(ns idn-mock.reference-test
  "The decoder and the Hello replies against bytes other people's IDN
   software and hardware sent: UDP payloads cut from the Uni Bonn Wireshark
   traces (test-resources/idn-reference/README.md, copied unchanged from
   laser-idn-project with its fixtures).

   The discrete-mode tests are laser-idn-project's reference-test, run on
   this copy of the decoder. Every expected value is a literal from the
   trace, the document or the specs. Don't edit, regenerate or loosen the
   fixtures or these literals to make a test pass: stop and report it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.hello :as hello]
            [idn-mock.wire :as wire])
  (:import [java.nio.file Files]
           [java.security MessageDigest]
           [java.util Arrays]))

(def ^:private dir "test-resources/idn-reference")

(def ^:private sha-256
  "Each fixture's SHA-256, as cut from the traces on 2026-12-01."
  {"discrete-mode-121.bin" "125831b32f6e7b30f896549c3fc159e9b146c20f518001791a6ce081798e008a"
   "discrete-mode-123.bin" "858c5ba53aef40ba6ef89d5f941fbbe154cc69953c41439890f3c9205f70865e"
   "discrete-mode-125.bin" "3d8d090c14a065b8845701e163e59f3fc2752687d85024b85182696168be44ab"
   "discrete-mode-127.bin" "1930c758e91e7fcbc275bda76a03b30d2ab85b14c40e0050a21abc2c609ff2b8"
   "scan-single-9.bin" "b609378cd8125ef055666fd3442fcddaa300e9b0132247a68917f74b9b93b3e3"
   "scan-single-54.bin" "39150589f38936efacd4563f727a8dd23d0d055c223e44a6b29115bcffc33a10"
   "scan-multiple-17.bin" "43c636ca029c88ccc386355241af90f7906d137444a0bcb6f3b2eab0e5b938d0"})

(defn- fixture ^bytes [name]
  (Files/readAllBytes (.toPath (io/file dir name))))

(defn- hex-sha-256 [^bytes b]
  (apply str (map #(format "%02x" (bit-and (long %) 0xFF))
                  (.digest (MessageDigest/getInstance "SHA-256") b))))

(defn- datagram [name]
  {:port 40119 :ns 0 :bytes (fixture name)})

(defn- signed-16 [v] (if (>= (long v) 0x8000) (- (long v) 0x10000) v))

