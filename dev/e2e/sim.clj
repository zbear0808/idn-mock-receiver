(ns e2e.sim
  "The mock's half of dev/e2e/run.sh: sim preview, as its command line starts
   it, until DIR/stop appears."
  (:require [e2e.recording :as recording]
            [idn-mock.sim.main :as main])
  (:import [java.io File]))

(defn -main [dir & preview-args]
  (doto (Thread. (fn []
                   (while (not (.exists (File. (str dir "/stop")))) (Thread/sleep 200))
                   (recording/finish! (str dir "/sim.jfr")))
                 "e2e-stop")
    (.setDaemon true)
    (.start))
  (apply main/-main "preview" preview-args))
