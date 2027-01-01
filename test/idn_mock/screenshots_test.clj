(ns idn-mock.screenshots-test
  "The README's screenshots, taken on the headless platform: the viewer with
   streams arriving, and with a stream breaking the rules beside one that
   went dark. Each also checks the scene was drawn.

   They are saved to target/screenshots, or to the idn-mock.screenshots
   property's folder: clj -M:<platform>:test:screenshots writes docs/images."
  (:require [clojure.test :refer [deftest is]]
            [idn-mock.fx :as ui]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.viewer :as viewer]))

(defn- hue [^double h]
  (let [k (fn [n] (mod (+ n (* h 6.0)) 6.0))
        f (fn [n] (- 1.0 (max 0.0 (min (k n) (- 4.0 (k n)) 1.0))))]
    [(f 5.0) (f 3.0) (f 1.0)]))

(defn- shape
  "A dark move to the start, then n segments of f(t), t in 0..2π, coloured
   by colour(t)."
  [n f colour]
  (let [pts (for [i (range (inc n))]
              (let [t (* 2 Math/PI (/ i (double n)))]
                (into (f t) (colour t))))]
    (into [(into (vec (take 2 (first pts))) [0.0 0.0 0.0])] pts)))

(def ^:private rainbow-star
  (shape 240 (fn [t] (let [r (* 0.8 (+ 0.62 (* 0.38 (Math/cos (* 5 t)))))]
                       [(* r (Math/cos t)) (* r (Math/sin t))]))
         (fn [t] (hue (/ t (* 2 Math/PI))))))

(def ^:private lissajous
  (shape 300 (fn [t] [(* 0.8 (Math/sin (* 3 t))) (* 0.8 (Math/sin (* 2 t)))])
         (constantly [0.1 0.65 1.0])))

(def ^:private spiral
  (shape 200 (fn [t] (let [r (* 0.8 (/ t (* 2 Math/PI)))] [(* r (Math/cos (* 4 t))) (* r (Math/sin (* 4 t)))]))
         (constantly [0.2 1.0 0.3])))

(defn- stream!
  "Send n frames of points on channel from socket s, 60 a second, its
   sequence numbers from *seq."
  [s r *seq channel points n]
  (dotimes [i n]
    (net/send! s r (p/frame-packet (swap! *seq inc) channel (* (long i) 16667) points))
    (Thread/sleep 16)))

(defn- settle!
  "Wait for the canvases to draw what has arrived: they redraw on the pulse,
   so two pulses make sure one has run since."
  []
  (ui/pulses! 2))

(deftest streams-screenshot-test
  (ui/with-viewer [r {:name "Bench DAC"}]
    (let [scanner (net/sender)
          a (net/sender)
          *seq (atom 0)]
      (try
        ;; Discovery first, as laser-show's Scan does it
        (net/send! scanner r (byte-array [0x10 0 0 1]))
        (net/send! scanner r (byte-array [0x12 0 0 1]))
        (stream! a r *seq 0 rainbow-star 1)
        (stream! a r *seq 1 lissajous 1)
        (is (rx/wait-for! #(= 2 (count (ui/canvases))) 3000))
        (dotimes [_ 30]
          (net/send! a r (p/frame-packet (swap! *seq inc) 0 (* @*seq 8333) rainbow-star))
          (net/send! a r (p/frame-packet (swap! *seq inc) 1 (* @*seq 8333) lissajous))
          (Thread/sleep 16))
        (settle!)
        (is (every? #(> (ui/coloured-pixels %) 1000) (vals (ui/canvases))) "both shapes are drawn")
        (ui/screenshot! "viewer.png")
        (finally (.close scanner) (.close a))))))

(deftest problems-screenshot-test
  (ui/with-viewer [r {:name "Bench DAC"}]
    (let [good (net/sender)
          gone (net/sender)
          *good (atom 0)
          *gone (atom 0)
          lit-first (assoc-in spiral [0 2] 1.0)]
      (try
        ;; One sender breaks the rules: a lit first sample, and a sequence gap
        (stream! good r *good 0 lit-first 20)
        (swap! *good + 5)
        (stream! good r *good 0 lit-first 5)
        ;; The other sends a frame, then falls silent
        (stream! gone r *gone 0 lissajous 3)
        (let [gone-key ["127.0.0.1" (.getLocalPort gone) 0]]
          (is (rx/wait-for! #(get (ui/canvases) gone-key) 3000))
          ;; The first keeps its link alive while the second times out
          (is (rx/wait-for! (fn []
                              (stream! good r *good 0 lit-first 3)
                              (= :timed-out (get-in @(:streams r) [gone-key :closed?])))
                            3000))
          (settle!)
          (is (seq (get-in @(:streams r) [["127.0.0.1" (.getLocalPort good) 0] :problems])))
          (is (zero? (ui/coloured-pixels (get (ui/canvases) gone-key))) "the silent one is dark")
          (ui/screenshot! "viewer-problems.png"))
        (finally (.close good) (.close gone))))))

(deftest units-screenshot-test
  (ui/with-units-viewer [u [{:name "Stage left"} {:name "Stage right"}]]
    (let [[l r] (:units u)
          a (net/sender)
          ;; A connection to each unit, so a sequence of its own (Hello §6)
          *l (atom 0)
          *r (atom 0)]
      (try
        (dotimes [_ 30]
          (net/send! a l (p/frame-packet (swap! *l inc) 0 (* @*l 8333) rainbow-star))
          (net/send! a r (p/frame-packet (swap! *r inc) 0 (* @*r 8333) spiral))
          (net/send! a r (p/frame-packet (swap! *r inc) 1 (* @*r 8333) lissajous))
          (Thread/sleep 16))
        (is (every? #(= [] (rx/violations %)) (:units u)))
        (is (rx/wait-for! #(= 3 (count (ui/canvases))) 3000))
        (settle!)
        (is (every? #(> (ui/coloured-pixels %) 1000) (vals (ui/canvases))) "every shape is drawn")
        (ui/screenshot! "viewer-units.png")
        (finally (.close a))))))

(deftest captions-wrap-test
  (is (every? #(<= (count %) 56)
              (viewer/caption ["127.0.0.1" 50000 0]
                              {:problems [{:detail "the first sample is lit: it SHALL be invisible (Stream §6.2), and then some more words"}]}))))