(deftest fixtures-are-as-fetched-test
  (testing "each fixture is the one fetched, octet for octet"
    (doseq [[name sum] sha-256]
      (is (= sum (hex-sha-256 (fixture name))) name)))
  (testing "no file is there that the list doesn't have"
    (is (= (conj (set (keys sha-256)) "README.md")
           (set (remove #(str/starts-with? % ".") (.list (io/file dir)))))))
  (testing "the README gives each one's SHA-256"
    (let [readme (slurp (io/file dir "README.md"))]
      (doseq [[name sum] sha-256]
        (is (str/includes? readme sum) name)))))


;; IDN-laser-discrete-mode.pcapng

(def ^:private first-ten-as-printed
  "Frame 121's first ten samples, X Y R G B, as page 7 prints them. Wireshark
   shows the 16-bit X and Y words unsigned; they are signed (Stream §3.4.7)."
  [[51216 63104 0 0 0]
   [51216 63424 0 0 0]
   [51472 63936 0 0 0]
   [51784 64224 0 0 0]
   [52200 64512 255 64 64]
   [52608 64704 255 64 64]
   [52608 64704 255 64 64]
   [52608 64704 255 64 64]
   [53072 64320 255 64 64]
   [53408 64304 255 64 64]])

(def ^:private header-keys
  [:cmd :seq :channel-id :has-config? :chunk-type :timestamp :service-id :service-mode :close? :duration-us :once?])

(deftest discrete-frame-with-its-configuration-test
  (let [[msg] (wire/decode-all [(datagram "discrete-mode-121.bin")])]
    (testing "the headers, as pages 6 and 7 show them"
      (is (= {:cmd 0x40 :seq 270 :channel-id 0 :has-config? true :chunk-type 0x02
              :timestamp 198175654 :service-id 1 :service-mode 0x02 :close? false
              :duration-us 13433 :once? false}
             (select-keys msg header-keys))))
    (testing "SCWC 4, eight tags: X P Y P R G B VOID"
      (is (= [0x4200 0x4010 0x4210 0x4010 0x527E 0x5214 0x51CC 0x0000] (:tags msg))))
    (testing "404 samples of 7 octets, the first ten as page 7 prints them"
      (is (= 404 (count (:samples msg))))
      (is (= (mapv (fn [[x y r g b]] [(signed-16 x) (signed-16 y) r g b]) first-ten-as-printed)
             (subvec (:samples msg) 0 10))))
    (testing "16-bit X and Y, 8-bit colours"
      (is (= {:x 16 :y 16 :r 8 :g 8 :b 8} (:depths msg))))))

(deftest discrete-frame-without-a-configuration-test
  (let [[_ msg] (wire/decode-all (mapv datagram ["discrete-mode-121.bin" "discrete-mode-123.bin"]))]
    (is (= {:cmd 0x40 :seq 271 :channel-id 0 :has-config? false :chunk-type 0x02
            :timestamp 198276634 :duration-us 13433 :once? false}
           (select-keys msg header-keys)))
    (testing "its samples are read with frame 121's configuration"
      (is (= 404 (count (:samples msg)))))))

(deftest a-real-producers-stream-test
  (let [datagrams (mapv datagram ["discrete-mode-121.bin" "discrete-mode-123.bin"
                                  "discrete-mode-125.bin" "discrete-mode-127.bin"])
        msgs (wire/decode-all datagrams)]
    (testing "one sequence number more each time (Hello §6), and rising timestamps (Stream §2.1)"
      (is (= [270 271 272 273] (map :seq msgs)))
      (is (apply < (map :timestamp msgs))))
    (testing "the configuration comes with every third message, 301 680 µs apart"
      (is (= [true false false true] (map :has-config? msgs)))
      (is (= 301680 (- (long (:timestamp (nth msgs 3))) (long (:timestamp (nth msgs 0)))))))
    (testing "check finds that and nothing else: Stream §2.2 says the configuration SHALL be
              present every 200 or 250 ms on unreliable links, from one to the next. This
              producer's deviation, recorded, not a tolerance: the rule stays 250 ms
              (laser-idn-project plans/2026-12-02-idn-conformance/00-overview.md@40257272, C2)"
      (let [found (wire/check datagrams)]
        (is (= [{:rule :config :port 40119 :seq 273}] (mapv #(select-keys % [:rule :port :seq]) found)))
        (is (str/includes? (str (:detail (first found))) "301680"))))))

(deftest points-of-a-real-frame-test
  (let [[msg] (wire/decode-all [(datagram "discrete-mode-121.bin")])
        pts (wire/points msg)]
    (testing "404 LaserPoints, x and y in -1..1, colours in 0..1"
      (is (= 404 (count pts)))
      (is (every? (fn [[x y r g b]] (and (<= -1.0 x 1.0) (<= -1.0 y 1.0) (<= 0.0 r 1.0) (<= 0.0 g 1.0) (<= 0.0 b 1.0)))
                  pts)))
    (testing "sample 4 as page 7 prints it, [52200 64512 255 64 64], scaled"
      (let [[x y r g b] (nth pts 4)]
        (is (== (/ (- 52200 65536) 32767.0) x))
        (is (== (/ (- 64512 65536) 32767.0) y))
        (is (== 1.0 r))
        (is (== (/ 64 255.0) g b))))))


;; IDN-scan-single-service-units.pcapng and IDN-scan-multiple-service-units.pcapng:
;; our replies, given what the real units said, are the units' bytes

(deftest scan-response-is-a-real-units-test
  (let [theirs (fixture "scan-single-9.bin")
        ours (hello/scan-response {:client-group 0 :seq 0}
                                  {:name "Graphics1" :unit-id (Arrays/copyOfRange theirs 8 24)})]
    (is (= (vec theirs) (vec ours)))))

(deftest servicemap-response-is-a-real-units-test
  (testing "one service, Center, type 0x80"
    (is (= (vec (fixture "scan-single-54.bin"))
           (vec (hello/servicemap-response {:client-group 0 :seq 1} [{:id 1 :name "Center"}])))))
  (testing "ten services of type 0x01"
    (let [theirs (fixture "scan-multiple-17.bin")
          names ["Left 3" "Left 2" "Left 1" "Center" "Right 1" "Right 2" "Right 3"
                 "Graphic 1 (Graphic)" "Graphic 2 (Graphic)" "Graphic 3 (Graphic)"]
          ours (hello/servicemap-response {:client-group (bit-and (aget theirs 1) 0x0F)
                                           :seq (bit-or (bit-shift-left (bit-and (aget theirs 2) 0xFF) 8)
                                                        (bit-and (aget theirs 3) 0xFF))}
                                          (map-indexed (fn [i n] {:id (inc i) :name n :type 0x01}) names))]
      (is (= (vec theirs) (vec ours))))))
