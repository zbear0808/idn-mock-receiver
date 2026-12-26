(ns idn-mock.sim.preview
  "The live preview: the scene rendered as a sender streams to its units,
   from a camera that orbits (drag), zooms (scroll) and pans (shift-drag).
   Where the projectors are placed.

   A render thread renders as fast as it can into the newest-frame atom;
   the FX pulse copies a new frame into the view's image and redraws the
   overlay (projectors, their aim and scan edges, the haze box), with the
   same camera. Frames never go through cljfx state (AGENTS.md): it holds
   the scene's problems and the projectors' names.

   Keys: C the scene's camera or the orbit one, O the overlay, P copies the
   camera as EDN for the scene file."
  (:require [cljfx.api :as fx]
            [clojure.string :as str]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.margin :as margin]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.scene :as scene]
            [idn-mock.trace :as trace]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.nio.file FileSystems Path StandardWatchEventKinds WatchEvent WatchService]
           [javafx.application Platform]
           [javafx.embed.swing SwingFXUtils]
           [javafx.stage Window]
           [javax.imageio ImageIO]
           [java.util.concurrent TimeUnit]
           [javafx.animation AnimationTimer]
           [javafx.scene Node]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label]
           [javafx.scene.image ImageView PixelFormat WritableImage]
           [javafx.scene.input Clipboard ClipboardContent KeyCode KeyEvent MouseEvent ScrollEvent]
           [javafx.scene.paint Color]
           [javafx.scene.text Font]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; The orbit camera

(defn orbit-of
  "An orbit around the scene camera's look-at, from where it stands."
  [{:keys [position look-at]}]
  (let [[dx dy dz] (map - position look-at)
        dx (double dx) dy (double dy) dz (double dz)
        d (Math/sqrt (+ (* dx dx) (* dy dy) (* dz dz)))]
    {:target (vec look-at) :distance d
     :yaw (Math/atan2 dx dz) :pitch (Math/asin (/ dy d))}))

(defn orbit-camera
  "The camera of an orbit, the rest of it from camera."
  [camera {:keys [target distance yaw pitch]}]
  (let [[tx ty tz] target
        tx (double tx) ty (double ty) tz (double tz)
        distance (double distance) yaw (double yaw) pitch (double pitch)
        c (Math/cos pitch)]
    (assoc camera
           :position [(+ tx (* distance c (Math/sin yaw))) (+ ty (* distance (Math/sin pitch)))
                      (+ tz (* distance c (Math/cos yaw)))]
           :look-at target)))

