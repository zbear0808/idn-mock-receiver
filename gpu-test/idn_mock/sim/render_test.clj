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

(use-fixtures :once (fn [f]
                      (let [r (render/renderer {:width w :height h})]
                        (try (binding [*r* r] (f))
                             (finally (render/close! r))))))

(def ^:private base
  (scene/parse "{:haze {:density 0.001 :albedo 1.0 :anisotropy 0.0 :box {:min [-20 -10 -20] :max [20 20 20]}}
                 :camera {:position [0 3 10] :look-at [0 3 0] :fov-deg 60 :resolution [320 180] :exposure 1.0}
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

(defn- render
  "The float image (RGBA a pixel) of scene s with each projector drawing its
   samples."
  ^floats [s per-projector]
  (let [cam (:camera s)
        projectors (mapv (fn [p smp]
                           (assoc (beams/steps p smp 0 shutter-ns {:camera cam :box (get-in s [:haze :box])})
                                  :beam (:beam p)))
                         (:projectors s) per-projector)]
    (:light (render/frame! *r* {:camera cam :haze (:haze s) :projectors projectors
                                :shutter-s (/ shutter-ns 1e9) :float? true}))))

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
