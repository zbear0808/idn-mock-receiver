(ns idn-mock.sim.live
  "What the units receive, as it arrives, into frame events per fixture for
   the live preview: each unit's datagrams decoded a second time, by the
   same kind's :replay a recording goes through (idn-mock.sim.playback).
   The receivers keep only each channel's newest frame; a scanner wants
   every one, in order.

   Each unit has a queue and a thread of its own, so a unit that sends a
   lot, or a kind that decodes slowly, doesn't hold up the others' frames;
   each fixture's events stay in order. The units' :on-record only queues
   (hook), so they're never held up."
  (:require [idn-mock.kinds :as kinds]
            [idn-mock.sim.playback :as playback]
            [idn-mock.trace :as trace])
  (:import [java.util.concurrent ConcurrentHashMap LinkedBlockingQueue TimeUnit]
           [java.util.function Function]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn feed
  "A live feed. Its hooks queue from the start; start! names the units, so
   their header entries are the started units' own, as a recording's are."
  []
  {:queues (ConcurrentHashMap.)
   ;; Units not decoded (no :replay, or their kind threw): their hooks drop
   :off (ConcurrentHashMap/newKeySet)
   :events (atom [])
   :errors (atom [])
   :threads (atom [])})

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

(defn- worker [f i {:keys [step idle due]} unit events errors]
  (let [q (queue f i)]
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
                    _ (when (seq evs) (swap! events into evs))
                    _ (when (and item (seq evs) (trace/on? trace/arrival-event)) (trace-arrivals! item evs))
                    now (System/nanoTime)]
                (if (and (not= ::failed state) (>= now (due-ns due state checked)))
                  (let [[state evs] (run-unit state #(idle % now) errors unit)]
                    (when (seq evs) (swap! events into evs))
                    (recur state now))
                  (recur state checked))))))))))

(defn start!
  "Decode what the hooks queue, until stop!. units are the started units'
   header entries (idn-mock.record/unit-entry), in the order of the hooks'
   numbers. A unit whose kind has no :replay isn't decoded."
  [{:keys [events errors threads] :as f} units]
  (doseq [[i unit] (map-indexed vector units)
          :let [replay (playback/replay-of unit)]]
    (if-not replay
      (turn-off! f i)
      (let [t (Thread. ^Runnable (worker f i replay unit events errors)
                       (str "idn-mock-live-" i))]
        ;; The thread is this unit's alone, so its kind's classloader is its
        ;; context one for every :replay call, as kinds/call-in gives :start!,
        ;; at no cost a call
        (when-let [^ClassLoader cl (kinds/loader (kinds/of unit))]
          (.setContextClassLoader t cl))
        (.setDaemon t true)
        (.start t)
        (swap! threads conj t))))
  f)

(defn stop! [{:keys [^ConcurrentHashMap queues threads]}]
  (doseq [^LinkedBlockingQueue q (.values queues)] (.put q ::stop))
  (doseq [^Thread t @threads] (.join t 2000)))

(defn take-events!
  "The events decoded since the last take, in order."
  [{:keys [events]}]
  (first (swap-vals! events (constantly []))))
