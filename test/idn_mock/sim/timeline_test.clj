(ns idn-mock.sim.timeline-test
  "The scanner, rule by rule (Stream §3.3, §6.2), with literal frames."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.timeline :as tl]))

(def ^:private ms 1000000)

(defn- frame
  "A frame event arriving at ms milliseconds, its duration d ms."
  [at d points & {:as more}]
  (merge {:type :frame :ns (* (long at) ms) :duration-us (* (long d) 1000) :points points} more))

(def ^:private closed
  "Starts and ends at the same point: a dark start, then three lit samples
   and back."
  [[0.5 0.5 0 0 0] [-0.5 0.5 1 0 0] [-0.5 -0.5 0 1 0] [0.5 -0.5 0 0 1] [0.5 0.5 1 1 1]])

(def ^:private open-line
  "Starts at the left, ends at the right."
  [[-1.0 0.0 0 0 0] [1.0 0.0 1 1 1]])

(defn- rows
  "Samples as [t-ms x y lit?]."
  [{:keys [n t x y r g b]}]
  (vec (for [i (range n)]
         [(/ (aget ^longs t i) (double ms)) (aget ^doubles x i) (aget ^doubles y i)
          (pos? (+ (aget ^doubles r i) (aget ^doubles g i) (aget ^doubles b i)))])))

(defn- times [s] (mapv first (rows s)))

(deftest sample-timing-test
  (testing "§6.2: the start point isn't counted; n samples over the duration are n - 1 steps"
    (let [s (tl/samples-of [(frame 0 4 closed)] (* 4 ms) {:blank-ns 0})]
      (is (= [0.0 1.0 2.0 3.0] (times s)) "the last sample, at 4 ms, is the next window's")
      (is (= [false true true true] (map peek (rows s))) "the start point is invisible (§6.2)")))
  (testing "a frame without a duration takes :sample-ns a sample"
    (is (= [0.0 1.0 2.0] (times (tl/samples-of [(frame 0 0 closed)] (* 2.5 ms) {:sample-ns ms :blank-ns 0}))))))

(deftest repeat-test
  (testing "the scanners start at home (0, 0): a hidden move to the first start point"
    (is (= [0.1 1.1] (take 2 (times (tl/samples-of [(frame 0 4 closed)] (* 2 ms)))))))
  (testing "§3.3: with nothing newer the last frame is drawn again"
    (let [s (tl/samples-of [(frame 0 4 closed)] (* 9 ms) {:blank-ns 0})]
      (is (= [0.0 1.0 2.0 3.0 4.0 4.0 5.0 6.0 7.0 8.0 8.0] (times s))
          "a closed frame starts again where it ended, with no hidden move")))
  (testing "§6.2: a hidden move when the start isn't where the last frame ended"
    (let [s (tl/samples-of [(frame 0 2 open-line)] (* 5.5 ms) {:blank-ns (* 0.5 ms)})]
      (is (= [[0.5 -1.0 0.0 false] [2.5 1.0 0.0 true]
              [3.0 -1.0 0.0 false] [5.0 1.0 0.0 true]]
             (rows s))
          "from home to the start, then from the end back to the start"))))

(deftest once-test
  (testing "§6.2 Once: drawn once, then home (0, 0), dark, until the next"
    (let [s (tl/samples-of [(frame 0 2 open-line :once? true) (frame 10 2 open-line)] (* 11 ms)
                           {:blank-ns (* 0.5 ms)})]
      (is (= [[0.5 -1.0 0.0 false] [2.5 1.0 0.0 true]
              [3.0 0.0 0.0 false]
              [10.5 -1.0 0.0 false]]
             (rows s))))))

(deftest newer-frames-test
  (testing "§3.3: a frame that started is finished, and then the newest is next; older ones are dropped"
    (let [a [[0.0 0.0 0 0 0] [0.1 0.0 1 0 0]]
          b [[0.0 0.0 0 0 0] [0.2 0.0 1 0 0]]
          c [[0.0 0.0 0 0 0] [0.3 0.0 1 0 0]]
          s (tl/samples-of [(frame 0 4 a) (frame 1 4 b) (frame 2 4 c)] (* 12.5 ms) {:blank-ns 0})]
      (is (= [0.1 0.3 0.3] (map second (filter peek (rows s))))
          "a, then c (b was overrun), then c again")))
  (testing "an idle scanner starts a frame when it arrives"
    (is (= [3.0 4.0 4.0] (times (tl/samples-of [(frame 3 1 [[0.0 0.0 0 0 0] [0.0 0.0 1 1 1]])] (* 4.5 ms)
                                               {:blank-ns 0})))
        "and draws it again from its end")))

(deftest empty-frame-test
  (testing "§6.2: an empty frame voids the frame buffer, dark until the next frame"
    (let [s (tl/samples-of [(frame 0 2 open-line) (frame 1 2 []) (frame 10 2 open-line)] (* 13 ms)
                           {:blank-ns 0})]
      (is (= [0.0 2.0 10.0 12.0 12.0] (times s))))))

(deftest dark-test
  (testing "a close stops the output at once, and the frames waiting are dropped"
    (let [s (tl/samples-of [(frame 0 4 closed) (frame 1 4 closed) {:type :dark :ns (* 2.5 ms)}]
                           (* 20 ms) {:blank-ns 0})]
      (is (= [0.0 1.0 2.0] (times s)))))
  (testing "after which a new frame starts it again"
    (let [s (tl/samples-of [(frame 0 4 closed) {:type :dark :ns (* 2.5 ms)} (frame 10 4 closed)]
                           (* 12 ms) {:blank-ns 0})]
      (is (= [0.0 1.0 2.0 10.0 11.0] (times s))))))

(deftest latency-test
  (is (= [5.0 7.0 7.0] (times (tl/samples-of [(frame 0 2 open-line)] (* 7.5 ms)
                                         {:latency-ns (* 5 ms) :blank-ns 0})))))

(deftest advance-in-pieces-test
  (testing "advancing in steps draws what one advance does"
    (let [events [(frame 0 4 closed) (frame 5 3 open-line) (frame 6 1 []) (frame 11 2 open-line :once? true)]
          whole (tl/samples-of events (* 20 ms))
          t0 (tl/feed (tl/timeline) events)
          pieces (loop [t t0 acc [] [edge & more] (map #(* % 0.7 ms) (range 1 30))]
                   (if (and edge (<= edge (* 20 ms)))
                     (let [[t s] (tl/advance t (long edge))] (recur t (into acc (rows s)) more))
                     (into acc (rows (second (tl/advance t (* 20 ms)))))))]
      (is (= (rows whole) pieces))))
  (testing "it only goes forward"
    (let [[t _] (tl/advance (tl/timeline) (* 5 ms))]
      (is (thrown? clojure.lang.ExceptionInfo (tl/advance t ms))))))
