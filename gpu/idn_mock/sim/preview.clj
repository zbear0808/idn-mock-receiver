(ns idn-mock.sim.preview
  "The live preview: the scene rendered as a sender streams to its units,
   from a camera that orbits (drag), zooms (scroll) and pans (shift-drag).
   Where the projectors are placed.

   It is a view (open!, view, close!) that sim preview puts in a window of
   its own, following a scene file (show!), and the mock's window beside its
   units (window-view), where projectors can be taken hold of: drag one to
   move it, with Alt along the floor, or with the right button to aim it.

   A render thread renders as fast as it can into the newest-frame atom;
   the FX pulse copies a new frame into the view's image and redraws the
   overlay (projectors, their aim and scan edges, the haze box), with the
   same camera. Frames never go through cljfx state (AGENTS.md): it holds
   the scene's problems and the projectors' names.

   Keys: C the scene's camera or the orbit one, O the overlay, P copies the
   camera as EDN for the scene file."
  (:require [cljfx.api :as fx]
            [clojure.string :as str]
            [idn-mock.session :as session]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.gizmo :as gizmo]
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
           [java.util.concurrent.locks LockSupport]
           [javafx.animation AnimationTimer]
           [javafx.scene Node]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label]
           [javafx.scene.image ImageView PixelFormat WritableImage]
           [javafx.scene.input Clipboard ClipboardContent KeyCode KeyEvent MouseButton MouseEvent ScrollEvent]
           [javafx.scene.layout Region]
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

