(ns stress
  "A stress test of the simulator's renderer: N projectors in a rig, each
   scanning a 30 kpps show at 60 frames a second, fed to the film in memory
   (no UDP), drawn the way `sim render` and `sim preview` draw them. The
   results and what they mean: docs/plans/simulator/09-performance.md.

     clj -M:mac-arm:sim:stress [--n 8,32,64,128,256] [--size 1920x1080,960x540]
                               [--modes phases,video,preview] [--frames 12] [--warmup 4]
                               [--camera audience|side] [--parallel] [--noise A] [--step-px P]
                               [--ffmpeg] [--raw PREFIX] [--png DIR] [--sheets] [--empty]
                               [--lowres-sweep-px P] [--along-pieces K] [--along-pieces-half K]
                               [--pass-lists on|off] [--runs-in-frame] [--support-sigmas K]
                               [--method scatter|gather] [--strips]
                               [--no-gpu] [--profile cpu|alloc]

   phases: one frame after another, each part timed on its own: feeding the
   scanners, the tracks' windows, beams/steps, and render/frame!. When the
   renderer keeps idn-mock.sim.render/last-timings (the perf-experiments
   branch) it also gives packing, upload, GPU time per pass from timestamp
   queries, and the read-back.
   video: sim render's pipeline: the CPU's half of frame k+1 on a producer
   thread while the GPU draws k, to ffmpeg (libx264 -preset slow, as
   idn-mock.sim.video) with --ffmpeg, raw RGBA to a file with --raw, else
   thrown away.
   preview: sim preview's loop, uncapped: feed, frame-at, frame!, BGRA.

   --lowres-sweep-px is the renderer's option (0 draws every sweep at full
   size); --parallel expands the projectors across the cores; --sheets estimates
   the fragments if each moving segment were one sheet; --empty feeds
   nothing (the frame's fixed cost); --no-gpu times the CPU only; --profile
   needs clj-async-profiler on the classpath (and -Djdk.attach.allowAttachSelf).
   --along-pieces K works the haze out per vertex, K pieces a beam
   (render/renderer's :along-pieces), --along-pieces-half K the half size's
   own count, --pass-lists on|off the renderer's :pass-lists?;
   --runs-in-frame makes the steps' runs with the steps, on the producer's
   side (film/frame-at's :runs?), not in the renderer. --support-sigmas K
   draws beams with the compact kernel of support K sigmas
   (render/renderer's). --method gather gathers the wide sweeps a pixel
   at a time from each projector's angular map instead (render/renderer's
   :method; 09-performance.md, An angular gather); --strips draws runs of
   sweeps as strips (:strips?).
   These need the perf-experiments branch's renderer, and do nothing or
   fail without it: --count (fragments counted on the GPU), --shader FILE,
   --noise-texture, --hdr FORMAT, --sheet-render, --pipelined,
   --no-timestamps, --merge, --reference-cpu.

   The rig: two in five projectors on the stage's front edge aimed over the
   audience, three in ten on a truss aimed down at it, one in five on an arc
   behind, one in ten on towers at the sides. The patterns, a quarter each:
   a fan of dwell beams, a circle (a cone), a line swept to and fro (a
   sheet), and a dense graphic with blanked jumps."
  (:require [clojure.string :as str]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.runs :as runs]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.track :as track]
            [idn-mock.sim.video :as video])
  (:import [java.util.concurrent ArrayBlockingQueue ExecutorService Executors Future TimeUnit]))

(set! *warn-on-reflection* true)

;; The show

(def ^:private scan-fps 60)
(def ^:private per-frame
  ;; 30k points a second at 60 frames a second
  500)
(def ^:private variants
  ;; Frames of each pattern, played in a loop: enough to move, few enough
  ;; that every projector's frames are the same few vectors
  24)

(defn- hold [n x y c] (into [(into [x y] [0 0 0])] (repeat n (into [x y] c))))

(defn- fan [^double t c]
  (let [k 8 n (quot per-frame k)]
    (vec (mapcat (fn [i]
                   (let [x (+ (* 0.7 (- (/ (* 2.0 i) (dec k)) 1.0)) (* 0.2 (Math/sin t)))]
                     (hold (dec n) (max -1.0 (min 1.0 x)) (+ 0.1 (* 0.1 (Math/sin (* 2 t)))) c)))
                 (range k)))))

(defn- cone [^double t c]
  (let [r (+ 0.3 (* 0.1 (Math/sin t)))]
    (into [[r 0.1 0 0 0]]
          (for [i (range per-frame)]
            (let [a (* 2 Math/PI (/ (inc i) (double per-frame)))]
              (into [(* r (Math/cos a)) (+ 0.1 (* r (Math/sin a)))] c))))))

(defn- sheet [^double t c]
  (let [y (* 0.3 (Math/sin t))]
    (into [[-0.7 y 0 0 0]]
          (for [i (range per-frame)]
            (let [u (/ (inc i) (double per-frame))]
              (into [(- 0.7 (* 1.4 (Math/abs (- (* 2 u) 1.0)))) y] c))))))

