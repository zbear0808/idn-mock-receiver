(ns idn-mock.sim.live
  "What the units receive, as it arrives, into frame events per fixture for
   the live preview: each unit's datagrams decoded a second time, on a
   thread of their own, by the same kind's :replay a recording goes through
   (idn-mock.sim.playback).
   The receivers keep only each channel's newest frame; a scanner wants
   every one, in order.

   The units' :on-record only queues (hook), so they're never held
   up."
  (:require [idn-mock.sim.playback :as playback])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(defn feed
  "A live feed. Its hooks queue from the start; start! names the units, so
   their header entries are the started units' own, as a recording's are."
  []
  {:queue (LinkedBlockingQueue.)
   :events (atom [])
   :errors (atom [])
   :thread (promise)})

(defn hook
  "The :on-record function for unit number i."
  [{:keys [^LinkedBlockingQueue queue]} i]
  (let [i (long i)]
    (fn [d] (.put queue [i d]))))

(defn- run-unit
  "[states events] after (f state) for unit i, f returning [state events].
   A unit whose kind throws stops being decoded, and says so once: the
   others go on."
  [[states evs] i f errors unit]
  (if (= ::failed (get states i))
    [states evs]
    (try
      (let [[u e] (f (get states i {}))]
        [(assoc states i u) (into evs e)])
      (catch Throwable t
        (let [msg (str "Live replay stops for unit \"" (:name unit) "\": its kind " (:kind unit) " threw " t)]
          (swap! errors conj msg)
          (binding [*out* *err*] (println msg)))
        [(assoc states i ::failed) evs]))))

(defn start!
  "Decode what the hooks queue, until stop!. units are the started units'
   header entries (idn-mock.record/unit-entry), in the order of the hooks'
   numbers."
  [{:keys [^LinkedBlockingQueue queue events errors thread] :as f} units]
  (let [units (vec units)
        replays (mapv playback/replay-of units)]
    (deliver thread
             (doto (Thread.
                    (fn []
                      ;; Links time out by the clock, not by the next datagram:
                      ;; every 100 ms, whatever arrives, the silent ones go
                      (let [expire (fn [states]
                                     (let [now (System/nanoTime)
                                           [states evs] (reduce (fn [acc i]
                                                                  (run-unit acc i #((:idle (get replays i)) % now) errors (nth units i)))
                                                                [states []] (keys states))]
                                       (when (seq evs) (swap! events into evs))
                                       states))]
                        (loop [states {} checked (System/nanoTime)]
                          (let [item (.poll queue 100 TimeUnit/MILLISECONDS)
                                states (if (= ::stop item)
                                         states
                                         (if-let [[i d] item]
                                           (if-let [{:keys [step]} (get replays i)]
                                             (let [[states evs] (run-unit [states []] i #(step % (nth units i) d) errors (nth units i))]
                                               (when (seq evs) (swap! events into evs))
                                               states)
                                             states)
                                           states))
                                now (System/nanoTime)]
                            (when-not (= ::stop item)
                              (if (> (- now (long checked)) 100000000)
                                (recur (expire states) now)
                                (recur states checked)))))))
                    "idn-mock-live")
               (.setDaemon true)
               (.start))))
  f)

(defn stop! [{:keys [^LinkedBlockingQueue queue thread]}]
  (.put queue ::stop)
  (when (realized? thread) (.join ^Thread @thread 2000)))

(defn take-events!
  "The events decoded since the last take, in order."
  [{:keys [events]}]
  (first (swap-vals! events (constantly []))))
