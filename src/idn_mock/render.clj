(ns idn-mock.render
  "Drawing a frame of LaserPoints [x y r g b] (x, y in -1..1, colours in
   0..1) on a JavaFX Canvas: lines between drawn points in the first one's
   colour, as the laser draws them, then a dot on each. A point whose
   channels are all below 1e-6 is blanked.

   Copied from laser-idn-project's src/laser_show/views/components/preview.clj
   (draw-preview), which keeps to one indexed pass for the lines and one for
   the dots, and a new Color only when the colour changes."
  (:import [javafx.scene.canvas Canvas GraphicsContext]
           [javafx.scene.paint Color]
           [javafx.scene.text Font]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private grid-color (Color/rgb 40 40 40))

(def ^:private message-color (Color/rgb 80 80 80))

(def ^:private message-font
  ;; A Font needs the FX toolkit, so it's made on first use
  (delay (Font. "System" 14.0)))

(defn- value
  "Point p's i-th value, or NaN if it isn't a number."
  ^double [p ^long i]
  (let [v (nth p i nil)]
    (if (number? v) (double v) Double/NaN)))

(defn- on-canvas? [^double x ^double y]
  (and (Double/isFinite x) (Double/isFinite y)))

(defn- lit?
  [^double r ^double g ^double b]
  (and (Double/isFinite r) (Double/isFinite g) (Double/isFinite b)
       (or (>= r 1e-6) (>= g 1e-6) (>= b 1e-6))))

(defn- clamp01 ^double [^double v]
  (Math/max 0.0 (Math/min 1.0 v)))

(defn- draw-background
  [^GraphicsContext gc ^double width ^double height]
  (.setFill gc Color/BLACK)
  (.fillRect gc 0 0 width height)
  (.setStroke gc grid-color)
  (.setLineWidth gc 0.5)
  (.strokeLine gc 0 (/ height 2) width (/ height 2))
  (.strokeLine gc (/ width 2) 0 (/ width 2) height))

(defn- draw-lines!
  [^GraphicsContext gc points ^double w ^double h]
  (.setLineWidth gc 2.0)
  (let [n (count points)]
    (loop [i 0
           before? false            ; was the point before drawn?
           x0 0.0 y0 0.0            ; where it is on the canvas
           r0 0.0 g0 0.0 b0 0.0     ; its colour
           sr -1.0 sg -1.0 sb -1.0] ; the stroke colour set last
      (when (< i n)
        (let [p (nth points i)
              x (value p 0) y (value p 1) r (value p 2) g (value p 3) b (value p 4)
              drawn? (and (on-canvas? x y) (lit? r g b))
              cx (* (+ x 1.0) 0.5 w)
              cy (* (- 1.0 y) 0.5 h)]
          (if (and drawn? before?)
            (if (and (== r0 sr) (== g0 sg) (== b0 sb))
              (do (.strokeLine gc x0 y0 cx cy)
                  (recur (inc i) drawn? cx cy r g b sr sg sb))
              (do (.setStroke gc (Color/color (clamp01 r0) (clamp01 g0) (clamp01 b0)))
                  (.strokeLine gc x0 y0 cx cy)
                  (recur (inc i) drawn? cx cy r g b r0 g0 b0)))
            (recur (inc i) drawn? cx cy r g b sr sg sb)))))))

(defn- draw-dots!
  [^GraphicsContext gc points ^double w ^double h]
  (let [n (count points)]
    (loop [i 0
           fr -1.0 fg -1.0 fb -1.0] ; the fill colour set last
      (when (< i n)
        (let [p (nth points i)
              x (value p 0) y (value p 1) r (value p 2) g (value p 3) b (value p 4)]
          (if (and (on-canvas? x y) (lit? r g b))
            (let [same? (and (== r fr) (== g fg) (== b fb))]
              (when-not same?
                (.setFill gc (Color/color (clamp01 r) (clamp01 g) (clamp01 b))))
              (.fillOval gc (- (* (+ x 1.0) 0.5 w) 2.0) (- (* (- 1.0 y) 0.5 h) 2.0) 4.0 4.0)
              (if same?
                (recur (inc i) fr fg fb)
                (recur (inc i) r g b)))
            (recur (inc i) fr fg fb)))))))

(defn- draw-message
  [^GraphicsContext gc ^double width ^double height ^String text]
  (.setFill gc message-color)
  (.setFont gc @message-font)
  (.fillText gc text (- (/ width 2) (* 4.0 (count text))) (/ height 2)))

(defn draw-frame
  "Draw points on canvas, or message when there are none."
  [^Canvas canvas points message]
  (let [gc (.getGraphicsContext2D canvas)
        width (.getWidth canvas)
        height (.getHeight canvas)]
    (draw-background gc width height)
    (if (seq points)
      (let [points (if (vector? points) points (vec points))]
        (draw-lines! gc points width height)
        (draw-dots! gc points width height))
      (draw-message gc width height message))))

(defn draw-caption
  "Lines of text in the canvas's top left corner."
  [^Canvas canvas lines]
  (let [gc (.getGraphicsContext2D canvas)]
    (.setFill gc (Color/rgb 150 150 150))
    (.setFont gc @message-font)
    (doseq [[i ^String line] (map-indexed vector lines)]
      (.fillText gc line 8.0 (+ 18.0 (* 17.0 (long i)))))))
