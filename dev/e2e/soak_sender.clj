(ns soak-sender
  "laser-show's half of a long run (run.sh soak): only the ticks' and sends'
   times, into preallocated arrays."
  (:require [e2e-rec :as r] [e2e-sender :as s]
            [laser-show.app :as app]
            [laser-show.backend.streaming-engine :as se]
            [laser-show.events.core :as events]
            [laser-show.services.show-clock :as show-clock]))
(def ticks (r/table 1000000 3))
(def sends (r/table 2000000 4))
(defn -main [n secs out]
  (let [n (parse-long n)]
    (alter-var-root #'show-clock/tick!
                    (fn [f] (fn [now-ns wall-ms]
                              (let [snap (f now-ns wall-ms)]
                                (r/rec! ticks (:tick snap) now-ns (:at-ns snap))
                                snap))))
    (alter-var-root #'se/send-frame!
                    (fn [f] (fn [engine frame session owner source ctx]
                              (let [x (f engine frame session owner source ctx)]
                                (r/rec! sends (- (:target-port session) 7300) @(:sequence-counter session) (or (:tick ctx) -1) (System/nanoTime))
                                x))))
    (app/start-test!)
    (events/write-state! assoc :projectors (into {} (for [i (range n)] [(keyword (str "p" i)) (s/projector i)])))
    (events/dispatch! {:event/type :grid/trigger-cell :col 0 :row 0})
    (show-clock/start!)
    (events/dispatch! {:event/type :idn/start-multi-streaming})
    (Thread/sleep (* 1000 (parse-long secs)))
    (r/dump (str out "-ticks.bin") ticks)
    (r/dump (str out "-sends.bin") sends)
    (println "SENDER-DONE") (flush)
    (.halt (Runtime/getRuntime) 0)))
