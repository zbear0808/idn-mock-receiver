(ns idn-mock.record-test
  "Recording what units receive, and replaying it into each fixture's frames."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.record :as record]
            [idn-mock.sim.playback :as playback]
            [idn-mock.sim.replay :as replay]
            [idn-mock.units :as units])
  (:import [java.io File RandomAccessFile]))

(defn- temp ^File []
  (doto (File/createTempFile "idn-mock" ".idnrec") (.deleteOnExit)))

(defn- recording!
  "Start units from specs, recording to file; returns [units recorder]."
  [specs file]
  (let [rec (record/recorder file)
        u (units/start! (map-indexed (fn [i s] (assoc s :on-record (record/hook rec i))) specs))]
    (record/start! rec (:units u))
    [u rec]))

(defn- stop! [[u rec]]
  (units/stop! u)
  (record/close! rec))

(deftest records-what-every-unit-receives-test
  (let [file (temp)
        session (recording! [{:name "Left"} {:name "Right"}] file)
        [u _] session
        [l r] (:units u)
        s (net/sender)]
    (try
      (net/send! s l (byte-array [0x10 0 0 1]))  ; a scan: answered, not recorded
      (dotimes [i 5]
        (net/send! s l (p/frame-packet (inc i) 0 (* i 1000) (p/dot 0.1)))
        (net/send! s r (p/frame-packet (inc i) 0 (* i 1000) (p/dot 0.2))))
      (is (rx/wait-for! #(= [5 5] (map (fn [x] @(:arrived x)) [l r])) 2000))
      (finally (.close s) (stop! session)))
    (let [h (record/header file)]
      (testing "the header names the units, their ports and services"
        (is (= ["Left" "Right"] (map :name (:units h))))
        (is (= (map :port [l r]) (map :port (:units h))))
        (is (= [1] (map :id (:services (first (:units h))))))
        (is (int? (:started-ns h)))))
    (testing "every stream datagram, by unit, as the receivers kept them"
      (is (= 10 (count (into [] (record/records file)))))
      (doseq [[i x] [[0 l] [1 r]]]
        (is (= (map (juxt :address :port :ns #(vec (:bytes %))) @(:received x))
               (map (juxt :address :port :ns #(vec (:bytes %))) (record/datagrams file i))))))
    (testing "a file cut short reads up to its last whole record"
      (with-open [f (RandomAccessFile. file "rw")]
        (.setLength f (- (.length f) 3)))
      (is (= 9 (count (into [] (record/records file))))))
    (testing "the reader gives them one at a time"
      (with-open [rd (record/reader file)]
        (is (= "Left" (-> rd :header :units first :name)))
        (is (= 9 (count (take-while some? (repeatedly #(record/next-record! rd))))))))))

(deftest not-a-recording-test
  (let [file (temp)]
    (spit file "hello, not a recording")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an IDN mock recording" (record/header file)))))

(deftest keeps-up-test
  ;; Eight units, each sent 300 frames of 200 points (1400 octets of
  ;; samples) as fast as the sender can: about what eight projectors at 30k
  ;; points a second send in a quarter of a second
  (let [file (temp)
        session (recording! (repeat 8 {}) file)
        [u _] session
        pts (into [[0.0 0.0 0.0 0.0 0.0]] (repeat 199 [0.5 0.5 1.0 1.0 1.0]))
        s (net/sender)]
    (try
      (dotimes [i 300]
        (doseq [x (:units u)]
          (net/send! s x (p/frame-packet (inc i) 0 (* i 1000) pts))))
      (rx/wait-for! #(= (* 8 300) (reduce + (map (fn [x] @(:arrived x)) (:units u)))) 5000)
      (finally (.close s) (stop! session)))
    (is (= (reduce + (map #(deref (:arrived %)) (:units u)))
           (count (into [] (record/records file))))
        "every datagram that arrived is in the file")))

(deftest replays-into-fixtures-test
  (let [file (temp)
        session (recording! [{:name "Left"}
                             {:name "Right" :services [{:id 1 :name "A"} {:id 2 :name "B" :default? true}]}]
                            file)
        [u _] session
        [l r] (:units u)
        s (net/sender)]
    (try
      (dotimes [i 3]
        (net/send! s l (p/frame-packet (inc i) 0 (* i 1000) (p/dot 0.1))))
      (net/send! s l (p/packet 0x44 4))   ; Left's channel closes
      ;; Right: channel 0 routed to service 2, channel 1 to 0 (the default, 2)
      ;; then to 1
      (net/send! s r (p/packet 0x40 1 (p/message {:channel 0 :config {:service 2} :data (p/frame-samples (map p/raw (p/dot 0.2)))})))
      (net/send! s r (p/packet 0x40 2 (p/message {:channel 1 :ts 10 :config {:service 0} :data (p/frame-samples (map p/raw (p/dot 0.3)))})))
      (net/send! s r (p/packet 0x40 3 (p/message {:channel 1 :ts 20 :config {:service 1} :data (p/frame-samples (map p/raw (p/dot 0.4)))})))
      (is (rx/wait-for! #(= [4 3] (map (fn [x] @(:arrived x)) [l r])) 2000))
      (finally (.close s) (stop! session)))
    (let [by (replay/by-fixture (playback/events file))
          xs (fn [f] (map #(some-> % :points second first (* 10) Math/round) (filter #(= :frame (:type %)) (get by f))))]
      (testing "a fixture is a unit's service, routed by each channel's configuration"
        (is (= [1 1 1] (xs ["Left" 1])))
        (is (= [2 3] (xs ["Right" 2])) "service 0 is the unit's default (Stream §2.2)")
        (is (= [4] (xs ["Right" 1])))
        (is (not-any? #(= :dark (:type %)) (butlast (get by ["Right" 2])))
            "channel 1 leaving service 2 doesn't darken it: channel 0 is still there"))
      (testing "the frames keep their timing"
        (is (every? #(= 1000 (:duration-us %)) (filter :points (get by ["Left" 1])))))
      (testing "a close darkens its fixture"
        (is (= :dark (:type (peek (get by ["Left" 1]))))))
      (testing "and at the end every link still open times out, a second after its last packet (Hello §7.2)"
        (let [last-frame (last (filter :points (get by ["Right" 1])))
              dark (peek (get by ["Right" 1]))]
          (is (= :dark (:type dark)))
          (is (= 1000000000 (- (:ns dark) (:ns last-frame))))))
      (testing "each fixture's events are in time order"
        (is (every? (fn [evs] (apply <= (map :ns evs))) (vals by)))))))

(deftest a-packet-held-up-past-the-timeout-test
  ;; Its timestamp says the sender never stopped, but nothing came for a
  ;; second: the receiver went dark meanwhile (it expires links by its own
  ;; clock), so the replay does
  (let [unit {:name "L" :services [{:id 1 :name "Laser" :default? true}]}
        packet (fn [sq ts-ms at-ms]
                 {:address "127.0.0.1" :port 5 :ns (* at-ms 1000000) :bytes (p/frame-packet sq 0 (* 1000 ts-ms) (p/dot 0.1))})
        [_ events] (reduce (fn [[state evs] d] (let [[state more] (replay/step state unit d)] [state (into evs more)]))
                           [{} []] [(packet 1 0 1) (packet 2 33 1501)])]
    (is (= [[:frame 1] [:dark 1001] [:frame 1501]] (map (fn [e] [(:type e) (quot (:ns e) 1000000)]) events)))))
