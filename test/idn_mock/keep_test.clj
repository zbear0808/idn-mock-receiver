(ns idn-mock.keep-test
  "The receiver's :keep cap (from laser-idn-project's fake-dac-keep-test): with {:keep n} it
   keeps only the last n datagrams, still counts every one in :arrived and
   quiet? still notices a new one; without it, it keeps them all."
  (:require [clojure.test :refer [deftest is]]
            [idn-mock.receiver :as dac])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]))

(defn- datagram
  "Datagram i: an IDN-Hello header (RT channel message) with sequence i."
  [i]
  (byte-array [0x40 0 0 (unchecked-byte i)]))

(defn- send-datagrams!
  "Send datagrams from..to-1 (datagram) to fake's port, in order, from one socket."
  [fake from to]
  (with-open [socket (DatagramSocket. 0 (InetAddress/getLoopbackAddress))]
    (doseq [i (range from to)]
      (let [^bytes b (datagram i)]
        (.send socket (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port fake))))))))

(defn- kept
  "The sequence numbers of the datagrams fake holds, in order."
  [fake]
  (mapv #(long (aget ^bytes (:bytes %) 3)) @(:received fake)))

(defn- with-fake [opts f]
  (let [fake (dac/start! opts)]
    (try
      (f fake)
      (finally
        (dac/stop! fake)))))

(deftest keeps-every-datagram-by-default-test
  (let [fake (dac/start!)]
    (try
      (send-datagrams! fake 0 5)
      (is (dac/wait-for! #(= 5 (count @(:received fake))) 3000))
      (is (= [0 1 2 3 4] (kept fake)))
      (is (= 5 @(:arrived fake)))
      (finally
        (dac/stop! fake)))))

(deftest keep-holds-only-the-last-n-test
  (with-fake {:keep 3}
    (fn [fake]
      (send-datagrams! fake 0 5)
      (is (dac/wait-for! #(= 5 @(:arrived fake)) 3000) "every datagram is counted")
      (is (= [2 3 4] (kept fake)) "the last 3, oldest first")
      (send-datagrams! fake 5 6)
      (is (dac/wait-for! #(= 6 @(:arrived fake)) 3000))
      (is (= [3 4 5] (kept fake)) "a new one pushes out the oldest"))))

(deftest keep-holds-a-vector-test
  ;; laser-idn-project's dev/laser_show/output_watch.clj subvecs :received
  (with-fake {:keep 3}
    (fn [fake]
      (send-datagrams! fake 0 10)
      (is (dac/wait-for! #(= 10 @(:arrived fake)) 3000))
      (let [v @(:received fake)]
        (is (vector? v))
        (is (= [7 8 9] (mapv #(long (aget ^bytes (:bytes %) 3)) (subvec v 0))))
        (is (= 9 (long (aget ^bytes (:bytes (peek v)) 3))) "peek is the newest, as on a vector")))))

(deftest quiet-notices-a-datagram-once-the-cap-is-full-test
  (with-fake {:keep 2}
    (fn [fake]
      (send-datagrams! fake 0 3)
      (is (dac/wait-for! #(= 3 @(:arrived fake)) 3000))
      (is (dac/quiet? fake 100) "nothing new")
      (let [sender (future
                     (Thread/sleep 200)
                     (send-datagrams! fake 3 4))]
        (is (not (dac/quiet? fake 5000)) "the 4th arrives while it waits, with the 2 kept unchanged in number")
        @sender))))

(deftest keep-last-is-exactly-the-last-n-test
  ;; Across the copies it makes every n cuts, at every step
  (doseq [n [1 2 3 5]]
    (is (every? true?
                (map (fn [i v] (and (vector? v) (= (vec (range (max 0 (- (inc i) n)) (inc i))) v)))
                     (range 40)
                     (rest (reductions #(#'dac/keep-last %1 n %2) [] (range 40)))))
        (str "n " n))))
