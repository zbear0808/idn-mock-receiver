(ns idn-mock.sim.light-test
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.light :as light]))

(defn- sphere-integral
  "The integral of f(cos theta) over the sphere, numerically."
  [f]
  (let [n 20000
        d (/ 2.0 n)]
    (* 2 Math/PI (reduce + (for [i (range n)] (* d (double (f (+ -1.0 (* d (+ 0.5 i)))))))))))

(deftest phase-test
  (testing "Henyey-Greenstein integrates to 1 over the sphere, for any g"
    (doseq [g [-0.5 0.0 0.3 0.75 0.9]]
      (is (< (Math/abs (- 1.0 (sphere-integral #(light/henyey-greenstein % g)))) 2e-3) (str "g " g))))
  (testing "and so does the two-lobe mix"
    (is (< (Math/abs (- 1.0 (sphere-integral #(light/phase % 0.75 0.1)))) 2e-3)))
  (testing "g > 0 scatters forward"
    (is (< 10 (/ (light/henyey-greenstein 1.0 0.75) (light/henyey-greenstein -1.0 0.75)))))
  (testing "the mix scatters more straight back than to the side, far less than forward"
    (is (< 2 (/ (light/phase -1.0 0.75 0.1) (light/phase 0.0 0.75 0.1)) 5))
    (is (< 10 (/ (light/phase 1.0 0.75 0.1) (light/phase -1.0 0.75 0.1)))))
  (testing "g 0 is the same every way, 1/(4 pi)"
    (is (< (Math/abs (- (/ 1 (* 4 Math/PI)) (light/henyey-greenstein 0.3 0.0))) 1e-12))))

(deftest colour-test
  (testing "the fit is close to the CIE 1931 table (530 nm: 0.1655 0.8620 0.0422)"
    (is (every? #(< (Math/abs (double %)) 0.03) (map - (light/cie-xyz 530) [0.1655 0.8620 0.0422]))))
  (testing "and at 640 nm (0.4479 0.1750 0.0000) and 460 nm (0.2908 0.0600 1.6692)"
    (is (every? #(< (Math/abs (double %)) 0.04) (map - (light/cie-xyz 640) [0.4479 0.1750 0.0])))
    (is (every? #(< (Math/abs (double %)) 0.08) (map - (light/cie-xyz 460) [0.2908 0.0600 1.6692]))))
  (testing "a 532 nm watt is green, and brighter to the eye than a 638 or 460 nm one"
    (let [[r g b] (light/linear-srgb 532)]
      (is (and (> g r) (> g b))))
    (let [y (fn [l] (second (light/cie-xyz l)))]
      (is (> (y 532) (* 3 (y 638))))
      (is (> (y 532) (* 10 (y 460))))))
  (testing "monochromatic light is outside sRGB"
    (is (some neg? (light/linear-srgb 532))))
  (testing "white is inside the lines' triangle: positive powers of 638, 532 and 460 nm mix to it"
    ;; Solve M p = (1 1 1) by Cramer's rule
    (let [m (light/colour-matrix {:r 638 :g 532 :b 460})
          col (fn [j] (subvec m (* 3 j) (* 3 (inc j))))
          det (fn [[a b c]] (let [[a0 a1 a2] a [b0 b1 b2] b [c0 c1 c2] c]
                              (- (+ (* a0 (- (* b1 c2) (* b2 c1))) (* b0 (- (* c1 a2) (* c2 a1))))
                                 (* c0 (- (* b1 a2) (* b2 a1))))))
          cols [(col 0) (col 1) (col 2)]
          d (det cols)
          powers (for [j (range 3)] (/ (det (assoc cols j [1.0 1.0 1.0])) d))]
      (is (every? pos? powers) (str "powers " (vec powers))))))

(deftest galvo-test
  (let [us 1000
        step (fn [tau]
               (let [g (light/galvo (* tau us))
                     n 400
                     t (long-array (for [i (range n)] (* i 10 us)))
                     x (double-array (cons 0.0 (repeat (dec n) 1.0)))
                     [ox] (g t x (double-array n) n)]
                 (fn [t-us] (aget ^doubles ox (quot t-us 10)))))]
    (testing "no time constant: the mirrors are where they're told"
      (is (= 1.0 ((step 0) 20))))
    (testing "a step: critically damped, it settles without overshoot"
      (let [at (step 100)]
        (is (< (at 110) 0.5) "a time constant after the step it's still well short")
        (is (< 0.95 (at 610)) "five time constants: 96% of the way")
        (is (< 0.99 (at 1000)))
        (is (every? #(<= (at %) 1.0000001) (range 0 4000 10)) "never past it")))
    (testing "its state carries from one call to the next"
      (let [g (light/galvo (* 100 us))
            [a] (g (long-array [0 (* 10 us)]) (double-array [0.0 1.0]) (double-array 2) 2)
            [b] (g (long-array [(* 300 us)]) (double-array [1.0]) (double-array 1) 1)]
        (is (= 0.0 (aget ^doubles a 1)) "at the second sample it had been told the first")
        (is (< 0.5 (aget ^doubles b 0) 1.0) "and later it is on its way")))))
