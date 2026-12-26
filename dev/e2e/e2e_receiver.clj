(ns e2e-receiver
  "The mock's half of the stage breakdown (run.sh stages): sim preview, with
   wrappers that stamp a frame from its arrival to its GPU submit."
  (:require [idn-mock.gpu :as gpu]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.main :as main]
            [idn-mock.sim.preview]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.timeline :as timeline])
  (:import [java.util.concurrent ConcurrentLinkedQueue ConcurrentHashMap]))

(def arrivals (ConcurrentLinkedQueue.)) ; port-index, seq, arrival ns
(def decoded (ConcurrentLinkedQueue.))  ; arrival ns, in-the-feed ns
(def taken (ConcurrentLinkedQueue.))    ; arrival ns, picked up by render loop ns
(def starts (ConcurrentHashMap.))       ; available ns -> scanner's start ns
(def renders (ConcurrentLinkedQueue.))  ; k, frame-at start, t1, frame-at end
(def submits (ConcurrentLinkedQueue.))  ; k, render! start, submit! start, submit! end
(def readbacks (ConcurrentLinkedQueue.)); k, image back on the CPU ns
(def current (volatile! nil))

(defn wrap! []
  (alter-var-root #'live/feed
                  (fn [f] (fn []
                            (let [fd (f)]
                              (add-watch (:events fd) ::e2e
                                         (fn [_ _ old new]
                                           (let [now (System/nanoTime) c (count old)]
                                             (when (> (count new) c)
                                               (doseq [e (subvec new c) :when (= :frame (:type e))]
                                                 (.add decoded (long-array [(:ns e) now])))))))
                              fd))))
  (alter-var-root #'live/hook
                  (fn [f] (fn [fd i]
                            (let [h (f fd i)]
                              (fn [d]
                                (let [^bytes b (:bytes d)]
                                  (.add arrivals (long-array [i (bit-or (bit-shift-left (bit-and (aget b 2) 0xFF) 8)
                                                                        (bit-and (aget b 3) 0xFF))
                                                              (:ns d)])))
                                (h d))))))
  (alter-var-root #'live/take-events!
                  (fn [f] (fn [fd]
                            (let [evs (f fd) now (System/nanoTime)]
                              (doseq [e evs :when (= :frame (:type e))]
                                (.add taken (long-array [(:ns e) now])))
                              evs))))
  (alter-var-root #'timeline/begin
                  (fn [f] (fn [tl fr ^long t]
                            (let [r (f tl fr t)]
                              (when (= :playing (:mode r))
                                (.putIfAbsent ^ConcurrentHashMap starts (:avail fr) (:t0 r)))
                              r))))
  (alter-var-root #'film/frame-at
                  (fn [f] (fn [fl t0 t1 k]
                            (let [s (System/nanoTime) r (f fl t0 t1 k)]
                              (.add renders (long-array [k s t1 (System/nanoTime)]))
                              r))))
  (alter-var-root #'render/render!
                  (fn [f] (fn [st job]
                            (vreset! current [(:frame-number job) (System/nanoTime)])
                            (try (f st job) (finally (vreset! current nil))))))
  (alter-var-root #'gpu/submit!
                  (fn [f] (fn [ctx g]
                            (let [s (System/nanoTime) r (f ctx g) e (System/nanoTime)]
                              (when-let [[k rs] @current]
                                (.add submits (long-array [k rs s e])))
                              r))))
  (alter-var-root #'render/submit-frame!
                  (fn [f] (fn [r job cb]
                            (f r job (fn [bgra ms]
                                       (.add readbacks (long-array [(:frame-number job) (System/nanoTime)]))
                                       (cb bgra ms)))))))

(defn dump [^String path rows]
  (with-open [w (java.io.PrintWriter. path)]
    (doseq [r rows] (.println w (apply str (interpose "," (seq r)))))))

(defn -main [scene latency-ms secs out]
  (wrap!)
  (doto (Thread. (fn []
                   (let [stop (java.io.File. (str out ".stop"))
                         end (+ (System/currentTimeMillis) (* 1000 (parse-long secs)))]
                     (while (and (not (.exists stop)) (< (System/currentTimeMillis) end)) (Thread/sleep 100)))
                   (dump (str out "-arrivals.csv") arrivals)
                   (dump (str out "-decoded.csv") decoded)
                   (dump (str out "-taken.csv") taken)
                   (dump (str out "-starts.csv") (map (fn [[a b]] [a b]) starts))
                   (dump (str out "-renders.csv") renders)
                   (dump (str out "-submits.csv") submits)
                   (dump (str out "-readbacks.csv") readbacks)
                   (println "RECEIVER-DONE" (count arrivals) (count submits))
                   (flush)
                   (.halt (Runtime/getRuntime) 0)))
    (.setDaemon true) (.start))
  (main/-main "preview" "--scene" scene "--host" "127.0.0.1" "--latency-ms" latency-ms
              "--snapshot" (str out ".png") "--after" "100000"))
