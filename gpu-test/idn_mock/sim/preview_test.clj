(ns idn-mock.sim.preview-test
  "The live preview, on JavaFX's headless platform and this machine's GPU:
   a sender streams to the scene's units, and the view shows the beam where
   the camera says, following the scene file as it's saved."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.fx :as ui]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.sim.main :as sim]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.preview :as preview]
            [idn-mock.sim.scene :as scene])
  (:import [java.io File]
           [jdk.jfr Recording]
           [jdk.jfr.consumer RecordedEvent RecordingFile]
           [java.net DatagramPacket DatagramSocket InetAddress]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label]
           [javafx.scene.image ImageView]
           [javafx.scene.paint Color]
           [javafx.stage Window]))

(defn- scene-text [rotation]
  (str "{:haze {:density 0.05 :noise {:amount 0.0} :box {:min [-20 -10 -20] :max [20 20 20]}}
         :camera {:position [0 3 10] :look-at [0 3 0] :fov-deg 60 :resolution [640 360] :bloom 0.0 :grain 0.0}
         :projectors [{:name \"Beam\" :unit {:name \"Bench\"} :position [0 3 0] :rotation " rotation "
                       :power-w {:r 2.0 :g 2.0 :b 2.0}}
                      {:name \"Spare\" :unit {:name \"Spare\"} :position [-3 3 0]}]}"))

(defn- root [] (some-> (some #(when (instance? javafx.stage.Stage %) %) (vec (Window/getWindows))) .getScene .getRoot))

(defn- lookup [id] (ui/fx! #(some-> (root) (.lookup id))))

(defn- view-pixel
  "[r g b] of the view's image at x, y."
  [x y]
  (ui/fx! #(when-let [^ImageView v (some-> (root) (.lookup "#view"))]
             (when-let [img (.getImage v)]
               (let [^Color c (.getColor (.getPixelReader img) (int x) (int y))]
                 [(.getRed c) (.getGreen c) (.getBlue c)])))))

(defn- lit? [px] (and px (< 0.2 (apply max px))))

(defn- dark? [px] (and px (> 0.05 (apply max px))))

(defn- streaming!
  "Stream a still white point to the unit at port, 60 frames a second, until
   the returned function is called."
  [port]
  (let [s (DatagramSocket. 0 (InetAddress/getLoopbackAddress))
        running (atom true)
        f (future
            (loop [i 1]
              (when @running
                (let [^bytes b (p/frame-packet i 0 (* i 16667) [[0.0 0.0 0.0 0.0 0.0] [0.0 0.0 1.0 1.0 1.0]])]
                  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int port))))
                ;; Pacing a sender, not waiting on the receiver
                (Thread/sleep 16)
                (recur (inc i)))))]
    (fn [] (reset! running false) @f (.close s))))

(deftest the-preview-follows-the-sender-and-the-scene-test
  (let [file (doto (File/createTempFile "idn-mock-scene" ".edn") (.deleteOnExit))
        _ (spit file (scene-text "{:pan 90}"))
        l (sim/start-live! (str file) "127.0.0.1" nil)
        close (preview/show! (str file) (:units l) (:feed l) (fn []) {:size [320 180] :latency-ms 50})
        bench (first (:units (:units l)))
        stop (streaming! (:port bench))
        cam (assoc (:camera (scene/read-scene (str file))) :resolution [320 180])
        [bx by] (optics/project cam [5 3 0])]
    (try
      (is (rx/wait-for! #(lookup "#view") 5000) "the window opens")
      (testing "the beam shows where the camera puts it"
        (is (rx/wait-for! #(lit? (view-pixel bx by)) 5000) (str (view-pixel bx by))))
      (testing "the overlay marks the projector where the camera puts it"
        (let [[mx my] (optics/project cam [0 3 0])]
          (is (rx/wait-for! #(ui/fx! (fn [] (let [^Canvas c (some-> (root) (.lookup "#overlay"))
                                                  ^Color px (.getColor (.getPixelReader (.snapshot c nil nil)) (int mx) (int my))]
                                              (< 0.5 (.getOpacity px)))))
                            3000))))
      (testing "saving the scene with the projector tilted moves the beam"
        (spit file (scene-text "{:pan 90 :tilt 20}"))
        (is (rx/wait-for! #(dark? (view-pixel bx by)) 5000) "it's gone from where it was")
        (is (rx/wait-for! #(some (fn [y] (lit? (view-pixel bx y))) (range 0 (long by))) 5000)
            "and above it now"))
      (testing "a broken scene is shown as a problem, and the last good one stays"
        (spit file "{:projectors [{:unit {:name \"Bench\"} :position [0 3]}]}")
        (is (rx/wait-for! #(some-> ^Label (lookup "#status") .getText (str/includes? "scene: 1 problem")) 5000)
            (some-> ^Label (lookup "#status") .getText))
        (is (some (fn [y] (lit? (view-pixel bx y))) (range 0 (long by))) "still drawing"))
      (finally
        (stop)
        (close)
        (sim/stop-live! l)))))

(deftest a-recording-follows-a-frame-to-the-window-test
  (let [file (doto (File/createTempFile "idn-mock-scene" ".edn") (.deleteOnExit))
        jfr (doto (File/createTempFile "idn-mock-trace" ".jfr") (.deleteOnExit))
        _ (spit file (scene-text "{:pan 90}"))
        recording (doto (Recording.) (.start))
        l (sim/start-live! (str file) "127.0.0.1" nil)
        close (preview/show! (str file) (:units l) (:feed l) (fn []) {:size [320 180] :latency-ms 30})
        stop (streaming! (:port (first (:units (:units l)))))]
    (try
      (is (rx/wait-for! #(some-> ^Label (lookup "#status") .getText (str/includes? " of 30 ms left at worst")) 5000)
          "the status line says what is left of the buffer")
      (finally
        (stop)
        (close)
        (sim/stop-live! l)
        (.stop recording)
        (.dump recording (.toPath jfr))
        (.close recording)))
    (let [events (group-by #(.getName (.getEventType ^RecordedEvent %)) (RecordingFile/readAllEvents (.toPath jfr)))
          of (fn [event k] (into {} (map (fn [^RecordedEvent e] [(.getLong e k) e])) (events event)))
          arrivals (of "idn_mock.Arrival" "arrivedNs")
          scans (of "idn_mock.Scan" "arrivedNs")
          drawn (sort-by key (of "idn_mock.Drawn" "windowEndNs"))
          shown (of "idn_mock.Shown" "render")
          followed (for [[arrived ^RecordedEvent fed] (of "idn_mock.Fed" "arrivedNs")
                         :let [^RecordedEvent a (arrivals arrived)
                               ^RecordedEvent scan (scans arrived)
                               ^RecordedEvent d (when scan (some (fn [[end d]] (when (> (long end) (.getLong scan "scanNs")) d)) drawn))]
                         :when (and a d)]
                     [arrived (.getLong a "decodedNs") (.getLong fed "takenNs") (.getLong d "geometryNs") (.getLong d "gpuStartNs")
                      (.getLong d "submittedNs") (.getLong d "imageNs")])]
      (is (< 3 (count followed)) (pr-str (update-vals events count)))
      (is (every? #(apply <= %) followed) "each step after the one before")
      (is (seq shown) "the window took an image")
      (is (every? (fn [[_ ^RecordedEvent d]] (if-let [^RecordedEvent w (shown (.getLong d "render"))]
                                               (<= (.getLong d "imageNs") (.getLong w "shownNs"))
                                               true))
                  drawn)))))

(deftest orbit-test
  (let [cam {:position [0 3 10] :look-at [0 3 0] :fov-deg 60 :resolution [320 180]}
        o (preview/orbit-of cam)]
    (testing "an orbit made from a camera gives that camera back"
      (is (every? #(< (Math/abs (double %)) 1e-9) (map - [0 3 10] (:position (preview/orbit-camera cam o))))))
    (testing "turning it keeps the distance"
      (let [moved (preview/orbit-camera cam (update o :yaw + 1.0))]
        (is (< (Math/abs (- 10.0 (Math/sqrt (reduce + (map #(* % %) (map - (:position moved) [0 3 0])))))) 1e-9))))))