(defn- select-key
  "What says a projector is the selected one: its name in a scene file, its
   unit and service in the window."
  [p]
  (let [[unit :as fixture] (session/fixture p)]
    (if unit fixture (:name p))))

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
        {box-min :min box-max :max} (:box haze)
        corner (fn [c] (mapv (fn [k lo hi] (if (zero? (long k)) lo hi)) c box-min box-max))]
    (.clearRect gc 0 0 w h)
    (.setLineWidth gc 1.0)
    (.setStroke gc (Color/rgb 90 90 90 0.6))
    (doseq [[a b] box-edges]
      (line! (corner a) (corner b)))
    (.setFont gc (Font. "System" 12.0))
    (doseq [p projectors]
      (let [beam (optics/projector-fn p)
            o (:position p)
            at (fn [x y r] (let [[dx dy dz] (beam x y)] (mapv + o (map #(* (double r) (double %)) [dx dy dz]))))
            sel? (= selected (select-key p))]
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

(def ^:private ^:const settle-ns
  "How long the view keeps a size before the renderer is made again for it."
  200000000)

(def ^:private ^:const max-pixels (* 1920 1080))

(defn- render-size
  "The frame for a view of w x h: as big, up to 1080p's pixels."
  [[w h]]
  (let [w (max 16.0 (double w)) h (max 16.0 (double h))
        k (min 1.0 (Math/sqrt (/ (double max-pixels) (* w h))))]
    [(long (* k w)) (long (* k h))]))

(defn- lowres-px ^double [v]
  (if (and v (pos? (double v))) (double v) 0.0))

(defn- gpu-opts [cfg]
  (let [p (:power cfg)
        b (:backend cfg)]
    (cond-> {}
      p (assoc :power p)
      b (assoc :backend b))))

(defn- resized!
  "The renderer for the view's size, half-res threshold and GPU choice: r,
   or a new one when the threshold or GPU changed, or a new size has settled.
   The frame in flight is finished first."
  [{:keys [*r *size renderer-opts adapters on-gpu-info]} ^java.util.concurrent.Future in-flight render-cfg]
  (let [{:keys [size since]} @*size
        r @*r
        [w h :as wanted] (render-size size)
        wanted-px (lowres-px (:lowres-sweep-px render-cfg))
        wanted-gpu (gpu-opts render-cfg)
        lowres-changed? (and r (not= wanted-px (lowres-px (:lowres-sweep-px r))))
        gpu-changed? (and r (not= wanted-gpu (:gpu-opts r)))
        size-changed? (and r (not= wanted [(:width r) (:height r)])
                           (>= (- (System/nanoTime) (long since)) (long settle-ns)))]
    (if (and r (not lowres-changed?) (not gpu-changed?) (not size-changed?))
      r
      (do (when in-flight (.get in-flight))
          (reset! *r nil)
          (when r (render/close! r))
          (let [next-r (assoc (render/renderer (merge (dissoc renderer-opts :power :backend)
                                                      wanted-gpu
                                                      {:width w :height h :lowres-sweep-px wanted-px :adapters adapters}))
                              :lowres-sweep-px wanted-px
                              :gpu-opts wanted-gpu)]
            (reset! *r next-r)
            (when on-gpu-info (on-gpu-info (:info next-r)))
            next-r)))))

(defn- wait-until!
  "Wait until due (System/nanoTime). In halves, as macOS wakes a timed wait
   up to half its length late."
  [^long due]
  (loop []
    (let [left (- due (System/nanoTime))]
      (when (pos? left)
        (LockSupport/parkNanos (if (> left 1000000) (quot left 2) left))
        (recur)))))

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

(defn- frame-budget-ns ^long [render-overrides film]
  (let [fps (long (if (contains? render-overrides :max-fps)
                    (:max-fps render-overrides)
                    (or (get-in (:scene film) [:render :max-fps]) 60)))]
    (if (pos? fps) (quot 1000000000 fps) 0)))

(defn- render-loop!
  "Render the live film into frame (an atom) until running stops, at most
   max-fps frames a second (0: as fast as it goes). One frame is in flight:
   the scanners and steps of the next run while the GPU draws this one,
   and the GPU's thread puts each frame in the atom as soon as it's done."
  [{:keys [feed *film *scene-next *orbit *use-orbit? *frame *r running latency-ns render-overrides] :as ctx}]
  ;; due: when the next frame may start. A frame that ran over is made up
  ;; for, so the rate is kept, but not more than one: no bursts
  (loop [k 0 due (System/nanoTime) ^java.util.concurrent.Future in-flight nil]
    (if-not @running
      (when in-flight (try (.get in-flight) (catch Exception _ nil)))
      (let [started (System/nanoTime)
            in-flight
            (try
              (when-let [s @*scene-next]
                (compare-and-set! *scene-next s nil)
                (swap! *film film/with-scene s))
              (let [render-cfg (merge (scene/render-opts (:scene @*film)) render-overrides)
                    was @*r
                    {:keys [width height] :as r} (resized! ctx in-flight render-cfg)
                    in-flight (when (identical? was r) in-flight)]
                (let [events (live/take-events! feed)]
                  (when (seq events) (note-margins! ctx @*film events))
                  (swap! *film film/feed events))
                (let [f @*film
                      base (get-in f [:scene :camera])
                      cam (cond-> (assoc base :resolution [width height])
                            @*use-orbit? (orbit-camera @*orbit))
                      f (-> f (assoc-in [:scene :camera] cam)
                            (assoc :step-px (:step-px render-cfg)))
                      t1 (- (System/nanoTime) (long latency-ns))
                      t0 (- t1 (film/shutter-ns cam))
                      [f job] (film/frame-at f t0 t1 k)
                      job (assoc job :strips? (:strips? render-cfg))
                      geometry (System/nanoTime)
                      cpu-ms (/ (- geometry started) 1e6)]
                  (swap! *film assoc :tracks (:tracks (trace-scans! f)))
                  (when in-flight (.get ^java.util.concurrent.Future in-flight))
                  (render/submit-frame! r job (fn [bgra {:keys [started-ns submitted-ns image-ns]}]
                                                (when (trace/on? trace/drawn-event)
                                                  (trace/emit! trace/drawn-event [k started t1 geometry started-ns submitted-ns image-ns]))
                                                (let [now (long image-ns)
                                                      gpu-ms (/ (- now (long started-ns)) 1e6)]
                                                  (swap! *frame (fn [{:keys [at gap-ms]}]
                                                                  {:bgra bgra :camera cam :k k :width width :height height
                                                                   :cpu-ms cpu-ms :gpu-ms gpu-ms :at now
                                                                   :gap-ms (let [gap (if at (/ (- now (long at)) 1e6) 16.7)]
                                                                             (if gap-ms (+ (* 0.95 (double gap-ms)) (* 0.05 gap)) gap))})))))))
              (catch Throwable t
                (reset! *frame {:error (str (if (instance? java.util.concurrent.ExecutionException t) (.getCause t) t))})
                (Thread/sleep 500)
                nil))
            budget-ns (frame-budget-ns render-overrides @*film)
            due (max (+ due budget-ns) (- (System/nanoTime) budget-ns))]
        (wait-until! due)
        (recur (inc k) due in-flight)))))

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

(defn- start-view! [^ImageView view {:keys [*frame *size fixed?]}]
  (let [shown (volatile! nil)
        *img (volatile! nil)
        size (volatile! nil)]
    (on-pulse! view (fn []
                      (when-let [^Region pane (.getParent view)]
                        (let [now [(.getWidth pane) (.getHeight pane)]]
                          (when (and (not= now @size) (every? #(< 1.0 (double %)) now))
                            (vreset! size now)
                            (.setFitWidth view (.getWidth pane))
                            (.setFitHeight view (.getHeight pane))
                            (when-not fixed?
                              ;; The first at once: nothing is being dragged
                              (swap! *size (fn [{:keys [shown?]}]
                                             {:size now :shown? true :since (if shown? (System/nanoTime) 0)}))))))
                      (let [{:keys [^bytes bgra k width height]} @*frame]
                        (when (and bgra (not= k @shown))
                          (vreset! shown k)
                          (let [^WritableImage img @*img
                                ^WritableImage img (if (and img (= [width height] [(long (.getWidth img)) (long (.getHeight img))]))
                                                     img
                                                     (let [i (WritableImage. (int width) (int height))]
                                                       (.setImage view i)
                                                       (vreset! *img i)))]
                            (.setPixels (.getPixelWriter img) 0 0 (int width) (int height)
                                        (PixelFormat/getByteBgraPreInstance) bgra 0 (int (* 4 (long width)))))
                          (when (trace/on? trace/shown-event)
                            (trace/emit! trace/shown-event [k (System/nanoTime)]))))))))

(defn- pane-camera
  "The newest frame's camera in the pixels of node's pane, where the mouse
   is and the overlay is drawn."
  [{:keys [*frame]} ^Node node]
  (when-let [camera (:camera @*frame)]
    (let [^Region pane (if (instance? Region node) node (.getParent node))]
      (assoc camera :resolution [(max 1.0 (.getWidth pane)) (max 1.0 (.getHeight pane))]))))

(defn- start-overlay! [^Canvas canvas {:keys [*film *scene-next *overlay? *selected] :as ctx}]
  (on-pulse! canvas (fn []
                      (when-let [^Region pane (.getParent canvas)]
                        (.setWidth canvas (.getWidth pane))
                        (.setHeight canvas (.getHeight pane)))
                      (let [camera (pane-camera ctx canvas)]
                        (if (and camera @*overlay?)
                          (draw-overlay! canvas (assoc (or @*scene-next (:scene @*film)) :camera camera) @*selected)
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

(defn- turn! [{:keys [*use-orbit? *orbit]} f]
  (reset! *use-orbit? true)
  (swap! *orbit f))

(defn- turn-by [o dx dy]
  (-> o
      (update :yaw - (* 0.005 (double dx)))
      (update :pitch #(max -1.5 (min 1.5 (+ (double %) (* 0.005 (double dy))))))))

(defn view
  "The view of ctx (open!'s), for a window: the rendered frame under the
   overlay, filling what it's given. What's grabbed goes to ctx's :edit,
   {:select! (fn [projector]) :grab! (fn []) :place! (fn [projector f])}."
  [{:keys [*film *scene-next *orbit *use-orbit? edit] drag :*drag :as ctx}]
  (let [{:keys [select! grab! place!]} edit
        projectors (fn [] (:projectors (or @*scene-next (:scene @*film))))
        by-key (fn [k] (some #(when (= k (select-key %)) %) (projectors)))]
    {:fx/type :stack-pane
     :id "view-pane"
     :min-width 0 :min-height 0
     :style "-fx-background-color: black;"
     :on-mouse-pressed (fn [^MouseEvent e]
                         (let [camera (pane-camera ctx (.getSource e))
                               hit (when (and edit camera) (gizmo/pick camera (projectors) (.getX e) (.getY e)))
                               right? (= MouseButton/SECONDARY (.getButton e))]
                           (reset! drag {:x (.getX e) :y (.getY e) :moved? false
                                         :hold (when hit (select-key hit))
                                         :how (cond (and hit right?) :aim
                                                    (and hit (.isAltDown e)) :floor
                                                    hit :move
                                                    (or right? (.isShiftDown e)) :pan
                                                    :else :turn)})))
     :on-mouse-dragged (fn [^MouseEvent e]
                         (when-let [{:keys [x y hold how moved?]} @drag]
                           (let [dx (- (.getX e) (double x)) dy (- (.getY e) (double y))
                                 camera (pane-camera ctx (.getSource e))
                                 p (when hold (by-key hold))]
                             ;; A click isn't a drag: a pixel or two is a hand's
                             (when (or moved? (< 3.0 (+ (Math/abs dx) (Math/abs dy))))
                               (when (and p (not moved?)) (grab!))
                               (case how
                                 :turn (turn! ctx #(turn-by % dx dy))
                                 :pan (turn! ctx #(pan % dx dy))
                                 (when (and p camera)
                                   (place! p (case how
                                               :move #(update % :position (fn [at] (gizmo/move camera at dx dy)))
                                               :floor #(update % :position (fn [at] (gizmo/move-on-floor camera at (.getX e) (.getY e))))
                                               :aim #(update % :rotation gizmo/aim dx dy)))))
                               (swap! drag assoc :x (.getX e) :y (.getY e) :moved? true)))))
     ;; Selected once it's let go: a window that shows its settings makes
     ;; room for them, and the view would move under a drag
     :on-mouse-released (fn [_]
                          (when-let [p (some-> (:hold (first (reset-vals! drag nil))) by-key)]
                            (select! p)))
     :on-scroll (fn [^ScrollEvent e]
                  (reset! *use-orbit? true)
                  (swap! *orbit update :distance #(max 0.5 (* (double %) (Math/exp (* -0.002 (.getDeltaY e)))))))
     ;; Not managed: they follow the pane's size, and mustn't hold it open
     :children [{:fx/type fx/ext-on-instance-lifecycle
                 :on-created #(start-view! % ctx)
                 :on-deleted stop-pulse!
                 :desc {:fx/type :image-view :id "view" :managed false}}
                {:fx/type fx/ext-on-instance-lifecycle
                 :on-created #(start-overlay! % ctx)
                 :on-deleted stop-pulse!
                 :desc {:fx/type :canvas :id "overlay" :managed false :mouse-transparent true}}]}))

(def ^:private ^:const default-latency-ms 50)

(defn- half-size
  "Half the scene camera's image, what the preview begins at."
  [scene]
  (mapv #(quot (long %) 2) (get-in scene [:camera :resolution])))

(defn open!
  "Start rendering scene live from feed (idn-mock.sim.live, started), for
   view. opts are show!'s, and :edit (view's), :camera-state (an earlier
   ctx's, to look from where it did). With a :size the frames keep it;
   without, they follow the view's. Throws when there's no GPU to use."
  [scene feed {:keys [size latency-ms max-fps edit camera-state on-gpu-info] :or {latency-ms default-latency-ms} :as opts}]
  (let [fixed? (some? size)
        [w h :as size] (or size (half-size scene))
        render-overrides (cond-> (select-keys opts [:lowres-sweep-px :strips? :step-px :power :backend])
                           (some? max-fps) (assoc :max-fps (long max-fps)))
        initial-render (merge (scene/render-opts scene) render-overrides)
        initial-lowres (lowres-px (:lowres-sweep-px initial-render))
        initial-gpu (gpu-opts initial-render)
        renderer-opts (merge {:format :bgra8unorm :strips? (:strips? initial-render) :lowres-sweep-px initial-lowres}
                             (select-keys opts render/drawing-options))
        first-r (assoc (render/renderer (merge renderer-opts initial-gpu {:width w :height h :lowres-sweep-px initial-lowres}))
                       :lowres-sweep-px initial-lowres
                       :gpu-opts initial-gpu)
        adapters (:adapters first-r)
        camera-state (or camera-state {:*orbit (atom (orbit-of (:camera scene)))
                                       :*use-orbit? (atom false)
                                       :*overlay? (atom true)})
        ctx (merge
             {:*r (atom first-r)
              :adapters adapters :gpu-info (:info first-r) :on-gpu-info on-gpu-info
              :renderer-opts renderer-opts :render-overrides render-overrides :feed feed :edit edit :fixed? fixed?
              :*size (atom {:size size :since 0})
              :latency-ns (* 1000000 (long latency-ms))
              :latency-ms (long latency-ms)
              ;; What was left of it when frames came, a second each
              :*margins (atom {})
              :*logged-ns (volatile! (System/nanoTime))
              :max-fps max-fps
              ;; The scanner looks ahead no further than the latency: frames
              ;; that come later than that start late, not at a time gone by
              :*film (atom (assoc (film/film scene [] (System/nanoTime) {:lookahead-ns (* 1000000 (long latency-ms)) :trace? true})
                                  :step-px (:step-px initial-render)))
              :*scene-next (atom nil)
              :*selected (atom nil)
              ;; Not view's own: placing a projector describes the window again
              :*drag (atom nil)
              :*frame (atom {})
              :camera-state camera-state
              :running (atom true)}
             camera-state)]
    (assoc ctx :thread (doto (Thread. #(render-loop! ctx) "idn-mock-preview-render") (.setDaemon true) (.start)))))

(defn set-scene! [{:keys [*scene-next]} scene]
  (reset! *scene-next scene))

(defn close! [{:keys [running ^Thread thread *r]}]
  (reset! running false)
  (.join thread 5000)
  (when-let [r (first (reset-vals! *r nil))]
    (render/close! r)))

(defn rate
  "\"60 fps\", or what went wrong."
  [{:keys [*frame]}]
  (let [{:keys [gap-ms error]} @*frame]
    (cond error (str "Render failed: " error)
          gap-ms (format "%.0f fps" (/ 1000.0 (double gap-ms))))))

(defn window-view
  "What the mock's window needs of the 3D view (idn-mock.viewer), without
   src/ naming it: a map of functions."
  []
  {:view view
   :rate-of rate
   :open! (fn [session camera-state {:keys [select! on-gpu]}]
            (let [latency-ms (long default-latency-ms)
                  *scene (:*scene session)
                  feed (session/open-feed! session (* 1000000 latency-ms))
                  ctx (open! @*scene feed
                             {:latency-ms latency-ms :camera-state camera-state
                              :on-gpu-info (when on-gpu #(on-gpu nil %))
                              :edit {:select! #(select! (session/fixture %))
                                     :grab! #(session/mark! session)
                                     :place! (fn [p f] (session/place! session (session/fixture p) f))}})]
              (when on-gpu (on-gpu (:adapters ctx) (:gpu-info ctx)))
              (add-watch *scene ::view (fn [_ _ old new] (when-not (= old new) (set-scene! ctx new))))
              (set-scene! ctx @*scene)
              (assoc ctx :session session)))
   :close! (fn [{:keys [session] :as ctx}]
             (remove-watch (:*scene session) ::view)
             (close! ctx))
   :select! (fn [{:keys [*selected]} k] (reset! *selected k))
   :reset-camera! (fn [{:keys [*use-orbit? *orbit *film]}]
                    (reset! *orbit (orbit-of (get-in @*film [:scene :camera])))
                    (reset! *use-orbit? false))
   :show-guides! (fn [{:keys [*overlay?]} show?] (reset! *overlay? (boolean show?)))
   :camera-of (fn [{:keys [*use-orbit? *orbit]}]
                (when @*use-orbit? (orbit-camera {} @*orbit)))})

;; A window of its own, on a scene file

(defn- root [{:keys [ctx size showing on-close projectors selected *ui]}]
  (let [{:keys [*orbit *use-orbit? *overlay?]} ctx
        [width height] size]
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
                                 KeyCode/P (.setContent (Clipboard/getSystemClipboard)
                                                        (doto (ClipboardContent.)
                                                          (.putString (pr-str (orbit-camera {} @*orbit)))))
                                 nil))
             :root {:fx/type :border-pane
                    :style "-fx-background-color: #121212;"
                    :top {:fx/type fx/ext-on-instance-lifecycle
                          :on-created #(start-status! % ctx)
                          :on-deleted stop-pulse!
                          :desc {:fx/type :label :id "status"
                                 :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 8 6 8;"}}
                    :center (cond-> (assoc (view ctx) :pref-width width :pref-height height)
                              (:fixed? ctx) (assoc :max-width width :max-height height))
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
   :size [w h], which the frames keep (without it the window begins at
   half the scene camera's, and they follow it), :latency-ms (50),
   :max-fps (60; 0 renders as fast as it can, for a measure of the headroom),
   :snapshot a PNG to save the window to after :after-s seconds (then it
   closes, for the README's picture and for checking by eye),
   :lowres-sweep-px, :along-pieces, :along-pieces-half, :pass-lists?,
   :support-sigmas, :method and :strips? for the renderer (its defaults,
   but strips on: 09-performance.md, Strips).
   on-close is called when the window is closed. Returns a function that
   closes everything it started."
  [scene-file units feed on-close & [{:keys [size snapshot after-s] :or {after-s 5} :as opts}]]
  (let [s (scene/read-scene scene-file)
        size (or size (half-size s))
        *ui (atom {:problems [] :selected nil})
        ctx (assoc (open! s feed opts) :units (:units units) :*ui *ui)
        stop-watch (watch-scene! scene-file
                                 (fn [s] (set-scene! ctx s) (swap! *ui assoc :problems []
                                                                   :names (mapv :name (:projectors s))))
                                 (fn [ps] (swap! *ui assoc :problems ps)))
        *state (atom {:ctx ctx :*ui *ui :size size :showing true :on-close on-close :projectors (mapv :name (:projectors s))})
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    (add-watch *ui ::names (fn [_ _ old new]
                             (when (not= (:names old) (:names new))
                               (swap! *state assoc :projectors (:names new)))
                             (when (not= (:selected old) (:selected new))
                               (reset! (:*selected ctx) (:selected new))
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
      (stop-watch)
      (swap! *state assoc :showing false)
      (fx/unmount-renderer *state renderer)
      (close! ctx))))