(defn- graphic
  "A star and four squiggles, each after a blanked jump, its corners held:
   a logo's worth of corners and short lines."
  [^double t c]
  (let [star (for [i (range 11)]
               (let [a (+ (* 0.3 t) (* i (/ (* 4 Math/PI) 5)))] [(* 0.35 (Math/cos a)) (* 0.35 (Math/sin a))]))
        squiggle (fn [cx cy] (for [i (range 9)] [(+ cx (* 0.04 i)) (+ cy (* 0.06 (if (even? i) 1 -1)) (* 0.02 (Math/sin (+ t i))))]))
        shapes [star (squiggle -0.6 -0.5) (squiggle 0.25 -0.5) (squiggle -0.6 0.5) (squiggle 0.25 0.5)]
        ;; Points along each shape, spread by length, three a corner
        per (quot per-frame (count shapes))
        pts (vec (mapcat (fn [shape]
                           (let [corners (vec shape)
                                 segs (dec (count corners))
                                 along (max 1 (- (quot per segs) 3))
                                 [x0 y0] (first corners)]
                             (concat [[x0 y0 0 0 0] [x0 y0 0 0 0]]
                                     (mapcat (fn [[[ax ay] [bx by]]]
                                               (concat (for [j (range 1 (inc along))]
                                                         (let [u (/ j (double along))]
                                                           (into [(+ ax (* u (- bx ax))) (+ ay (* u (- by ay)))] c)))
                                                       (repeat 3 (into [bx by] c))))
                                             (partition 2 1 corners)))))
                         shapes))]
    (vec (take (inc per-frame) (concat pts (repeat (peek pts)))))))

(def ^:private colours [[1.0 0.1 0.05] [0.1 1.0 0.2] [0.2 0.4 1.0] [1.0 0.8 0.1] [0.8 0.2 1.0] [1.0 1.0 1.0]])

(def ^:private kinds [fan cone sheet graphic])

(def ^:private patterns
  ;; [kind colour variant] -> points, made once
  (memoize (fn [kind colour v]
             ((kinds kind) (* 2 Math/PI (/ v (double variants))) (colours colour)))))

(defn- projector-points [i scan-k]
  (patterns (mod i (count kinds)) (mod i (count colours)) (mod (+ scan-k (* 5 i)) variants)))

;; The rig

(defn- frac ^double [^double x] (- x (Math/floor x)))

(defn- place
  "Projector i: where it stands and where it aims."
  [i]
  (let [u (frac (* 0.618034 i))
        x (- (* 24.0 u) 12.0)
        group (case (long (mod i 10)) (0 1 2 3) :front (4 5 6) :truss (7 8) :arc 9 :side)]
    (merge
     {:name (str "P" i) :unit {:name (str "U" (quot i 8)) :service (inc (mod i 8))}
      :power-w {:r 1.0 :g 0.8 :b 1.0}
      :zone {:flip-x? true :scale [0.9 0.8]}}
     (case group
       :front {:position [x 1.2 1.0] :rotation {:pan (* -1.5 x) :tilt (+ 6 (* 14 (frac (* 0.37 i))))}}
       :truss {:position [x 8.0 -2.0] :rotation {:pan (* -1.0 x) :tilt (- -15 (* 15 (frac (* 0.41 i))))}}
       :arc (let [a (* (- u 0.5) (/ Math/PI 1.5))]
              {:position [(* 11 (Math/sin a)) 2.5 (- (* 6 (- 1 (Math/cos a))) 7)]
               :rotation {:pan (* -0.5 (Math/toDegrees a)) :tilt 15}})
       :side (let [left? (even? (quot i 10))]
               {:position [(if left? -14 14) (+ 4 (* 2 u)) (* 8 u)]
                :rotation {:pan (if left? 80 -80) :tilt (* 10 u)}})))))

(def ^:private cameras
  {:audience {:position [0 1.7 18] :look-at [0 4 0] :fov-deg 70}
   :side {:position [15 3 9] :look-at [0 4 0] :fov-deg 70}})

(defn rig
  "The scene of n projectors, seen from camera (a key of cameras)."
  [n camera {:keys [noise]}]
  (scene/parse (pr-str (cond-> {:haze {:box {:min [-16 0 -9] :max [16 12 26]} :density 0.05}
                                :camera (cameras camera)
                                :projectors (mapv place (range n))}
                         noise (assoc-in [:haze :noise :amount] noise)))))

;; Feeding the scanners

(defn- events
  "The frame events of every projector for scanner frames [from, to)."
  [s start-ns from to]
  (vec (for [k (range from to)
             [i p] (map-indexed vector (:projectors s))]
         {:type :frame :fixture [(get-in p [:unit :name]) (get-in p [:unit :service])]
          :ns (+ (long start-ns) (long (/ (* 1e9 k) scan-fps)))
          :points (projector-points i k) :duration-us (quot 1000000 scan-fps) :once? false})))

