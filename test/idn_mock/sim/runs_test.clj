(ns idn-mock.sim.runs-test
  "Beam steps merged into the runs the renderer draws."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.runs :as runs]))

(defn- steps
  "8-float steps (beams/steps's layout) from [dx dy dz t r g b]s."
  [rows]
  {:steps (float-array (mapcat #(conj (vec %) 0) rows)) :count (count rows)})

(defn- run [{:keys [^floats runs]} i] (vec (take 12 (drop (* 12 i) runs))))

(deftest a-still-beam-is-one-run-test
  (let [r (runs/runs (steps (for [i (range 40)] [0 0 1 (* i 1e-4) 0.01 0.02 0.03])) 0.0 0.016 360)
        [x y z t lr lg lb _ x1 y1 z1 duration] (run r 0)]
    (is (= 1 (:run-count r)))
    (is (= [0.0 0.0 1.0 0.0 0.0 0.0 1.0 0.0] (mapv double [x y z t x1 y1 z1 duration])) "a step: no duration")
    (testing "with all of its light"
      (is (< (Math/abs (- 0.4 lr)) 1e-6))
      (is (< (Math/abs (- 0.8 lg)) 1e-6))
      (is (< (Math/abs (- 1.2 lb)) 1e-6)))))

(deftest a-still-beam-splits-where-the-rows-change-test
  ;; A rolling shutter: steps in other rows' windows aren't the same quad
  (let [rows (for [i (range 40)] [0 0 1 (* i 4e-4) 0.01 0.01 0.01])]
    (is (= 1 (:run-count (runs/runs (steps rows) 0.0 0.016 360))))
    (is (< 1 (:run-count (runs/runs (steps rows) 0.016 0.016 360))))))

(deftest a-steady-turn-is-sweeps-test
  (let [n 40
        rows (for [i (range n)] (let [a (* i 1e-3)] [(Math/sin a) 0 (Math/cos a) (* i 1e-4) 0.01 0.01 0.01]))
        r (runs/runs (steps rows) 0.0 0.016 360)
        m (:run-count r)]
    (is (= (long (Math/ceil (/ n 16.0))) m) "sweeps of 16 steps at most")
    (testing "each from half a step before its first to half after its last"
      (let [[x _ _ t _ _ _ _ x1 _ _ duration] (run r 0)]
        (is (< (Math/abs (- x (Math/sin -5e-4))) 1e-6))
        (is (< (Math/abs (- x1 (Math/sin 15.5e-3))) 1e-6))
        (is (< (Math/abs (- t -5e-5)) 1e-9))
        (is (< (Math/abs (- duration 16e-4)) 1e-9))))
    (is (< (Math/abs (- (* n 0.01) (reduce + (for [i (range m)] (nth (run r i) 4))))) 1e-6) "the light all there")))

(deftest unmerged-is-a-run-a-step-test
  (let [rows (for [i (range 10)] [0 0 1 (* i 1e-4) 0.01 0.01 0.01])
        r (runs/runs (steps rows) 0.0 0.016 360 false)]
    (is (= 10 (:run-count r)))
    (is (zero? (:run-count (runs/runs {:steps (float-array 0) :count 0} 0.0 0.016 360))))))