(defn- pan [{:keys [yaw] :as o} dx dy]
  (let [k (* 0.002 (double (:distance o)))
        dx (double dx) dy (double dy)
        right [(Math/cos yaw) 0.0 (- (Math/sin yaw))]]
    (update o :target (fn [t] (mapv + t (map #(* (- k) dx (double %)) right) [0.0 (* k dy) 0.0])))))

;; The overlay

(def ^:private box-edges
  (let [corners (vec (for [x [0 1] y [0 1] z [0 1]] [x y z]))]
    (for [i (range 8) j (range (inc (long i)) 8)
          :when (= 1 (count (filter true? (map not= (corners i) (corners j)))))]
      [(corners i) (corners j)])))

(defn- draw-overlay! [^Canvas canvas {:keys [camera haze projectors]} selected]
  (let [gc (.getGraphicsContext2D canvas)
        w (.getWidth canvas) h (.getHeight canvas)
        cam (assoc camera :resolution [(long w) (long h)])
        project (optics/projector cam)
        line! (fn [a b]
                (let [pa (project a) pb (project b)]
                  (when (and pa pb (pos? (double (nth pa 2))) (pos? (double (nth pb 2))))
                    (.strokeLine gc (first pa) (second pa) (first pb) (second pb)))))
        {[x0 y0 z0] :min [x1 y1 z1] :max} (:box haze)]
    (.clearRect gc 0 0 w h)
    (.setLineWidth gc 1.0)
    (.setStroke gc (Color/rgb 90 90 90 0.6))
    (doseq [[a b] box-edges]
      (line! (mapv (fn [k lo hi] (if (zero? (long k)) lo hi)) a [x0 y0 z0] [x1 y1 z1])
             (mapv (fn [k lo hi] (if (zero? (long k)) lo hi)) b [x0 y0 z0] [x1 y1 z1])))
    (.setFont gc (Font. "System" 12.0))
    (doseq [p projectors]
      (let [beam (optics/projector-fn p)
            o (:position p)
            at (fn [x y r] (let [[dx dy dz] (beam x y)] (mapv + o (map #(* (double r) (double %)) [dx dy dz]))))
            sel? (= selected (:name p))]
        (.setStroke gc (if sel? Color/WHITE (Color/rgb 200 200 80 0.8)))
        (line! o (at 0 0 3.0))
        (.setStroke gc (if sel? (Color/rgb 255 255 255 0.7) (Color/rgb 140 140 140 0.5)))
        (let [corners [(at -1 -1 2.0) (at 1 -1 2.0) (at 1 1 2.0) (at -1 1 2.0)]]
          (doseq [c corners] (line! o c))
          (doseq [[a b] (partition 2 1 (conj corners (first corners)))] (line! a b)))
        (when-let [[px py depth] (project o)]
          (when (pos? (double depth))
            (.setFill gc (if sel? Color/WHITE (Color/rgb 230 230 120)))
            (.fillOval gc (- (double px) 4) (- (double py) 4) 8 8)
            (.fillText gc (str (:name p)) (+ (double px) 7) (- (double py) 7))))))))

;; Rendering

(defn- note-margins!
  "What frames events bring found left of the buffer: kept for the status
   line, traced, and once a minute printed when it ran low."
  [{:keys [*margins *logged-ns latency-ms]} film events]
  (let [now (System/nanoTime)
        found (film/margins film events)
        margins (swap! *margins margin/add now (filter :playing? found))]
    (when (trace/on? trace/fed-event)
      (doseq [{:keys [fixture ns playing? left-ns late?]} found]
        (trace/emit! trace/fed-event [(trace/fixture-text fixture) (long ns) now (if playing? 1 0) (long (or left-ns 0)) (if late? 1 0)])))
    (when (>= (- now (long @*logged-ns)) 60000000000)
      (vreset! *logged-ns now)
      (when-let [w (margin/worst margins now)]
        (when (margin/low? w)
          (binding [*out* *err*] (println "Preview" (margin/text w latency-ms))))))))

(defn- trace-scans!
  "film with the scans it began traced."
  [film]
  (let [[film begun] (film/take-begun film)]
    (when (and (seq begun) (trace/on? trace/scan-event))
      (doseq [[fixture arrived scan] begun]
        (trace/emit! trace/scan-event [(trace/fixture-text fixture) (long arrived) (long scan)])))
    film))

(defn- render-loop!
  "Render the live film into frame (an atom) until running stops, at most
   max-fps frames a second (0: as fast as it goes). One frame is in flight:
   the scanners and steps of the next run while the GPU draws this one,
   and the GPU's thread puts each frame in the atom as soon as it's done."
  [{:keys [r feed *film *scene-next *orbit *use-orbit? *frame running latency-ns width height max-fps] :as ctx}]
  (let [budget-ns (if (pos? (long max-fps)) (quot 1000000000 (long max-fps)) 0)]
    (loop [k 0 ^java.util.concurrent.Future in-flight nil]
      (when @running
        (let [started (System/nanoTime)
              in-flight
              (try
                (when-let [s @*scene-next]
                  (reset! *scene-next nil)
                  (swap! *film film/with-scene s))
                (let [events (live/take-events! feed)]
                  (when (seq events) (note-margins! ctx @*film events))
                  (swap! *film film/feed events))
                (let [f @*film
                      base (get-in f [:scene :camera])
                      cam (cond-> (assoc base :resolution [width height])
                            @*use-orbit? (orbit-camera @*orbit))
                      f (assoc-in f [:scene :camera] cam)
                      t1 (- (System/nanoTime) (long latency-ns))
                      t0 (- t1 (film/shutter-ns cam))
                      [f job] (film/frame-at f t0 t1 k)
                      geometry (System/nanoTime)
                      cpu-ms (/ (- geometry started) 1e6)]
                  (swap! *film assoc :tracks (:tracks (trace-scans! f)))
                  (when in-flight (.get in-flight))
                  (render/submit-frame! r job
                                        (fn [bgra {:keys [started-ns submitted-ns image-ns]}]
                                          (when (trace/on? trace/drawn-event)
                                            (trace/emit! trace/drawn-event [k started t1 geometry started-ns submitted-ns image-ns]))
                                          (reset! *frame {:bgra bgra :camera cam :k k :cpu-ms cpu-ms
                                                          :gpu-ms (/ (- (long image-ns) (long started-ns)) 1e6)}))))
                (catch Throwable t
                  (reset! *frame {:error (str (if (instance? java.util.concurrent.ExecutionException t) (.getCause t) t))})
                  (Thread/sleep 500)
                  nil))]
          (let [wait (- budget-ns (- (System/nanoTime) started))]
            (when (pos? wait) (Thread/sleep (quot wait 1000000) (int (mod wait 1000000)))))
          (recur (inc k) in-flight))))))

;; The scene file

(defn- watch-scene!
  "Read path again when it changes: on-scene with the scene, or on-problems
   with what's wrong. Returns a function that stops watching."
  [path on-scene on-problems]
  (let [file (.toAbsolutePath (Path/of (str path) (make-array String 0)))
        dir (.getParent file)
        ^WatchService ws (.newWatchService (FileSystems/getDefault))
        _ (.register dir ws ^"[Ljava.nio.file.WatchEvent$Kind;"
                     (into-array java.nio.file.WatchEvent$Kind [StandardWatchEventKinds/ENTRY_MODIFY StandardWatchEventKinds/ENTRY_CREATE]))
        running (atom true)
        t (doto (Thread.
                 (fn []
                   (while @running
                     (when-let [key (.poll ws 200 TimeUnit/MILLISECONDS)]
                       (when (some #(= (.getFileName file) (.context ^WatchEvent %)) (.pollEvents key))
                         (try (on-scene (scene/read-scene (str file)))
                              (catch Exception e (on-problems (or (:problems (ex-data e)) [{:path [] :detail (.getMessage e)}])))))
                       (.reset key))))
                 "idn-mock-scene-watch")
            (.setDaemon true)
            (.start))]
    (fn [] (reset! running false) (.join t 1000) (.close ws))))

;; The window

(defn- on-pulse! [^Node node f]
  (let [timer (proxy [AnimationTimer] [] (handle [_] (f)))]
    (.put (.getProperties node) ::timer timer)
    (.start timer)))

(defn- stop-pulse! [^Node node]
  (when-let [^AnimationTimer t (.remove (.getProperties node) ::timer)] (.stop t)))

(defn- start-view! [^ImageView view {:keys [*frame width height]}]
  (let [img (WritableImage. (int width) (int height))
        shown (volatile! nil)]
    (.setImage view img)
    (on-pulse! view (fn []
                      (let [{:keys [^bytes bgra k]} @*frame]
                        (when (and bgra (not= k @shown))
                          (vreset! shown k)
                          (.setPixels (.getPixelWriter img) 0 0 (int width) (int height)
                                      (PixelFormat/getByteBgraPreInstance) bgra 0 (int (* 4 (long width))))
                          (when (trace/on? trace/shown-event)
                            (trace/emit! trace/shown-event [k (System/nanoTime)]))))))))

(defn- start-overlay! [^Canvas canvas {:keys [*frame *film *overlay? *ui]}]
  (on-pulse! canvas (fn []
                      (let [{:keys [camera]} @*frame]
                        (if (and camera @*overlay?)
                          (draw-overlay! canvas (assoc (:scene @*film) :camera camera) (:selected @*ui))
                          (.clearRect (.getGraphicsContext2D canvas) 0 0 (.getWidth canvas) (.getHeight canvas)))))))

(defn status-line
  "The status line: the units, the render, the buffer (margin/text, or nil),
   the scene's problems."
  [rxs {:keys [cpu-ms gpu-ms error]} buffer problems]
  (str (str/join "   " (for [rx rxs]
                         (str (get-in rx [:unit :name]) " " (units/brief rx))))
       (when gpu-ms
         (format "   %.1f ms a frame (scanners %.1f, GPU %.1f)"
                 (+ (double cpu-ms) (double gpu-ms)) (double cpu-ms) (double gpu-ms)))
       (when buffer (str "   " buffer))
       (when error (str "   render failed: " error))
       (when (seq problems)
         (str "   scene: " (count problems) (if (= 1 (count problems)) " problem: " " problems, first: ")
              (pr-str (:path (first problems))) " " (:detail (first problems))))))

(defn- start-status! [^Label label {:keys [units *frame *ui *margins latency-ms]}]
  (on-pulse! label (fn []
                     (let [t (status-line units @*frame (some-> (margin/worst @*margins (System/nanoTime)) (margin/text latency-ms))
                                          (:problems @*ui))]
                       (when-not (= t (.getText label)) (.setText label t))))))

(defn- root [{:keys [ctx showing on-close projectors selected]}]
  (let [{:keys [width height *orbit *use-orbit? *overlay? *ui]} ctx
        drag (atom nil)]
    {:fx/type :stage
     :showing showing
     :title "IDN Mock Simulator"
     :on-close-request (fn [_] (on-close))
     :scene {:fx/type :scene
             :fill "#000000"
             :on-key-pressed (fn [^KeyEvent e]
                               (condp = (.getCode e)
                                 KeyCode/C (swap! *use-orbit? not)
                                 KeyCode/O (swap! *overlay? not)
                                 KeyCode/P (let [cam (orbit-camera {} @*orbit)]
                                             (.setContent (Clipboard/getSystemClipboard)
                                                          (doto (ClipboardContent.)
                                                            (.putString (pr-str (select-keys cam [:position :look-at]))))))
                                 nil))
             :root {:fx/type :border-pane
                    :style "-fx-background-color: #121212;"
                    :top {:fx/type fx/ext-on-instance-lifecycle
                          :on-created #(start-status! % ctx)
                          :on-deleted stop-pulse!
                          :desc {:fx/type :label :id "status"
                                 :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 8 6 8;"}}
                    :center {:fx/type :stack-pane
                             :id "view-pane"
                             :on-mouse-pressed (fn [^MouseEvent e] (reset! drag [(.getX e) (.getY e)]))
                             :on-mouse-dragged (fn [^MouseEvent e]
                                                 (when-let [[x y] @drag]
                                                   (let [dx (- (.getX e) (double x)) dy (- (.getY e) (double y))]
                                                     (reset! *use-orbit? true)
                                                     (if (.isShiftDown e)
                                                       (swap! *orbit pan dx dy)
                                                       (swap! *orbit (fn [o] (-> o (update :yaw - (* 0.005 dx))
                                                                                 (update :pitch #(max -1.5 (min 1.5 (+ (double %) (* 0.005 dy)))))))))
                                                     (reset! drag [(.getX e) (.getY e)]))))
                             :on-scroll (fn [^ScrollEvent e]
                                          (reset! *use-orbit? true)
                                          (swap! *orbit update :distance #(max 0.5 (* (double %) (Math/exp (* -0.002 (.getDeltaY e)))))))
                             :children [{:fx/type fx/ext-on-instance-lifecycle
                                         :on-created #(start-view! % ctx)
                                         :on-deleted stop-pulse!
                                         :desc {:fx/type :image-view :id "view"}}
                                        {:fx/type fx/ext-on-instance-lifecycle
                                         :on-created #(start-overlay! % ctx)
                                         :on-deleted stop-pulse!
                                         :desc {:fx/type :canvas :id "overlay" :width width :height height
                                                :mouse-transparent true}}]}
                    :right {:fx/type :list-view
                            :pref-width 200
                            :style "-fx-background-color: #1a1a1a; -fx-control-inner-background: #1a1a1a;"
                            :items projectors
                            :on-selected-item-changed (fn [p] (swap! *ui assoc :selected p))
                            :cell-factory {:fx/cell-type :list-cell
                                           :describe (fn [p] {:text (str p) :style (if (= p selected) "-fx-font-weight: bold;" "")})}}}}}))

(defn show!
  "Open the preview of scene-file's scene, live from units (an
   idn-mock.units map) through feed (idn-mock.sim.live, started). opts:
   :size [w h] (default half the scene camera's), :latency-ms (50),
   :max-fps (60; 0 renders as fast as it can, for a measure of the headroom),
   :snapshot a PNG to save the window to after :after-s seconds (then it
   closes, for the README's picture and for checking by eye),
   :lowres-sweep-px, :along-pieces, :along-pieces-half, :pass-lists?,
   :support-sigmas, :method and :strips? for the renderer (its defaults,
   but strips on: 09-performance.md, Strips).
   on-close is called when the window is closed. Returns a function that
   closes everything it started."
  [scene-file units feed on-close & [{:keys [size latency-ms max-fps snapshot after-s] :or {latency-ms 50 max-fps 60 after-s 5} :as opts}]]
  (let [s (scene/read-scene scene-file)
        [cw ch] (get-in s [:camera :resolution])
        [width height] (or size [(quot (long cw) 2) (quot (long ch) 2)])
        *ui (atom {:problems [] :selected nil})
        r (render/renderer (merge {:width width :height height :format :bgra8unorm :strips? true}
                                  (select-keys opts [:lowres-sweep-px :along-pieces :along-pieces-half :pass-lists?
                                                     :support-sigmas :method :strips?])))
        ctx {:r r :feed feed :units (:units units) :width width :height height
             :latency-ns (* 1000000 (long latency-ms))
             :latency-ms (long latency-ms)
             ;; What was left of it when frames came, a second each
             :*margins (atom {})
             :*logged-ns (volatile! (System/nanoTime))
             :max-fps max-fps
             ;; The scanner looks ahead no further than the latency: frames
             ;; that come later than that start late, not at a time gone by
             ;; Steps 1.5 px apart, not 0.75: +16% at 540p with 64
             ;; projectors (09-performance.md), and a preview hardly shows it
             :*film (atom (assoc (film/film s [] (System/nanoTime) {:lookahead-ns (* 1000000 (long latency-ms)) :trace? true})
                                 :step-px 1.5))
             :*scene-next (atom nil)
             :*orbit (atom (orbit-of (:camera s)))
             :*use-orbit? (atom false)
             :*overlay? (atom true)
             :*frame (atom {})
             :*ui *ui
             :running (atom true)}
        stop-watch (watch-scene! scene-file
                                 (fn [s] (reset! (:*scene-next ctx) s) (swap! *ui assoc :problems []
                                                                              :names (mapv :name (:projectors s))))
                                 (fn [ps] (swap! *ui assoc :problems ps)))
        render-thread (doto (Thread. #(render-loop! ctx) "idn-mock-preview-render") (.setDaemon true) (.start))
        *state (atom {:ctx ctx :showing true :on-close on-close :projectors (mapv :name (:projectors s))})
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    (add-watch *ui ::names (fn [_ _ old new]
                             (when (not= (:names old) (:names new))
                               (swap! *state assoc :projectors (:names new)))
                             (when (not= (:selected old) (:selected new))
                               (swap! *state assoc :selected (:selected new)))))
    (fx/mount-renderer *state renderer)
    (when snapshot
      (future
        (Thread/sleep (long (* 1000 (double after-s))))
        (Platform/runLater
         (fn []
           (when-let [^javafx.stage.Stage w (some #(when (instance? javafx.stage.Stage %) %) (Window/getWindows))]
             (ImageIO/write (SwingFXUtils/fromFXImage (.snapshot (.getScene w) nil) nil) "png" (File. (str snapshot))))
           (on-close)))))
    (fn []
      (reset! (:running ctx) false)
      (.join render-thread 2000)
      (stop-watch)
      (swap! *state assoc :showing false)
      (fx/unmount-renderer *state renderer)
      (render/close! r))))
