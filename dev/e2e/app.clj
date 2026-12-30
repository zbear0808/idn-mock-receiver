(ns e2e.app
  "laser-show's half of dev/e2e/run.sh, on laser-show's classpath: the app in
   test mode streaming the default show's first cue to the mock's units, one
   laser a unit from port 7300."
  (:require [e2e.recording :as recording]
            [laser-show.app :as app]
            [laser-show.events.core :as events]
            [laser-show.idn.stream :as stream]
            [laser-show.services.show-clock :as show-clock]))

(defn- projector [i]
  {:name (str "P" i) :host "127.0.0.1" :port (+ 7300 i) :service-id 0 :enabled? true
   :zone-groups [] :exclude-from-all? false :tags #{}
   :scan-rate stream/DEFAULT_SCAN_RATE
   :output-config {:color-bit-depth 8 :xy-bit-depth 16}})

(defn -main [lasers seconds dir]
  (app/start-test!)
  (events/write-state! assoc :projectors
                       (into {} (for [i (range (parse-long lasers))] [(keyword (str "p" i)) (projector i)])))
  (events/dispatch! {:event/type :grid/trigger-cell :col 0 :row 0})
  (show-clock/start!)
  (events/dispatch! {:event/type :idn/start-multi-streaming})
  (Thread/sleep (* 1000 (parse-long seconds)))
  (recording/finish! (str dir "/app.jfr")))
