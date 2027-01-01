(ns idn-mock.viewer-test
  "The viewer, headless: a canvas per channel, drawing what arrives and going
   dark when a channel closes or its sender falls silent."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.fx :as ui]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.session :as session]
            [idn-mock.viewer :as viewer]))

(def ^:private red-square
  "A dark move to a corner, then a square drawn in red."
  (into [[-0.5 -0.5 0 0 0]]
        (map (fn [[x y]] [x y 1.0 0.0 0.0]) [[-0.5 -0.5] [0.5 -0.5] [0.5 0.5] [-0.5 0.5] [-0.5 -0.5]])))

(defn- bottom-edge
  "The colour of the square's bottom edge on canvas, beside the axis."
  [canvas]
  (ui/at canvas 0.1 -0.5))

(defn- red? [[r g b]] (and (> (double r) 0.6) (< (double g) 0.3) (< (double b) 0.3)))

(defn- black? [[r g b]] (every? #(< (double %) 0.05) [r g b]))

(defn- channel-canvas [k]
  (rx/wait-for! #(get (ui/canvases) k) 3000))

(deftest before-anything-arrives-test
  (ui/with-viewer [r {:name "Bench"}]
    (testing "one placeholder canvas"
      (is (rx/wait-for! #(= [nil] (keys (ui/canvases))) 3000)))
    (testing "its details name the address and the unit"
      (ui/select! "Bench")
      (ui/press! "details-toggle")
      (is (rx/wait-for! #(some-> (ui/text "details") (str/replace #"\n *" " ") (str/starts-with? (str "Listening on 127.0.0.1:" (:port r) " as \"Bench\""))) 3000)
          (ui/text "details")))))

(deftest a-frame-is-drawn-test
  (ui/with-viewer [r {}]
    (let [s (net/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is canvas "the channel's canvas replaces the placeholder")
          (is (not (contains? (ui/canvases) nil)))
          (testing "the square's edge is red where the laser draws it"
            (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000)))
          (testing "inside the square, off its edges and the axes, is black"
            (is (black? (ui/at canvas -0.4 0.4)))))
        (finally (.close s))))))

(deftest a-canvas-per-channel-test
  (ui/with-viewer [r {}]
    (let [s (net/sender)
          port (.getLocalPort s)]
      (try
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (net/send! s r (p/frame-packet 2 3 10 red-square))
        (is (rx/wait-for! #(= #{["127.0.0.1" port 0] ["127.0.0.1" port 3]} (set (keys (ui/canvases)))) 3000)
            "both appear, though they arrived within a moment of each other")
        (finally (.close s))))))

(deftest a-closed-channel-goes-dark-test
  (ui/with-viewer [r {}]
    (let [s (net/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000))
          (net/send! s r (p/packet 0x44 2))
          (is (rx/wait-for! #(black? (bottom-edge canvas)) 3000)
              "Hello §6.2.2: the close stops its output"))
        (finally (.close s))))))

(deftest a-silent-sender-goes-dark-test
  (ui/with-viewer [r {}]
    (let [s (net/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (let [canvas (channel-canvas k)]
          (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000))
          (is (rx/wait-for! #(black? (bottom-edge canvas)) 3000)
              "Hello §7.2: a second without a packet closes the connection"))
        (finally (.close s))))))

(deftest the-details-count-test
  (ui/with-viewer [r {:name "Bench"}]
    (let [s (net/sender)]
      (try
        (ui/select! "Bench")
        (ui/press! "details-toggle")
        (net/send! s r (byte-array [0x10 0 0 1]))
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (is (rx/wait-for! #(some-> (ui/text "details") (str/replace #"\s+" " ") (str/includes? "1 Hello requests answered 1 stream datagrams")) 3000)
            (ui/text "details"))
        (finally (.close s))))))

(deftest several-units-test
  (ui/with-units-viewer [u [{:name "Left"} {:name "Right"}]]
    (let [[l r] (:units u)
          s (net/sender)
          k ["127.0.0.1" (.getLocalPort s) 0]]
      (try
        (testing "each is in the list, with a placeholder"
          (is (rx/wait-for! #(= #{["Left" nil] ["Right" nil]} (set (keys (ui/canvases)))) 3000))
          (is (= ["Left" "Right"] (ui/unit-rows))))
        (net/send! s r (p/frame-packet 1 0 0 red-square))
        (testing "a frame sent to one unit is drawn as its own, and only there"
          (let [canvas (rx/wait-for! #(get (ui/canvases) ["Right" k]) 3000)]
            (is canvas)
            (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000)))
          (is (contains? (ui/canvases) ["Left" nil]) "the other unit still waits"))
        (net/send! s l (p/frame-packet 1 0 0 red-square))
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

(def ^:private local {:host "127.0.0.1" :port 0 :name "Mock"})

(defn- opts-of [s unit-name]
  (some #(when (= unit-name (get-in % [:opts :name])) (:opts %)) @(:entries (:rig s))))

(deftest running-the-rig-from-the-window-test
  (ui/with-window [s (session/start! [{}] local)]
    (testing "+ adds one, and shows its settings"
      (ui/add-kind! "IDN")
      (is (rx/wait-for! #(= ["Mock" "Mock 2"] (ui/unit-rows)) 3000))
      (is (rx/wait-for! #(= "Mock 2" (ui/text "name")) 3000)))
    (testing "Enter applies a name and outputs"
      (ui/enter! "name" "Right")
      (is (rx/wait-for! #(= ["Mock" "Right"] (ui/unit-rows)) 3000))
      (ui/enter! "outputs" "Beam, Graphics")
      (is (rx/wait-for! #(= ["Beam" "Graphics"] (map :name (:services (opts-of s "Right")))) 3000)))
    (testing "what can't be is said, and changes nothing"
      (ui/enter! "name" "Mock")
      (is (rx/wait-for! #(some-> (ui/text "notice-text") (str/includes? "already a unit named")) 3000))
      (ui/enter! "port" "none")
      (is (rx/wait-for! #(some-> (ui/text "notice-text") (str/includes? "A port is")) 3000))
      (is (= ["Mock" "Right"] (ui/unit-rows))))
    (testing "its projector's numbers"
      (ui/press! "projector-toggle")
      (ui/enter! "position-0" "2.5")
      (is (rx/wait-for! #(some (fn [p] (= 2.5 (first (:position p)))) (:projectors @(:*scene s))) 3000)))
    (testing "duplicate and remove"
      (ui/press! "duplicate")
      (is (rx/wait-for! #(= ["Mock" "Right" "Right 2"] (ui/unit-rows)) 3000))
      (is (rx/wait-for! #(= "Right 2" (ui/text "name")) 3000))
      (ui/press! "remove")
      (is (rx/wait-for! #(= ["Mock" "Right"] (ui/unit-rows)) 3000))
      (is (rx/wait-for! #(nil? (ui/control "settings")) 3000) "its settings go with it"))))

(deftest a-unit-that-didnt-start-test
  (let [held (net/sender)]
    (ui/with-window [s (session/start! [{:name "Left" :port (.getLocalPort held)}] local)]
      (ui/select! "Left")
      (is (rx/wait-for! #(seq (ui/text "error")) 3000) "its settings say why")
      (.close held)
      (ui/press! "retry")
      (is (rx/wait-for! #(:unit (first @(:entries (:rig s)))) 3000))
      (is (rx/wait-for! #(nil? (ui/control "error")) 3000)))))

(deftest a-restarted-unit-is-followed-test
  (ui/with-window [s (session/start! [{:name "Left"}] local)]
    (let [sock (net/sender)
          k ["127.0.0.1" (.getLocalPort sock) 0]
          send! #(net/send! sock (:unit (first @(:entries (:rig s)))) (p/frame-packet 1 0 0 red-square))]
      (try
        (send!)
        (is (channel-canvas k))
        (is (deref (session/do! s #(session/change! s 1 {:name "Right"})) 3000 nil))
        (is (rx/wait-for! #(= [nil] (keys (ui/canvases))) 3000) "it starts again with no streams")
        (send!)
        (let [canvas (channel-canvas k)]
          (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000)))
        (finally (.close sock))))))

(deftest no-gpu-code-test
  (testing "without gpu/ on the classpath, 3D says so and Scope shows"
    (let [s (session/start! [{}] local)
          close (viewer/show! s (fn []) {:view :3d})]
      (try
        (is (rx/wait-for! #(some-> (ui/text "notice-text") (str/includes? "no GPU code")) 5000))
        (is (rx/wait-for! #(= [nil] (keys (ui/canvases))) 3000))
        (is (let [b (ui/control "3d")] (ui/fx! #(.isDisabled b))))
        (finally (close) (session/close! s))))))

(deftest a-small-buffer-freezes-the-picture-test
  (ui/with-viewer [r {:buffer-ms 400}]
    (let [s (net/sender)
          blue-square (mapv (fn [[x y r _ _]] [x y 0.0 0.0 r]) red-square)
          frame (fn [sq ts pts] (net/send! s r (p/frame-packet sq 0 ts pts)))]
      (try
        (frame 1 0 red-square)
        (let [canvas (channel-canvas ["127.0.0.1" (.getLocalPort s) 0])]
          (is (not (red? (bottom-edge canvas))) "nothing until the buffer has filled")
          (is (rx/wait-for! #(red? (bottom-edge canvas)) 3000))
          (frame 2 600000 blue-square)
          (is (rx/wait-for! #(= 2 (some-> @(:streams r) first val :frames)) 3000))
          (is (red? (bottom-edge canvas)) "the last frame stays until the next is due")
          (is (rx/wait-for! #(let [[r _ b] (bottom-edge canvas)] (and (> (double b) 0.6) (< (double r) 0.3))) 900)))
        (finally (.close s))))))

(deftest tile-side-test
  (is (= 580 (viewer/tile-side 1000 626 1)))
  (is (= 485 (viewer/tile-side 1000 626 2)) "side by side")
  (is (= 200 (viewer/tile-side 1000 626 40)) "then they scroll"))

(defn- find-settings-stage ^javafx.stage.Stage []
  (some (fn [^javafx.stage.Window w]
          (when (and (instance? javafx.stage.Stage w)
                     (.isShowing w)
                     (= "Settings" (.getTitle ^javafx.stage.Stage w)))
            w))
        (vec (javafx.stage.Window/getWindows))))

(defn- settings-stage ^javafx.stage.Stage []
  (ui/fx! find-settings-stage))

(defn- settings-node [id]
  (ui/fx! #(some-> (find-settings-stage) .getScene .getRoot (.lookup (str "#" id)))))

(defn- fire-shortcut! [^javafx.stage.Stage st ^javafx.scene.input.KeyCode code shortcut?]
  (let [os (str/lower-case (System/getProperty "os.name"))
        mac? (str/includes? os "mac")]
    (ui/fx! #(javafx.event.Event/fireEvent
              (.getScene st)
              (javafx.scene.input.KeyEvent. javafx.scene.input.KeyEvent/KEY_PRESSED
                                            "" "" code false (and shortcut? (not mac?)) false (and shortcut? mac?))))))

(deftest settings-dialog-test
  (ui/with-window [s (session/start! [{:name "Mock"}] local)]
    (testing "opens from the File menu bar item"
      (let [^javafx.scene.control.MenuBar mb (ui/control "menu-bar")]
        (ui/fx! #(let [^javafx.scene.control.Menu file (first (.getMenus mb))
                       ^javafx.scene.control.MenuItem item (some (fn [^javafx.scene.control.MenuItem i]
                                                                   (when (= "open-settings" (.getId i)) i))
                                                                 (.getItems file))]
                   (.fire item))))
      (is (rx/wait-for! settings-stage 3000) "settings window opens")
      (doseq [id ["setting-lowres-sweeps" "setting-strips" "setting-coarse-steps"]]
        (let [^javafx.scene.control.CheckBox cb (settings-node id)]
          (is cb (str id " exists"))
          (is (ui/fx! #(.isSelected cb)) (str id " starts checked"))))
      (let [^javafx.scene.control.ComboBox fps (settings-node "setting-max-fps")]
        (is fps "setting-max-fps exists")
        (is (= 60 (ui/fx! #(.getValue fps))) "defaults to 60 fps")
        (is (= [30 60 120 144 240] (vec (ui/fx! #(.getItems fps))))))
      (is (nil? (settings-node "setting-gpu")) "GPU picker hidden when there aren't multiple GPUs"))
    (testing "checkboxes and frame rate limit update the session scene's :render settings"
      (doseq [[id k] [["setting-lowres-sweeps" :lowres-sweeps?]
                      ["setting-strips" :strips?]
                      ["setting-coarse-steps" :coarse-steps?]]]
        (let [^javafx.scene.control.CheckBox cb (settings-node id)]
          (ui/fx! #(.fire cb)))
        (is (rx/wait-for! #(false? (get-in @(:*scene s) [:render k])) 3000)))
      (let [^javafx.scene.control.ComboBox fps (settings-node "setting-max-fps")]
        (ui/fx! #(.setValue fps 240))
        (is (rx/wait-for! #(= 240 (get-in @(:*scene s) [:render :max-fps])) 3000))))
    (testing "closes via Close button"
      (let [^javafx.scene.control.ButtonBase close-btn (settings-node "settings-close")]
        (ui/fx! #(.fire close-btn)))
      (is (rx/wait-for! #(nil? (settings-stage)) 3000)))
    (testing "opens with Ctrl/Cmd+, and closes with Escape"
      (fire-shortcut! (ui/stage) javafx.scene.input.KeyCode/COMMA true)
      (is (rx/wait-for! settings-stage 3000))
      (is (every? #(let [^javafx.scene.control.CheckBox cb (settings-node %)]
                     (false? (ui/fx! (fn [] (.isSelected cb)))))
                  ["setting-lowres-sweeps" "setting-strips" "setting-coarse-steps"])
          "keeps previous choices when reopened")
      (is (= 240 (let [^javafx.scene.control.ComboBox fps (settings-node "setting-max-fps")]
                   (ui/fx! #(.getValue fps))))
          "keeps frame rate limit when reopened")
      (fire-shortcut! (settings-stage) javafx.scene.input.KeyCode/ESCAPE false)
      (is (rx/wait-for! #(nil? (settings-stage)) 3000)))))

(deftest multi-gpu-settings-test
  (let [adapters [{:choice :high-performance
                   :label "RTX 4060 (discrete, dx12)"
                   :power :high-performance
                   :backend nil
                   :info {:device "RTX 4060" :backend "dx12" :adapter-type "discrete-gpu"}}
                  {:choice :low-power
                   :label "Radeon 780M (integrated, dx12)"
                   :power :low-power
                   :backend nil
                   :info {:device "Radeon 780M" :backend "dx12" :adapter-type "integrated-gpu"}}]
        fake-3d {:view (fn [_] {:fx/type :region})
                 :rate-of (constantly "60 fps")
                 :open! (fn [_ camera-state {:keys [on-gpu]}]
                          (when on-gpu (on-gpu adapters (:info (first adapters))))
                          {:camera-state (or camera-state {})})
                 :close! (fn [_] nil)
                 :select! (fn [_ _] nil)
                 :reset-camera! (fn [_] nil)
                 :show-guides! (fn [_ _] nil)
                 :camera-of (constantly nil)}]
    (with-redefs [viewer/resolve-3d (constantly fake-3d)]
      (let [s (session/start! [{:name "Mock"}] local)
            close (viewer/show! s (fn []) {:view :3d})]
        (try
          (is (rx/wait-for! ui/stage 5000))
          (is (rx/wait-for! (fn []
                              (when-let [^javafx.scene.control.MenuBar mb (ui/control "menu-bar")]
                                (ui/fx! (fn []
                                          (let [^javafx.scene.control.Menu file (first (.getMenus mb))
                                                ^javafx.scene.control.MenuItem item (some (fn [^javafx.scene.control.MenuItem i]
                                                                                            (when (= "open-settings" (.getId i)) i))
                                                                                          (.getItems file))]
                                            (.fire item))))
                                true))
                            3000))
          (is (rx/wait-for! #(some? (settings-node "setting-gpu")) 3000) "GPU picker appears for multi-GPU")
          (let [^javafx.scene.control.ComboBox gpu (settings-node "setting-gpu")]
            (is (= ["Automatic" "RTX 4060 (discrete, dx12)" "Radeon 780M (integrated, dx12)"]
                   (vec (ui/fx! #(.getItems gpu)))))
            (is (= "Automatic" (ui/fx! #(.getValue gpu))))
            (ui/fx! #(.setValue gpu "Radeon 780M (integrated, dx12)"))
            (is (rx/wait-for! #(= :low-power (get-in @(:*scene s) [:render :gpu])) 3000))
            (ui/fx! #(.setValue gpu "Automatic"))
            (is (rx/wait-for! #(= :auto (get-in @(:*scene s) [:render :gpu])) 3000)))
          (finally
            (close)
            (rx/wait-for! #(nil? (ui/stage)) 5000)
            (session/close! s)))))))
