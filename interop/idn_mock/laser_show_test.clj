(ns idn-mock.laser-show-test
  "laser-show's own IDN code against the mock: its :idn output driver streams
   to it, and its discovery finds it. Needs ../laser-idn-project:
   clj -M:<platform>:test:interop"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.receiver :as rx]
            [idn-mock.wire :as wire]
            [laser-show.idn.driver :as idn-driver]
            [laser-show.idn.hello :as ls-hello]))

(defn- circle [n]
  (into [[1.0 0.0 0.0 0.0 0.0]]
        (for [i (range n)]
          (let [a (* 2 Math/PI (/ i (double n)))]
            [(Math/cos a) (Math/sin a) 0.0 1.0 0.5]))))

(defn- close-to? [a b]
  (every? true? (map (fn [u v] (< (Math/abs (- (double u) (double v))) 0.01)) a b)))

(deftest the-idn-driver-streams-to-the-mock-test
  (let [r (rx/start!)
        {:keys [open send-frame! close!]} idn-driver/driver
        session (open {:host "127.0.0.1" :port (:port r)} {:id :interop :scan-rate 30000 :fps 60})
        frame (circle 100)]
    (try
      (dotimes [_ 5] (send-frame! session frame))
      (close! session)
      (is (rx/wait-for! #(= 5 (some-> @(:streams r) first val :frames)) 2000))
      (testing "the mock draws what the app sent, to the encoder's resolution"
        (let [pts (wire/points (last (rx/frames r)))]
          (is (= 101 (count pts)))
          (is (every? true? (map close-to? frame pts)))))
      (testing "the close pair closes the channel, and it goes dark"
        (is (rx/wait-for! #(= :closed (some-> @(:streams r) first val :closed?)) 2000))
        (is (nil? (-> @(:streams r) first val :points))))
      (testing "and the stream keeps the rules"
        (is (= [] (rx/violations r))))
      (finally (rx/stop! r)))))

(deftest ^:laser-show-finding fragmented-frames-arrive-whole-test
  ;; Fails today: laser-show's fragmentation (off by default) writes a chunk
  ;; header into every sequel fragment as well as the first. Stream §6 and
  ;; §6.2 split the chunk, header and samples, across the fragments, so the
  ;; header is in the first only; a receiver reads the extra octets as
  ;; samples. Run with: clj -M:<platform>:test:interop:findings
  (let [r (rx/start!)
        {:keys [open send-frame! close!]} idn-driver/driver
        session (open {:host "127.0.0.1" :port (:port r) :fragmentation-enabled? true :target-mtu 600}
                      {:id :interop :scan-rate 30000 :fps 60})
        frame (circle 300)]
    (try
      (send-frame! session frame)
      (close! session)
      (is (rx/wait-for! #(seq (rx/frames r)) 2000))
      (let [f (first (rx/frames r))]
        (is (< 1 (long (:fragments f))) "the frame was fragmented")
        (is (= (count frame) (count (wire/points f))))
        (is (every? true? (map close-to? frame (wire/points f)))))
      (finally (rx/stop! r)))))

(deftest laser-shows-discovery-finds-the-mock-test
  ;; Unicast to the mock: whether a 255.255.255.255 broadcast reaches a socket
  ;; on the same host depends on the OS (see the broadcast test)
  (let [r (rx/start! {:host "0.0.0.0" :port 7255 :name "Interop Mock"
                      :services [{:id 1 :name "Left" :default? true} {:id 2 :name "Right"}]})]
    (try
      (let [[device :as devices] (ls-hello/discover-devices-with-services "127.0.0.1" 1000 1000)]
        (is (= 1 (count devices)))
        (is (= 7255 (:port device)))
        (testing "its name, NUL padding and all (laser-show's str/trim keeps U+0000)"
          (is (= "Interop Mock" (str/replace (:host-name device) #"\u0000+$" ""))))
        (is (= [1 2] (map :service-id (:services device)))))
      (finally (rx/stop! r)))))

(deftest ^:broadcast laser-shows-broadcast-scan-finds-the-mock-test
  (let [r (rx/start! {:host "0.0.0.0" :port 7255 :name "Broadcast Mock"})]
    (try
      (let [devices (ls-hello/discover-devices-with-services "255.255.255.255" 1000 1000)]
        (is (some #(str/starts-with? (:host-name %) "Broadcast Mock") devices)
            (str "found: " (pr-str (map (juxt :address :host-name) devices)))))
      (finally (rx/stop! r)))))
