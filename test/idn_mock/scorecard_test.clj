(ns idn-mock.scorecard-test
  "The allocation scorecard: bytes the receiving and live threads' code
   allocates per datagram (a count, not a timing), each metric warmed
   3,000 calls then averaged over 500, in a JVM of its own with escape
   analysis off so that every run counts the same, against scorecard.edn.
   A metric fails above its baseline × 1.15 and below × 0.85: a change to
   the hot path (AGENTS.md, Latency) says what it did to these.
   clj -M:<platform>:test -n idn-mock.scorecard-test"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.hello :as hello]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as receiver]
            [idn-mock.sim.replay :as replay]
            [idn-mock.toy-kind :as toy]
            [idn-mock.unit.api :as api]
            [idn-mock.wire :as wire])
  (:import [com.sun.management ThreadMXBean]
           [java.io File]
           [java.lang.management ManagementFactory]
           [java.util Map]
           [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private baseline-file "test/idn_mock/scorecard.edn")

(def ^:private ^:const warm-up 3000)
(def ^:private ^:const measured 500)
(def ^:private ^:const points-a-frame 200)

(def counting-jvm-opts
  ;; The shipped flags that change an object's size (deps.edn :run), so the
  ;; counts are of the objects the app makes
  ["-XX:-DoEscapeAnalysis" "-XX:+UseSerialGC" "-Xmx1g" "-XX:+UseCompactObjectHeaders"
   "-Djavafx.enablePreview=true" "-Djavafx.suppressPreviewWarning=true" "--enable-native-access=ALL-UNNAMED"
   "-Dglass.platform=headless" "-Dprism.order=sw" "-Djava.awt.headless=true"])

(defn- counts-allocations? []
  (let [mx (ManagementFactory/getThreadMXBean)]
    (and (instance? ThreadMXBean mx) (.isThreadAllocatedMemorySupported ^ThreadMXBean mx))))

(defn- allocated ^long []
  (.getCurrentThreadAllocatedBytes ^ThreadMXBean (ManagementFactory/getThreadMXBean)))

(defn- bytes-per-call
  "f is called with 0, 1, … : its inputs are made before counting starts,
   so only the code under test is counted."
  ^double [f]
  (dotimes [i warm-up] (f i))
  (let [before (allocated)]
    (dotimes [i measured] (f (+ warm-up i)))
    (/ (double (- (allocated) before)) (double measured))))

(def ^:private frame-points
  (into [[0.0 0.0 0.0 0.0 0.0]] (repeat (dec points-a-frame) [0.5 -0.5 1.0 0.5 0.25])))

(defn- idn-datagrams
  "warm-up + measured datagrams of frames from one sender, cmd 0x40 or
   0x41, 1 ms apart, each with the routed configuration: a sender's
   sequence numbers and timestamps."
  [cmd]
  (let [^bytes t (p/frame-packet 1 0 0 frame-points)]
    (mapv (fn [^long i]
            (let [b (aclone t)
                  sq (bit-and i 0xFFFF)
                  ts (bit-and (* i 1000) 0xFFFFFFFF)]
              (aset b 0 (unchecked-byte cmd))
              (aset b 2 (unchecked-byte (bit-shift-right sq 8)))
              (aset b 3 (unchecked-byte sq))
              (dotimes [j 4] (aset b (+ 8 j) (unchecked-byte (bit-shift-right ts (* 8 (- 3 j))))))
              {:address "127.0.0.1" :port 5000 :ns (* i 1000000) :bytes b}))
          (range (+ warm-up measured)))))

(defn- idn-decode []
  (let [ds (idn-datagrams 0x40)
        state (volatile! {})
        last-msg (volatile! nil)]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [[msg st] (wire/decode-step @state (nth ds i) {:samples? false})]
                                (vreset! state st)
                                (vreset! last-msg msg))))
     :points (count (wire/points @last-msg))
     :problems (:problems @last-msg)}))

