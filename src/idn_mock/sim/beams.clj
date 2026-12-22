(ns idn-mock.sim.beams
  "A projector's samples in one shutter window to beam steps, the
   instances the renderer draws: each step is the beam for a short time,
   one direction from the projector, with the light it carried then.

   A segment runs from one sample to the next and has the colour of the one
   it ends at (Stream §6.2). Position is interpolated linearly in the
   samples' x, y (Stream §3.1: samples of a waveform at uniform times), then
   each step goes through the projector's zone and scan angles
   (optics/projector-fn). A segment is cut into steps small enough that the
   beam moves less than :step-px pixels on the camera's image from one to
   the next, or less than its own width there where that's wider, wherever
   it moves most (steps-needed): so a still beam is one step a sample, and a
   fast sweep many.

   A step's light is power x time: the sample's colour (0..1 a channel)
   times the projector's :power-w, times the step's share of the window, in
   joules. Summed over the steps, the light of a window doesn't depend on
   how it was cut.

   Steps come out as float[] of 8 a step, as the WGSL struct reads them:
     dir.x dir.y dir.z t   r g b 0
   t in seconds from the window's start."
  (:require [idn-mock.sim.optics :as optics]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const floats-per-step 8)

(defn- slab-near
  "Where the ray (origin o, direction d) enters the slab lo..hi on one axis."
  ^double [^double o ^double d ^double lo ^double hi]
  (if (< (Math/abs d) 1e-12)
    (if (and (<= lo o) (<= o hi)) Double/NEGATIVE_INFINITY 1.0)
    (let [a (/ (- lo o) d) b (/ (- hi o) d)] (Math/min a b))))

(defn- slab-far ^double [^double o ^double d ^double lo ^double hi]
  (if (< (Math/abs d) 1e-12)
    (if (and (<= lo o) (<= o hi)) Double/POSITIVE_INFINITY 0.0)
    (let [a (/ (- lo o) d) b (/ (- hi o) d)] (Math/max a b))))

(defn- box-exit*
  "box-exit of o[0..2] along d[0..2], box as [x0 y0 z0 x1 y1 z1]."
  ^double [^doubles o ^doubles d ^doubles box]
  (let [ox (aget o 0) oy (aget o 1) oz (aget o 2)
        dx (aget d 0) dy (aget d 1) dz (aget d 2)
        near (Math/max (Math/max (Math/max 0.0 (slab-near ox dx (aget box 0) (aget box 3)))
                                 (slab-near oy dy (aget box 1) (aget box 4)))
                       (slab-near oz dz (aget box 2) (aget box 5)))
        far (Math/min (Math/min (slab-far ox dx (aget box 0) (aget box 3))
                                (slab-far oy dy (aget box 1) (aget box 4)))
                      (slab-far oz dz (aget box 2) (aget box 5)))]
    (if (> far near) far 0.0)))

(defn- box-array ^doubles [{[x0 y0 z0] :min [x1 y1 z1] :max}]
  (double-array [x0 y0 z0 x1 y1 z1]))

(defn box-exit
  "How far from origin, along unit vector dir, the ray leaves box ({:min
   :max}), or 0 when it misses it."
  ^double [[ox oy oz] [dx dy dz] box]
  (box-exit* (double-array [ox oy oz]) (double-array [dx dy dz]) (box-array box)))

(def ^:private ^:const near-m
  ;; Closer than this to the camera a point says nothing useful about the
  ;; beam's motion: the near plane is 0.05 m
  0.5)

