(ns idn-mock.sim.live
  "What the units receive, as it arrives, into frame events per fixture for
   the live preview: each unit's datagrams decoded a second time, on a
   thread of their own, by the same replay/step a recording goes through.
   The receivers keep only each channel's newest frame; a scanner wants
   every one, in order.

   The receivers' :on-datagram only queues (hook), so they're never held
   up."
  (:require [idn-mock.sim.replay :as replay])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(defn feed
  "A live feed for units (their header entries: {:name :services}, in the
   order of the hooks' numbers). Start it with start!."
  [units]
  {:units (vec units)
   :queue (LinkedBlockingQueue.)
   :events (atom [])
   :thread (promise)})

(defn hook
  "The :on-datagram function for unit number i."
  [{:keys [^LinkedBlockingQueue queue]} i]
  (let [i (long i)]
    (fn [d] (.put queue [i d]))))

(defn start!
  "Decode what the hooks queue, until stop!."
  [{:keys [units ^LinkedBlockingQueue queue events thread] :as f}]
  (deliver thread
           (doto (Thread.
                  (fn []
                    ;; Links time out by the clock, not by the next datagram:
                    ;; every 100 ms, whatever arrives, the silent ones go
                    (let [expire (fn [states]
                                   (let [now (System/nanoTime)
                                         [states evs] (reduce (fn [[sts evs] [i u]]
                                                                (let [[u e] (replay/idle u now)]
                                                                  [(assoc sts i u) (into evs e)]))
                                                              [states []] states)]
                                     (when (seq evs) (swap! events into evs))
                                     states))]
                      (loop [states {} checked (System/nanoTime)]
                        (let [item (.poll queue 100 TimeUnit/MILLISECONDS)
                              states (if (= ::stop item)
                                       states
                                       (if-let [[i d] item]
                                         (let [[u evs] (replay/step (get states i {}) (nth units i) d)]
                                           (when (seq evs) (swap! events into evs))
                                           (assoc states i u))
                                         states))
                              now (System/nanoTime)]
                          (when-not (= ::stop item)
                            (if (> (- now (long checked)) 100000000)
                              (recur (expire states) now)
                              (recur states checked)))))))
                  "idn-mock-live")
             (.setDaemon true)
             (.start)))
  f)

(defn stop! [{:keys [^LinkedBlockingQueue queue thread]}]
  (.put queue ::stop)
  (when (realized? thread) (.join ^Thread @thread 2000)))

(defn take-events!
  "The events decoded since the last take, in order."
  [{:keys [events]}]
  (first (swap-vals! events (constantly []))))
