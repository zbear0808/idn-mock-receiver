(ns idn-mock.net
  "A sender's end of UDP on loopback, for tests, without JavaFX (as
   idn-mock.fx needs). Not a test namespace."
  (:import [java.net DatagramPacket DatagramSocket InetAddress]))

(defn sender
  "A UDP socket on loopback, as a sender's. Its reads wait at most 1 s."
  ^DatagramSocket []
  (doto (DatagramSocket. 0 (InetAddress/getLoopbackAddress)) (.setSoTimeout 1000)))

(defn send!
  "Send bytes from socket s to receiver or unit r."
  [^DatagramSocket s r ^bytes b]
  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r)))))

(defn reply
  "The next datagram socket s gets."
  ^DatagramPacket [^DatagramSocket s]
  (let [buf (byte-array 2048)
        pkt (DatagramPacket. buf (alength buf))]
    (.receive s pkt)
    pkt))
