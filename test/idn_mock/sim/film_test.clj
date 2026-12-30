(ns idn-mock.sim.film-test
  "What the film says of its frames for a trace: how early they came, and
   when their first scan started."
  (:require [clojure.test :refer [deftest is]]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.timeline :as timeline]))

(def ^:private ms 1000000)

(def ^:private scene
  (scene/parse "{:camera {:resolution [64 36]}
                 :projectors [{:name \"Beam\" :unit {:name \"U\"} :position [0 3 0]}]}"))

(def ^:private still [[0.0 0.0 0 0 0] [0.0 0.0 1 1 1]])

(defn- frame [at]
  {:type :frame :fixture ["U" 1] :ns (* (long at) ms) :points still :duration-us 10000})

(defn- draw [f from to]
  (first (film/frame-at f (* (long from) ms) (* (long to) ms) 0)))

(deftest margins-test
  (let [f (film/film scene [] 0 {:lookahead-ns 0 :chunk-ns ms})]
    (is (= [{:fixture ["U" 1] :ns 0 :playing? false}] (film/margins f [(frame 0)])) "a scanner that isn't playing needs nothing by a time")
    (let [f (draw (film/feed f [(frame 0)]) 0 20)
          reach (get-in f [:tracks 0 :tl :t])]
      (is (= 10 (quot (long (get-in f [:tracks 0 :tl :t0])) ms)) "scans 10 ms long: the second began at 10, the third begins at 20")
      (is (= [[25 false] [11 false] [10 true] [5 true]]
             (map (fn [{:keys [left-ns late?]}] [(quot (+ (long left-ns) (long reach)) ms) late?])
                  (film/margins f [(frame 25) (frame 11) (frame 10) (frame 5)])))
          "each measured from what is worked out, and late when the scan it could have been in has begun"))))

(deftest a-late-frame-is-one-that-changes-the-picture-test
  (let [draw-to-17 (fn [events] (draw (film/film scene events 0 {:lookahead-ns 0 :chunk-ns ms}) 0 17))
        moved (assoc (frame 13) :points [[0.5 0.0 0 0 0] [0.5 0.0 1 1 1]])
        then (fn [f] (vec (:x (second (timeline/advance (get-in f [:tracks 0 :tl]) (* 60 ms))))))
        f (draw-to-17 [(frame 0)])]
    (is (= [[false true]] (map (juxt :late? (comp neg? long :left-ns)) (film/margins f [moved]))) "past what was worked out, not late")
    (is (= (then (draw-to-17 [(frame 0) moved])) (then (film/feed f [moved]))) "it's scanned as if it had been there")))

(deftest take-begun-test
  (let [events [(frame 0) (frame 12)]
        play (fn [opts] (draw (film/film scene events 0 (merge {:lookahead-ns 0 :chunk-ns ms} opts)) 0 35))
        [f begun] (film/take-begun (play {:trace? true}))]
    (is (= [[["U" 1] 0 0] [["U" 1] (* 12 ms) (* 20 ms)]] begun)
        "each frame once, however often it is drawn again; the second waits for the first's end")
    (is (= [] (second (film/take-begun f))) "taken")
    (is (= [] (second (film/take-begun (play {})))) "nothing kept unless asked")))

(deftest tracing-changes-no-sample-test
  (let [events [(frame 0) (frame 12) (frame 14) (frame 31)]
        samples (fn [opts] (let [{:keys [n t x y r g b]} (timeline/samples-of events (* 60 ms) opts)]
                             [n (vec t) (vec x) (vec y) (vec r) (vec g) (vec b)]))]
    (is (= (samples {}) (samples {:trace? true})))))
