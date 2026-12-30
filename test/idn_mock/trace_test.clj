(ns idn-mock.trace-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.trace :as trace])
  (:import [java.io File]
           [jdk.jfr Recording]
           [jdk.jfr.consumer RecordedEvent RecordingFile]))

(defn- recorded
  "Our events recorded while (f) runs."
  [f]
  (let [file (File/createTempFile "idn-mock-trace" ".jfr")]
    (try
      (with-open [r (Recording.)]
        (.start r) (f) (.stop r) (.dump r (.toPath file)))
      (filterv (fn [^RecordedEvent e] (.startsWith (.getName (.getEventType e)) "idn_mock."))
               (RecordingFile/readAllEvents (.toPath file)))
      (finally (.delete file)))))

(deftest events-need-no-setup-test
  (is (not (trace/on? trace/fed-event)) "no recording")
  (let [before (System/nanoTime)
        [^RecordedEvent e :as events] (recorded #(do (is (trace/on? trace/fed-event))
                                                     (trace/emit! trace/fed-event ["U/1" 10 20 1 -5 0])))]
    (is (= 1 (count events)))
    (is (= ["U/1" 10 20 -5] [(.getString e "fixture") (.getLong e "arrivedNs") (.getLong e "takenNs") (.getLong e "leftNs")]))
    (is (<= before (.getLong e "emittedNs") (System/nanoTime)))))

(deftest a-failure-never-throws-test
  (is (= [] (recorded #(trace/emit! trace/fed-event [1 2 3 4 5 6]))) "a number for a name")
  (testing "an event that can't be made is off"
    (let [broken (delay (#'trace/kind "idn_mock.Broken" [] ["not a field name"]))]
      (is (nil? @broken))
      (is (= [] (recorded #(is (not (trace/on? broken)))))))))
