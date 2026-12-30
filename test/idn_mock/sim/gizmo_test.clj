(ns idn-mock.sim.gizmo-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.gizmo :as gizmo]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.scene :as scene]))

(def ^:private camera {:position [3 2 12] :look-at [0 4 0] :fov-deg 60 :resolution [800 450]})

(defn- near? [a b tol] (every? #(< (Math/abs (double %)) (double tol)) (map - a b)))

(deftest pick-test
  (let [ps [{:name "A" :position [-3 3 0]} {:name "B" :position [3 3 0]} {:name "Behind" :position [3 2 20]}]
        [x y] (optics/project camera [3 3 0])]
    (is (= "B" (:name (gizmo/pick camera ps (+ x 5) (- y 5)))))
    (is (nil? (gizmo/pick camera ps (+ x 40) y)) "none within reach")))

(deftest move-test
  (testing "it stays under the mouse"
    (doseq [[dx dy] [[50 0] [0 -40] [-120 33]]]
      (let [p [-3 3 0]
            [x y] (optics/project camera p)]
        (is (near? [(+ x dx) (+ y dy)] (take 2 (optics/project camera (gizmo/move camera p dx dy))) 0.1))
        (let [q (gizmo/move-on-floor camera p (+ x dx) (- y (abs dy)))]
          (is (== 3 (second q)) "on the floor plane, at its height")))))
  (testing "on the floor plane too"
    (let [p [-3 1 0]
          [x y] (optics/project camera p)]
      (is (near? p (gizmo/move-on-floor camera p x y) 0.01))
      (is (near? [(+ x 60) (+ y 20)] (take 2 (optics/project camera (gizmo/move-on-floor camera p (+ x 60) (+ y 20)))) 0.2))
      (is (= p (gizmo/move-on-floor camera p x 0)) "above the horizon it stays"))))

(deftest aim-test
  (testing "the beam goes where the mouse does, for a camera in the audience"
    (let [end (fn [r] (let [[dx dy dz] ((optics/projector-fn {:rotation r :scan-deg [60 60] :mapping :galvo :zone (:zone scene/projector-defaults)}) 0 0)]
                        (optics/project camera (mapv + [0 3 0] (map #(* 3.0 %) [dx dy dz])))))
          r {:pan 0 :tilt 10 :roll 0}
          [x y] (end r)
          [x' y'] (end (gizmo/aim r 40 -40))]
      (is (= {:pan 10.0 :tilt 20.0 :roll 0} (gizmo/aim r 40 -40)))
      (is (< x x'))
      (is (< y' y)))))
