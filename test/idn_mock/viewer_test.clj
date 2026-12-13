(ns idn-mock.viewer-test
  "The viewer, headless: a canvas per channel, drawing what arrives and going
   dark when a channel closes or its sender falls silent."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.fx :as ui]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.viewer :as viewer]))

(def ^:private side 420)

(def ^:private red-square
  "A dark move to a corner, then a square drawn in red."
  (into [[-0.5 -0.5 0 0 0]]
        (map (fn [[x y]] [x y 1.0 0.0 0.0]) [[-0.5 -0.5] [0.5 -0.5] [0.5 0.5] [-0.5 0.5] [-0.5 -0.5]])))

(defn- bottom-edge
  "The middle of the square's bottom edge, on the canvas."
  []
  (ui/canvas-xy 0.0 -0.5 side))

(defn- red? [[r g b]] (and (> (double r) 0.6) (< (double g) 0.3) (< (double b) 0.3)))

(defn- black? [[r g b]] (every? #(< (double %) 0.05) [r g b]))

(defn- channel-canvas [k]
  (rx/wait-for! #(get (ui/canvases) k) 3000))

(deftest before-anything-arrives-test
  (ui/with-viewer [r {:name "Bench"}]
    (testing "one placeholder canvas"
      (is (rx/wait-for! #(= [nil] (keys (ui/canvases))) 3000)))
    (testing "the status line names the address and the unit"
      (is (rx/wait-for! #(some-> (ui/status-text) (str/starts-with? (str "Listening on 127.0.0.1:" (:port r) " as \"Bench\""))) 3000)))))

(deftest a-frame-is-drawn-test
  (ui/with-viewer [r {}]
    (let [s (ui/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is canvas "the channel's canvas replaces the placeholder")
          (is (not (contains? (ui/canvases) nil)))
          (testing "the square's edge is red where the laser draws it"
            (is (rx/wait-for! #(red? (apply ui/pixel canvas (bottom-edge))) 3000)))
          (testing "inside the square, off its edges and the axes, is black"
            (is (black? (ui/pixel canvas (* 0.3 side) (* 0.3 side))))))
        (finally (.close s))))))

(deftest a-canvas-per-channel-test
  (ui/with-viewer [r {}]
    (let [s (ui/sender)
          port (.getLocalPort s)]
      (try
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (ui/send! s r (p/frame-packet 2 3 10 red-square))
        (is (rx/wait-for! #(= #{["127.0.0.1" port 0] ["127.0.0.1" port 3]} (set (keys (ui/canvases)))) 3000)
            "both appear, though they arrived within a moment of each other")
        (finally (.close s))))))

(deftest a-closed-channel-goes-dark-test
  (ui/with-viewer [r {}]
    (let [s (ui/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is (rx/wait-for! #(red? (apply ui/pixel canvas (bottom-edge))) 3000))
          (ui/send! s r (p/packet 0x44 2))
          (is (rx/wait-for! #(black? (apply ui/pixel canvas (bottom-edge))) 3000)
              "Hello §6.2.2: the close stops its output"))
        (finally (.close s))))))

(deftest a-silent-sender-goes-dark-test
  (ui/with-viewer [r {}]
    (let [s (ui/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is (rx/wait-for! #(red? (apply ui/pixel canvas (bottom-edge))) 3000))
          (is (rx/wait-for! #(black? (apply ui/pixel canvas (bottom-edge))) 3000)
              "Hello §7.2: a second without a packet closes the connection"))
        (finally (.close s))))))

(deftest the-status-line-counts-test
  (ui/with-viewer [r {}]
    (let [s (ui/sender)]
      (try
        (ui/send! s r (byte-array [0x10 0 0 1]))
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (is (rx/wait-for! #(some-> (ui/status-text) (str/includes? "1 Hello requests answered   1 stream datagrams")) 3000)
            (ui/status-text))
        (finally (.close s))))))

(deftest several-units-test
  (ui/with-units-viewer [u [{:name "Left"} {:name "Right"}]]
    (let [[l r] (:units u)
          s (ui/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (testing "a placeholder under each unit's own status line"
          (is (rx/wait-for! #(= #{["Left" nil] ["Right" nil]} (set (keys (ui/canvases)))) 3000))
          (is (rx/wait-for! #(= [(str "Listening on 127.0.0.1:" (:port l) " as \"Left\"")
                                 (str "Listening on 127.0.0.1:" (:port r) " as \"Right\"")]
                                (map (fn [t] (re-find #"^[^\"]*\"[^\"]*\"" t)) (ui/unit-status-texts)))
                            3000)))
        (testing "the status line counts every unit"
          (is (rx/wait-for! #(some-> (ui/status-text) (str/starts-with? "2 units")) 3000)))
        (ui/send! s r (p/frame-packet 1 0 0 red-square))
        (testing "a frame sent to one unit is drawn under it, and only there"
          (let [canvas (rx/wait-for! #(get (ui/canvases) ["Right" k]) 3000)]
            (is canvas)
            (is (rx/wait-for! #(red? (apply ui/pixel canvas (bottom-edge))) 3000)))
          (is (contains? (ui/canvases) ["Left" nil]) "the other unit still waits"))
        (ui/send! s l (p/frame-packet 1 0 0 red-square))
        (testing "then one to the other unit gets a canvas of its own"
          (is (rx/wait-for! #(= #{["Left" k] ["Right" k]} (set (keys (ui/canvases)))) 3000)))
        (finally (.close s))))))

(deftest the-close-button-test
  (let [r (rx/start!)
        closed (promise)
        close (viewer/show! r #(deliver closed true))]
    (try
      (is (rx/wait-for! ui/stage 5000))
      (ui/close-request!)
      (is (deref closed 3000 false) "the viewer's on-close is called")
      (finally
        (close)
        (rx/wait-for! #(nil? (ui/stage)) 5000)
        (rx/stop! r)))))