(defn- project!
  "Where the point at, r along d from o, lands on the image: [px py depth]
   into out, false when it's behind the camera. cam: the camera's view and
   projection matrices and its image's width and height, in one
   double[34]."
  [^doubles cam ^doubles o ^doubles d r ^doubles out]
  (let [r (double r)
        x (+ (aget o 0) (* r (aget d 0))) y (+ (aget o 1) (* r (aget d 1))) z (+ (aget o 2) (* r (aget d 2)))
        vx (+ (* (aget cam 0) x) (* (aget cam 4) y) (* (aget cam 8) z) (aget cam 12))
        vy (+ (* (aget cam 1) x) (* (aget cam 5) y) (* (aget cam 9) z) (aget cam 13))
        vz (+ (* (aget cam 2) x) (* (aget cam 6) y) (* (aget cam 10) z) (aget cam 14))
        cx (+ (* (aget cam 16) vx) (* (aget cam 20) vy) (* (aget cam 24) vz) (aget cam 28))
        cy (+ (* (aget cam 17) vx) (* (aget cam 21) vy) (* (aget cam 25) vz) (aget cam 29))
        cw (+ (* (aget cam 19) vx) (* (aget cam 23) vy) (* (aget cam 27) vz) (aget cam 31))]
    (when (pos? cw)
      (aset out 0 (* (+ 1.0 (/ cx cw)) 0.5 (aget cam 32)))
      (aset out 1 (* (- 1.0 (/ cy cw)) 0.5 (aget cam 33)))
      (aset out 2 (- vz))
      true)))

(defn- steps-needed
  "How many steps the beam needs between directions a and b (a[0..2],
   b[0..2]): at each point looked at along it, how far it moves on the
   image over how far apart steps may be there, step-px or the beam's own
   sigma on the image where that's wider (steps closer than the beam is
   wide overlap anyway). The points: a quarter, a half, three quarters and
   all of the way to where it leaves the haze, and where it passes closest
   to the camera (r-near), leaving out those behind or within near-m of the
   camera. beam: [diameter divergence] (m, rad); pa: radians a pixel; pa*
   and pb* scratch.

   The closest point matters, and so does the width: a beam passing near
   the camera moves most on the image there, and steps sized by its far
   end show as separate rays (09-performance.md, item 6)."
  [^doubles cam ^doubles o ^doubles a ^doubles b reach r-near ^doubles beam ^doubles pa ^doubles pb]
  (let [step-px (aget beam 2) rad-px (aget beam 3)
        need (fn [^double r ^double most]
               (if (and (project! cam o a r pa) (project! cam o b r pb)
                        (> (aget pa 2) near-m) (> (aget pb 2) near-m))
                 (let [moved (Math/hypot (- (aget pa 0) (aget pb 0)) (- (aget pa 1) (aget pb 1)))
                       ;; The shader cuts a quad at 32 px: past 12 px sigmas a
                       ;; beam is drawn narrower than it is, so space for that
                       sigma (Math/min 12.0 (/ (* 0.5 (+ (aget beam 0) (* (aget beam 1) r))) (* (aget pa 2) rad-px)))]
                   (Math/max most (/ moved (Math/max step-px sigma))))
                 most))
        r-near (double r-near)
        most (loop [i 1 most 0.0]
               (if (> i 4)
                 most
                 (recur (inc i) (double (need (* (double reach) 0.25 i) most)))))]
    (if (and (< 0.0 r-near) (< r-near (double reach))) (double (need r-near most)) (double most))))

