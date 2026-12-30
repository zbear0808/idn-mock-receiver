(ns idn-mock.window-test
  "The mock's window with its 3D view, on JavaFX's headless platform and this
   machine's GPU."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.fx :as ui]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.session :as session]
            [idn-mock.sim.optics :as optics]
            [idn-mock.viewer :as viewer])
  (:import [java.io File]
           [javafx.event Event]
           [javafx.scene.image ImageView]
           [javafx.scene.input MouseButton MouseEvent]
           [javafx.scene.layout Region]
           [javafx.scene.paint Color]))

(def ^:private local {:host "127.0.0.1" :port 0 :name "Mock"})

(defn- streaming!
  "Stream a circle to each unit of session s, 60 frames a second, until the
   returned function is called."
  [s]
  (let [sock (net/sender)
        running (atom true)
        circle (into [[0.5 0 0 0 0]] (for [j (range 101)] (let [t (* 2 Math/PI (/ j 100.0))] [(* 0.5 (Math/cos t)) (* 0.5 (Math/sin t)) 1 1 1])))
        f (future (loop [i 1]
                    (when @running
                      (doseq [{:keys [unit]} @(:entries (:rig s)) :when unit]
                        (net/send! sock unit (p/frame-packet i 0 (* i 16667) circle)))
                      (Thread/sleep 16)
                      (recur (inc i)))))]
    (fn [] (reset! running false) @f (.close sock))))

