(ns idn-mock.laser-show-test
  "laser-show's own IDN code against the mock: its :idn output driver streams
   to it, and its discovery finds it. Needs ../laser-idn-project:
   clj -M:<platform>:test:interop"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.receiver :as rx]
            [idn-mock.units :as units]
            [idn-mock.wire :as wire]
            [laser-show.animation.frame :as frame]
            [laser-show.idn.driver :as idn-driver]
            [laser-show.idn.output-config :as output-config]
            [laser-show.idn.hello :as ls-hello]))

(defn- circle [n]
  (into [[1.0 0.0 0.0 0.0 0.0]]
        (for [i (range n)]
          (let [a (* 2 Math/PI (/ i (double n)))]
            [(Math/cos a) (Math/sin a) 0.0 1.0 0.5]))))

;; What the engine gives a driver with each frame; the IDN driver doesn't read it
(def ^:private ctx {})

(defn- target
  "What laser-show's projector settings give the driver for one at port."
  [port]
  {:host "127.0.0.1" :port port :channel-id 0 :service-id 1 :output-config output-config/default-config})

(defn- close-to? [a b]
  (every? true? (map (fn [u v] (< (Math/abs (- (double u) (double v))) 0.01)) a b)))

(deftest the-idn-driver-streams-to-the-mock-test
  (let [r (rx/start!)
        {:keys [open send-frame! close!]} idn-driver/driver
        session (open (target (:port r)) {:id :interop :scan-rate 30000 :fps 60})
        frame (circle 100)
        packed (frame/from-vectors frame)]
    (try
      (dotimes [_ 5] (send-frame! session packed ctx))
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

(deftest the-idn-driver-streams-to-several-units-test
  ;; A rig: a projector per unit, each unit on its own port, all streamed
  ;; at once as laser-show's engines do
  (let [u (units/start! [{:name "Left"} {:name "Centre"} {:name "Right"}])
        {:keys [open send-frame! close!]} idn-driver/driver
        frames (mapv (fn [n] (mapv (fn [[x y r g b]] [(* x (+ 0.3 (* 0.3 n))) (* y (+ 0.3 (* 0.3 n))) r g b]) (circle 100)))
                     (range 3))
        packed (mapv frame/from-vectors frames)
        sessions (mapv (fn [r i] (open (target (:port r)) {:id (keyword (str "p" i)) :scan-rate 30000 :fps 60}))
                       (:units u) (range))]
    (try
      (dotimes [_ 5]
        (doseq [[s f] (map vector sessions packed)]
          (send-frame! s f ctx)))
      (run! close! sessions)
      (is (rx/wait-for! #(every? (fn [r] (= 5 (some-> @(:streams r) first val :frames))) (:units u)) 2000)
          "every unit gets its projector's five frames")
      (testing "and only its own: each unit draws its projector's circle"
        (doseq [[r f] (map vector (:units u) frames)]
          (is (= 1 (count @(:streams r))))
          (is (every? true? (map close-to? f (wire/points (last (rx/frames r))))))))
      (is (every? #(= [] (rx/violations %)) (:units u)))
      (finally (units/stop! u)))))

(deftest laser-shows-discovery-finds-the-mock-test
  ;; Unicast to the mock: whether a 255.255.255.255 broadcast reaches a socket
  ;; on the same host depends on the OS (see the broadcast test)
  (let [r (rx/start! {:host "0.0.0.0" :port 7255 :name "Interop Mock"
                      :services [{:id 1 :name "Left" :default? true} {:id 2 :name "Right"}]})]
    (try
      (let [[device :as devices] (ls-hello/discover-devices-with-services "127.0.0.1" 1000 1000)]
        (is (= 1 (count devices)))
        (is (= 7255 (:port device)))
        (testing "its name, which ends at its zero padding (Hello §4.1.2; laser-show 84582845)"
          (is (= "Interop Mock" (:host-name device))))
        (is (= [1 2] (map :service-id (:services device)))))
      (finally (rx/stop! r)))))

(deftest ^:broadcast laser-shows-broadcast-scan-finds-the-mock-test
  (let [r (rx/start! {:host "0.0.0.0" :port 7255 :name "Broadcast Mock"})]
    (try
      (let [devices (ls-hello/discover-devices-with-services "255.255.255.255" 1000 1000)]
        (is (some #(str/starts-with? (:host-name %) "Broadcast Mock") devices)
            (str "found: " (pr-str (map (juxt :address :host-name) devices)))))
      (finally (rx/stop! r)))))