(defn steps
  "The beam steps of projector p in the window [t0, t1) (ns), from samples
   as idn-mock.sim.track/window gives them. opts:
   - :camera, :box - the scene's camera and haze box
   - :step-px - the most a step may move on the image (default 0.75)
   - :max-steps - a segment's most (default 4096)
   Returns {:origin :steps float[] :count n :light [r g b] (joules)
            :clipped n (steps clipped to the scan's edge)}.

   Primitive all the way: it runs for every sample of every projector each
   frame."
  [{:keys [position power-w] :as p} {:keys [n ^longs t ^doubles x ^doubles y ^doubles r ^doubles g ^doubles b]}
   t0 t1 {:keys [camera box step-px max-steps] :or {step-px 0.75 max-steps 4096}}]
  (let [t0 (long t0) t1 (long t1) n (long n)
        ^idn_mock.sim.optics.Beam beam (optics/beam-fn p)
        [w h] (:resolution camera)
        cam (double-array (concat (optics/view camera) (optics/projection camera) [w h]))
        [cx cy cz] (:position camera)
        ;; The beam's width, the step size and a pixel's angle, for steps-needed
        beam-w (double-array [(/ (double (get-in p [:beam :diameter-mm] 4)) 1000.0)
                              (/ (double (get-in p [:beam :divergence-mrad] 1)) 1000.0)
                              (double step-px)
                              (/ (* 2.0 (Math/tan (/ (Math/toRadians (double (:fov-deg camera))) 2.0))) (double h))])
        ;; From the projector to the camera, for each segment's closest approach
        to-cam (double-array [(- (double cx) (double (nth position 0)))
                              (- (double cy) (double (nth position 1)))
                              (- (double cz) (double (nth position 2)))])
        o (double-array position)
        bx (box-array box)
        pr (double (:r power-w)) pg (double (:g power-w)) pb (double (:b power-w))
        max-steps (long max-steps)
        da (double-array 3) db (double-array 3) dm (double-array 3) de (double-array 3)
        sa (double-array 3) sb (double-array 3)
        out (object-array [(float-array (* 64 floats-per-step))])
        light (double-array 3)]
    (loop [i 1 c 0 clipped 0]
      (if (< i n)
        (let [ta (aget t (dec i)) tb (aget t i)
              ca (max ta t0) cb (min tb t1)
              cr (aget r i) cg (aget g i) cb* (aget b i)]
          (if (and (< ca cb) (< ta tb) (or (>= cr 1e-6) (>= cg 1e-6) (>= cb* 1e-6)))
            (let [span (double (- tb ta))
                  ua (/ (double (- ca ta)) span)
                  ub (/ (double (- cb ta)) span)
                  xa (aget x (dec i)) ya (aget y (dec i))
                  dx (- (aget x i) xa) dy (- (aget y i) ya)
                  _ (.aim beam (+ xa (* ua dx)) (+ ya (* ua dy)) da)
                  _ (.aim beam (+ xa (* ub dx)) (+ ya (* ub dy)) db)
                  um (* 0.5 (+ ua ub))
                  _ (.aim beam (+ xa (* um dx)) (+ ya (* um dy)) dm)
                  reach (box-exit* o dm bx)
                  r-near (+ (* (aget to-cam 0) (aget dm 0)) (* (aget to-cam 1) (aget dm 1)) (* (aget to-cam 2) (aget dm 2)))
                  needed (if (pos? reach) (double (steps-needed cam o da db reach r-near beam-w sa sb)) 0.0)
                  k (long (min max-steps (max 1 (long (Math/ceil needed)))))
                  seg-s (/ (double (- cb ca)) 1e9)
                  dt (/ seg-s (double k))
                  er (* cr pr dt) eg (* cg pg dt) eb (* cb* pb dt)
                  start-s (/ (double (- ca t0)) 1e9)
                  ^floats a (let [^floats a (aget out 0)
                                  need (* (+ c k) floats-per-step)]
                              (if (<= need (alength a))
                                a
                                (let [a (java.util.Arrays/copyOf a (int (max need (* 2 (alength a)))))]
                                  (aset out 0 a)
                                  a)))
                  [c clipped] (loop [j 0 c c clipped clipped]
                                (if (< j k)
                                  (let [u (+ ua (* (/ (+ 0.5 (double j)) (double k)) (- ub ua)))
                                        shown (.aim beam (+ xa (* u dx)) (+ ya (* u dy)) de)]
                                    (if (zero? shown)
                                      (recur (inc j) c clipped)
                                      (let [ts (+ start-s (* (+ 0.5 (double j)) dt))
                                            o (* c floats-per-step)]
                                        (aset light 0 (+ (aget light 0) er))
                                        (aset light 1 (+ (aget light 1) eg))
                                        (aset light 2 (+ (aget light 2) eb))
                                        (aset a o (float (aget de 0)))
                                        (aset a (+ o 1) (float (aget de 1)))
                                        (aset a (+ o 2) (float (aget de 2)))
                                        (aset a (+ o 3) (float ts))
                                        (aset a (+ o 4) (float er))
                                        (aset a (+ o 5) (float eg))
                                        (aset a (+ o 6) (float eb))
                                        (aset a (+ o 7) (float 0.0))
                                        (recur (inc j) (inc c) (if (== 2 shown) (inc clipped) clipped)))))
                                  [c clipped]))]
              (recur (inc i) (long c) (long clipped)))
            (recur (inc i) c clipped)))
        {:origin position
         :steps (java.util.Arrays/copyOf ^floats (aget out 0) (int (* c floats-per-step)))
         :count c :light (vec light) :clipped clipped}))))
