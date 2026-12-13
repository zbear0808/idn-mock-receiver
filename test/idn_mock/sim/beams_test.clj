(ns idn-mock.sim.beams-test
  "Samples to beam steps, and the track that gives each window its samples."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.timeline :as timeline]
            [idn-mock.sim.track :as track]))

(def ^:private ms 1000000)

(def ^:private s
  (scene/parse "{:camera {:position [0 2 15] :look-at [0 4 0] :resolution [640 360]}
                 :projectors [{:unit {:name \"L\"} :position [0 3 0] :rotation {:tilt 10}
                               :power-w {:r 2.0 :g 1.0 :b 0.5}}]}"))

(def ^:private p (first (:projectors s)))

(def ^:private opts {:camera (:camera s) :box (get-in s [:haze :box])})

(defn- frame [at d points]
  {:type :frame :ns (* (long at) ms) :duration-us (* (long d) 1000) :points points})

(defn- window-steps
  "Steps of the events' samples over windows of w us, from 0 to t1 us."
  [events w t1 & [o]]
  (let [us 1000
        tr (track/track (timeline/feed (timeline/timeline {:blank-ns 0}) events))]
    (loop [tr tr t0 0 acc []]
      (if (>= t0 t1)
        acc
        (let [[tr samples] (track/window tr (* t0 us) (* (+ t0 w) us))]
          (recur tr (+ t0 w) (conj acc (beams/steps p samples (* t0 us) (* (+ t0 w) us) (merge opts o)))))))))

(defn- total [results] (apply mapv + (map :light results)))

(defn- close? [a b] (every? #(< (Math/abs (double %)) 1e-6) (map - a b)))

(def ^:private still
  "A dark start, then four samples at the centre in white."
  (into [[0.0 0.0 0 0 0]] (repeat 4 [0.0 0.0 1.0 1.0 1.0])))

(def ^:private sweep
  "From the left edge to the right, white."
  [[-1.0 0.0 0 0 0] [1.0 0.0 1.0 1.0 1.0]])

(deftest box-exit-test
  (is (< (Math/abs (- 5.0 (beams/box-exit [0 0 0] [1 0 0] {:min [-1 -1 -1] :max [5 1 1]}))) 1e-12))
  (is (zero? (beams/box-exit [0 0 0] [1 0 0] {:min [2 2 2] :max [3 3 3]})) "it misses"))

(deftest still-point-test
  (let [[r] (window-steps [(frame 0 4 still)] 4000 4000)]
    (testing "a still beam is one step a segment"
      (is (= 4 (:count r)) "the first from the start point, which takes the colour of the sample it ends at"))
    (testing "its light is power x time, at the sample's colour"
      (is (close? [(* 2.0 0.004) (* 1.0 0.004) (* 0.5 0.004)] (:light r))))
    (testing "along the projector's aim"
      (let [a (:steps r)]
        (is (close? (optics/rotate (optics/pose {:tilt 10}) [0 0 1]) [(aget ^floats a 0) (aget ^floats a 1) (aget ^floats a 2)]))))))

(deftest sweep-test
  (let [[r] (window-steps [(frame 0 4 sweep)] 4000 4000)
        a ^floats (:steps r)
        pts (for [i (range (:count r))]
              (let [k (* i beams/floats-per-step)
                    reach 10.0
                    d [(aget a k) (aget a (+ k 1)) (aget a (+ k 2))]]
                (optics/project (:camera s) (mapv + (:position p) (map #(* reach (double %)) d)))))]
    (testing "a sweep is cut into many steps"
      (is (< 100 (:count r))))
    (testing "each moves a little on the image"
      (is (every? (fn [[a b]] (< (Math/hypot (- (first a) (first b)) (- (second a) (second b))) 1.0))
                  (partition 2 1 pts))))
    (testing "and carries, all together, what a still beam does in the same time"
      (is (close? (:light (first (window-steps [(frame 0 4 still)] 4000 4000)))
                  (:light r))))))

(deftest window-edges-test
  (testing "windows cutting through segments add up to one window over the lot"
    (let [events [(frame 0 4 sweep) (frame 5 3 still)]
          whole (total (window-steps events 20000 20000))
          cut (total (window-steps events 700 20300))
          cut-whole (total (window-steps events 20300 20300))]
      (is (close? cut-whole cut))
      (is (pos? (first whole)))))
  (testing "the track gives each window the sample before it and the one after"
    (let [tr (track/track (timeline/feed (timeline/timeline {:blank-ns 0}) [(frame 0 4 still)]))
          [tr a] (track/window tr (* 1.5 ms) (* 2.5 ms))
          [_ b] (track/window tr (* 2.5 ms) (* 3.5 ms))]
      (is (= [1 2 3] (map #(/ % ms) (seq ^longs (:t a)))))
      (is (= [2 3 4] (map #(/ % ms) (seq ^longs (:t b))))))))

(deftest dark-test
  (testing "blanked segments carry nothing"
    (is (zero? (:count (first (window-steps [(frame 0 4 (mapv #(assoc % 2 0 3 0 4 0) still))] 4000 4000))))))
  (testing "nor do masked ones"
    (let [masked (assoc-in p [:zone :masks] [{:min [-0.5 -0.5] :max [0.5 0.5]}])
          tr (track/track (timeline/feed (timeline/timeline {:blank-ns 0}) [(frame 0 4 still)]))
          [_ samples] (track/window tr 0 (* 4 ms))]
      (is (zero? (:count (beams/steps masked samples 0 (* 4 ms) opts)))))))
