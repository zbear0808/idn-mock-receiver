(ns idn-mock.sim.live
  "What the units receive, as it arrives, into frame events per fixture for
   the live preview: each unit's datagrams decoded a second time, by the
   same kind's :replay a recording goes through (idn-mock.sim.playback).
   The receivers keep only each channel's newest frame; a scanner wants
   every one, in order.

   Each unit has a queue and a thread of its own, so a unit that sends a
   lot, or a kind that decodes slowly, doesn't hold up the others' frames;
   each fixture's events stay in order. The units' :on-record only queues
   (hook), so they're never held up.

   A unit is a number, its place in a scene or its :id in a rig
   (idn-mock.rig), and may come and go while the feed runs (start-unit!,
   stop-unit!). One with a buffer (idn-mock.buffer) has its frames' times
   moved to when they play (play-out)."
  (:require [idn-mock.buffer :as buffer]
            [idn-mock.kinds :as kinds]
            [idn-mock.sim.playback :as playback]
            [idn-mock.trace :as trace])
  (:import [idn_mock.buffer Buffer]
           [java.util.concurrent ConcurrentHashMap LinkedBlockingQueue TimeUnit]
           [java.util.function Function]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn feed
  "A live feed. Its hooks queue from the start; start! names the units, so
   their header entries are the started units' own, as a recording's are.
   :latency-ns is how long after a frame's time the view shows it: a
   buffer's delay counts towards it, not on top of it."
  [& [{:keys [latency-ns] :or {latency-ns 0}}]]
  {:latency-ns latency-ns
   :queues (ConcurrentHashMap.)
   ;; Units not decoded (no :replay, or their kind threw): their hooks drop
   :off (ConcurrentHashMap/newKeySet)
   :events (atom [])
   :errors (atom [])
   ;; {number {:unit :thread}}
   :units (atom {})})

(def ^:private new-queue
  (reify Function (apply [_ _] (LinkedBlockingQueue.))))

(defn- queue ^LinkedBlockingQueue [{:keys [^ConcurrentHashMap queues]} i]
  (.computeIfAbsent queues (long i) new-queue))

(defn hook
  "The :on-record function for unit number i."
  [{:keys [^java.util.Set off] :as f} i]
  (let [q (queue f i)
        i (long i)]
    (fn [d] (when-not (.contains off i) (.put q d)))))

(defn- turn-off! [{:keys [^java.util.Set off] :as f} i]
  (.add off (long i))
  (.clear (queue f i)))

(defn- run-unit
  "[state events] after (f state), f returning [state events]. A kind that
   throws stops being decoded (::failed), and says so once."
  [state f errors unit]
  (try
    (f state)
    (catch Throwable t
      (let [msg (str "Live replay stops for unit \"" (:name unit) "\": its kind " (:kind unit) " threw " t)]
        (swap! errors conj msg)
        (binding [*out* *err*] (println msg)))
      [::failed []])))

(def ^:private ^:const idle-every-ns
  ;; Links time out by the clock, not by the next datagram: every 100 ms,
  ;; whatever arrives, the silent ones go
  100000000)

(defn- due-ns
  "When idle is next due: every 100 ms, or sooner when the kind's :due says
   its output changes before then (a FIFO running dry, a timeout)."
  ^long [due state ^long checked]
  (let [every (+ checked idle-every-ns)]
    (if-let [d (when due (try (due state) (catch Throwable _ nil)))]
      (min every (long d))
      every)))

(defn- trace-arrivals!
  "An Arrival for each frame among evs, decoded from item."
  [item evs]
  (let [now (System/nanoTime)]
    (doseq [e evs :when (= :frame (:type e))]
      (trace/emit! trace/arrival-event [(trace/fixture-text (:fixture e)) (long (or (:port item) -1)) (long (or (:seq e) -1))
                                        (long (count (:points e)))
                                        (long (:ns e)) now]))))

(defn play-out
  "[buffers' events'] of a unit's events with a buffer of size-ms:
   each frame's :ns is when it plays, less lead-ns at most, and :arrived-ns
   when it came, for a trace; one the full buffer dropped is gone. buffers
   is {channel {:b :fixture}}, from {}. It has the receiver's arrival times
   and timestamps, so the two views agree. A new size starts over, and a
   :dark clears what was still to play."
  [buffers size-ms lead-ns events]
  (let [size-ms (long size-ms)
        lead (min (* 1000000 size-ms) (long lead-ns))]
    (if (and (zero? size-ms) (empty? buffers))
      [buffers events]
      (reduce
       (fn [[bufs out] {:keys [type fixture channel ns timestamp duration-us] :as e}]
         (if (= :dark type)
           [(into {} (remove #(= fixture (:fixture (val %)))) bufs) (conj out e)]
           (let [^Buffer b (get-in bufs [channel :b])
                 same? (and b (= size-ms (buffer/size-ms b)))
                 out (if (and b (not same?)) (conj out {:type :dark :fixture fixture :ns ns}) out)]
             (if (zero? size-ms)
               [(dissoc bufs channel) (conj out e)]
               (let [^Buffer b (buffer/frame (if same? b (buffer/buffer size-ms)) ns timestamp duration-us)
                     at (.-play-at b)]
                 [(assoc bufs channel {:b b :fixture fixture})
                  (if (neg? at) out (conj out (assoc e :ns (- at lead) :arrived-ns ns)))])))))
       [buffers []] events))))

(defn- worker [{:keys [latency-ns] :as f} i {:keys [step idle due]} unit buffer-size events errors]
  (let [q (queue f i)
        buffers (volatile! {})
        put! (fn [evs]
               (when (seq evs)
                 (let [[bufs evs] (play-out @buffers (if buffer-size @buffer-size 0) latency-ns evs)]
                   (vreset! buffers bufs)
                   (swap! events into evs))))]
    (fn []
      (loop [state {} checked (System/nanoTime)]
        (if (= ::failed state)
          (turn-off! f i)
          (let [wait (- (due-ns due state checked) (System/nanoTime))
                ;; macOS wakes a timed wait up to about half its length late:
                ;; wait half of what's left, and again, so idle runs on time
                wait (if (> wait 2000000) (quot wait 2) wait)
                item (if (pos? wait) (.poll q wait TimeUnit/NANOSECONDS) (.poll q))]
            (when-not (= ::stop item)
              (let [[state evs] (if item (run-unit state #(step % unit item) errors unit) [state []])
                    _ (put! evs)
                    ;; As they came, not as the buffer plays them: what it drops arrived too
                    _ (when (and item (seq evs) (trace/on? trace/arrival-event)) (trace-arrivals! item evs))
                    now (System/nanoTime)]
                (if (and (not= ::failed state) (>= now (due-ns due state checked)))
                  (let [[state evs] (run-unit state #(idle % now) errors unit)]
                    (put! evs)
                    (recur state now))
                  (recur state checked))))))))))

(defn start-unit!
  "Decode what unit number i's hook queues. unit is its header entry
   (idn-mock.record/unit-entry); buffer-size the atom of its buffer's size in
   ms, or nil. A unit whose kind has no :replay isn't decoded."
  ([f i unit] (start-unit! f i unit nil))
  ([{:keys [events errors units] :as f} i unit buffer-size]
   (if-let [replay (playback/replay-of unit)]
     (let [t (Thread. ^Runnable (worker f i replay unit buffer-size events errors)
                      (str "idn-mock-live-" i))]
       ;; The thread is this unit's alone, so its kind's classloader is its
       ;; context one for every :replay call, as kinds/call-in gives :start!,
       ;; at no cost a call
       (when-let [^ClassLoader cl (kinds/loader (kinds/of unit))]
         (.setContextClassLoader t cl))
       (.setDaemon t true)
       (swap! units assoc i {:unit unit :thread t})
       (.start t))
     (turn-off! f i))
   f))

(defn stop-unit!
  "Stop decoding unit number i, and turn its fixtures dark. A hook made
   for i after this is a new unit's, decoded from its start."
  [{:keys [^ConcurrentHashMap queues ^java.util.Set off units events]} i]
  (let [{:keys [unit ^Thread thread]} (get @units i)]
    (when-let [^LinkedBlockingQueue q (.remove queues (long i))]
      (.put q ::stop))
    (when thread (.join thread 2000))
    (.remove off (long i))
    (swap! units dissoc i)
    (when unit
      (let [now (System/nanoTime)]
        (swap! events into (map (fn [s] {:type :dark :fixture [(:name unit) (:id s)] :ns now})) (:services unit))))))

(defn start!
  "Decode what the hooks queue, until stop!. started are the units' header
   entries (idn-mock.record/unit-entry), in the order of the hooks' numbers."
  [f started]
  (doseq [[i unit] (map-indexed vector started)]
    (start-unit! f i unit))
  f)

(defn stop! [{:keys [^ConcurrentHashMap queues units]}]
  (doseq [^LinkedBlockingQueue q (.values queues)] (.put q ::stop))
  (doseq [{:keys [^Thread thread]} (vals @units)] (.join thread 2000)))

(defn take-events!
  "The events decoded since the last take, in order."
  [{:keys [events]}]
  (first (swap-vals! events (constantly []))))
