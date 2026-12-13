(ns idn-mock.sim.optics
  "Where a sample's beam goes: the projector's zone, its scan angles, its
   pose in the room. And the camera's matrices. Pure, on doubles.

   The room: metres, right-handed, y up; the stage around z = 0, the
   audience at +z looking along -z, so their right is +x.

   A projector's frame: forward f, up u, right r = f x u. At no rotation it
   aims at the audience, f = +z, u = +y, so r = -x. Samples are as the
   projector sees them, \"All directions referenced to front projection\"
   (ILDA IDTF rev 011 §5.2.1): x = +1 is to the right of someone behind the
   projector looking where it points. Aimed at the audience, it draws
   mirrored for them, as a real one does; the zone's :flip-x? undoes it.

   Matrices are double[9] (3x3, row-major) and double[16] (4x4,
   column-major, as WGSL's mat4x4f reads them).")

(set! *warn-on-reflection* true)

(defn- rad ^double [^double deg] (Math/toRadians deg))

(defn- mat* ^doubles [^doubles a ^doubles b]
  (let [m (double-array 9)]
    (dotimes [i 3]
      (dotimes [j 3]
        (aset m (+ (* 3 i) j)
              (+ (* (aget a (* 3 i)) (aget b j))
                 (* (aget a (+ (* 3 i) 1)) (aget b (+ 3 j)))
                 (* (aget a (+ (* 3 i) 2)) (aget b (+ 6 j)))))))
    m))

(defn rotate
  "Matrix m applied to [x y z]."
  [^doubles m [x y z]]
  (let [x (double x) y (double y) z (double z)]
    [(+ (* (aget m 0) x) (* (aget m 1) y) (* (aget m 2) z))
     (+ (* (aget m 3) x) (* (aget m 4) y) (* (aget m 5) z))
     (+ (* (aget m 6) x) (* (aget m 7) y) (* (aget m 8) z))]))

(defn pose
  "A projector's rotation, from its frame to the room's, from :pan (about
   the room's y: +90 turns its aim from +z to +x), :tilt (+ aims up) and
   :roll (about its aim: + turns its up towards its right), in degrees.
   Roll first, then tilt, then pan."
  ^doubles [{:keys [pan tilt roll] :or {pan 0 tilt 0 roll 0}}]
  (let [p (rad pan) t (rad tilt) r (rad roll)
        ;; About y: +z towards +x
        ry (double-array [(Math/cos p) 0 (Math/sin p)
                          0 1 0
                          (- (Math/sin p)) 0 (Math/cos p)])
        ;; About x: +z towards +y
        rx (double-array [1 0 0
                          0 (Math/cos t) (Math/sin t)
                          0 (- (Math/sin t)) (Math/cos t)])
        ;; About z: +y towards the projector's right, -x
        rz (double-array [(Math/cos r) (- (Math/sin r)) 0
                          (Math/sin r) (Math/cos r) 0
                          0 0 1])]
    (mat* ry (mat* rx rz))))

(defn- clip ^double [^double v] (Math/max -1.0 (Math/min 1.0 v)))

(defn zone-fn
  "A function of a sample's x, y to [x' y' shown?] through zone: flip,
   scale, rotate, keystone, offset, in that order; then a sample in one of
   the masks is blanked; then x and y are clipped to -1..1, as a DAC does
   (shown? is :clipped when they were). The keystone's [kx ky] makes the
   height grow with x and the width with y."
  [{:keys [scale offset rotate-deg keystone flip-x? flip-y? masks]
    :or {scale [1 1] offset [0 0] rotate-deg 0 keystone [0 0]}}]
  (let [[sx sy] (map double scale)
        [ox oy] (map double offset)
        [kx ky] (map double keystone)
        a (rad (double rotate-deg))
        c (Math/cos a) s (Math/sin a)
        fx (if flip-x? -1.0 1.0)
        fy (if flip-y? -1.0 1.0)
        masks (mapv (fn [{[x0 y0] :min [x1 y1] :max}] (mapv double [x0 y0 x1 y1])) masks)]
    (fn [x y]
      (let [x (* fx sx (double x))
            y (* fy sy (double y))
            xr (- (* c x) (* s y))
            yr (+ (* s x) (* c y))
            xk (* xr (+ 1.0 (* ky yr)))
            yk (* yr (+ 1.0 (* kx xr)))
            x (+ xk ox)
            y (+ yk oy)
            masked? (some (fn [[x0 y0 x1 y1]] (and (<= x0 x x1) (<= y0 y y1))) masks)
            cx (clip x) cy (clip y)]
        [cx cy (cond masked? false
                     (or (not= cx x) (not= cy y)) :clipped
                     :else true)]))))

(defn direction
  "The unit vector in the projector's frame (x along -x, the projector's
   right r; y up, u; forward +z) for scan angles ax, ay in radians (ax to
   its right, ay up).
   - :flat - normalize(f + tan(ax) r + tan(ay) u): a straight raster on a
     wall square to the aim.
   - :galvo - the X mirror, which the beam meets first, turns it by ax
     about u; the Y mirror after it tilts that by ay about r. Lines of
     constant y bow, as real scanners draw them."
  [mapping ^double ax ^double ay]
  (case mapping
    :flat (let [x (- (Math/tan ax)) y (Math/tan ay)
                n (Math/sqrt (+ (* x x) (* y y) 1.0))]
            [(/ x n) (/ y n) (/ 1.0 n)])
    :galvo (let [ca (Math/cos ax)]
             [(- (Math/sin ax)) (* ca (Math/sin ay)) (* ca (Math/cos ay))])))

(defn projector-fn
  "A function of a sample's x, y (-1..1) to [dx dy dz shown?]: the beam's
   direction in the room, and whether it shows (see zone-fn) for projector
   p (a scene projector, idn-mock.sim.scene)."
  [{:keys [rotation scan-deg mapping zone]}]
  (let [z (zone-fn zone)
        ^doubles m (pose rotation)
        [sx sy] scan-deg
        hx (/ (rad (double sx)) 2.0)
        hy (/ (rad (double sy)) 2.0)]
    (fn [x y]
      (let [[zx zy shown?] (z x y)
            d (rotate m (direction mapping (* hx (double zx)) (* hy (double zy))))]
        (conj d shown?)))))

;; The camera

(defn- sub [[ax ay az] [bx by bz]] [(- ax bx) (- ay by) (- az bz)])

(defn- cross [[ax ay az] [bx by bz]]
  [(- (* ay bz) (* az by)) (- (* az bx) (* ax bz)) (- (* ax by) (* ay bx))])

(defn- dot ^double [[ax ay az] [bx by bz]] (+ (* ax bx) (* ay by) (* az bz)))

(defn- normalize [v]
  (let [n (Math/sqrt (dot v v))] (mapv #(/ (double %) n) v)))

(defn view
  "The camera's view matrix: the room to the camera's frame, looking along
   its -z, y up (column-major double[16])."
  ^doubles [{:keys [position look-at]}]
  (let [f (normalize (sub look-at position))
        s (normalize (cross f [0 1 0]))
        u (cross s f)
        [sx sy sz] s [ux uy uz] u [fx fy fz] f]
    (double-array [sx ux (- fx) 0
                   sy uy (- fy) 0
                   sz uz (- fz) 0
                   (- (dot s position)) (- (dot u position)) (dot f position) 1])))

(defn projection
  "A perspective projection to WebGPU's clip space (z in 0..1) for the
   vertical :fov-deg and the aspect of :resolution, near and far planes in
   metres (column-major double[16])."
  (^doubles [camera] (projection camera 0.05 1000.0))
  (^doubles [{:keys [fov-deg resolution]} near far]
   (let [[w h] resolution
         aspect (/ (double w) (double h))
         f (/ 1.0 (Math/tan (/ (rad (double fov-deg)) 2.0)))
         near (double near) far (double far)]
     (double-array [(/ f aspect) 0 0 0
                    0 f 0 0
                    0 0 (/ far (- near far)) -1
                    0 0 (/ (* near far) (- near far)) 0]))))

(defn- mat4-apply [^doubles m [x y z w]]
  (let [x (double x) y (double y) z (double z) w (double w)]
    (mapv (fn [r] (+ (* (aget m r) x) (* (aget m (+ 4 r)) y) (* (aget m (+ 8 r)) z) (* (aget m (+ 12 r)) w)))
          (range 4))))

(defn project
  "Where a point in the room lands on the camera's image: [px py depth] in
   pixels from the top left, depth the distance along the view, or nil
   when it is behind the camera."
  [camera [x y z]]
  (let [[vx vy vz vw] (mat4-apply (view camera) [x y z 1.0])
        [cx cy _ cw] (mat4-apply (projection camera) [vx vy vz vw])
        [w h] (:resolution camera)]
    (when (pos? (double cw))
      [(* (+ 1.0 (/ (double cx) (double cw))) 0.5 (double w))
       (* (- 1.0 (/ (double cy) (double cw))) 0.5 (double h))
       (- (double vz))])))
