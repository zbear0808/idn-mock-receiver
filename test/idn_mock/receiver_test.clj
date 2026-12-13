(ns idn-mock.receiver-test
  "The receiver on loopback: it answers Hello requests from its own socket,
   and keeps the newest frame of each stream as LaserPoints."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]
           [java.nio.file Files]
           [java.util Arrays]))

(defn- fixture ^bytes [name]
  (Files/readAllBytes (.toPath (io/file "test-resources/idn-reference" name))))

(defn- client ^DatagramSocket []
  (doto (DatagramSocket. 0 (InetAddress/getLoopbackAddress)) (.setSoTimeout 1000)))

(defn- send! [^DatagramSocket s r ^bytes b]
  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r)))))

(defn- octets [^DatagramPacket pkt]
  (mapv #(bit-and (long %) 0xFF) (take (.getLength pkt) (.getData pkt))))

(defn- reply ^DatagramPacket [^DatagramSocket s]
  (let [buf (byte-array 2048)
        pkt (DatagramPacket. buf (alength buf))]
    (.receive s pkt)
    pkt))

(deftest answers-hello-requests-test
  (let [r (rx/start! {:name "Bench"})
        s (client)]
    (try
      (testing "a scan request gets a 44-octet scan response, its sequence echoed, from the receiver's port"
        (send! s r (byte-array [0x10 0 0 7]))
        (let [pkt (reply s)
              b (Arrays/copyOf (.getData pkt) (.getLength pkt))]
          (is (= 44 (alength b)))
          (is (= [0x11 0 0 7] (mapv #(bit-and (long %) 0xFF) (take 4 b))))
          (is (= (:port r) (.getPort pkt)))
          (is (= "Bench" (String. b 24 5 "UTF-8")))))
      (testing "a service map request lists one laser service"
        (send! s r (byte-array [0x12 0 0 1]))
        (let [pkt (reply s)
              b (Arrays/copyOf (.getData pkt) (.getLength pkt))]
          (is (= 32 (alength b)))
          (is (= [0x13 0 0 1 4 24 0 1 1 0x80] (mapv #(bit-and (long %) 0xFF) (take 10 b))))))
      (testing "a ping comes back with its payload"
        (send! s r (byte-array [0x08 0 0 2 1 2 3]))
        (let [pkt (reply s)]
          (is (= [0x09 0 0 2 1 2 3] (mapv #(bit-and (long %) 0xFF) (take (.getLength pkt) (.getData pkt)))))))
      (testing "requests are answered, not recorded as stream datagrams"
        (is (= 3 (count @(:hellos r))))
        (is (= 0 @(:arrived r))))
      (finally (.close s) (rx/stop! r)))))

(deftest keeps-the-newest-frame-test
  (let [r (rx/start! {:keep 10})
        s (client)]
    (try
      (send! s r (fixture "discrete-mode-121.bin"))
      (send! s r (fixture "discrete-mode-123.bin"))
      (is (rx/wait-for! #(= 2 (some-> @(:streams r) first val :frames)) 2000))
      (let [[[address port channel] st] (first @(:streams r))]
        (testing "keyed by the sender's address, port and channel"
          (is (= ["127.0.0.1" (.getLocalPort s) 0] [address port channel])))
        (testing "the second frame, which has no config, drawn with the first's"
          (is (= 404 (count (:points st))))
          (is (= 1 (:service-id st)))))
      (is (= [] (rx/violations r)))
      (finally (.close s) (rx/stop! r)))))

(deftest more-hello-requests-test
  (let [r (rx/start!)
        s (client)]
    (try
      (testing "the client group of a request is copied into the reply (Hello §2.1)"
        (send! s r (byte-array [0x08 0x05 0 9]))
        (is (= [0x09 0x05 0 9] (octets (reply s)))))
      (testing "an empty ping comes back empty (Hello §3.1.1)"
        (send! s r (byte-array [0x08 0 0 3]))
        (is (= [0x09 0 0 3] (octets (reply s)))))
      (testing "a client group get: OK, every group allowed (Hello §3.2)"
        (send! s r (byte-array (concat [0x0C 0 0 4 16 0x01 0 0] (repeat 12 0))))
        (is (= [0x0D 0 0 4 4 0x00 0xFF 0xFF] (octets (reply s)))))
      (testing "a client group set: not supported"
        (send! s r (byte-array (concat [0x0C 0 0 5 16 0x02 0 1] (repeat 12 0))))
        (is (= 0xFE (nth (octets (reply s)) 5))))
      (testing "a client group request of the wrong size: invalid"
        (send! s r (byte-array [0x0C 0 0 6 4 0x01 0 0]))
        (is (= 0xFF (nth (octets (reply s)) 5))))
      (testing "a scan request with flags 0xF0 is answered, and its problem kept"
        (send! s r (byte-array [0x10 0xF0 0 7]))
        (is (= 0x11 (first (octets (reply s)))))
        (is (seq (:problems (peek @(:hellos r))))))
      (finally (.close s) (rx/stop! r)))))

(deftest acknowledges-test
  (let [r (rx/start!)
        s (client)]
    (try
      (send! s r (p/packet 0x41 0x03 77 (p/message {:config {} :data (p/frame-samples p/square)})))
      (let [b (octets (reply s))]
        (testing "16 octets: 0x47, the request's group and sequence, struct size 12, result OK (Hello §6.3.3)"
          (is (= [0x47 0x03 0 77 12 0x00] (subvec b 0 6)))
          (is (= 16 (count b))))
        (testing "New, Channel Routed, open channels"
          (is (= [0x00 0x01 0x00 0x01 0x01] (subvec b 6 11)))))
      (is (rx/wait-for! #(= 5 (count (some-> @(:streams r) first val :points))) 2000))
      (finally (.close s) (rx/stop! r)))))

(deftest survives-malformed-packets-test
  (let [r (rx/start!)
        s (client)]
    (try
      (send! s r (p/packet 0x40 1 [0x00 0x08 0xC0 0x02 0 0 0 0]))
      (send! s r (p/packet 0x40 2 (p/message {:config {} :data (p/frame-samples p/square)})))
      (is (rx/wait-for! #(some-> @(:streams r) first val :points seq) 2000)
          "the next packet is still read")
      (is (= [] @(:errors r)))
      (finally (.close s) (rx/stop! r)))))

(deftest a-silent-sender-goes-dark-test
  ;; Hello §7.2: the link times out after a second
  (let [r (rx/start!)
        s (client)]
    (try
      (send! s r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (is (rx/wait-for! #(some-> @(:streams r) first val :points seq) 2000))
      (is (rx/wait-for! #(= :timed-out (some-> @(:streams r) first val :closed?)) 3000))
      (is (nil? (-> @(:streams r) first val :points)))
      (finally (.close s) (rx/stop! r)))))

(deftest senders-and-payloads-test
  (let [r (rx/start!)
        s (client)]
    (try
      (send! s r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (send! s r (p/packet 0x44 2))
      (is (rx/wait-for! #(= 2 @(:arrived r)) 2000))
      (is (= #{(.getLocalPort s)} (rx/senders r)))
      (is (= #{(.getLocalPort s)} (rx/senders r :since-ns (rx/ms-ago 5000))))
      (testing "a close with no message keeps a nil payload"
        (let [close (last (rx/messages r))]
          (is (= 0x44 (:cmd close)))
          (is (contains? close :payload))
          (is (nil? (:payload close)))))
      (finally (.close s) (rx/stop! r)))))

(deftest two-senders-and-stop-test
  (let [r (rx/start!)
        a (client)
        b (client)]
    (try
      (send! a r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (send! b r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (send! a r (p/packet 0x40 2 (p/message {:ts 10 :data (p/frame-samples p/square)})))
      (is (rx/wait-for! #(= 3 (count (rx/frames r))) 2000))
      (testing "each sender is its own connection, its sequence its own"
        (is (= #{(.getLocalPort a) (.getLocalPort b)} (rx/senders r)))
        (is (= [] (rx/violations r))))
      (finally (.close a) (.close b) (rx/stop! r))))
  (let [r (rx/start!)]
    (rx/stop! r)
    (is (not (.isAlive ^Thread (:thread r))) "stop! ends the receiver thread")))

(deftest closed-senders-test
  (let [r (rx/start!)
        a (client)
        b (client)]
    (try
      (send! a r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (send! b r (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))
      (send! a r (p/packet 0x44 2))
      (is (rx/wait-for! #(= 3 @(:arrived r)) 2000))
      (is (= #{(.getLocalPort a)} (rx/closed-senders r)) "a closed, b is still streaming")
      (is (= #{} (rx/closed-senders r :since-ns (System/nanoTime))))
      (finally (.close a) (.close b) (rx/stop! r)))))

(deftest violations-with-commands-test
  (let [r (rx/start!)
        s (client)]
    (try
      (send! s r (byte-array [0x08 0 0 1]))
      (is (= 0x09 (bit-and 0xFF (aget (.getData (reply s)) 0))))
      (is (= [] (rx/violations r)) "a ping is fine on its own")
      (is (= [:hello-header] (map :rule (rx/violations r :commands #{0x40 0x44})))
          "but not from a sender that only streams")
      (finally (.close s) (rx/stop! r)))))
