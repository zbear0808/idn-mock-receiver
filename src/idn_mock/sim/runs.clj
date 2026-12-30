(ns idn-mock.sim.runs
  "A projector's beam steps (beams/steps) merged into runs, the instances
   the renderer draws (beams.wgsl's Step, 12 floats each):
     dir.x dir.y dir.z t   r g b projector   dir1.x dir1.y dir1.z duration
   Runs of steps become one each, so the GPU shades each pixel once rather
   than once for every quad over it:
   - a beam that holds still: the steps after the first that go the same
     way, in the same rows' shutter windows, add their light to it (a still
     beam is a step a sample, a hundred quads on one line);
   - a beam that turns steadily: steps of the same light, evenly spaced,
     along a line, become a sweep from half a step before the first to half
     a step after the last.

   Per projector, sharing nothing: the renderer merges them across the
   cores, where one thread had spent as long on it as the GPU on its beams
   for 200 projectors on a 4-core laptop; film/frame-at can instead, on
   the core that made each one's steps (:runs?), and the renderer only
   copies them out (09-performance.md, Pass lists)."
  (:require [idn-mock.sim.beams :as beams]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const floats-per-run
  ;; beams.wgsl's Step: dir t, light projector, dir1 duration
  12)

(defn- rows-opened ^long [^double t ^double rolling ^long height]
  (Math/max 0 (Math/min height (inc (long (Math/floor (- (/ (* t height) rolling) 0.5)))))))

(defn row-cell
  "Which rows' shutter windows a step at t (s from the window's start) falls
   in, as a number: steps with the same one are drawn in the same rows
   (beams.wgsl: row y is open over [(y + 0.5) / height * rolling, that +
   shutter)). With no rolling shutter every row is open over the whole
   window."
  ^long [^double t ^double rolling ^double shutter ^long height]
  (if (<= rolling 0.0)
    0
    ;; Rows opened by t, less those closed by then
    (+ (* (rows-opened t rolling height) (inc height)) (rows-opened (- t shutter) rolling height))))

(def ^:private max-sweep
  ;; Steps in one sweep at most: beams/steps cuts them 0.75 px apart, so a
  ;; sweep turns through a dozen pixels, and the linear sweep the shader
  ;; integrates stays within a fraction of a pixel of the beam's path
  16)

(defn- sweepable?
  "Can step k (of the 8-float steps in a) extend the sweep of n steps from
   step i? The same light each, evenly spaced in time, and every direction
   within a fifth of a step's turn of the line from step i's to step k's,
   so that the beam turned steadily."
  [^floats a ^long i ^long n ^long k]
  (let [per (long beams/floats-per-step)
        si (* i per) sk (* k per) sl (* (+ i (dec n)) per)
        same (fn [^long o] (let [x (aget a (+ si o)) y (aget a (+ sk o))]
                             (<= (Math/abs (- x y)) (* 1e-5 (Math/max (Math/abs x) (Math/abs y))))))
        dt (if (> n 1) (- (aget a (+ si per 3)) (aget a (+ si 3))) (- (aget a (+ sk 3)) (aget a (+ si 3))))
        gap (- (aget a (+ sk 3)) (aget a (+ sl 3)))
        m (double (- k i))
        vx (/ (- (aget a sk) (aget a si)) m)
        vy (/ (- (aget a (+ sk 1)) (aget a (+ si 1))) m)
        vz (/ (- (aget a (+ sk 2)) (aget a (+ si 2))) m)
        turn (Math/sqrt (+ (* vx vx) (* vy vy) (* vz vz)))
        tol (* 0.2 turn)]
    (and (< n (long max-sweep))
         (same 4) (same 5) (same 6)
         (pos? dt) (<= (Math/abs (- gap dt)) (* 1e-3 dt))
         (pos? turn)
         (loop [j 1]
           (or (> j n)
               (let [sj (* (+ i j) per)
                     ex (- (aget a sj) (+ (aget a si) (* j vx)))
                     ey (- (aget a (+ sj 1)) (+ (aget a (+ si 1)) (* j vy)))
                     ez (- (aget a (+ sj 2)) (+ (aget a (+ si 2)) (* j vz)))]
                 (and (<= (Math/sqrt (+ (* ex ex) (* ey ey) (* ez ez))) tol)
                      (recur (inc j)))))))))

(def ^:private still-bit
  ;; A run's start, in run-starts, with this set when it's a still beam (or
  ;; a step on its own)
  (bit-shift-left 1 30))

(defn- run-starts
  "Where each run of the c steps in a starts, still-bit set for a still
   beam's: an int[] and how many. Which steps join a run doesn't depend on
   the light the run has gathered, so the runs are found first and then
   written straight to where they go."
  [^floats a c merge? [rolling shutter height]]
  (let [c (long c) rolling (double rolling) shutter (double shutter) height (long height)
        per (long beams/floats-per-step)
        out (int-array (max 1 c))
        still (long still-bit)]
    (if (zero? c)
      [out 0]
      (loop [k 1 i 0 n 1 still? true at 0]
        (if (>= k c)
          (do (aset out at (int (if still? (bit-or i still) i))) [out (inc at)])
          (let [sk (* k per) si (* i per)
                same-way? (and (== (aget a sk) (aget a si))
                               (== (aget a (+ sk 1)) (aget a (+ si 1)))
                               (== (aget a (+ sk 2)) (aget a (+ si 2))))]
            (cond
              (and merge? still? same-way? (== (row-cell (aget a (+ sk 3)) rolling shutter height)
                                                         (row-cell (aget a (+ si 3)) rolling shutter height)))
              (recur (inc k) i (inc n) true at)

              (and merge? (or (== n 1) (not still?)) (not same-way?) (sweepable? a i (long n) k))
              (recur (inc k) i (inc n) false at)

              :else
              (do (aset out at (int (if still? (bit-or i still) i)))
                  (recur (inc k) k 1 true (inc at))))))))))

(defn- emit!
  "The m runs of the c steps in a (starts from run-starts) into out, one
   after another. The light adds up in doubles, step by step."
  [^floats a c ^ints starts m ^floats out]
  (let [c (long c) m (long m)
        per (long beams/floats-per-step)
        sw (long floats-per-run)
        mask (dec (long still-bit))]
    (dotimes [r m]
      (let [o (* r sw)
            s (aget starts r)
            still? (not (zero? (bit-and s (long still-bit))))
            i (bit-and s mask)
            e (if (< (inc r) m) (bit-and (aget starts (inc r)) mask) c)
            n (- e i)
            si (* i per) sl (* (+ i (dec n)) per)]
        (if still?
          (do (dotimes [ch 3]
                (aset out (+ o ch) (aget a (+ si ch)))
                (aset out (+ o 8 ch) (aget a (+ si ch))))
              (aset out (+ o 3) (aget a (+ si 3)))
              (aset out (+ o 11) (float 0.0)))
          (let [half (/ 0.5 (double (dec n)))
                dt (- (aget a (+ si per 3)) (aget a (+ si 3)))]
            (dotimes [ch 3]
              (let [v (- (aget a (+ sl ch)) (aget a (+ si ch)))]
                (aset out (+ o ch) (float (- (aget a (+ si ch)) (* half v))))
                (aset out (+ o 8 ch) (float (+ (aget a (+ sl ch)) (* half v))))))
            (aset out (+ o 3) (float (- (aget a (+ si 3)) (* 0.5 dt))))
            (aset out (+ o 11) (float (* n dt)))))
        (dotimes [ch 3]
          (let [light (loop [k (inc i) sum (double (aget a (+ si 4 ch)))]
                        (if (< k e) (recur (inc k) (+ sum (aget a (+ (* k per) 4 ch)))) sum))]
            (aset out (+ o 4 ch) (float light))))))
    out))

(defn key-of
  "What a projector's runs depend on besides its steps: they're good for a
   frame with the same."
  [rolling-s shutter-s height]
  [(double (or rolling-s 0.0)) (double shutter-s) (long height)])

(defn- run-counts
  "How many of the c steps each of the m runs (starts from run-starts) has."
  ^ints [c ^ints starts m]
  (let [m (long m) mask (dec (long still-bit))
        out (int-array (max 1 m))]
    (dotimes [r m]
      (let [e (if (< (inc r) m) (bit-and (aget starts (inc r)) mask) (long c))]
        (aset out r (int (- e (bit-and (aget starts r) mask))))))
    out))

(defn runs
  "Projector steps' (beams/steps: :steps float[], :count) runs, for a frame
   whose rows open over rolling-s, each for shutter-s, height rows:
   {:runs float[] :run-count n :counts int[] (the steps in each)
   :runs-key (key-of ...)}, the projector number in each 0 (the renderer
   writes it). merge? false: each step its own."
  ([projector-steps rolling-s shutter-s height] (runs projector-steps rolling-s shutter-s height true))
  ([{:keys [steps count]} rolling-s shutter-s height merge?]
   (let [k (key-of rolling-s shutter-s height)
         c (long (or count 0))
         [starts m] (run-starts steps c merge? k)
         m (long m)
         out (emit! steps c starts m (float-array (* m (long floats-per-run))))]
     {:runs out :run-count m :counts (run-counts c starts m) :runs-key (conj k (boolean merge?))})))