(defn- idn-receive
  "The receiving thread's work on a datagram, without the socket: keep it,
   decode it, update :streams."
  []
  (let [ds (idn-datagrams 0x40)
        keep-last @#'receiver/keep-last
        stream-update @#'receiver/stream-update
        received (volatile! [])
        state (volatile! {})
        streams (volatile! {})]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [d (nth ds i)
                                    _ (vswap! received keep-last 64 d)
                                    [msg st] (wire/decode-step @state d {:samples? false})]
                                (vreset! state st)
                                (vswap! streams stream-update msg 0))))
     :points (mapv (comp count :points) (vals @streams))}))

(defn- idn-ack
  "A 0x41 frame decoded and its acknowledgement built (Hello §6.3.3)."
  []
  (let [ds (idn-datagrams 0x41)
        state (volatile! {})
        acks (long-array 1)]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [d (nth ds i)
                                    ^bytes b (:bytes d)
                                    [msg st] (wire/decode-step @state d {:samples? false})]
                                (vreset! state st)
                                (when-let [a (:ack msg)]
                                  (aset acks 0 (inc (aget acks 0)))
                                  (hello/ack-response {:client-group (bit-and (aget b 1) 0x0F) :seq (:seq msg)} a)))))
     :acks (aget acks 0)}))

(defn- idn-replay
  "The live thread's work on a recorded IDN datagram (idn-mock.sim.replay)."
  []
  (let [ds (idn-datagrams 0x40)
        unit {:name "U" :services [{:id 1 :name "Laser" :default? true}]}
        state (volatile! {})
        frames (long-array 1)]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [[st evs] (replay/step @state unit (nth ds i))]
                                (vreset! state st)
                                (aset frames 0 (+ (aget frames 0) (count evs))))))
     :frames (aget frames 0)}))

(defn- toy-datagrams []
  (let [b (toy/datagram frame-points)]
    (mapv (fn [^long i] {:tag 0 :address "127.0.0.1" :port 5000 :ns (* i 1000000) :bytes (aclone ^bytes b)})
          (range (+ warm-up measured)))))

(defn- toy-receive
  "The guide's kind (docs/ADDONS.md §7) on its receiving thread: its points
   and api/with-frame, as an add-on's kind does."
  []
  (let [ds (toy-datagrams)
        streams (volatile! {})
        k ["127.0.0.1" 5000]]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [d (nth ds i)]
                                (vswap! streams update k api/with-frame (toy/points (:bytes d)) (:ns d)
                                        {:service-id 1 :duration-us 1000}))))
     :points (count (:points (get @streams k)))}))

(defn- toy-replay []
  (let [ds (toy-datagrams)
        step (get-in toy/kind [:replay :step])
        unit {:name "T"}
        state (volatile! {})]
    {:bytes (bytes-per-call (fn [^long i]
                              (let [[st _] (step @state unit (nth ds i))]
                                (vreset! state st))))}))

(defn count-metrics []
  [[:idn-decode (idn-decode)]
   [:idn-receive (idn-receive)]
   [:idn-ack (idn-ack)]
   [:idn-replay (idn-replay)]
   [:toy-receive (toy-receive)]
   [:toy-replay (toy-replay)]])

(defn write-counts!
  "Count every metric and write them to file as EDN: what the counting JVM
   runs. With no file, the one -Didn-mock.scorecard.out names."
  ([] (write-counts! (System/getProperty "idn-mock.scorecard.out")))
  ([file] (spit file (pr-str (count-metrics)))))

(defn- tail [s n]
  (str/join "\n" (take-last n (str/split-lines s))))

