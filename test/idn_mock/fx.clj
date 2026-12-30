(ns idn-mock.fx
  "Driving the viewer in tests, on JavaFX's headless platform (the :test
   alias sets -Dglass.platform=headless -Dprism.order=sw): no window on
   screen, no display needed. Not a test namespace."
  (:require [clojure.java.io :as io]
            [idn-mock.receiver :as rx]
            [idn-mock.session :as session]
            [idn-mock.units :as units]
            [idn-mock.viewer :as viewer])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]
           [javafx.animation AnimationTimer]
           [javafx.application Platform]
           [javafx.embed.swing SwingFXUtils]
           [javafx.event ActionEvent]
           [javafx.scene Node Scene]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control ButtonBase Labeled MenuButton MenuItem TextField TextInputControl]
           [javafx.scene.paint Color]
           [javafx.stage Stage Window WindowEvent]
           [javax.imageio ImageIO]))

(defn fx!
  "(f) on the FX thread, its value or what it threw, waiting at most 5 s."
  [f]
  (let [p (promise)]
    (Platform/runLater #(deliver p (try {:ok (f)} (catch Throwable t {:error t}))))
    (let [{:keys [ok error] :as r} (deref p 5000 nil)]
      (cond (nil? r) (throw (ex-info "The FX thread didn't run it within 5 s" {}))
            error (throw error)
            :else ok))))

(defn pulses!
  "Wait for n FX pulses, at most 5 s. A whole pulse after the call means
   every canvas's AnimationTimer has run on what had arrived by then;
   runLater alone can run before any pulse comes."
  [n]
  (let [done (promise)
        left (atom n)
        timer (proxy [AnimationTimer] []
                (handle [_]
                  (when (<= (swap! left dec) 0)
                    (.stop ^AnimationTimer this)
                    (deliver done true))))]
    (fx! #(.start timer))
    (when-not (deref done 5000 nil)
      (fx! #(.stop timer))
      (throw (ex-info (str "No " n " FX pulses within 5 s") {})))))

(defn- showing-stage
  "On the FX thread: the showing viewer window, or nil."
  ^Stage []
  (some (fn [^Window w] (when (and (instance? Stage w) (.isShowing w)) w))
        (vec (Window/getWindows))))

(defn stage
  "The showing viewer window, or nil."
  ^Stage []
  (fx! showing-stage))

(defn- scene-root
  "On the FX thread: the viewer's scene root, or nil."
  ^javafx.scene.Parent []
  (some-> (showing-stage) .getScene .getRoot))

(defn control
  "The control or node with id in the window, or nil."
  ^Node [id]
  (fx! #(some-> (scene-root) (.lookup (str "#" id)))))

(defn text
  "The text of the label or field with id, or nil."
  [id]
  (fx! #(let [n (some-> (scene-root) (.lookup (str "#" id)))]
          (cond (instance? Labeled n) (.getText ^Labeled n)
                (instance? TextInputControl n) (.getText ^TextInputControl n)))))

(defn press!
  "Press the button with id, once it's there."
  [id]
  (rx/wait-for! #(control id) 3000)
  (fx! #(.fire ^ButtonBase (.lookup (scene-root) (str "#" id)))))

(defn enter!
  "Type value in the field with id, and press Enter."
  [id value]
  (rx/wait-for! #(control id) 3000)
  (fx! #(let [^TextField f (.lookup (scene-root) (str "#" id))]
          (.setText f (str value))
          (.fireEvent f (ActionEvent.)))))

(defn- rows []
  (when-let [root (scene-root)] (vec (.lookupAll root ".row"))))

(defn unit-rows
  "The names in the list of DACs."
  []
  (fx! #(mapv (fn [^Node n] (.getUserData n)) (rows))))

(defn select!
  "Click the DAC with that name in the list."
  [unit-name]
  (let [row (fn [] (some (fn [^Node n] (when (= unit-name (.getUserData n)) n)) (rows)))]
    (rx/wait-for! #(fx! row) 3000)
    (fx! #(.fire ^ButtonBase (row)))))

(defn add-kind!
  "Choose the kind called kind-name from the + menu."
  [kind-name]
  (fx! #(let [^MenuButton b (.lookup (scene-root) "#add")]
          (.fire ^MenuItem (some (fn [^MenuItem i] (when (= kind-name (.getText i)) i)) (.getItems b))))))

(defn canvases
  "{[address port channel] canvas} of the channels shown, nil the key of the
   placeholder; with several units, {[unit-name key] canvas}."
  []
  (fx! #(when-let [root (scene-root)]
          (into {} (map (fn [^Node n] [(.getUserData n) n])) (.lookupAll root ".stream")))))

(defn pixel
  "[r g b] in 0..1 of canvas at x, y, as drawn."
  [^Canvas canvas x y]
  (fx! #(let [^Color c (.getColor (.getPixelReader (.snapshot canvas nil nil)) (int x) (int y))]
          [(.getRed c) (.getGreen c) (.getBlue c)])))

(defn coloured-pixels
  "How many of canvas's pixels are coloured, a beam's light rather than the
   grey of captions and axes."
  [^Canvas canvas]
  (fx! #(let [img (.snapshot canvas nil nil)
              reader (.getPixelReader img)]
          (count (for [x (range 0 (int (.getWidth img))) y (range 0 (int (.getHeight img)))
                       :let [^Color c (.getColor reader (int x) (int y))
                             hi (max (.getRed c) (.getGreen c) (.getBlue c))
                             lo (min (.getRed c) (.getGreen c) (.getBlue c))]
                       :when (> (- hi lo) 0.3)]
                   true)))))

(defn at
  "[r g b] where LaserPoint x, y lands on canvas, as the viewer maps it."
  [^Canvas canvas x y]
  (pixel canvas (* (+ (double x) 1.0) 0.5 (.getWidth canvas)) (* (- 1.0 (double y)) 0.5 (.getHeight canvas))))

(defn close-request!
  "Ask the viewer window to close, as its close button does."
  []
  (let [s (stage)]
    (fx! #(.fireEvent s (WindowEvent. s WindowEvent/WINDOW_CLOSE_REQUEST)))))

(defn screenshot!
  "Save the viewer window's scene as file name in the screenshots folder:
   the idn-mock.screenshots property, or target/screenshots. Returns the
   file."
  [name]
  (let [dir (io/file (or (System/getProperty "idn-mock.screenshots") "target/screenshots"))
        file (io/file dir name)
        img (fx! #(.snapshot ^Scene (.getScene (showing-stage)) nil))]
    (.mkdirs dir)
    (ImageIO/write (SwingFXUtils/fromFXImage img nil) "png" file)
    file))

(defn sender
  "A UDP socket on loopback, as a sender's."
  ^DatagramSocket []
  (doto (DatagramSocket. 0 (InetAddress/getLoopbackAddress)) (.setSoTimeout 1000)))

(defn send!
  "Send bytes from socket s to receiver r."
  [^DatagramSocket s r ^bytes b]
  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r)))))

(defmacro with-viewer
  "Run body with r bound to a receiver started with opts and its viewer
   open. Closes the viewer and stops the receiver after."
  [[r opts] & body]
  `(let [~r (rx/start! ~opts)
         close# (viewer/show! ~r (fn []))]
     (try
       (rx/wait-for! #(stage) 5000)
       ~@body
       (finally
         (close#)
         (rx/wait-for! #(nil? (stage)) 5000)
         (rx/stop! ~r)))))

(defmacro with-units-viewer
  "Run body with u bound to units started from specs (on free ports) and
   their viewer open. Closes the viewer and stops the units after."
  [[u specs] & body]
  `(let [~u (units/start! ~specs)
         close# (viewer/show! ~u (fn []))]
     (try
       (rx/wait-for! #(stage) 5000)
       ~@body
       (finally
         (close#)
         (rx/wait-for! #(nil? (stage)) 5000)
         (units/stop! ~u)))))

(defmacro with-window
  "Run body with s bound to a session (idn-mock.session) and its window
   open; both are closed after."
  [[s session] & body]
  `(let [~s ~session
         close# (viewer/show! ~s (fn []))]
     (try
       (rx/wait-for! #(stage) 5000)
       ~@body
       (finally
         (close#)
         (rx/wait-for! #(nil? (stage)) 5000)
         (session/close! ~s)))))

(Platform/setImplicitExit false)
