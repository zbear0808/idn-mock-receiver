(ns idn-mock.sim.margin-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.margin :as margin]))

(def ^:private s 1000000000)
(def ^:private ms 1000000)

(defn- left [& times] (map (fn [t] {:left-ns (* t ms) :late? false}) times))

(deftest the-last-minutes-least-test
  (let [m (-> {} (margin/add (* 5 s) (left 20 12)) (margin/add (* 6 s) (left 30)))]
    (is (= [(* 12 ms) 0] (margin/worst m (* 7 s))))
    (is (= "buffer: 12 of 30 ms left at worst, 0 late (last minute)" (margin/text (margin/worst m (* 7 s)) 30)))
    (testing "a second over a minute old no longer counts"
      (is (= [(* 30 ms) 0] (margin/worst m (+ (* 65 s) 1))))
      (is (nil? (margin/worst m (* 70 s)))))
    (testing "and goes at the next frame"
      (is (= #{6 65} (set (keys (margin/add m (* 65 s) (left 1)))))))))

(deftest late-frames-test
  (let [w (margin/worst (margin/add {} 0 [{:left-ns (* -2 ms) :late? true} {:left-ns (* -1 ms) :late? false} {:left-ns (* 9 ms) :late? false}]) 0)]
    (is (= [(* -2 ms) 1] w) "past what was worked out, but in time for its scan, isn't late")
    (is (margin/low? w)))
  (is (margin/low? [(* 4 ms) 0]) "under 5 ms left")
  (is (not (margin/low? [(* 5 ms) 0])))
  (is (nil? (margin/worst (margin/add {} 0 []) 0)) "no frame, nothing to say"))