(defn- count-in-own-jvm []
  (let [results (File/createTempFile "scorecard" ".edn")
        output (File/createTempFile "scorecard" ".log")
        ;; The path goes as a property, and the form has no strings: Windows'
        ;; ProcessBuilder doesn't escape the quotes inside an argument
        form "(require 'idn-mock.scorecard-test) (idn-mock.scorecard-test/write-counts!) (System/exit 0)"
        ^java.util.List command (-> [(str (io/file (System/getProperty "java.home") "bin" "java"))]
                                    (into counting-jvm-opts)
                                    (into [(str "-Didn-mock.scorecard.out=" results) "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" form]))
        pb (doto (ProcessBuilder. command)
             (.redirectErrorStream true)
             (.redirectOutput output))]
    (doto ^Map (.environment pb)
      (.remove "JAVA_TOOL_OPTIONS")
      (.remove "JDK_JAVA_OPTIONS")
      (.remove "_JAVA_OPTIONS"))
    (try
      (let [process (.start pb)]
        (cond
          (not (.waitFor process 5 TimeUnit/MINUTES))
          (do (.destroyForcibly process)
              {:failure (str "no counts after 5 minutes:\n" (tail (slurp output) 60))})

          (not (zero? (.exitValue process)))
          {:failure (str "exit " (.exitValue process) ":\n" (tail (slurp output) 60))}

          :else
          {:results (edn/read-string (slurp results))}))
      (finally
        (.delete results)
        (.delete output)))))

(defn- jdk ^long [] (.feature (Runtime/version)))

(defn- check [metric ^double bytes ^long baseline]
  (let [n (Math/round bytes)]
    (is (<= bytes (* 1.15 baseline))
        (format "%s allocates %,d bytes a call, more than its baseline of %,d × 1.15. Find what allocates more; if it's meant, raise the baseline in %s to %d and say why in the commit."
                (name metric) n baseline baseline-file n))
    (is (>= bytes (* 0.85 baseline))
        (format "%s allocates %,d bytes a call, less than its baseline of %,d × 0.85: lower the baseline to %d in %s, in the commit that claims the gain."
                (name metric) n baseline n baseline-file))))

(defn- report [results baselines]
  (println (format "Allocation scorecard, bytes a call with escape analysis off (JDK %d, %s %s), against %s:"
                   (jdk) (System/getProperty "os.name") (System/getProperty "os.arch") baseline-file))
  (doseq [[metric {:keys [bytes]}] results
          :let [baseline (get baselines metric)]]
    (println (format "  %-12s %,9d   %s" (name metric) (Math/round (double bytes))
                     (if baseline
                       (format "baseline %,9d %+6.1f %%" baseline
                               (* 100.0 (/ (- (double bytes) (double baseline)) (double baseline))))
                       "no baseline")))))

(deftest allocation-scorecard-test
  (let [{baselines :bytes-per-call baseline-jdk :jdk} (edn/read-string (slurp baseline-file))]
    (cond
      (not (counts-allocations?))
      (println "Allocation scorecard skipped: this JVM doesn't count the bytes a thread allocates.")

      (not= baseline-jdk (jdk))
      (println (str "Allocation scorecard skipped: " baseline-file " has counts from JDK " baseline-jdk
                    ", this is JDK " (jdk) ", and counts differ between JDKs. To move it, set :jdk to "
                    (jdk) " and take the numbers the failures then give."))

      :else
      (let [{:keys [results failure]} (count-in-own-jvm)
            by-metric (into {} results)]
        (is (nil? failure) (str "The counting JVM failed: " failure))
        (when results
          (report results baselines)
          (testing "the inputs are what the metrics say"
            (is (= points-a-frame (get-in by-metric [:idn-decode :points])) "idn-decode: every frame's points")
            (is (= [] (get-in by-metric [:idn-decode :problems])) "idn-decode: a sender that keeps the rules")
            (is (= [points-a-frame] (get-in by-metric [:idn-receive :points])) "idn-receive: one stream, its newest frame")
            (is (= (+ warm-up measured) (get-in by-metric [:idn-ack :acks])) "idn-ack: every 0x41 acknowledged")
            (is (= (+ warm-up measured) (get-in by-metric [:idn-replay :frames])) "idn-replay: a frame event a datagram")
            (is (= points-a-frame (get-in by-metric [:toy-receive :points])) "toy-receive: every frame's points"))
          (is (= (set (keys by-metric)) (set (keys baselines))) (str "one baseline for each metric in " baseline-file))
          (doseq [[metric {:keys [bytes]}] results
                  :let [baseline (get baselines metric)]
                  :when baseline]
            (testing (name metric)
              (check metric bytes baseline))))))))