(defn- image-size []
  (when-let [v (ui/control "view")]
    (ui/fx! #(when-let [i (.getImage ^ImageView v)] [(.getWidth i) (.getHeight i)]))))

(defn- brightness
  "The view's mean brightness, over a grid of its pixels."
  []
  (when-let [v (ui/control "view")]
    (ui/fx! #(when-let [img (.getImage ^ImageView v)]
               (let [r (.getPixelReader img)
                     w (int (.getWidth img)) h (int (.getHeight img))
                     vs (for [x (range 0 w 7) y (range 0 h 7)] (let [^Color c (.getColor r x y)] (+ (.getRed c) (.getGreen c) (.getBlue c))))]
                 (/ (reduce + vs) (count vs)))))))

(defn- mouse! [type button x y]
  (let [^Region pane (ui/control "view-pane")
        primary? (= MouseButton/PRIMARY button)]
    (ui/fx! #(let [at (.localToScene pane (double x) (double y))]
               (Event/fireEvent pane (MouseEvent. type (.getX at) (.getY at) (.getX at) (.getY at) button 1
                                                  false false false false primary? false (not primary?) false false false nil))))))

(defn- drag! [button [x y] [dx dy]]
  (mouse! MouseEvent/MOUSE_PRESSED button x y)
  (doseq [i (range 1 11)]
    (mouse! MouseEvent/MOUSE_DRAGGED button (+ x (* dx (/ i 10.0))) (+ y (* dy (/ i 10.0)))))
  (mouse! MouseEvent/MOUSE_RELEASED button (+ x dx) (+ y dy)))

(defn- marker
  "Where projector p's marker is in the view, for the scene's own camera."
  [s p]
  (let [^Region pane (ui/control "view-pane")]
    (vec (take 2 (optics/project (assoc (:camera @(:*scene s)) :resolution (ui/fx! #(vector (.getWidth pane) (.getHeight pane))))
                                 (:position p))))))

(defn- projector [s i] (nth (:projectors @(:*scene s)) i))

(defmacro ^:private with-3d [[s session] & body]
  `(let [~s ~session
         close# (viewer/show! ~s (fn []) {:view :3d})]
     (try (is (rx/wait-for! image-size 15000) "3D is what it opens on")
          ~@body
          (finally (close#) (session/close! ~s)))))

(deftest the-window-in-3d-test
  (with-3d [s (session/start! [{:name "Left"} {:name "Right"}] local)]
    (let [stop (streaming! s)]
      (try
        (let [lit (rx/wait-for! #(let [b (brightness)] (when (and b (> b 0.02)) b)) 8000)]
          (is lit "beams, with no scene file")
          (is (rx/wait-for! #(re-matches #"\d+ fps" (str (ui/text "rate"))) 3000))
          (testing "dragging a marker selects its unit and moves its projector"
            (drag! MouseButton/PRIMARY (marker s (projector s 0)) [0 0])
            (is (rx/wait-for! #(= "Left" (ui/text "name")) 3000))
            ;; The settings have taken their room once the frames have shrunk
            (is (rx/wait-for! #(< (first (image-size)) 700) 5000))
            (let [p (projector s 0)
                  [x y] (marker s p)]
              (is (= #{:name :place} (:auto p)) "a click doesn't move it")
              (drag! MouseButton/PRIMARY [x y] [60 -30])
              (is (every? #(< (abs %) 1.5) (map - (marker s (projector s 0)) [(+ x 60) (- y 30)])) "it's under the mouse")
              (testing "the right button aims it"
                (drag! MouseButton/SECONDARY (marker s (projector s 0)) [40 0])
                (is (= (+ 10.0 (get-in p [:rotation :pan])) (double (get-in (projector s 0) [:rotation :pan])))))
              (testing "each is one undo"
                (session/undo! s)
                (is (= (get-in p [:rotation :pan]) (get-in (projector s 0) [:rotation :pan])))
                (session/undo! s)
                (is (= (:position p) (:position (projector s 0)))))))
          (testing "a drag beside them turns the camera"
            (let [before (:projectors @(:*scene s))]
              (drag! MouseButton/PRIMARY [20 20] [80 0])
              (is (= before (:projectors @(:*scene s))))))
          (testing "the frames follow the window's size"
            (let [[w _] (image-size)
                  stage (ui/stage)]
              (ui/fx! #(.setWidth stage 1000.0))
              (is (rx/wait-for! #(< (first (image-size)) w) 5000)))))
        (testing "a unit added while it shows has a beam too"
          (ui/add-kind! "IDN")
          (is (rx/wait-for! #(= 3 (count (:projectors @(:*scene s)))) 3000)))
        (testing "Scope lets go of the GPU and the feed, and 3D takes them again"
          (ui/press! "scope")
          (is (rx/wait-for! #(nil? @(:*feed s)) 5000))
          (is (rx/wait-for! #(seq (ui/canvases)) 3000))
          (ui/press! "3d")
          (is (rx/wait-for! #(some-> (brightness) (> 0.004)) 5000) (str (brightness) " " (ui/text "rate") " " (ui/text "notice-text")))
          (ui/screenshot! "3d-again.png"))
        (finally (stop))))))

(deftest an-empty-rig-test
  (with-3d [s (session/start! [] local)]
    (is (rx/wait-for! #(re-matches #"\d+ fps" (str (ui/text "rate"))) 5000) (ui/text "rate"))
    (ui/add-kind! "IDN")
    (is (rx/wait-for! #(= ["Mock"] (ui/unit-rows)) 3000))
    (let [stop (streaming! s)]
      (try (is (rx/wait-for! #(some-> (brightness) (> 0.01)) 8000))
           (finally (stop))))))

(deftest record-and-render-test
  (let [dir (doto (File/createTempFile "idn-mock" "") (.delete) (.mkdirs))
        file (io/file dir "show.idnrec")
        out (io/file dir "frames")]
    (.mkdirs out)
    (with-redefs [session/new-recording-file (constantly file)
                  ;; The system's own dialog
                  viewer/choose-file (constantly out)]
      (with-3d [s (session/start! [{:name "Left"}] local)]
        (let [stop (streaming! s)]
          (try
            (swap! (:*scene s) assoc-in [:camera :resolution] [320 180])
            (ui/press! "record")
            (is (rx/wait-for! #(some-> @(:*recording s) :rec :written deref (> 30)) 5000))
            (ui/press! "record")
            (is (rx/wait-for! #(some-> (ui/text "notice-text") (str/starts-with? "Recorded")) 5000))
            (finally (stop))))
        (ui/press! "render")
        (is (rx/wait-for! #(some-> (ui/text "notice-text") (str/starts-with? "Rendered")) 60000) (ui/text "notice-text"))
        (is (< 5 (count (.list out))))
        (testing "and 3D comes back"
          (is (rx/wait-for! image-size 15000)))))
    (run! #(io/delete-file % true) (reverse (file-seq dir)))))
