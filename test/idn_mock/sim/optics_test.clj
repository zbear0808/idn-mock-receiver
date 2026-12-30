(ns idn-mock.sim.optics-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.optics :as o]
            [idn-mock.sim.scene :as scene]))

(def ^:private plain-zone (:zone scene/projector-defaults))

(defn- close? [a b] (every? #(< (Math/abs (double %)) 1e-9) (map - a b)))

(defn- angle-deg [a b]
  (Math/toDegrees (Math/acos (min 1.0 (reduce + (map * a b))))))

(def ^:private projector
  {:rotation {:pan 0 :tilt 0 :roll 0} :scan-deg [60 40] :mapping :galvo :zone plain-zone})

(defn- dir [p x y] (vec (take 3 ((o/projector-fn p) x y))))

(deftest scan-angles-test
  (testing "the centre sample goes along the aim, +z at no rotation"
    (is (close? [0 0 1] (dir projector 0 0))))
  (testing "x = +1 is half the scan angle to the projector's right: the room's -x (IDTF §5.2.1, front projection)"
    (let [d (dir projector 1 0)]
      (is (< (Math/abs (- 30.0 (angle-deg d [0 0 1]))) 1e-9))
      (is (neg? (first d)))))
  (testing "y = +1 is half the y scan angle up"
    (let [d (dir projector 0 1)]
      (is (< (Math/abs (- 20.0 (angle-deg d [0 0 1]))) 1e-9))
      (is (pos? (second d)))))
  (testing "galvo and flat agree on the axes, and differ in the corners"
    (let [flat (assoc projector :mapping :flat)]
      (is (close? (dir projector 1 0) (dir flat 1 0)))
      (is (close? (dir projector 0 1) (dir flat 0 1)))
      (is (not (close? (dir projector 1 1) (dir flat 1 1))))))
  (testing "flat: a straight raster, the corners on a wall square to the aim"
    (let [flat (assoc projector :mapping :flat)
          on-wall (fn [[x y z]] [(/ x z) (/ y z)])]
      (is (close? [(- (Math/tan (Math/toRadians 30))) (Math/tan (Math/toRadians 20))] (on-wall (dir flat 1 1)))))))

(deftest pose-test
  (testing "pan +90 turns the aim from +z to +x"
    (is (close? [1 0 0] (dir (assoc projector :rotation {:pan 90}) 0 0))))
  (testing "tilt + aims up"
    (is (close? [0 1 0] (dir (assoc projector :rotation {:tilt 90}) 0 0))))
  (testing "roll + turns the projector's up towards its right"
    (let [d (dir (assoc projector :rotation {:roll 90}) 0 1)]
      (is (neg? (first d)) "up now points along its right, the room's -x")
      (is (< (Math/abs (double (second d))) 1e-9))))
  (testing "roll, then tilt, then pan"
    (is (close? [(Math/sin (Math/toRadians 30)) 0 (Math/cos (Math/toRadians 30))]
                (o/rotate (o/pose {:pan 30 :roll 45}) [0 0 1])))
    (let [d (o/rotate (o/pose {:pan 90 :tilt 45}) [0 0 1])]
      (is (close? [(Math/sqrt 0.5) (Math/sqrt 0.5) 0] d) "tilted up, then turned to +x"))))

(deftest zone-test
  (let [z (fn [zone x y] ((o/zone-fn (merge plain-zone zone)) x y))]
    (testing "nothing changes a sample"
      (is (= [0.5 -0.25 true] (z {} 0.5 -0.25))))
    (testing "flip, then scale"
      (is (close? [-0.25 0.5] (take 2 (z {:flip-x? true :scale [0.5 1]} 0.5 0.5)))))
    (testing "scale, then offset: not the same as offset, then scale"
      (is (close? [0.75 0] (take 2 (z {:scale [0.5 0.5] :offset [0.5 0]} 0.5 0)))))
    (testing "rotate by 90 degrees: +x to +y"
      (is (close? [0 0.5] (take 2 (z {:rotate-deg 90} 0.5 0)))))
    (testing "keystone: the width grows with y"
      (is (close? [0.75 0.5] (take 2 (z {:keystone [0 1]} 0.5 0.5))))
      (is (close? [0.25 -0.5] (take 2 (z {:keystone [0 1]} 0.5 -0.5)))))
    (testing "a sample in a mask is blanked"
      (is (false? (peek (z {:masks [{:min [-1 -1] :max [1 -0.5]}]} 0.0 -0.9))))
      (is (true? (peek (z {:masks [{:min [-1 -1] :max [1 -0.5]}]} 0.0 0.0)))))
    (testing "outside -1..1 it is clipped to the edge, and says so"
      (is (= [1.0 0.5 :clipped] (z {:scale [2 1]} 0.9 0.5))))))

(deftest camera-test
  (let [camera {:position [0 2 10] :look-at [0 2 0] :fov-deg 60 :resolution [1920 1080]}]
    (testing "a point on the look-at axis lands in the middle, its depth its distance"
      (is (close? [960 540 10] (o/project camera [0 2 0]))))
    (testing "a point at the top of the field of view lands on the top edge"
      (let [[_ py] (o/project camera [0 (+ 2 (* 10 (Math/tan (Math/toRadians 30)))) 0])]
        (is (< (Math/abs (double py)) 1e-6))))
    (testing "+x is to the right on the image"
      (is (< 960 (first (o/project camera [1 2 0])))))
    (testing "behind the camera is nowhere"
      (is (nil? (o/project camera [0 2 20]))))))

(deftest beam-fn-is-projector-fn-test
  ;; The renderer's unboxed twin gives the same doubles and the same
  ;; verdict, through every part of the zone
  (let [zone {:scale [0.9 1.1] :offset [0.1 -0.05] :rotate-deg 12 :keystone [0.1 -0.2]
              :flip-x? true :masks [{:min [-0.2 -0.2] :max [0.1 0.3]}]}
        rng (java.util.Random. 7)
        out (double-array 3)]
    (doseq [mapping [:galvo :flat]
            z [plain-zone (merge plain-zone zone)]]
      (let [p (assoc projector :mapping mapping :zone z :rotation {:pan 20 :tilt -10 :roll 5})
            slow (o/projector-fn p)
            ^idn_mock.sim.optics.Beam fast (o/beam-fn p)
            differ (for [_ (range 2000)
                         :let [x (- (* 2.6 (.nextDouble rng)) 1.3) y (- (* 2.6 (.nextDouble rng)) 1.3)
                               [dx dy dz shown?] (slow x y)
                               code (.aim fast x y out)]
                         :when (or (not= ({false 0 true 1 :clipped 2} shown?) code) (not= [dx dy dz] (vec out)))]
                     [x y])]
        (is (empty? (doall differ)) (pr-str mapping z))))))