(defn- feeder
  "A function of a film and a time (ns) to the film fed every scanner frame
   that arrives before then plus a margin: as the live preview is fed."
  [s start-ns]
  (let [fed (volatile! 0)]
    (fn [f ^long until-ns]
      (let [upto (long (Math/ceil (/ (* (- (+ until-ns 100000000) (long start-ns)) scan-fps) 1e9)))]
        (if (> upto (long @fed))
          (let [evs (events s start-ns @fed upto)]
            (vreset! fed upto)
            (film/feed f evs))
          f)))))

;; Timing

(defn- ms ^double [^long from] (/ (- (System/nanoTime) from) 1e6))

(defn- median [xs]
  (let [v (vec (sort (remove nil? xs)))]
    (when (seq v) (v (quot (count v) 2)))))

(def ^:private pool
  (delay (Executors/newFixedThreadPool (.availableProcessors (Runtime/getRuntime)))))

(defn- map-par
  "(mapv f xs), across the cores when parallel?."
  [parallel? f xs]
  (if parallel?
    (mapv #(.get ^Future %) (.invokeAll ^ExecutorService @pool ^java.util.Collection (mapv (fn [x] (fn [] (f x))) xs)))
    (mapv f xs)))

(def ^:private reference-steps
  ;; The expansion as it was, on the perf-experiments branch
  (delay (or (resolve 'idn-mock.sim.beams/steps-reference) beams/steps)))

(defn- frame-parts
  "film/frame-at, its parts timed: [film' job {:track-ms :steps-ms :samples}]."
  [{:keys [scene tracks] :as f} t0 t1 k parallel?]
  (let [cam (:camera scene)
        opts (cond-> {:camera cam :box (get-in scene [:haze :box]) :project (optics/projector cam)}
               (:step-px scene) (assoc :step-px (:step-px scene))
               (:merge? scene) (assoc :merge? true))
        shutter-s (/ (film/shutter-ns cam) 1e9) rolling-s (/ (film/rolling-ns cam) 1e9)
        ;; As film/frame-at with :runs?: each projector's runs where its
        ;; steps are made
        runs? (:frame-runs? scene)
        a (System/nanoTime)
        windows (map-par parallel? #(track/window % t0 t1) tracks)
        track-ms (ms a)
        b (System/nanoTime)
        projectors (map-par parallel?
                            (fn [[[_ samples] p]]
                              (let [s (cond (:sheets-gpu? scene) ((requiring-resolve 'idn-mock.sim.sheets/sheets) p samples t0 t1 opts)
                                            (:reference-cpu? scene) (@reference-steps p samples t0 t1 opts)
                                            :else (beams/steps p samples t0 t1 opts))]
                                (cond-> (assoc s :beam (:beam p) :wavelength-nm (:wavelength-nm p))
                                  runs? (merge (runs/runs s rolling-s shutter-s (second (:resolution cam)))))))
                            (map vector windows (:projectors scene)))
        steps-ms (ms b)]
    [(assoc f :tracks (mapv first windows))
     {:camera cam :haze (:haze scene) :projectors projectors
      :shutter-s shutter-s :rolling-s rolling-s
      :time-s (/ (- (long t0) (long (:start-ns f))) 1e9) :frame-number k}
     {:track-ms track-ms :steps-ms steps-ms :windows windows
      :samples (reduce + (map (comp :n second) windows))}]))

;; Fragments, estimated as the vertex shader makes the quads (beams.wgsl)

(defn- clip-range
  "The part [lo hi] of 2D segment a-b (0..1 along it) inside the rectangle
   [0 w] x [0 h] (Liang-Barsky), or nil."
  [ax ay bx by w h]
  (let [ax (double ax) ay (double ay) bx (double bx) by (double by) w (double w) h (double h)
        dx (- bx ax) dy (- by ay)
        [lo hi] (reduce (fn [[lo hi] [p q]]
                          (let [p (double p) q (double q) lo (double lo) hi (double hi)]
                            (cond (< (Math/abs p) 1e-12) (if (neg? q) [1.0 0.0] [lo hi])
                                  (neg? p) [(max lo (/ q p)) hi]
                                  :else [lo (min hi (/ q p))])))
                        [0.0 1.0]
                        [[(- dx) ax] [dx (- w ax)] [(- dy) ay] [dy (- h ay)]])]
    (when (< (double lo) (double hi)) [lo hi])))

(defn- fragments
  "About how many fragments the beams pass shades for job, from every
   every-th step: each step's trapezoid as beams.wgsl's vertex shader makes
   it (ends clipped to the near plane, three sigmas wide at each end),
   clipped to the image. The perf-experiments renderer counts them on the
   GPU instead (--count)."
  [{:keys [camera projectors haze]} every]
  (let [^doubles v (optics/view camera)
        ^doubles pm (optics/projection camera)
        [w h] (:resolution camera)
        w (double w) h (double h)
        pa (/ (* 2.0 (Math/tan (/ (Math/toRadians (double (:fov-deg camera))) 2.0))) h)
        box (:box haze)
        every (long every)
        ;; The room to clip space [x y w]
        clip (fn [[x y z]]
               (let [x (double x) y (double y) z (double z)
                     row (fn ^double [^long r] (+ (* (aget v r) x) (* (aget v (+ 4 r)) y) (* (aget v (+ 8 r)) z) (aget v (+ 12 r))))
                     vx (row 0) vy (row 1) vz (row 2)]
                 [(+ (* (aget pm 0) vx) (* (aget pm 8) vz)) (+ (* (aget pm 5) vy) (* (aget pm 9) vz)) (- vz)]))
        screen (fn [[cx cy cw]] [(* (+ 1.0 (/ (double cx) (double cw))) 0.5 w) (* (- 1.0 (/ (double cy) (double cw))) 0.5 h)])
        lerp (fn [a b ^double u] (mapv #(+ (double %1) (* u (- (double %2) (double %1)))) a b))]
    (* every
       (reduce + (for [{:keys [origin ^floats steps beam] c :count} projectors
                       k (range 0 c every)
                       :let [base (* (long k) beams/floats-per-step)
                             dir [(aget steps base) (aget steps (+ base 1)) (aget steps (+ base 2))]
                             far (beams/box-exit origin dir box)
                             at (fn [^double r] (mapv #(+ (double %1) (* r (double %2))) origin dir))
                             c0 (clip (at 0.0)) c1 (clip (at far))
                             w0 (double (nth c0 2)) w1 (double (nth c1 2))]
                       :when (and (pos? far) (or (>= w0 0.05) (>= w1 0.05)))
                       :let [[c0 r0] (if (< w0 0.05) (let [u (/ (- 0.05 w0) (- w1 w0))] [(lerp c0 c1 u) (* u far)]) [c0 0.0])
                             [c1 r1] (if (< w1 0.05) (let [u (/ (- 0.05 w1) (- w0 w1))] [(lerp c1 c0 u) (* (- 1.0 u) far)]) [c1 far])
                             [ax ay] (screen c0) [bx by] (screen c1)
                             d (/ (double (:diameter-mm beam 4)) 1000.0)
                             div (/ (double (:divergence-mrad beam 1)) 1000.0)
                             h0 (+ 1.0 (max 1.5 (min 32.0 (* 1.5 (/ (+ d (* div (double r0))) (* (double (nth c0 2)) pa))))))
                             h1 (+ 1.0 (max 1.5 (min 32.0 (* 1.5 (/ (+ d (* div (double r1))) (* (double (nth c1 2)) pa))))))
                             len (Math/hypot (- (double bx) (double ax)) (- (double by) (double ay)))
                             ;; The trapezoid runs h0 and h1 beyond its ends
                             total (+ len h0 h1)
                             ux (if (> len 1e-4) (/ (- (double bx) (double ax)) len) 1.0)
                             uy (if (> len 1e-4) (/ (- (double by) (double ay)) len) 0.0)
                             ex0 (- (double ax) (* ux h0)) ey0 (- (double ay) (* uy h0))
                             ex1 (+ (double bx) (* ux h1)) ey1 (+ (double by) (* uy h1))
                             ;; The image grown by the half width, so a quad along an edge counts
                             m (max h0 h1)
                             range (clip-range (+ ex0 m) (+ ey0 m) (+ ex1 m) (+ ey1 m) (+ w m m) (+ h m m))]
                       :when range
                       :let [[lo hi] range
                             width-at (fn [^double t] (* 2.0 (+ h0 (* t (- h1 h0)))))]]
                   (* total (- (double hi) (double lo)) 0.5 (+ (double (width-at lo)) (double (width-at hi)))))))))

;; Fragments if a moving segment were drawn as one sheet (estimated)

(defn- cross2 ^double [[ox oy] [ax ay] [bx by]]
  (- (* (- (double ax) (double ox)) (- (double by) (double oy))) (* (- (double ay) (double oy)) (- (double bx) (double ox)))))

(defn- hull
  "The convex hull of 2D points, anticlockwise (monotone chain)."
  [pts]
  (let [ps (sort (distinct pts))
        half (fn [ps] (reduce (fn [h p]
                                (loop [h h]
                                  (if (and (>= (count h) 2) (<= (cross2 (h (- (count h) 2)) (peek h) p) 0.0))
                                    (recur (pop h))
                                    (conj h p))))
                              [] ps))]
    (if (< (count ps) 3)
      (vec ps)
      (let [lo (half ps) hi (half (reverse ps))]
        (into (pop lo) (pop hi))))))

(defn- clip-poly
  "Convex polygon poly clipped to [0 w] x [0 h] (Sutherland-Hodgman)."
  [poly w h]
  (let [w (double w) h (double h)
        edge (fn [poly inside? cut]
               (if (empty? poly)
                 poly
                 (vec (mapcat (fn [a b]
                                (let [ia (inside? a) ib (inside? b)]
                                  (cond (and ia ib) [b]
                                        ia [(cut a b)]
                                        ib [(cut a b) b]
                                        :else [])))
                              (cons (peek poly) poly) poly))))
        at-x (fn [x0] (fn [[ax ay] [bx by]] (let [u (/ (- x0 ax) (- bx ax))] [x0 (+ ay (* u (- by ay)))])))
        at-y (fn [y0] (fn [[ax ay] [bx by]] (let [u (/ (- y0 ay) (- by ay))] [(+ ax (* u (- bx ax))) y0])))]
    (-> poly
        (edge #(>= (double (first %)) 0.0) (at-x 0.0))
        (edge #(<= (double (first %)) w) (at-x w))
        (edge #(>= (double (second %)) 0.0) (at-y 0.0))
        (edge #(<= (double (second %)) h) (at-y h)))))

(defn- area ^double [poly]
  (if (< (count poly) 3)
    0.0
    (Math/abs (* 0.5 (reduce + (map (fn [[ax ay] [bx by]] (- (* (double ax) (double by)) (* (double bx) (double ay))))
                                    poly (conj (vec (rest poly)) (first poly))))))))

(def ^:private margin-scale
  ;; Experiments: the quads' half width over beams.wgsl's
  (atom 1.0))

(defn- quad-of
  "The corners on the image of the quad beams.wgsl draws for a beam from
   origin along dir, or nil when it's behind the camera or out of the haze."
  [camera box beam origin dir]
  (let [^doubles v (optics/view camera)
        ^doubles pm (optics/projection camera)
        [w h] (:resolution camera)
        w (double w) h (double h)
        pa (/ (* 2.0 (Math/tan (/ (Math/toRadians (double (:fov-deg camera))) 2.0))) h)
        clip (fn [[x y z]]
               (let [x (double x) y (double y) z (double z)
                     row (fn ^double [^long r] (+ (* (aget v r) x) (* (aget v (+ 4 r)) y) (* (aget v (+ 8 r)) z) (aget v (+ 12 r))))
                     vx (row 0) vy (row 1) vz (row 2)]
                 [(+ (* (aget pm 0) vx) (* (aget pm 8) vz)) (+ (* (aget pm 5) vy) (* (aget pm 9) vz)) (- vz)]))
        screen (fn [[cx cy cw]] [(* (+ 1.0 (/ (double cx) (double cw))) 0.5 w) (* (- 1.0 (/ (double cy) (double cw))) 0.5 h)])
        lerp (fn [a b ^double u] (mapv #(+ (double %1) (* u (- (double %2) (double %1)))) a b))
        far (beams/box-exit origin dir box)
        at (fn [^double r] (mapv #(+ (double %1) (* r (double %2))) origin dir))]
    (when (pos? far)
      (let [c0 (clip (at 0.0)) c1 (clip (at far))
            w0 (double (nth c0 2)) w1 (double (nth c1 2))]
        (when (or (>= w0 0.05) (>= w1 0.05))
          (let [[c0 r0] (if (< w0 0.05) (let [u (/ (- 0.05 w0) (- w1 w0))] [(lerp c0 c1 u) (* u far)]) [c0 0.0])
                [c1 r1] (if (< w1 0.05) (let [u (/ (- 0.05 w1) (- w0 w1))] [(lerp c1 c0 u) (* (- 1.0 u) far)]) [c1 far])
                [ax ay] (screen c0) [bx by] (screen c1)
                d (/ (double (:diameter-mm beam 4)) 1000.0)
                div (/ (double (:divergence-mrad beam 1)) 1000.0)
                h0 (* (double @margin-scale) (+ 1.0 (max 1.5 (min 32.0 (* 1.5 (/ (+ d (* div (double r0))) (* (double (nth c0 2)) pa)))))))
                h1 (* (double @margin-scale) (+ 1.0 (max 1.5 (min 32.0 (* 1.5 (/ (+ d (* div (double r1))) (* (double (nth c1 2)) pa)))))))
                len (Math/hypot (- (double bx) (double ax)) (- (double by) (double ay)))
                ux (if (> len 1e-4) (/ (- (double bx) (double ax)) len) 1.0)
                uy (if (> len 1e-4) (/ (- (double by) (double ay)) len) 0.0)
                nx (- uy) ny ux
                ex0 (- (double ax) (* ux h0)) ey0 (- (double ay) (* uy h0))
                ex1 (+ (double bx) (* ux h1)) ey1 (+ (double by) (* uy h1))]
            [[(- ex0 (* nx h0)) (- ey0 (* ny h0))] [(+ ex0 (* nx h0)) (+ ey0 (* ny h0))]
             [(+ ex1 (* nx h1)) (+ ey1 (* ny h1))] [(- ex1 (* nx h1)) (- ey1 (* ny h1))]]))))))

(defn- sheet-fragments
  "About how many fragments the beams pass would shade if each lit segment
   (sample to sample) were one primitive: a still one a beam's quad, merged
   with the one before when it doesn't move, a moving one the hull of its
   two ends' quads. Also returns how many primitives: [fragments prims]."
  [{:keys [camera haze]} scene windows t0 t1]
  (let [[w h] (:resolution camera)
        box (:box haze)
        t0 (long t0) t1 (long t1)]
    (reduce
     (fn [[frags prims] [p {:keys [n ^longs t ^doubles x ^doubles y ^doubles r ^doubles g ^doubles b]}]]
       (let [beam-fn (optics/projector-fn p)
             origin (:position p)]
         (loop [i 1 frags (double frags) prims (long prims) last-dir nil]
           (if (>= i (long n))
             [frags prims]
             (let [ta (aget t (dec i)) tb (aget t i)
                   ca (max ta t0) cb (min tb t1)]
               (if (and (< ca cb) (< ta tb) (or (>= (aget r i) 1e-6) (>= (aget g i) 1e-6) (>= (aget b i) 1e-6)))
                 (let [span (double (- tb ta))
                       ua (/ (double (- ca ta)) span) ub (/ (double (- cb ta)) span)
                       xa (aget x (dec i)) ya (aget y (dec i))
                       dx (- (aget x i) xa) dy (- (aget y i) ya)
                       da (beam-fn (+ xa (* ua dx)) (+ ya (* ua dy)))
                       db (beam-fn (+ xa (* ub dx)) (+ ya (* ub dy)))
                       still? (= (subvec da 0 3) (subvec db 0 3))]
                   (if (and still? (= last-dir (subvec da 0 3)))
                     (recur (inc i) frags prims last-dir)
                     (let [qa (quad-of camera box (:beam p) origin (subvec da 0 3))
                           qb (when-not still? (quad-of camera box (:beam p) origin (subvec db 0 3)))
                           poly (hull (concat qa qb))]
                       (recur (inc i) (+ frags (area (clip-poly poly w h))) (inc prims) (when still? (subvec da 0 3))))))
                 (recur (inc i) frags prims nil)))))))
     [0.0 0]
     (map vector (:projectors scene) (map second windows)))))

;; The runs

(defn- write-png! [^bytes rgba [w h] path]
  (let [w (long w) h (long h)
        img (java.awt.image.BufferedImage. w h java.awt.image.BufferedImage/TYPE_INT_RGB)]
    (dotimes [i (* w h)]
      (let [k (* 4 i)]
        (.setRGB img (int (mod i w)) (int (quot i w))
                 (unchecked-int (bit-or (bit-shift-left (bit-and (aget rgba k) 0xFF) 16)
                                        (bit-shift-left (bit-and (aget rgba (+ k 1)) 0xFF) 8)
                                        (bit-and (aget rgba (+ k 2)) 0xFF))))))
    (.mkdirs (.getParentFile (java.io.File. ^String path)))
    (javax.imageio.ImageIO/write img "png" (java.io.File. ^String path))))

(defn- film-for [n [width height] {:keys [camera step-px] :as opts}]
  (let [s (cond-> (film/with-camera (rig n camera opts) {:resolution [width height]})
            step-px (assoc :step-px step-px)
            (:merge? opts) (assoc :merge? true)
            (:frame-runs? opts) (assoc :frame-runs? true)
            (:reference-cpu? opts) (assoc :reference-cpu? true)
            (:sheets-gpu? opts) (assoc :sheets-gpu? true))
        start-ns 0]
    [(film/film s [] start-ns) (if (:empty? opts) (fn [f _] f) (feeder s start-ns))]))

(def ^:private renderer-opts
  ;; Options the perf-experiments renderer takes (--shader, --count); the
  ;; main one ignores them
  (atom {}))

(defn- renderer [n [width height] fmt]
  (render/renderer (merge {:width width :height height :max-projectors (max 64 (long n)) :format fmt
                           :timestamps? true}
                          @renderer-opts)))

(def ^:private gpu-keys [:sheets :sheet-verts :gpu-fragments :gpu-lit :pack-ms :upload-ms :encode-ms :gpu-beams-ms :gpu-down-ms :gpu-blur-h-ms :gpu-blur-v-ms
                         :gpu-tone-ms :gpu-total-ms :map-wait-ms :unpad-ms])

(defn phases
  "Frames one after another, each part timed: a map of medians."
  [n size {:keys [frames warmup parallel?] :as opts}]
  (let [[f feed] (film-for n size opts)
        r (renderer n size :rgba8unorm)
        timings (some-> (resolve 'idn-mock.sim.render/last-timings) deref)]
    (try
      (loop [f f k 0 rows []]
        (if (< k (+ (long warmup) (long frames)))
          (let [[t0 t1] (film/frame-window f k 0)
                a (System/nanoTime)
                f (feed f t1)
                feed-ms (ms a)
                [f job parts] (frame-parts f t0 t1 k parallel?)
                steps (reduce + (map :count (:projectors job)))
                b (System/nanoTime)
                rgba (when-not (:no-gpu? opts) (render/frame! r job))
                frame-ms (ms b)
                _ (when (and rgba (:png opts) (= k (dec (+ (long warmup) (long frames)))))
                    (write-png! rgba size (str (:png opts) "/stress-" n "-" (first size) "-" (name (:camera opts)) ".png")))
                row (merge (dissoc parts :windows) {:feed-ms feed-ms :frame-ms frame-ms :steps steps
                                  :cpu-ms (+ feed-ms (double (:track-ms parts)) (double (:steps-ms parts)))
                                  :fragments (when (= k (dec (+ (long warmup) (long frames))))
                                               (fragments job (max 1 (quot steps 20000))))}
                           (when (and (:sheets? opts) (= k (dec (+ (long warmup) (long frames)))))
                             (let [[fr pr] (sheet-fragments job (:scene f) (:windows parts) t0 t1)]
                               {:sheet-fragments fr :sheet-prims pr}))
                           (when (and timings (not (:no-gpu? opts))) (select-keys @timings gpu-keys)))]
            (recur f (inc k) (if (>= k (long warmup)) (conj rows row) rows)))
          (into {} (for [key (into [:samples :steps :feed-ms :track-ms :steps-ms :cpu-ms :frame-ms :fragments :sheet-fragments :sheet-prims] gpu-keys)]
                     [key (median (map key rows))]))))
      (finally (render/close! r)))))

(defn video
  "sim render's pipeline (idn-mock.sim.main/render-video!): frames a second."
  [n [width height :as size] {:keys [frames warmup parallel? ffmpeg?] :as opts}]
  (let [[f feed] (film-for n size opts)
        r (renderer n size :rgba8unorm)
        total (+ (long warmup) (long frames))
        w (cond ffmpeg?
                (video/writer {:ffmpeg "ffmpeg" :width width :height height :fps 30 :crf 16
                               :out (str "target/stress-" n "-" width ".mp4")})
                (:raw opts)
                (let [o (java.io.BufferedOutputStream. (java.io.FileOutputStream. (str (:raw opts) "-" n "-" width ".rgba")) (* 1 1024 1024))]
                  {:write! (fn [^bytes b] (.write o b)) :close! (fn [] (.close o))})
                :else {:write! (fn [_]) :close! (fn [])})
        jobs (ArrayBlockingQueue. 3)
        producer (future
                   (loop [f f k 0]
                     (when (< k total)
                       (let [[t0 t1] (film/frame-window f k 0)
                             [f job] (frame-parts (feed f t1) t0 t1 k parallel?)]
                         (.put jobs job)
                         (recur f (inc k))))))]
    (try
      (let [started (volatile! nil)]
        (dotimes [k total]
          (when (= k (long warmup)) (vreset! started (System/nanoTime)))
          (let [job (loop [] (or (.poll jobs 100 TimeUnit/MILLISECONDS)
                                 (if (realized? producer) (do @producer (throw (ex-info "no frames" {}))) (recur))))]
            (if (:pipelined? opts)
              (when-let [rgba ((requiring-resolve 'idn-mock.sim.render/frame-pipelined!) r job)] ((:write! w) rgba))
              ((:write! w) (render/frame! r job)))))
        (when (:pipelined? opts)
          (when-let [rgba ((requiring-resolve 'idn-mock.sim.render/frame-pipelined!) r nil)] ((:write! w) rgba)))
        ((:close! w))
        (/ (double frames) (/ (ms @started) 1000.0)))
      (finally (future-cancel producer) (render/close! r)))))

(defn preview
  "sim preview's render loop, uncapped, BGRA: frames a second."
  [n size {:keys [frames warmup parallel?] :as opts}]
  (let [[f feed] (film-for n size opts)
        r (renderer n size :bgra8unorm)
        total (+ (long warmup) (long frames))
        period (long (/ 1e9 60))
        shutter (film/shutter-ns (get-in f [:scene :camera]))]
    (try
      (loop [f f k 0 started nil]
        (if (< k total)
          (let [started (if (= k (long warmup)) (System/nanoTime) started)
                t1 (+ 100000000 (* k period))
                [f job] (frame-parts (feed f t1) (- t1 shutter) t1 k parallel?)]
            (render/frame! r job)
            (recur f (inc k) started))
          (/ (double frames) (/ (ms started) 1000.0))))
      (finally (render/close! r)))))

;; The command line

(defn- parse-args [args]
  (loop [[a b & more :as all] args o {:n [8 32 64 128 256] :sizes [[1920 1080] [960 540]]
                                      :modes [:phases :video :preview] :frames 12 :warmup 4 :camera :audience}]
    (case a
      nil o
      "--n" (recur more (assoc o :n (mapv parse-long (str/split b #","))))
      "--size" (recur more (assoc o :sizes (mapv #(mapv parse-long (str/split % #"x")) (str/split b #","))))
      "--modes" (recur more (assoc o :modes (mapv keyword (str/split b #","))))
      "--frames" (recur more (assoc o :frames (parse-long b)))
      "--warmup" (recur more (assoc o :warmup (parse-long b)))
      "--camera" (recur more (assoc o :camera (keyword b)))
      "--noise" (recur more (assoc o :noise (parse-double b)))
      "--step-px" (recur more (assoc o :step-px (parse-double b)))
      "--parallel" (recur (rest all) (assoc o :parallel? true))
      "--ffmpeg" (recur (rest all) (assoc o :ffmpeg? true))
      "--sheets" (recur (rest all) (assoc o :sheets? true))
      "--no-gpu" (recur (rest all) (assoc o :no-gpu? true))
      "--profile" (recur more (assoc o :profile b))
      "--png" (recur more (assoc o :png b))
      "--shader" (do (swap! renderer-opts assoc :shader b) (recur more o))
      "--noise-texture" (do (swap! renderer-opts assoc :noise-texture? true :shader "experiments/beams-tex.wgsl") (recur (rest all) o))
      "--lowres-sweep-px" (do (swap! renderer-opts assoc :lowres-sweep-px (parse-double b)) (recur more o))
      "--hdr" (do (swap! renderer-opts assoc :hdr-format (keyword b)) (recur more o))
      "--raw" (recur more (assoc o :raw b))
      "--reference-cpu" (recur (rest all) (assoc o :reference-cpu? true))
      "--empty" (recur (rest all) (assoc o :empty? true))
      "--sheet-render" (do (swap! renderer-opts assoc :sheets? true :noise-texture? true :shader "experiments/beams-tex.wgsl")
                           (recur (rest all) (assoc o :sheets-gpu? true)))
      "--pipelined" (do (swap! renderer-opts assoc :timestamps? false) (recur (rest all) (assoc o :pipelined? true)))
      "--no-timestamps" (do (swap! renderer-opts assoc :timestamps? false) (recur (rest all) o))
      "--merge" (recur (rest all) (assoc o :merge? true))
      "--runs-in-frame" (recur (rest all) (assoc o :frame-runs? true))
      "--along-pieces" (do (swap! renderer-opts assoc :along-pieces (parse-long b)) (recur more o))
      "--along-pieces-half" (do (swap! renderer-opts assoc :along-pieces-half (parse-long b)) (recur more o))
      "--pass-lists" (do (swap! renderer-opts assoc :pass-lists? (not= "off" b)) (recur more o))
      "--support-sigmas" (do (swap! renderer-opts assoc :support-sigmas (parse-double b)) (recur more o))
      "--method" (do (swap! renderer-opts assoc :method (keyword b)) (recur more o))
      "--strips" (do (swap! renderer-opts assoc :strips? true) (recur (rest all) o))
      "--count" (do (swap! renderer-opts assoc :count-fragments? true) (recur (rest all) o))
      (throw (ex-info (str "Unknown option " a) {})))))

(defn- fmt [v]
  (cond (nil? v) "-"
        (and (number? v) (>= (double v) 1e6)) (format "%.1fM" (/ (double v) 1e6))
        (integer? v) (str v)
        (number? v) (format "%.2f" (double v))
        :else (str v)))

(def ^:private columns
  [:samples :steps :sheets :sheet-verts :fragments :sheet-prims :sheet-fragments :gpu-fragments :gpu-lit :feed-ms :track-ms :steps-ms :frame-ms :pack-ms :upload-ms :encode-ms
   :gpu-beams-ms :gpu-total-ms :map-wait-ms :unpad-ms])

(defn -main [& args]
  (let [{:keys [n sizes modes] :as o} (parse-args args)]
    (println "stress:" (pr-str (dissoc o :n :sizes :modes)) "cores" (.availableProcessors (Runtime/getRuntime)))
    (when-let [event (:profile o)]
      ((requiring-resolve 'clj-async-profiler.core/start) {:event (keyword event) :interval 1000000}))
    (when (some #{:phases} modes)
      (println (str/join "\t" (into ["N" "size"] (map name columns))))
      (doseq [k n [w h :as size] sizes]
        ;; A frame can outlast the renderer's read-back deadline: say so and go on
        (let [row (try (phases k size o) (catch Exception e {:failed (.getMessage e)}))]
          (println (str/join "\t" (into [k (str w "x" h)] (if (:failed row) ["failed:" (:failed row)] (map (comp fmt row) columns)))))
          (flush))))
    (doseq [mode [:video :preview] :when (some #{mode} modes)
            k n size sizes]
      (let [fps (try ((if (= mode :video) video preview) k size o) (catch Exception e (.getMessage e)))]
        (println (name mode) k (str/join "x" size) (if (number? fps) (format "%.2f fps" fps) (str "failed: " fps)))
        (flush)))
    (when (:profile o)
      (let [f ((requiring-resolve 'clj-async-profiler.core/stop) {:generate-flamegraph? false})]
        (println "profile:" (str f))))
    (shutdown-agents)
    (System/exit 0)))
