(ns idn-mock.sim.render-test
  "The renderer on this machine's GPU, at 320x180, judged on the float image
   of light it adds up, before tone mapping."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.scene :as scene]))

(def ^:private w 320)
(def ^:private h 180)

(def ^:dynamic *r* nil)

(def ^:dynamic *pieces*
  ;; The renderer's :along-pieces for render-job: nil, the haze per pixel
  nil)

(def ^:dynamic *support*
  ;; The renderer's :support-sigmas for render-job: nil, the Gaussian
  nil)

(def ^:private support
  ;; The compact kernel the tests below try
  2.0)

(use-fixtures :once (fn [f]
                      (let [r (render/renderer {:width w :height h})]
                        (try (binding [*r* r] (f))
                             (finally (render/close! r))))))

(def ^:private base
  ;; Even haze, no bloom or grain: the physics alone
  (scene/parse "{:haze {:density 0.001 :albedo 1.0 :anisotropy 0.0 :back-scatter 0.0 :falloff-m 0.001
                        :noise {:amount 0.0} :box {:min [-20 -10 -20] :max [20 20 20]}}
                 :camera {:position [0 3 10] :look-at [0 3 0] :fov-deg 60 :resolution [320 180] :exposure 1.0
                          :bloom 0.0 :grain 0.0}
                 :projectors [{:unit {:name \"L\"} :position [-30 3 0] :rotation {:pan 90}
                               :scan-deg [60 60] :beam {:diameter-mm 1 :divergence-mrad 0}}]}"))

(def ^:private shutter-ns 16666667)

(defn- samples
  "A segment of n samples over the shutter, from x0 to x1 at y, white."
  [x0 x1 y n]
  {:n n
   :t (long-array (for [i (range n)] (quot (* i shutter-ns) (dec n))))
   :x (double-array (for [i (range n)] (+ x0 (* (- x1 x0) (/ i (double (dec n)))))))
   :y (double-array (repeat n y))
   :r (double-array (repeat n 1.0)) :g (double-array (repeat n 1.0)) :b (double-array (repeat n 1.0))})

(defn- render-job
  "The frame of scene s with each projector drawing its samples: {:rgba
   :light}. extra goes into the job (:time-s :rolling-s :window-ns)."
  [s per-projector & [{:keys [window-ns] :or {window-ns shutter-ns} :as extra}]]
  (let [cam (:camera s)
        projectors (mapv (fn [p smp]
                           (assoc (beams/steps p smp 0 window-ns {:camera cam :box (get-in s [:haze :box])})
                                  :beam (:beam p) :wavelength-nm (:wavelength-nm p)))
                         (:projectors s) per-projector)]
    (render/frame! *r* (merge {:camera cam :haze (:haze s) :projectors projectors
                               :shutter-s (/ shutter-ns 1e9) :float? true :along-pieces *pieces*
                               :support-sigmas *support*}
                              (dissoc extra :window-ns)))))

(defn- render
  "The float image (RGBA a pixel) of scene s with each projector drawing its
   samples."
  ^floats [s per-projector & [extra]]
  (:light (render-job s per-projector extra)))

(defn- red ^double [^floats img x y] (aget img (* 4 (+ (long x) (* (long y) w)))))

(defn- total ^double [^floats img] (reduce + (for [i (range 0 (alength img) 4)] (aget img i))))

(defn- column ^double [img x] (reduce + (for [y (range h)] (red img x y))))

(deftest a-still-beam-lands-where-the-camera-says-test
  (let [img (render base [(samples 0 0 0 2)])
        [_ row] (optics/project (:camera base) [0 3 0])]
    (is (< 1e-3 (column img 160)) "it is drawn")
    (testing "on the row the camera matrix puts it, across the image"
      (doseq [x [20 160 300]]
        (let [peak (apply max-key #(red img x %) (range h))]
          (is (<= (Math/abs (- (double peak) (double row))) 1.0) (str "column " x)))))
    (testing "and nowhere else"
      (is (< (reduce + (for [x (range w) y (range h) :when (> (Math/abs (- y (double row))) 4)] (red img x y)))
             (* 1e-3 (total img)))))))

(deftest light-follows-power-test
  (let [one (total (render base [(samples 0 0 0 2)]))
        two (total (render (assoc-in base [:projectors 0 :power-w] {:r 2.0 :g 2.0 :b 2.0}) [(samples 0 0 0 2)]))]
    (is (< (Math/abs (- 2.0 (/ two one))) 1e-3) "twice the power, twice the light")))

(deftest a-fan-is-its-beams-test
  ;; A sweep over the shutter carries the light of still beams spread evenly
  ;; over the same angles, each for its share of the time
  (let [sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}
        swept (total (render base [sweep]))
        n 16
        still (/ (reduce + (for [i (range n)]
                             (total (render base [(samples 0 0 (- (* 0.25 (/ (+ 0.5 i) n)) 0.125) 2)]))))
                 n)]
    (is (< (Math/abs (- 1.0 (/ swept still))) 0.03)
        (str "the sweep " swept ", the still beams " still))))

(deftest light-stops-at-the-haze-test
  (let [s (assoc-in base [:haze :box :max 0] 0.0)
        img (render s [(samples 0 0 0 2)])
        [edge] (optics/project (:camera s) [0 3 0])]
    (is (pos? (column img (- (long edge) 20))))
    (is (< (column img (+ (long edge) 20)) (* 1e-4 (column img (- (long edge) 20))))
        "past the box's edge there's nothing")))

(deftest farther-is-dimmer-test
  ;; The same beam crossing the view at 10 m and at 20 m, square to it:
  ;; a column's light goes as 1/distance
  (let [near (column (render base [(samples 0 0 0 2)]) 160)
        far-scene (-> base
                      (assoc-in [:camera :position] [0 3 20]))
        far (column (render far-scene [(samples 0 0 0 2)]) 160)]
    (is (< (Math/abs (- 2.0 (/ near far))) 0.05) (str "near " near ", far " far))))

(deftest clear-air-takes-no-light-test
  ;; Outside the haze box nothing is lost: moving the camera or the
  ;; projector back through clear air leaves only the 1/distance, however
  ;; the beams are drawn (steps, sweeps, pieces, strips, gathered)
  (let [thick (-> base (assoc-in [:haze :density] 0.05) (assoc-in [:haze :albedo] 0.5)
                  (assoc-in [:haze :box] {:min [-20 -10 -5] :max [20 20 5]}))
        back (assoc-in thick [:camera :position] [0 3 20])
        far-off (assoc-in thick [:projectors 0 :position] [-60 3 0])
        n 9
        sweep {:n n :t (long-array (for [i (range n)] (quot (* i shutter-ns) (dec n))))
               :x (double-array n) :y (double-array (for [i (range n)] (- (* 0.12 (/ i (double (dec n)))) 0.06)))
               :r (double-array (repeat n 1.0)) :g (double-array (repeat n 1.0)) :b (double-array (repeat n 1.0))}]
    (doseq [[how opts pieces] [["per pixel" {:lowres-sweep-px 0} nil] ["in pieces" {:lowres-sweep-px 0} 16]
                               ["in strips" {:strips? true} nil] ["gathered" {:method :gather} nil]]]
      (let [r (render/renderer (merge {:width w :height h} opts))]
        (try
          (binding [*r* r *pieces* pieces]
            (doseq [[what smp] [["a still beam" (samples 0 0 0 2)] ["a sweep" sweep]]]
              (testing (str what ", " how)
                (let [light (fn [s] (/ (reduce + (map #(column (render s [smp]) %) (range 156 165))) 9.0))
                      here (light thick)]
                  (is (pos? here))
                  (is (< (Math/abs (- 2.0 (/ here (light back)))) 0.08) "the camera twice as far, 10 m more of it clear")
                  (is (< (Math/abs (- 1.0 (/ here (light far-off)))) 0.05) "the projector 30 m farther off")))))
          (finally (render/close! r)))))))

;; Step 7: the realism

(defn- same? [^floats a ^floats b] (java.util.Arrays/equals a b))

(deftest drifting-haze-test
  (let [lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 1.0 :drift-m-s [0.5 0 0] :seed 1})
        beam [(samples 0 0 0 2)]]
    (testing "even haze looks the same from one moment to the next"
      (is (same? (render base beam {:time-s 0.0}) (render base beam {:time-s 1.0}))))
    (testing "lumpy haze drifts: the beam changes along its length"
      (is (not (same? (render lumpy beam {:time-s 0.0}) (render lumpy beam {:time-s 1.0})))))
    (testing "the same seed is the same haze, another seed another"
      (is (same? (render lumpy beam {:time-s 0.5}) (render lumpy beam {:time-s 0.5})))
      (is (not (same? (render lumpy beam {:time-s 0.5})
                      (render (assoc-in lumpy [:haze :noise :seed] 2) beam {:time-s 0.5})))))
    (testing "its light varies along the beam"
      (let [img (render lumpy beam {:time-s 0.0})
            cols (map #(column img %) (range 20 300 10))]
        (is (< 1.5 (/ (apply max cols) (apply min cols))))))))

(deftest forward-scattering-test
  ;; The beam comes at the camera at an angle, or goes away from it at the
  ;; same angle: with g > 0, towards is brighter
  (let [forward (assoc-in base [:haze :anisotropy] 0.75)
        towards (-> forward (assoc-in [:projectors 0 :position] [-15 3 -8]) (assoc-in [:projectors 0 :rotation] {:pan 50}))
        away (-> forward (assoc-in [:projectors 0 :position] [-15 3 8]) (assoc-in [:projectors 0 :rotation] {:pan 130}))]
    (is (< 3 (/ (total (render towards [(samples 0 0 0 2)])) (total (render away [(samples 0 0 0 2)])))))))

(deftest laser-colours-test
  (let [green (-> base (assoc-in [:projectors 0 :power-w] {:r 0.0 :g 1.0 :b 0.0}))
        {:keys [rgba light]} (render-job green [(samples 0 0 0 2)] {})
        ^floats light light
        ^bytes rgba rgba]
    (testing "a 532 nm line is outside sRGB: the light has a negative channel"
      (is (some neg? (for [i (range 0 (alength light) 4)] (aget light i)))))
    (testing "and the frame is green, with nothing broken"
      (let [px (for [i (range 0 (alength rgba) 4)] (mapv #(bit-and (aget rgba (+ i %)) 0xFF) [0 1 2]))
            lit (filter #(< 40 (second %)) px)]
        (is (seq lit))
        (is (every? (fn [[r g b]] (and (> g r) (> g b))) lit))))
    (testing "and dimmer per watt in blue than in green, as the eye has it"
      (let [blue (-> base (assoc-in [:projectors 0 :power-w] {:r 0.0 :g 0.0 :b 1.0}))
            lum (fn [^floats img] (reduce + (for [i (range 0 (alength img) 4)]
                                              (+ (* 0.2126 (aget img i)) (* 0.7152 (aget img (+ i 1))) (* 0.0722 (aget img (+ i 2)))))))]
        (is (< 5 (/ (lum light) (lum (render blue [(samples 0 0 0 2)])))))))))

(deftest bloom-test
  (let [glowing (assoc-in base [:camera :bloom] 0.5)
        plain (:rgba (render-job base [(samples 0 0 0 2)] {}))
        glow (:rgba (render-job glowing [(samples 0 0 0 2)] {}))
        ^bytes plain plain ^bytes glow glow
        row (fn [^bytes img y] (bit-and (aget img (* 4 (+ 160 (* y w)))) 0xFF))
        ;; The glow eight rows off is under an 8-bit step, so whether one
        ;; pixel shows it is up to the dither (it doesn't on a GTX 1060): the
        ;; whole row does, the dither being the same in both frames
        row-sum (fn [^bytes img y] (reduce + (for [x (range w)] (bit-and (aget img (* 4 (+ x (* y w)))) 0xFF))))
        [_ beam-row] (optics/project (:camera base) [0 3 0])
        off (+ (long beam-row) 8)]
    (is (= 0 (row plain off)) "without bloom, eight rows off the beam is dark")
    (is (< (row-sum plain off) (row-sum glow off)) "with it, the beam glows there")))

(deftest rolling-shutter-test
  ;; A beam straight up the middle, lit for the first half of the shutter.
  ;; With the shutter's sweep as long as it is open, the top rows' windows
  ;; open while it's lit, the bottom ones' after it went dark
  (let [s (-> base
              (assoc-in [:projectors 0 :position] [0 -5 0])
              (assoc-in [:projectors 0 :rotation] {:tilt 90}))
        half (quot shutter-ns 2)
        blink {:n 3 :t (long-array [0 half (* 2 shutter-ns)])
               :x (double-array [0 0 0]) :y (double-array [0 0 0])
               :r (double-array [0 1 0]) :g (double-array [0 1 0]) :b (double-array [0 1 0])}
        img (render s [blink] {:rolling-s (/ shutter-ns 1e9) :window-ns (* 2 shutter-ns)})
        rows (fn [ys] (reduce + (for [y ys x (range 150 170)] (red img x y))))]
    (is (pos? (rows (range 10 40))) "the top rows saw it")
    (is (zero? (rows (range 140 170))) "the bottom rows didn't")))

;; Drawing runs of steps as one

(defn- close-images?
  "The same light within rel of the total, column by column."
  [^floats a ^floats b rel]
  (let [ta (total a)]
    (and (< (Math/abs (- ta (total b))) (* rel ta))
         (every? #(< (Math/abs (- (column a %) (column b %))) (* rel ta 0.05)) (range 0 w 8)))))

(deftest a-still-beam-merged-is-its-steps-test
  ;; Forty samples in one place: one quad, not forty, the same light
  (let [beam [(samples 0 0 0 41)]
        merged (render base beam)
        apart (render base beam {:merge? false})]
    (is (close-images? merged apart 1e-4))))

(deftest a-sweep-is-its-steps-test
  ;; A beam turning steadily across a quarter of the scan: sweeps, or the
  ;; steps 0.75 px apart they're made of, give the same picture
  (let [lit (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 1.0 :drift-m-s [0 0 0] :seed 3})]
    (doseq [[what s] [["even haze" base] ["lumpy haze" lit]]
            smp [{:n 2 :t (long-array [0 shutter-ns])
                  :x (double-array [0 0]) :y (double-array [-0.125 0.125])
                  :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}
                 ;; Edge on: the beam turns in a plane through the camera
                 (samples -0.2 0.2 0 2)
                 (samples -0.1 0.1 -0.1 5)]]
      (testing what
        (let [merged (render s [smp])
              apart (render s [smp] {:merge? false})]
          (is (pos? (total apart)))
          (is (close-images? merged apart 0.01)))))))

(deftest a-frame-behind-test
  ;; frame-pipelined! returns frame k - 1 as it draws frame k: the same
  ;; frames as frame!, in order, the last on the flush
  (let [cam (:camera base)
        job (fn [y k] {:camera cam :haze (:haze base) :shutter-s (/ shutter-ns 1e9) :frame-number k
                       :projectors [(assoc (beams/steps (first (:projectors base)) (samples 0 0 y 2) 0 shutter-ns
                                                        {:camera cam :box (get-in base [:haze :box])})
                                           :beam (:beam (first (:projectors base))))]})
        jobs (map-indexed (fn [k y] (job y k)) [-0.1 0.0 0.1])
        plain (mapv #(vec (render/frame! *r* (dissoc % :float?))) jobs)
        drawn (mapv #(some-> (render/frame-pipelined! *r* %) vec) jobs)
        behind (conj drawn (some-> (render/frame-pipelined! *r* nil) vec))]
    (is (nil? (first behind)) "nothing the first time")
    (is (= plain (subvec behind 1)) "then each frame, one behind")
    (is (nil? (render/frame-pipelined! *r* nil)) "and nothing left after the flush")))

(deftest wide-sweeps-at-half-size-test
  ;; The fixture's renderer draws sweeps wider than 6 px at half size (the
  ;; default); one with :lowres-sweep-px 0 draws all of them at full size
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})
        lit (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 1.0 :drift-m-s [0 0 0] :seed 3})
        both (fn [s smp & [extra]]
               [(render s [smp] extra) (binding [*r* full] (render s [smp] extra))])]
    (try
      (testing "a wide sweep: the same light, within 2%"
        (doseq [[what s] [["even haze" base] ["lumpy haze" lit]]
                smp [{:n 2 :t (long-array [0 shutter-ns])
                      :x (double-array [0 0]) :y (double-array [-0.125 0.125])
                      :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}
                     (samples -0.1 0.1 -0.1 5)]]
          (testing what
            (let [[half whole] (both s smp)]
              (is (not (same? half whole)) "it was drawn at half size")
              (is (pos? (total whole)))
              (is (< (Math/abs (- 1.0 (/ (total half) (total whole)))) 0.02)
                  (str "half size " (total half) ", full " (total whole)))
              (is (close-images? half whole 0.02))))))
      (testing "with a rolling shutter too"
        (let [[half whole] (both base (samples -0.1 0.1 -0.1 5) {:rolling-s (/ shutter-ns 1e9)})]
          (is (< (Math/abs (- 1.0 (/ (total half) (total whole)))) 0.02))))
      (testing "a thin still beam is drawn at full size, as it was"
        (let [[half whole] (both base (samples 0 0 0 2))]
          (is (pos? (total whole)))
          (is (same? half whole))))
      (finally (render/close! full)))))

;; The haze per vertex

(defn- profile
  "The light in 8-column bins: along a beam across the image."
  [img]
  (mapv #(reduce + %) (partition 8 (map #(column img %) (range w)))))

(defn- haze-cases
  "[what scene samples extra]: beams and sweeps in lumpy haze, forward
   scattering, and past, before, behind and across the lens, where an
   approximation of the per-pixel shader is likeliest to be off."
  []
  (let [lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        forward (-> lumpy (assoc-in [:haze :anisotropy] 0.75) (assoc-in [:haze :back-scatter] 0.1))
        ;; From the box's far end, past the lens 0.6 m to its side
        past-the-lens (-> forward (assoc-in [:projectors 0 :position] [0.6 3 -25]) (assoc-in [:projectors 0 :rotation] {:pan 0}))
        ;; Across the view half a metre in front of the lens
        before-the-lens (assoc-in forward [:projectors 0 :position] [-30 3 9.5])
        ;; From just behind the camera, away from it
        from-behind (-> forward (assoc-in [:projectors 0 :position] [0.3 2.8 15]) (assoc-in [:projectors 0 :rotation] {:pan 180}))
        sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}]
    [["even haze" base [(samples 0 0 0 2)]]
     ["lumpy haze" lumpy [(samples 0 0 0 2)]]
     ["forward scattering" forward [(samples 0 0 0 2)]]
     ["a sweep in even haze" base [sweep]]
     ["a sweep in lumpy haze" lumpy [sweep]]
     ["a sweep, forward scattering" forward [(samples -0.1 0.1 -0.1 5)]]
     ["a sweep, a rolling shutter" lumpy [(samples -0.1 0.1 -0.1 5)] {:rolling-s (/ shutter-ns 1e9)}]
     ["past the lens" past-the-lens [(samples 0 0 0 2)]]
     ["sweeping past the lens" past-the-lens [(samples -0.02 0.02 0 5)]]
     ["before the lens" before-the-lens [(samples 0 0 0 2)]]
     ["from behind the camera" from-behind [(samples 0 0 0 2)]]
     ;; The camera inside the sweep: fs_main draws it
     ["sweeping across the lens" from-behind [(samples -0.02 0.02 0.01 5)]]]))

(deftest the-haze-in-pieces-is-the-haze-per-pixel-test
  ;; :along-pieces 16 works out what changes along a beam at the ends of
  ;; pieces of it, not at every pixel: its light, all of it and along it, is
  ;; the per-pixel shader's to a few percent. Lumpy haze is the worst for it
  ;; (the noise finer than a piece is lost) and a beam coming at the camera
  ;; (the forward lobe is a few pixels where it's seen end on). The same
  ;; with the wide sweeps at half size (the fixture's renderer), each pass
  ;; drawing its own in pieces: against the per-pixel shader at full size,
  ;; as the half size's own error near the lens (a sweep past it at 0.6 m
  ;; is 24% too bright per pixel at half size) would hide the pieces'
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})]
    (try
      (doseq [[what s smp extra] (haze-cases)]
        (testing what
          (let [per-pixel (binding [*r* full] (render s smp (assoc extra :along-pieces 0)))
                t (total per-pixel)]
            (is (pos? t))
            (doseq [[size r k most] [["at full size" full {} 0.05] ["wide sweeps at half size" *r* {} 0.05]
                                     ;; 8 pieces leave the lumpy, forward-scattering sweep
                                     ;; edge on past the lens 6% over its steps; this was within
                                     ;; 5% only while the per-pixel shader was itself 1.7% over
                                     ;; them (its spike where the beams start, fixed since:
                                     ;; an-edge-on-sweep-is-its-steps-test)
                                     ["at half size, 8 pieces there" *r* {:along-pieces-half 8 :pass-lists? true} 0.07]]]
              (testing size
                (let [pieces (binding [*r* r] (render s smp (merge (assoc extra :along-pieces 16) k)))
                      off (map #(Math/abs (- (double %1) (double %2))) (profile per-pixel) (profile pieces))]
                  (is (< (Math/abs (- 1.0 (/ (total pieces) t))) most) (str "all of it: " (total pieces) " against " t))
                  (is (< (reduce + off) (* 0.1 t)) "along it")
                  (is (< (apply max off) (* 0.03 t)) "and no stretch of it much off")))))))
      (finally (render/close! full)))))

(deftest the-physics-holds-in-pieces-test
  ;; All but drifting-haze-test's contrast along the beam: its noise has 1 m
  ;; cells (octaves down to 25 cm) over 27 m of beam in view, and 16 pieces
  ;; smooth it, the brightest column over the dimmest going from 1.77 to
  ;; about 1.5 (1.47 to 1.62 for 8 to 64 pieces, as the knots fall). The
  ;; test above has the default 2 m noise
  (binding [*pieces* 16]
    (doseq [t [#'a-still-beam-lands-where-the-camera-says-test #'light-follows-power-test #'a-fan-is-its-beams-test
               #'light-stops-at-the-haze-test #'farther-is-dimmer-test #'forward-scattering-test
               #'laser-colours-test #'rolling-shutter-test #'a-still-beam-merged-is-its-steps-test
               #'a-sweep-is-its-steps-test]]
      (t))))

;; The pass lists

(deftest the-pass-lists-draw-what-the-passes-would-test
  ;; With :pass-lists? each draw runs only its own pass's instances, sorted
  ;; on the GPU, in their order: the same image to the bit, at full size
  ;; and with the half size, per pixel and in pieces, with the Gaussian
  ;; and the compact kernel (whose module makes its own lists), and with
  ;; strips (theirs, a strip whole in one list). The lumpy
  ;; forward haze of the pieces' test, steps, sweeps, a rolling shutter, a
  ;; sweep across the lens (kept at full size), several projectors at once
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})
        lumpy (-> base
                  (assoc-in [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
                  (assoc-in [:haze :anisotropy] 0.75) (assoc-in [:haze :back-scatter] 0.1))
        from-behind (-> lumpy (assoc-in [:projectors 0 :position] [0.3 2.8 15]) (assoc-in [:projectors 0 :rotation] {:pan 180}))
        three (update lumpy :projectors (fn [[p]] [p (assoc p :position [-30 6 -5]) (assoc p :position [30 1 -3] :rotation {:pan -90})]))
        sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}]
    (try
      (doseq [[what s smp extra] [["a still beam" lumpy [(samples 0 0 0 2)]]
                                  ["a sweep" lumpy [sweep]]
                                  ["a sweep of steps, a rolling shutter" lumpy [(samples -0.1 0.1 -0.1 5)] {:rolling-s (/ shutter-ns 1e9)}]
                                  ["sweeping across the lens" from-behind [(samples -0.02 0.02 0.01 5)]]
                                  ["three projectors" three [sweep (samples -0.1 0.1 -0.1 5) (samples 0 0 0.05 2)]]]
              [size r] [["at full size" full] ["wide sweeps at half size" *r*]]
              pieces [0 16]
              kernel [nil support]
              strips? [false true]]
        (testing (str what ", " size ", " pieces " pieces" (when kernel ", the compact kernel") (when strips? ", strips"))
          (let [job (assoc extra :along-pieces pieces :support-sigmas kernel :strips? strips?)
                off (binding [*r* r] (render s smp (assoc job :pass-lists? false)))
                on (binding [*r* r] (render s smp (assoc job :pass-lists? true)))]
            (is (pos? (total off)))
            (is (same? off on)))))
      (testing "more instances than the renderer had room for, the lists sorted across many workgroups"
        ;; 70k steps of a slow sweep, each drawn on its own: the buffers
        ;; grow, and the scan's one workgroup takes two of the others' each
        (let [smp (samples -0.1 0.1 -0.1 70001)]
          (doseq [pieces [0 16] kernel [nil support]]
            (let [off (render lumpy [smp] {:merge? false :along-pieces pieces :pass-lists? false :support-sigmas kernel})
                  on (render lumpy [smp] {:merge? false :along-pieces pieces :pass-lists? true :support-sigmas kernel})]
              (is (pos? (total off)))
              (is (same? off on) (str pieces " pieces" (when kernel ", the compact kernel")))))))
      (finally (render/close! full)))))

;; The compact kernel

(defn- ripple
  "How much a beam's column sums in img wobble with where it passes between
   pixel centres, over their mean: against those of ref, the same beam
   drawn wide enough not to (the trend along the beam divided away), the
   most they vary over any period columns from x0 to x1."
  [img ref period x0 x1]
  (let [ratio (mapv #(/ (column img %) (column ref %)) (range w))]
    (apply max (for [x (range x0 (- (long x1) (long period)))]
                 (let [win (subvec ratio x (+ x (long period)))]
                   (/ (- (apply max win) (apply min win)) (/ (reduce + win) (double period))))))))

(deftest a-thin-beam-has-no-moire-test
  ;; A still beam rising a row every 32 columns across the middle of the
  ;; image, so it passes every offset between pixel centres: drawn with
  ;; too narrow or too sharply cut a kernel, its column sums wobble with
  ;; that period, a moire along slowly slanted lines. The compact kernel's
  ;; stays under render.clj's ripple-bound, which its floor in pixels is
  ;; set for (on the M1: 0.62, 0.64, 0.30 and 0.02% for the four, the
  ;; Gaussian's, cut at its outline's edge, 0.95, 0.45, 0.26 and 0.15%).
  ;; The total light is the Gaussian's, to a percent
  (let [bound @#'render/ripple-bound
        rise (/ (Math/toDegrees (Math/atan (/ 1.0 32))) 30.0)
        beam [(samples 0 0 rise 2)]
        ;; At 10 m a pixel is 6.4 cm: sigma = half the diameter over that
        mm (fn [sigma-px] (* sigma-px 2.0 64.15))
        wide (render (assoc-in base [:projectors 0 :beam :diameter-mm] (mm 4.0)) beam {:support-sigmas support})]
    (doseq [[what diameter] [["at sigma's floor" 1] ["a sigma of 0.9 px" (mm 0.9)] ["of 1.2 px" (mm 1.2)] ["of 2 px" (mm 2.0)]]]
      (testing what
        (let [s (assoc-in base [:projectors 0 :beam :diameter-mm] diameter)
              gauss (render s beam {:support-sigmas nil})
              compact (render s beam {:support-sigmas support})]
          (println "ripple" what ": Gaussian" (format "%.3f%%" (* 100 (ripple gauss wide 32 48 272)))
                   "compact" (format "%.3f%%" (* 100 (ripple compact wide 32 48 272)))
                   "light" (format "%.4f" (/ (total compact) (total gauss))))
          (is (< (ripple compact wide 32 48 272) bound))
          (is (< (Math/abs (- 1.0 (/ (total compact) (total gauss)))) 0.01)))))))

(deftest the-compact-kernel-keeps-the-light-test
  ;; The compact kernel against the Gaussian in the cases the pieces are
  ;; tested in, per pixel and in 16 pieces, at full size and with the wide
  ;; sweeps at half size: the same light, all of it and along the beam, its
  ;; integral kept across and its end caps as long as the Gaussian's. But
  ;; not the sweeps passing the lens per pixel at half size, the half
  ;; size's worst case (24% and 76 times the full size's light, the-haze-
  ;; in-pieces-is-the-haze-per-pixel-test), where neither kernel is right
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})]
    (try
      (doseq [[what s smp extra] (haze-cases)
              [size r] [["at full size" full] ["at half size" *r*]]
              pieces [0 16]
              :when (not (and (= r *r*) (zero? pieces) (#{"sweeping past the lens" "sweeping across the lens"} what)))]
        (testing (str what ", " size (when (pos? pieces) ", in pieces"))
          (let [job (assoc extra :along-pieces pieces)
                [gauss compact] (binding [*r* r]
                                  [(render s smp (assoc job :support-sigmas nil)) (render s smp (assoc job :support-sigmas support))])
                t (total gauss)
                off (map #(Math/abs (- (double %1) (double %2))) (profile gauss) (profile compact))]
            (is (pos? t))
            (is (< (Math/abs (- 1.0 (/ (total compact) t))) 0.02) (str "all of it: " (total compact) " against " t))
            (is (< (reduce + off) (* 0.05 t)) "along it")
            (is (< (apply max off) (* 0.02 t)) "and no stretch of it much off"))))
      (finally (render/close! full)))))

(deftest the-physics-holds-with-the-compact-kernel-test
  ;; The physics tests again with the compact kernel, per pixel and in
  ;; pieces, and the half size's
  (binding [*support* support]
    (doseq [t [#'a-still-beam-lands-where-the-camera-says-test #'light-follows-power-test #'a-fan-is-its-beams-test
               #'light-stops-at-the-haze-test #'farther-is-dimmer-test #'drifting-haze-test #'forward-scattering-test
               #'laser-colours-test #'rolling-shutter-test #'a-still-beam-merged-is-its-steps-test
               #'a-sweep-is-its-steps-test #'wide-sweeps-at-half-size-test]]
      (t))
    (#'the-physics-holds-in-pieces-test)))

;; The angular gather

(deftest gathered-sweeps-are-scattered-ones-test
  ;; :method :gather draws the wide sweeps from each projector's angular map
  ;; a pixel at a time (gather.wgsl) instead of shading their outlines: the
  ;; same light as the per-pixel shader at full size, all of it and along
  ;; the beam, to a few percent. A sweep edge on past the lens is against its
  ;; steps: fs_main's sweep puts a spike where the beam starts seen end on
  ;; (38% more light than its steps), which the gather doesn't
  (let [gather (render/renderer {:width w :height h :method :gather})
        full (render/renderer {:width w :height h :lowres-sweep-px 0})
        lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        forward (-> lumpy (assoc-in [:haze :anisotropy] 0.75) (assoc-in [:haze :back-scatter] 0.1))
        past-the-lens (fn [s] (-> s (assoc-in [:projectors 0 :position] [0.6 3 -25]) (assoc-in [:projectors 0 :rotation] {:pan 0})))
        sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}]
    (try
      (doseq [[what s smp against] [["a sweep in even haze" base [sweep]]
                                    ["a sweep in lumpy haze" lumpy [sweep]]
                                    ["a sweep, forward scattering" forward [(samples -0.1 0.1 -0.1 5)]]
                                    ["a wide sweep, forward scattering" forward [(samples -0.5 0.5 -0.3 9)]]
                                    ["a sweep edge on" lumpy [(samples -0.2 0.2 0 2)]]
                                    ["sweeping past the lens" (past-the-lens forward) [(samples -0.02 0.02 0 5)]]
                                    ["edge on, past the lens" (past-the-lens base) [(samples -0.02 0.02 0 5)] :steps]]]
        (testing what
          (let [reference (binding [*r* full] (render s smp {:merge? (not= against :steps)}))
                t (total reference)
                gathered (binding [*r* gather] (render s smp))
                off (map #(Math/abs (- (double %1) (double %2))) (profile reference) (profile gathered))]
            (is (pos? t))
            (is (not (same? gathered (render s smp))) "it was gathered")
            (is (< (Math/abs (- 1.0 (/ (total gathered) t))) 0.05) (str "all of it: " (total gathered) " against " t))
            (is (< (reduce + off) (* 0.1 t)) "along it")
            (is (< (apply max off) (* 0.05 t)) "and no stretch of it much off"))))
      (testing "a rolling shutter isn't gathered: the frame is scatter's"
        (let [smp [(samples -0.1 0.1 -0.1 5)] extra {:rolling-s (/ shutter-ns 1e9)}]
          (is (same? (binding [*r* gather] (render lumpy smp extra)) (render lumpy smp extra)))))
      (finally (render/close! gather) (render/close! full)))))

(deftest the-physics-holds-gathered-test
  ;; The physics tests with the wide sweeps gathered (a fan's, a sweep's
  ;; against its steps, drawn as ever)
  (let [r (render/renderer {:width w :height h :method :gather})]
    (try
      (binding [*r* r]
        (doseq [t [#'a-still-beam-lands-where-the-camera-says-test #'light-follows-power-test #'a-fan-is-its-beams-test
                   #'light-stops-at-the-haze-test #'farther-is-dimmer-test #'forward-scattering-test #'drifting-haze-test
                   #'laser-colours-test #'bloom-test #'rolling-shutter-test #'a-still-beam-merged-is-its-steps-test
                   #'a-sweep-is-its-steps-test]]
          (t)))
      (finally (render/close! r)))))

;; All of them together

(deftest the-gather-with-the-others-test
  ;; :method :gather with the pieces, the lists and the compact kernel
  ;; (render/renderer): the full size drawn as scattered, what the gather
  ;; leaves at half size per pixel, the compact kernel on all that's
  ;; scattered. Against the per-pixel shader at full size with the same
  ;; kernel, the gather's own tolerances (gathered-sweeps-are-scattered-
  ;; ones-test); strips are drawn as scattered, the gather having the rest;
  ;; the lists change nothing, to the bit; a sweep fanning across
  ;; the lens is drawn once, at full size, as scattered in pieces; with no
  ;; half size the pieces don't apply; a rolling shutter is scattered, with
  ;; the rest as asked
  (let [gather (render/renderer {:width w :height h :method :gather})
        gather-full (render/renderer {:width w :height h :method :gather :lowres-sweep-px 0})
        full (render/renderer {:width w :height h :lowres-sweep-px 0})
        lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        forward (-> lumpy (assoc-in [:haze :anisotropy] 0.75) (assoc-in [:haze :back-scatter] 0.1))
        from-behind (-> forward (assoc-in [:projectors 0 :position] [0.3 2.8 15]) (assoc-in [:projectors 0 :rotation] {:pan 180}))
        three (update forward :projectors (fn [[p]] [p (assoc p :position [-30 6 -5]) (assoc p :position [30 1 -3] :rotation {:pan -90})]))
        sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}
        combos [["16 pieces" {:along-pieces 16}]
                ["the compact kernel" {:support-sigmas support}]
                ["16 pieces, the compact kernel" {:along-pieces 16 :support-sigmas support}]
                ["strips" {:strips? true}]
                ["strips, 16 pieces" {:along-pieces 16 :strips? true}]]]
    (try
      (doseq [[what s smp] [["a sweep in lumpy haze" lumpy [sweep]]
                            ["a sweep, forward scattering" forward [(samples -0.1 0.1 -0.1 5)]]
                            ["a wide sweep, forward scattering" forward [(samples -0.5 0.5 -0.3 9)]]
                            ["three projectors" three [sweep (samples -0.1 0.1 -0.1 5) (samples 0 0 0.05 2)]]]
              [combo extra] combos]
        (testing (str what ", " combo)
          (let [reference (binding [*r* full] (render s smp (assoc extra :along-pieces 0 :strips? false)))
                t (total reference)
                listed (binding [*r* gather] (render s smp (assoc extra :pass-lists? true)))
                unlisted (binding [*r* gather] (render s smp (assoc extra :pass-lists? false)))
                off (map #(Math/abs (- (double %1) (double %2))) (profile reference) (profile listed))]
            (is (pos? t))
            (is (same? listed unlisted) "the lists change nothing")
            ;; Stripped, all of a sweep that's one strip is scattered
            (if (:strips? extra)
              (is (not (same? listed (binding [*r* gather] (render s smp (assoc extra :strips? false))))) "it was stripped")
              (is (not (same? listed (render s smp extra))) "it was gathered"))
            (is (< (Math/abs (- 1.0 (/ (total listed) t))) 0.05) (str "all of it: " (total listed) " against " t))
            (is (< (reduce + off) (* 0.1 t)) "along it")
            (is (< (apply max off) (* 0.05 t)) "and no stretch of it much off"))))
      (doseq [[combo extra] combos]
        (when (:along-pieces extra)
          (testing (str "sweeping across the lens, " combo ": once, at full size in pieces, as scattered")
            (let [smp [(samples -0.02 0.02 0.01 5)]
                  scattered (render from-behind smp extra)]
              (is (pos? (total scattered)))
              (is (same? scattered (binding [*r* gather] (render from-behind smp extra)))))))
        (testing (str "no half size, " combo ": the pieces don't apply")
          (let [smp [(samples -0.1 0.1 -0.1 5)]]
            (is (same? (binding [*r* gather-full] (render forward smp (assoc extra :along-pieces 0)))
                       (binding [*r* gather-full] (render forward smp extra))))))
        (testing (str "a rolling shutter, " combo ": scattered")
          (let [smp [(samples -0.1 0.1 -0.1 5)] job (assoc extra :rolling-s (/ shutter-ns 1e9))]
            (is (same? (binding [*r* gather] (render lumpy smp job)) (render lumpy smp job))))))
      (finally (render/close! gather) (render/close! gather-full) (render/close! full)))))

;; Strips

(defn- circle
  "A circle of n samples over the shutter, radius r about [0 cy], white: a
   cone."
  [r cy n]
  (let [a (fn [i] (* 2 Math/PI (/ i (double (dec n)))))]
    {:n n
     :t (long-array (for [i (range n)] (quot (* i shutter-ns) (dec n))))
     :x (double-array (for [i (range n)] (* r (Math/cos (a i)))))
     :y (double-array (for [i (range n)] (+ cy (* r (Math/sin (a i))))))
     :r (double-array (repeat n 1.0)) :g (double-array (repeat n 1.0)) :b (double-array (repeat n 1.0))}))

(defn- to-and-fro
  "A line swept from x0 to x1 and back over the shutter at y: a sheet."
  [x0 x1 y n]
  (assoc (samples x0 x1 y n)
         :x (double-array (for [i (range n)] (let [u (/ i (double (dec n)))] (+ x0 (* (- x1 x0) (- 1.0 (Math/abs (- (* 2 u) 1.0))))))))))

(def ^:private strip-cases
  ;; [what scene samples strips?]: strips? whether any sweeps join
  (let [lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        forward (-> lumpy (assoc-in [:haze :anisotropy] 0.75) (assoc-in [:haze :back-scatter] 0.1))
        ;; In the haze and on the image: its sweeps meet at its point
        in-the-box (assoc-in forward [:projectors 0 :position] [-8 2 -2])
        sweep {:n 2 :t (long-array [0 shutter-ns])
               :x (double-array [0 0]) :y (double-array [-0.125 0.125])
               :r (double-array [1 1]) :g (double-array [1 1]) :b (double-array [1 1])}]
    [["a sweep, even haze" base [sweep] true]
     ["a sweep, lumpy haze" lumpy [sweep] true]
     ["a sheet, to and fro" lumpy [(to-and-fro -0.1 0.1 -0.1 41)] true]
     ["a cone" forward [(circle 0.1 0 126)] true]
     ["a cone from in the haze" in-the-box [(circle 0.1 0 126)] true]
     ["a sheet from in the haze" in-the-box [(to-and-fro -0.1 0.1 -0.1 41)] true]
     ;; Its plane all but through the camera; in it, nothing joins
     ["nearly edge on" lumpy [(samples -0.2 0.2 0.02 2)] true]
     ["edge on" lumpy [(samples -0.2 0.2 0 2)] false]
     ["half a metre before the lens" (assoc-in forward [:projectors 0 :position] [-30 3 9.5]) [(samples -0.1 0.1 -0.05 5)] true]
     ;; Its sweeps fan out across the image: drawn as they are
     ["sweeping past the lens" (-> forward (assoc-in [:projectors 0 :position] [0.6 3 -25]) (assoc-in [:projectors 0 :rotation] {:pan 0}))
      [(samples -0.02 0.02 0 5)] false]]))

(deftest a-strip-is-its-sweeps-test
  ;; :strips? true draws runs of sweeps that go on into each other without
  ;; margins between them, a pixel shaded by one of them for the light of
  ;; the whole run: the sweeps' light and the steps', at full size and with
  ;; the half size. A little more than either, as their quads cut off the
  ;; Gaussian's tails past 2.5 sigmas (1.2% of a beam's light) and a strip
  ;; keeps them between its sweeps: with quads twice as wide the three
  ;; agree to 0.01% (09-performance.md, Strips)
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})]
    (try
      (doseq [[what s smp joins?] strip-cases
              [size r] [["with the half size" *r*] ["at full size" full]]]
        (testing (str what ", " size)
          (binding [*r* r]
            (let [sweeps (render s smp)
                  strips (render s smp {:strips? true})
                  steps (render s smp {:merge? false})]
              (is (pos? (total sweeps)))
              ;; Past the lens the half size itself is a quarter too bright
              ;; (the-haze-in-pieces-is-the-haze-per-pixel-test): unjoined,
              ;; it's the sweeps' frame
              (if-not joins?
                (is (same? sweeps strips) "drawn as sweeps")
                (do (is (not (same? sweeps strips)) "drawn as strips")
                    (is (< (Math/abs (- 1.0 (/ (total strips) (total sweeps)))) 0.02)
                        (str "strips " (total strips) ", sweeps " (total sweeps)))
                    (is (< (Math/abs (- 1.0 (/ (total strips) (total steps)))) 0.025)
                        (str "strips " (total strips) ", steps " (total steps)))
                    (is (close-images? strips sweeps 0.02))))))))
      (finally (render/close! full)))))

(deftest strips-and-the-rolling-shutter-test
  ;; A row's window would cut a strip short where its sweeps don't know
  ;; it: with a rolling shutter the sweeps are drawn as they are
  (let [s (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        smp [(samples -0.1 0.1 -0.1 5)]
        rolling {:rolling-s (/ shutter-ns 1e9)}]
    (is (not (same? (render s smp) (render s smp {:strips? true}))) "without it, strips")
    (is (same? (render s smp rolling) (render s smp (assoc rolling :strips? true))))))

(deftest strips-with-the-haze-in-pieces-test
  ;; With :along-pieces the strips are still shaded per pixel, the rest in
  ;; pieces: the light of the pieces alone
  (doseq [[what s smp joins?] strip-cases :when joins?]
    (testing what
      (let [pieces (render s smp {:along-pieces 16})
            both (render s smp {:along-pieces 16 :strips? true})]
        (is (< (Math/abs (- 1.0 (/ (total both) (total pieces)))) 0.025)
            (str "strips and pieces " (total both) ", pieces " (total pieces)))))))

(deftest the-physics-holds-in-strips-test
  ;; The physics tests with every run of sweeps a strip, the half size on
  ;; (the fixture's renderer, strips on)
  (let [r (render/renderer {:width w :height h :strips? true})]
    (try
      (binding [*r* r]
        (doseq [t [#'a-still-beam-lands-where-the-camera-says-test #'light-follows-power-test #'a-fan-is-its-beams-test
                   #'light-stops-at-the-haze-test #'farther-is-dimmer-test #'drifting-haze-test #'forward-scattering-test
                   #'laser-colours-test #'rolling-shutter-test #'a-still-beam-merged-is-its-steps-test
                   #'a-sweep-is-its-steps-test]]
          (t)))
      (finally (render/close! r)))))

(deftest strips-and-the-compact-kernel-test
  ;; The strips' closed form across is the Gaussian's: with the compact
  ;; kernel the sweeps are drawn as they are, in pieces or not
  (doseq [[what s smp] strip-cases
          pieces [0 16]]
    (testing (str what ", " pieces " pieces")
      (let [job {:support-sigmas support :along-pieces pieces}]
        (is (same? (render s smp job) (render s smp (assoc job :strips? true))))))))

;; A sweep seen edge on

(defn- tilted
  "A sweep of n samples over the shutter from (x0, y0) to (x1, y1), white."
  [x0 y0 x1 y1 n]
  {:n n
   :t (long-array (for [i (range n)] (quot (* i shutter-ns) (dec n))))
   :x (double-array (for [i (range n)] (+ x0 (* (- x1 x0) (/ i (double (dec n)))))))
   :y (double-array (for [i (range n)] (+ y0 (* (- y1 y0) (/ i (double (dec n)))))))
   :r (double-array (repeat n 1.0)) :g (double-array (repeat n 1.0)) :b (double-array (repeat n 1.0))})

(deftest an-edge-on-sweep-is-its-steps-test
  ;; A sweep whose beams all lie in one plane through the camera has the same
  ;; e at every pixel of its line, and every beam of it reaches each of them.
  ;; fs_main took the light along from one of its beams at its nearest point
  ;; to the ray, which for a ray all but along a beam coming at the camera is
  ;; just before the lens or behind it: a spike where the beams start, 38%
  ;; more light than its steps at full size, four times at half (beams.wgsl,
  ;; edge_past, sweep_u). Sweeps in the camera's plane and tilted 1 and 3
  ;; degrees off it, crossing the view or coming at the camera, from near and
  ;; far, in even and lumpy haze: their light, all of it and along the image
  ;; in 8-column bins, is their steps' (each step drawn as a still beam at
  ;; full size, per pixel, with the same kernel) within 2%, at full size and
  ;; half, per pixel and in 16 pieces, with the Gaussian and the compact
  ;; kernel, and in strips, which leave such sweeps as they are
  (let [full (render/renderer {:width w :height h :lowres-sweep-px 0})
        lumpy (assoc-in base [:haze :noise] {:amount 0.8 :scale-m 2.0 :drift-m-s [0 0 0] :seed 3})
        at (fn [s position pan] (-> s (assoc-in [:projectors 0 :position] position) (assoc-in [:projectors 0 :rotation] {:pan pan})))]
    (try
      (doseq [[where position pan] [["across the view, from 30 m" [-30 3 0] 90] ["across the view, from 7 m" [-6 3 4] 90]
                                    ;; Coming at the camera, past it at 0.25 to 1 m: the spike's
                                    ["coming at the camera, from 35 m" [0.6 3 -25] 0]
                                    ["coming at the camera, from 8 m" [1.5 3 2] 0]]
              [haze hs] [["even haze" base] ["lumpy haze" lumpy]]
              [tilt dy] [["edge on" 0.0] ["1 degree off" 0.00035] ["3 degrees off" 0.001]]
              :let [s (at hs position pan)
                    smp [(tilted -0.02 (- dy) 0.02 dy 5)]]]
        (testing (str where ", " haze ", " tilt)
          (doseq [[kernel support] [["Gaussian" nil] ["compact" support]]
                  :let [steps (binding [*r* full] (render s smp {:merge? false :support-sigmas support}))
                        t (total steps)]]
            (is (pos? t))
            (doseq [[how r extra] (concat [["full size, per pixel" full {}] ["half size, per pixel" *r* {}]
                                           ["full size, 16 pieces" full {:along-pieces 16}] ["half size, 16 pieces" *r* {:along-pieces 16}]]
                                          (when-not support
                                            [["strips" *r* {:strips? true}] ["strips, 16 pieces" *r* {:strips? true :along-pieces 16}]]))]
              (testing (str kernel ", " how)
                (let [swept (binding [*r* r] (render s smp (assoc extra :support-sigmas support)))
                      off (map #(Math/abs (- (double %1) (double %2))) (profile steps) (profile swept))]
                  (is (< (Math/abs (- 1.0 (/ (total swept) t))) 0.02) (str "all of it: " (total swept) " against " t))
                  (is (< (apply max off) (* 0.02 t)) "and along it, bin by bin")))))))
      (finally (render/close! full)))))
