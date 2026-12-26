(ns idn-mock.trace
  "The mock's events in Java Flight Recorder, beside the JVM's own (garbage
   collection, threads, CPU): what happened to each frame from its arrival
   to the window. Record with -XX:StartFlightRecording or jcmd; with no
   recording an event costs a flag check. dev/e2e/run.sh joins them with
   laser-show's.

   Times are System/nanoTime, as a datagram's :ns. An event's emittedNs is
   that clock as the event was made, so its distance from the event's
   startTime puts the JVM's events on the same clock."
  (:import [jdk.jfr AnnotationElement Category Event EventFactory FlightRecorder Name StackTrace ValueDescriptor]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- factory
  "An event's factory; nil, said once, when the JVM can't make it."
  [^String event-name texts numbers]
  (try
    (EventFactory/create [(AnnotationElement. Name event-name)
                          (AnnotationElement. Category (into-array String ["IDN Mock"]))
                          (AnnotationElement. StackTrace false)]
                         (-> [(ValueDescriptor. Long/TYPE "emittedNs")]
                             (into (map (fn [^String f] (ValueDescriptor. String f))) texts)
                             (into (map (fn [^String f] (ValueDescriptor. Long/TYPE f))) numbers)))
    (catch Throwable t
      (binding [*out* *err*] (println "Flight Recorder has no" event-name "events:" (str t)))
      nil)))

(defonce ^{:doc "A frame decoded for the preview: the sender's port and sequence number (-1 when its kind gives none)."}
  arrival-event
  (delay (factory "idn_mock.Arrival" ["unit"] ["fromPort" "sequence" "arrivedNs" "decodedNs"])))

(defonce ^{:doc "A frame given to its projector's scanner while it played: leftNs, how long before the scanner needed it (negative: late)."}
  fed-event
  (delay (factory "idn_mock.Fed" ["projector"] ["arrivedNs" "takenNs" "leftNs"])))

(defonce ^{:doc "A frame's first scan: when, on the scanner's clock."}
  scan-event
  (delay (factory "idn_mock.Scan" ["projector"] ["arrivedNs" "scanNs"])))

(defonce ^{:doc "An image: when its loop began, its shutter closed, its beams were ready, the GPU's thread took it, the GPU had it, and it came back."}
  drawn-event
  (delay (factory "idn_mock.Drawn" [] ["render" "startNs" "windowEndNs" "geometryNs" "gpuStartNs" "submittedNs" "imageNs"])))

(defonce ^{:doc "An image copied into the window."}
  shown-event
  (delay (factory "idn_mock.Shown" [] ["render" "shownNs"])))

(defn on?
  "Is a recording taking event (one of the vars above) now? Never
   throws: one that can't be made is off."
  [event]
  (boolean (and (FlightRecorder/isInitialized)
                (when-some [^EventFactory f @event]
                  (.isEnabled (.getEventType f))))))

(defonce ^:private failed? (atom false))

(defn emit!
  "Commit event with values, its fields in order after emittedNs. Never
   throws: the first failure is printed. Ask on? before making the values."
  [event values]
  (try
    (let [^Event e (.newEvent ^EventFactory @event)]
      (.set e 0 (System/nanoTime))
      (reduce (fn [^long i value] (.set e (int i) value) (inc i)) 1 values)
      (.commit e))
    (catch Throwable t
      (when (compare-and-set! failed? false true)
        (binding [*out* *err*] (println "A Flight Recorder event failed:" (str t) (pr-str values))))))
  nil)
