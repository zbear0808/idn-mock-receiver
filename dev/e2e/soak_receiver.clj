(ns soak-receiver
  "The mock's half of a long run (run.sh soak): how much of --latency-ms is
   left as each frame reaches its scanner, into preallocated arrays."
  (:require [e2e-rec :as r]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.main :as main]
            [idn-mock.sim.preview]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.timeline :as timeline]))
(def N 2000000)
(def arrivals (r/table N 3)) ; unit, seq, arrival
(def decoded (r/table N 2))  ; arrival, decoded
(def feeds (r/table N 5))    ; arrival, fed at, scanner has played up to, its current frame's start, playing?
(def renders (r/table N 4))  ; k, start, window end, end
(def done (r/table N 2))     ; k, image back

(defn wrap! []
  (alter-var-root #'live/feed
                  (fn [f] (fn []
                            (let [fd (f)]
                              (add-watch (:events fd) ::soak
                                         (fn [_ _ old new]
                                           (let [now (System/nanoTime) c (count old)]
                                             (when (> (count new) c)
                                               (doseq [e (subvec new c) :when (= :frame (:type e))]
                                                 (r/rec! decoded (:ns e) now))))))
                              fd))))
  (alter-var-root #'live/hook
                  (fn [f] (fn [fd i]
                            (let [h (f fd i)]
                              (fn [d]
                                (let [^bytes b (:bytes d)]
                                  (r/rec! arrivals i (bit-or (bit-shift-left (bit-and (aget b 2) 0xFF) 8) (bit-and (aget b 3) 0xFF)) (:ns d)))
                                (h d))))))
  (alter-var-root #'timeline/feed
                  (fn [f] (fn [tl events]
                            (when-let [t (:t tl)]
                              (let [now (System/nanoTime)]
                                (doseq [e events :when (= :frame (:type e))]
                                  (r/rec! feeds (:ns e) now t (or (:t0 tl) 0) (if (= :playing (:mode tl)) 1 0)))))
                            (f tl events))))
  (alter-var-root #'film/frame-at
                  (fn [f] (fn [fl t0 t1 k]
                            (let [s (System/nanoTime) x (f fl t0 t1 k)]
                              (r/rec! renders k s t1 (System/nanoTime))
                              x))))
  (alter-var-root #'render/submit-frame!
                  (fn [f] (fn [rr job cb]
                            (f rr job (fn [bgra ms]
                                        (r/rec! done (:frame-number job) (System/nanoTime))
                                        (cb bgra ms)))))))

(defn -main [scene latency-ms secs out]
  (wrap!)
  (doto (Thread. (fn []
                   (let [stop (java.io.File. (str out ".stop"))
                         end (+ (System/currentTimeMillis) (* 1000 (parse-long secs)))]
                     (while (and (not (.exists stop)) (< (System/currentTimeMillis) end)) (Thread/sleep 200)))
                   (doseq [[n t] {"arrivals" arrivals "decoded" decoded "feeds" feeds "renders" renders "done" done}]
                     (r/dump (str out "-" n ".bin") t))
                   (println "RECEIVER-DONE") (flush)
                   (.halt (Runtime/getRuntime) 0)))
    (.setDaemon true) (.start))
  (main/-main "preview" "--scene" scene "--host" "127.0.0.1" "--latency-ms" latency-ms))
