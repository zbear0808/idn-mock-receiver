(ns idn-mock.sim.light
  "The physics the renderer leans on that can be checked without a GPU:
   laser wavelengths as colours, the haze's phase function, and a galvo's
   response. Pure.")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; Colour

(defn- lobe ^double [^double l ^double mu ^double s1 ^double s2]
  (let [s (if (< l mu) s1 s2)
        d (/ (- l mu) s)]
    (Math/exp (* -0.5 d d))))

(defn cie-xyz
  "The CIE 1931 2-degree colour matching functions at wavelength l (nm), by
   the multi-lobe fit of Wyman, Sloan and Shirley, \"Simple Analytic
   Approximations to the CIE XYZ Color Matching Functions\" (JCGT 2013)."
  [l]
  (let [l (double l)]
    [(+ (* 1.056 (lobe l 599.8 37.9 31.0)) (* 0.362 (lobe l 442.0 16.0 26.7)) (* -0.065 (lobe l 501.1 20.4 26.2)))
     (+ (* 0.821 (lobe l 568.8 46.9 40.5)) (* 0.286 (lobe l 530.9 16.3 31.1)))
     (+ (* 1.217 (lobe l 437.0 11.8 36.0)) (* 0.681 (lobe l 459.0 26.0 13.8)))]))

(def ^:private xyz->srgb
  ;; IEC 61966-2-1, D65
  [[3.2406 -1.5372 -0.4986]
   [-0.9689 1.8758 0.0415]
   [0.0557 -0.2040 1.0570]])

(defn linear-srgb
  "Linear sRGB of a watt of light at wavelength l, its luminance Y the
   eye's relative sensitivity there (1 at 555 nm). Monochromatic light is
   outside sRGB: some components are negative."
  [l]
  (let [xyz (cie-xyz l)]
    (mapv (fn [row] (reduce + (map * row xyz))) xyz->srgb)))

(defn colour-matrix
  "The 3x3 matrix (columns the projector's red, green and blue lines) that
   takes a step's light per line (joules) to linear sRGB, for the lines'
   wavelengths {:r :g :b}: column-major, 9 doubles."
  [{:keys [r g b]}]
  (vec (mapcat linear-srgb [r g b])))

;; The haze's phase function

(defn henyey-greenstein
  "The share of scattered light going per steradian at angle theta (cos-t
   its cosine) from the beam's direction, for anisotropy g: forward when g
   > 0. Normalised over the sphere."
  ^double [^double cos-t ^double g]
  (let [g2 (* g g)]
    (/ (- 1.0 g2) (* 4.0 Math/PI (Math/pow (Math/max 1e-12 (- (+ 1.0 g2) (* 2.0 g cos-t))) 1.5)))))

(def ^:const back-lobe-g
  ;; Droplets scatter more straight back than to the side. With the default
  ;; back-scatter of 0.1 this gives 0.067 per steradian at 180 degrees, as
  ;; Mie theory does for droplets about 2 um across (0.07; index 1.44, 532
  ;; nm); real haze fluid varies. beams.wgsl's phase has the same number
  -0.55)

(defn phase
  "The haze's phase function: a forward lobe of g, and back-scatter of it
   (0..1) in a lobe of back-lobe-g."
  ^double [^double cos-t ^double g ^double back-scatter]
  (+ (* (- 1.0 back-scatter) (henyey-greenstein cos-t g))
     (* back-scatter (henyey-greenstein cos-t back-lobe-g))))

;; The galvos

(defn galvo
  "A galvo's response: a function of [t x y] samples (t in ns, in order) to
   where the mirrors are at each, through a critically damped second order
   filter per axis with time constant tau-ns (0: they're where they're
   told). State carries from call to call, as the mirrors do: it's a
   stateful function, one per projector."
  [tau-ns]
  (let [tau (double tau-ns)
        state (double-array 7)          ; x, vx, y, vy, the last sample's t, x, y
        started? (volatile! false)]
    (fn [^longs t ^doubles x ^doubles y ^long n]
      (if (<= tau 0.0)
        [x y]
        (let [ox (double-array n) oy (double-array n)
              w (/ 1.0 tau)
              ;; Semi-implicit Euler, stable and close enough at a twentieth
              ;; of the time constant
              h-max (/ tau 20.0)]
          (dotimes [i n]
            (let [ti (double (aget t i)) ux (aget x i) uy (aget y i)]
              (if-not @started?
                (do (vreset! started? true)
                    (aset state 0 ux) (aset state 1 0.0) (aset state 2 uy) (aset state 3 0.0))
                ;; The mirrors chase the commanded position: the DAC holds a
                ;; sample until the next, so over the time up to sample i
                ;; they're told sample i - 1
                (let [dt (- ti (aget state 4))
                      cx (aget state 5) cy (aget state 6)
                      k (long (Math/max 1.0 (Math/ceil (/ dt h-max))))
                      h (/ dt k)]
                  (dotimes [_ k]
                    (let [ax (- (* w w (- cx (aget state 0))) (* 2.0 w (aget state 1)))
                          ay (- (* w w (- cy (aget state 2))) (* 2.0 w (aget state 3)))]
                      (aset state 1 (+ (aget state 1) (* h ax)))
                      (aset state 0 (+ (aget state 0) (* h (aget state 1))))
                      (aset state 3 (+ (aget state 3) (* h ay)))
                      (aset state 2 (+ (aget state 2) (* h (aget state 3))))))))
              (aset state 4 ti) (aset state 5 ux) (aset state 6 uy)
              (aset ox i (aget state 0))
              (aset oy i (aget state 2))))
          [ox oy])))))
