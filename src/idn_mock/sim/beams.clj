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
   the next, where it moves most: so a still beam is one step a sample, and
   a fast sweep many.

   A step's light is power x time: the sample's colour (0..1 a channel)
   times the projector's :power-w, times the step's share of the window, in
   joules. Summed over the steps, the light of a window doesn't depend on
   how it was cut.

   Steps come out as float[] of 8 a step, as the WGSL struct reads them:
     dir.x dir.y dir.z t   r g b 0
   t in seconds from the window's start."
  (:require [idn-mock.sim.optics :as optics]))

(set! *warn-on-reflection* true)

(def ^:const floats-per-step 8)

(defn box-exit
  "How far from origin, along unit vector dir, the ray leaves box ({:min
   :max}), or 0 when it misses it."
  ^double [[ox oy oz] [dx dy dz] {[x0 y0 z0] :min [x1 y1 z1] :max}]
  (let [slab (fn [^double o ^double d ^double lo ^double hi]
               (if (< (Math/abs d) 1e-12)
                 (if (<= lo o hi) [Double/NEGATIVE_INFINITY Double/POSITIVE_INFINITY] [1.0 0.0])
                 (let [a (/ (- lo o) d) b (/ (- hi o) d)]
                   [(Math/min a b) (Math/max a b)])))
        [ax bx] (slab (double ox) (double dx) (double x0) (double x1))
        [ay by] (slab (double oy) (double dy) (double y0) (double y1))
        [az bz] (slab (double oz) (double dz) (double z0) (double z1))
        near (max 0.0 (double ax) (double ay) (double az))
        far (min (double bx) (double by) (double bz))]
    (if (> far near) far 0.0)))

(def ^:private ^:const near-m
  ;; Closer than this to the camera a beam is wide on the image and passes
  ;; quickly: its motion there doesn't set the step size
  2.0)

(defn- screen-move
  "How far, in pixels, the beam moves on the image between directions a and
   b, where it moves most of the points looked at along it (a quarter, a
   half, three quarters and all of the way to where it leaves the haze),
   leaving out those behind or within near-m of the camera; nil when none
   is in front."
  [project origin a b reach]
  (let [at (fn [[dx dy dz] ^double r]
             (let [[ox oy oz] origin]
               [(+ (double ox) (* r (double dx))) (+ (double oy) (* r (double dy))) (+ (double oz) (* r (double dz)))]))
        moves (for [f [0.25 0.5 0.75 1.0]
                    :let [r (* (double reach) (double f))
                          pa (project (at a r))
                          pb (project (at b r))]
                    :when (and pa pb (> (double (nth pa 2)) near-m) (> (double (nth pb 2)) near-m))]
                (Math/hypot (- (double (first pa)) (double (first pb)))
                            (- (double (second pa)) (double (second pb)))))]
    (when (seq moves) (reduce max moves))))

(defn steps
  "The beam steps of projector p in the window [t0, t1) (ns), from samples
   as idn-mock.sim.track/window gives them. opts:
   - :camera, :box - the scene's camera and haze box
   - :project - optics/projector of the camera, to make it once a frame
   - :step-px - the most a step may move on the image (default 0.75)
   - :max-steps - a segment's most (default 4096)
   Returns {:origin :steps float[] :count n :light [r g b] (joules)
            :clipped n (steps clipped to the scan's edge)}."
  [{:keys [position power-w] :as p} {:keys [n ^longs t ^doubles x ^doubles y ^doubles r ^doubles g ^doubles b]}
   t0 t1 {:keys [camera box step-px max-steps] :or {step-px 0.75 max-steps 4096} :as opts}]
  (let [t0 (long t0) t1 (long t1) n (long n)
        beam (optics/projector-fn p)
        project (or (:project opts) (optics/projector camera))
        pr (double (:r power-w)) pg (double (:g power-w)) pb (double (:b power-w))
        out (java.util.ArrayList.)
        light (double-array 3)
        clipped (volatile! 0)
        step-px (double step-px)
        max-steps (long max-steps)]
    (loop [i 1]
      (when (< i n)
        (let [ta (aget t (dec i)) tb (aget t i)
              ca (max ta t0) cb (min tb t1)
              cr (aget r i) cg (aget g i) cb* (aget b i)]
          (when (and (< ca cb) (< ta tb) (or (>= cr 1e-6) (>= cg 1e-6) (>= cb* 1e-6)))
            (let [span (double (- tb ta))
                  ua (/ (double (- ca ta)) span)
                  ub (/ (double (- cb ta)) span)
                  xa (aget x (dec i)) ya (aget y (dec i))
                  dx (- (aget x i) xa) dy (- (aget y i) ya)
                  dir-at (fn [^double u] (beam (+ xa (* u dx)) (+ ya (* u dy))))
                  da (dir-at ua) db (dir-at ub)
                  mid (dir-at (* 0.5 (+ ua ub)))
                  reach (box-exit position (subvec mid 0 3) box)
                  moved (or (when (pos? reach) (screen-move project position (subvec da 0 3) (subvec db 0 3) reach)) 0.0)
                  k (long (min max-steps (max 1 (long (Math/ceil (/ moved step-px))))))
                  seg-s (/ (double (- cb ca)) 1e9)
                  dt (/ seg-s (double k))]
              (dotimes [j k]
                (let [u (+ ua (* (/ (+ 0.5 (double j)) (double k)) (- ub ua)))
                      [ex ey ez shown?] (dir-at u)]
                  (when shown?
                    (when (= :clipped shown?) (vswap! clipped inc))
                    (let [er (* cr pr dt) eg (* cg pg dt) eb (* cb* pb dt)
                          ts (+ (/ (double (- ca t0)) 1e9) (* (+ 0.5 (double j)) dt))]
                      (aset light 0 (+ (aget light 0) er))
                      (aset light 1 (+ (aget light 1) eg))
                      (aset light 2 (+ (aget light 2) eb))
                      (.add out (float-array [ex ey ez ts er eg eb 0.0])))))))))
        (recur (inc i))))
    (let [c (.size out)
          a (float-array (* floats-per-step c))]
      (dotimes [i c]
        (System/arraycopy (.get out i) 0 a (* floats-per-step i) floats-per-step))
      {:origin position :steps a :count c :light (vec light) :clipped @clipped})))
