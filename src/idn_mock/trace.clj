(ns idn-mock.trace
  "The mock's events in Java Flight Recorder, beside the JVM's own (garbage
   collection, threads, CPU): what happened to each frame from its arrival
   to the window. Record with -XX:StartFlightRecording or jcmd; with no
   recording an event costs a flag check. dev/e2e/run.sh joins them with
   laser-show's.

   Times are System/nanoTime, as a datagram's :ns. An event's emittedNs is
   that clock as the event was made, so its distance from the event's
   startTime puts the JVM's events on the same clock."
  (:import [jdk.jfr AnnotationElement Category Event EventFactory EventType FlightRecorder FlightRecorderListener
            Name StackTrace ValueDescriptor]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defrecord ^:private Kind [^EventFactory factory ^EventType type])

(defn- kind
  "An event's Kind; nil, said once, when the JVM can't make it."
  [^String event-name texts numbers]
  (try
    (let [f (EventFactory/create [(AnnotationElement. Name event-name)
                                  (AnnotationElement. Category (into-array String ["IDN Mock"]))
                                  (AnnotationElement. StackTrace false)]
                                 (-> [(ValueDescriptor. Long/TYPE "emittedNs")]
                                     (into (map (fn [^String f] (ValueDescriptor. String f))) texts)
                                     (into (map (fn [^String f] (ValueDescriptor. Long/TYPE f))) numbers)))]
      (->Kind f (.getEventType f)))
    (catch Throwable t
      (binding [*out* *err*] (println "Flight Recorder has no" event-name "events:" (str t)))
      nil)))

(defonce ^{:doc "A frame decoded for the preview, and its fixture (unit/service): the sender's port and sequence number (-1 when its kind gives none)."}
  arrival-event
  (delay (kind "idn_mock.Arrival" ["fixture"] ["fromPort" "sequence" "points" "arrivedNs" "decodedNs"])))

(defonce ^{:doc "A frame given to its fixture's scanner. playing: 1 when it was scanning, and then leftNs is how long the frame came before what is already worked out, and late is 1 when the scan it could have been in had begun."}
  fed-event
  (delay (kind "idn_mock.Fed" ["fixture"] ["arrivedNs" "takenNs" "playing" "leftNs" "late"])))

(defonce ^{:doc "A frame's first scan: when, on the scanner's clock."}
  scan-event
  (delay (kind "idn_mock.Scan" ["fixture"] ["arrivedNs" "scanNs"])))

(defonce ^{:doc "An image: when its loop began, its shutter closed, its beams were ready, the GPU's thread took it, the GPU had it, and it came back."}
  drawn-event
  (delay (kind "idn_mock.Drawn" [] ["render" "startNs" "windowEndNs" "geometryNs" "gpuStartNs" "submittedNs" "imageNs"])))

(defonce ^{:doc "An image copied into the window."}
  shown-event
  (delay (kind "idn_mock.Shown" [] ["render" "shownNs"])))

(defn on?
  "Is a recording taking event (one of the vars above) now? Reads a
   flag: no lock (EventFactory's getEventType takes the recorder's), no
   throw. One not made yet, or that can't be made, is off."
  [event]
  (and (realized? event)
       (if-some [^Kind k @event]
         (.isEnabled ^EventType (.-type k))
         false)))

;; Made as the recorder starts, so not in the middle of a frame
(FlightRecorder/addListener
 (reify FlightRecorderListener
   (recorderInitialized [_ _recorder]
     (run! deref [arrival-event fed-event scan-event drawn-event shown-event]))))

(defonce ^:private failed? (atom false))

(defn emit!
  "Commit event with values, its fields in order after emittedNs. Never
   throws: the first failure is printed. Ask on? before making the values."
  [event values]
  (try
    (let [^Event e (.newEvent ^EventFactory (.-factory ^Kind @event))]
      (.set e 0 (System/nanoTime))
      (reduce (fn [^long i value] (.set e (int i) value) (inc i)) 1 values)
      (.commit e))
    (catch Throwable t
      (when (compare-and-set! failed? false true)
        (binding [*out* *err*] (println "A Flight Recorder event failed:" (str t) (pr-str values))))))
  nil)

(defn fixture-text
  "A fixture, [unit-name service-id], as the events name it."
  [[unit service]]
  (str unit "/" service))
