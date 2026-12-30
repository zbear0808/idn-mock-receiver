(ns e2e.recording
  "The end of a recorded run."
  (:import [java.nio.file Path]
           [jdk.jfr FlightRecorder Recording]))

(defn finish!
  "Write the recording -XX:StartFlightRecording began to file, say so, and
   end the JVM at once: closing the windows isn't part of the run."
  [file]
  (let [^Recording r (first (.getRecordings (FlightRecorder/getFlightRecorder)))]
    (.stop r)
    (.dump r (Path/of file (make-array String 0)))
    (println "RECORDED" file)
    (flush)
    (.halt (Runtime/getRuntime) 0)))
