(ns idn-mock.sim.margin-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.margin :as margin]))

(def ^:private s 1000000000)
(def ^:private ms 1000000)

(deftest the-last-minutes-least-test
  (let [m (-> {} (margin/add (* 5 s) [(* 20 ms) (* 12 ms)]) (margin/add (* 6 s) [(* 30 ms)]))]
    (is (= [(* 12 ms) 0] (margin/worst m (* 7 s))))
    (is (= "buffer: 12 of 30 ms left at worst, 0 late (last minute)" (margin/text (margin/worst m (* 7 s)) 30)))
    (testing "a second over a minute old no longer counts"
      (is (= [(* 30 ms) 0] (margin/worst m (+ (* 65 s) 1))))
      (is (nil? (margin/worst m (* 70 s)))))
    (testing "and goes at the next frame"
      (is (= #{6 65} (set (keys (margin/add m (* 65 s) [ms]))))))))

(deftest late-frames-test
  (let [w (margin/worst (margin/add {} 0 [(* -2 ms) (* -1 ms) (* 9 ms)]) 0)]
    (is (= [(* -2 ms) 2] w))
    (is (margin/low? w)))
  (is (margin/low? [(* 4 ms) 0]) "under 5 ms left")
  (is (not (margin/low? [(* 5 ms) 0])))
  (is (nil? (margin/worst (margin/add {} 0 []) 0)) "no frame, nothing to say"))
