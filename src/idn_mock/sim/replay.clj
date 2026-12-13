(ns idn-mock.sim.replay
  "A recording (idn-mock.record) back into what each projector was sent:
   frame events per fixture, a fixture being [unit-name service-id], the
   service a laser on a unit is.

   Each unit's datagrams go through wire/decode-step in order, as the
   receiver does, and a channel goes to the service its configuration routed
   it to, as receiver/stream-update keeps it. Service ID 0 is the unit's
   default service (Stream §2.2).

   An event is one of
     {:type :frame :fixture f :ns arrival :points [[x y r g b] ...]
      :duration-us d :once? bool :channel [[address port] channel]}
     {:type :dark :fixture f :ns when}
   :dark when the channel closes, or its link times out a second after the
   last packet (Hello §6.2.2, §7.2)."
  (:require [idn-mock.record :as record]
            [idn-mock.wire :as wire]))

(def ^:private ^:const link-timeout-ns
  ;; Hello §7.2: a link times out after 1 second
  1000000000)

(defn- default-service [unit]
  (or (:id (first (filter :default? (:services unit))))
      (:id (first (:services unit)))
      1))

(defn- fixture [unit service]
  [(:name unit) (if (zero? (long service)) (default-service unit) service)])

(defn- leave
  "[ustate events]: channel k gone from its fixture at ns. The fixture goes
   dark unless another channel still draws on it."
  [ustate events k ns]
  (if-let [f (get-in ustate [:channels k])]
    (let [u (update ustate :channels dissoc k)]
      [u (if (some #{f} (vals (:channels u))) events (conj events {:type :dark :fixture f :ns ns}))])
    [ustate events]))

(defn- darken
  "[ustate events]: the sender's channels in chs gone dark at ns."
  [ustate events sender chs ns]
  (reduce (fn [[u evs] ch] (leave u evs [sender ch] ns)) [ustate events] chs))

(defn- sender-channels [ustate sender]
  (keep (fn [[[s ch] _]] (when (= s sender) ch)) (:channels ustate)))

(defn- expire
  "[ustate events] with the links silent for the timeout by ns closed."
  [ustate events ns]
  (let [[wire-state gone] (wire/expire (:wire ustate) ns)]
    (reduce (fn [[u evs] sender]
              (darken u evs sender (sender-channels u sender)
                      (+ (long (get-in u [:last-ns sender])) link-timeout-ns)))
            [(assoc ustate :wire wire-state) events]
            gone)))

(defn step
  "A unit's replay state (from {}) after datagram d, and the events it
   brings: [ustate' events]. unit is the recording header's entry for it."
  [ustate unit {:keys [address port ns] :as d}]
  (let [sender [address port]
        [ustate events] (expire ustate [] ns)
        [msg wire-state] (wire/decode-step (:wire ustate) d)
        ustate (-> ustate (assoc :wire wire-state) (assoc-in [:last-ns sender] ns))
        ch (:channel-id msg)
        [ustate events] (if (:timed-out? msg)
                          (darken ustate events sender (:closed-channels msg)
                                  (+ (long (get-in ustate [:last-ns sender] ns)) link-timeout-ns))
                          [ustate events])
        [ustate events] (if-let [f (and ch (:routed-service msg) (fixture unit (:routed-service msg)))]
                          (let [k [sender ch]
                                ;; Routed elsewhere: it leaves the service it drew on
                                [u evs] (if (= f (get-in ustate [:channels k] f))
                                          [ustate events]
                                          (leave ustate events k ns))]
                            [(assoc-in u [:channels k] f) evs])
                          [ustate events])
        events (if-let [f (and (:frame? msg) (get-in ustate [:channels [sender ch]]))]
                 (conj events {:type :frame :fixture f :ns ns
                               :points (or (wire/points msg) [])
                               :duration-us (:duration-us msg)
                               :once? (boolean (:once? msg))
                               :channel [sender ch]})
                 events)]
    (if (and (seq (:closed-channels msg)) (not (:timed-out? msg)))
      (darken ustate events sender (:closed-channels msg) ns)
      [ustate events])))

(defn idle
  "A unit's replay state when nothing has arrived by now-ns, and the events
   that brings: links silent for a second time out (Hello §7.2). For live
   use, where the next datagram may be a long time coming."
  [ustate now-ns]
  (expire ustate [] now-ns))

(defn finish
  "The events at the recording's end: every link still open times out a
   second after its last packet."
  [ustate]
  (if-let [last-ns (seq (vals (:last-ns ustate)))]
    (second (expire ustate [] (+ (long (apply max last-ns)) link-timeout-ns 1)))
    []))

(defn events
  "Every event of the recording at path, in the order its records were
   written (each fixture's in time order)."
  [path]
  (let [{:keys [units]} (record/header path)
        [states evs] (reduce (fn [[states evs] {:keys [unit] :as r}]
                               (let [[u e] (step (get states unit {}) (nth units unit) (dissoc r :unit))]
                                 [(assoc states unit u) (into evs e)]))
                             [{} []]
                             (record/records path))]
    (into evs (mapcat finish (vals states)))))

(defn by-fixture
  "events grouped by fixture, each fixture's in order."
  [events]
  (reduce (fn [m e] (update m (:fixture e) (fnil conj []) e)) {} events))
