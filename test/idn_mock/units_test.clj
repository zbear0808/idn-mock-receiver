(ns idn-mock.units-test
  "Several units in one process, on loopback and free ports: each answers
   Hello requests as itself, and keeps only the streams sent to it."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.units :as units])
  (:import [java.net DatagramPacket DatagramSocket InetAddress InetSocketAddress]
           [java.util Arrays]))

(defn- client ^DatagramSocket []
  (doto (DatagramSocket. 0 (InetAddress/getLoopbackAddress)) (.setSoTimeout 1000)))

(defn- send! [^DatagramSocket s r ^bytes b]
  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r)))))

(defn- reply ^DatagramPacket [^DatagramSocket s]
  (let [buf (byte-array 2048)
        pkt (DatagramPacket. buf (alength buf))]
    (.receive s pkt)
    pkt))

(defn- octets [^DatagramPacket pkt]
  (Arrays/copyOf (.getData pkt) (.getLength pkt)))

(defn- three []
  (units/start! [{:name "Left"}
                 {:name "Centre" :services [{:id 1 :name "Beam" :default? true} {:id 2 :name "Graphics"}]}
                 {:name "Right"}]))

(deftest plan-test
  (testing "ports follow on from the first, a unit's own port restarts the count"
    (is (= [7255 7256 7300 7301]
           (map :port (units/plan [{} {} {:port 7300} {}] {:port 7255})))))
  (testing "port 0 stays 0: a free port each"
    (is (= [0 0] (map :port (units/plan [{} {}] {})))))
  (testing "unnamed units are numbered, a single one keeps the name"
    (is (= ["Bench 1" "Bench 2"] (map :name (units/plan [{} {}] {:name "Bench"}))))
    (is (= ["Bench"] (map :name (units/plan [{}] {:name "Bench"})))))
  (testing "the defaults go under each unit"
    (is (= [{:id 1 :name "A"}] (:services (first (units/plan [{}] {:services [{:id 1 :name "A"}]}))))))
  (testing "the same name twice, or the same address and port, is refused before binding"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same name"
                          (units/plan [{:name "A"} {:name "A"}] {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same address and port"
                          (units/plan [{:name "A" :port 7300} {:name "B" :port 7300}] {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same address and port"
                          (units/plan [{:name "A" :port 7300 :host "127.0.0.1"} {:name "B" :port 7300}] {}))
        "an address given and the default one are the same address")))

(deftest each-unit-answers-as-itself-test
  (let [u (three)
        s (client)]
    (try
      (is (apply distinct? (map :port (:units u))))
      (let [replies (for [r (:units u)]
                      (do (send! s r (byte-array [0x10 0 0 1]))
                          (let [pkt (reply s)]
                            {:from (.getPort pkt) :bytes (octets pkt)})))]
        (testing "a scan is answered from the unit's own port (Hello §7.1)"
          (is (= (map :port (:units u)) (map :from replies))))
        (testing "with its own name"
          (is (= ["Left" "Centre" "Right"]
                 (map #(.trim (String. ^bytes (:bytes %) 24 20 "UTF-8")) replies))))
        (testing "and its own unit ID (Hello §4.1.2: it identifies the unit)"
          (is (apply distinct? (map #(vec (Arrays/copyOfRange ^bytes (:bytes %) 8 24)) replies)))))
      (testing "the service map lists each unit's own services"
        (send! s (units/unit u "Centre") (byte-array [0x12 0 0 2]))
        (is (= 2 (aget (octets (reply s)) 7)) "two services")
        (send! s (units/unit u "Right") (byte-array [0x12 0 0 3]))
        (is (= 1 (aget (octets (reply s)) 7)) "one"))
      (finally (.close s) (units/stop! u)))))

(defn- dot [x]
  [[x 0.0 0.0 0.0 0.0] [x 0.0 1.0 1.0 1.0]])

(deftest streams-stay-apart-test
  (testing "three senders, one to each unit"
    (let [u (three)
          senders (repeatedly 3 client)]
      (try
        (dotimes [i 40]
          (doseq [[n s r] (map vector (range) senders (:units u))]
            (send! s r (p/frame-packet (inc i) 0 (* i 1000) (dot (* 0.25 n))))))
        (is (rx/wait-for! #(every? (fn [r] (= 40 (some-> @(:streams r) first val :frames))) (:units u)) 3000)
            "every frame arrives at its unit")
        (testing "each unit has only its own sender's stream"
          (is (every? #(= 1 (count @(:streams %))) (:units u)))
          (is (= [0.0 0.25 0.5]
                 (map #(-> @(:streams %) first val :points first first (* 100.0) Math/round (/ 100.0))
                      (:units u)))))
        (is (every? #(= [] (rx/violations %)) (:units u)))
        (finally (run! #(.close ^DatagramSocket %) senders) (units/stop! u)))))
  (testing "one sender to every unit, as one laser-show does: a connection each"
    (let [u (three)
          s (client)
          [l c r] (:units u)]
      (try
        (doseq [[n x] (map vector (range) (:units u))]
          (send! s x (p/frame-packet 1 0 0 (dot (* 0.25 n)))))
        (is (rx/wait-for! #(every? (fn [x] (some-> @(:streams x) first val :points seq)) (:units u)) 2000))
        (send! s c (p/packet 0x44 2))
        (is (rx/wait-for! #(= :closed (some-> @(:streams c) first val :closed?)) 2000)
            "the close goes to the centre unit")
        (doseq [x [l r]]
          (send! s x (p/frame-packet 2 0 1000 (dot 0.0))))
        (is (rx/wait-for! #(= [2 2] (map (fn [x] (some-> @(:streams x) first val :frames)) [l r])) 2000))
        (is (every? #(seq (some-> @(:streams %) first val :points)) [l r])
            "and leaves the others lit")
        (testing "units/streams keys every stream by its unit"
          (is (= #{"Left" "Centre" "Right"} (set (map first (keys (units/streams u))))))
          (is (= [nil] (distinct (map (comp :closed? val)
                                      (remove #(= "Centre" (ffirst %)) (units/streams u)))))))
        (finally (.close s) (units/stop! u))))))

(deftest a-unit-that-cant-bind-test
  (let [held (DatagramSocket. (InetSocketAddress. (InetAddress/getLoopbackAddress) 0))
        taken (.getLocalPort held)
        free-port (fn [] (with-open [s (DatagramSocket. 0 (InetAddress/getLoopbackAddress))] (.getLocalPort s)))
        first-port (free-port)]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\"B\" didn't start"
                            (units/start! [{:name "A" :port first-port} {:name "B" :port taken}])))
      (testing "a port another socket has isn't shared: the unit fails"
        (is (thrown? java.net.BindException (rx/start! {:port taken}))))
      (testing "the units already started were stopped: their port is free again"
        (with-open [s (DatagramSocket. first-port (InetAddress/getLoopbackAddress))]
          (is (= first-port (.getLocalPort s)))))
      (finally (.close held)))))
