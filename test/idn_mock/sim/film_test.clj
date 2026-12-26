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
    (is (= [] (film/margins f [(frame 0)])) "a scanner that isn't playing needs nothing by a time")
    (let [f (draw (film/feed f [(frame 0)]) 0 20)
          reach (get-in f [:tracks 0 :tl :t])]
      (is (= [["Beam" (* 25 ms) (- (* 25 ms) (long reach))] ["Beam" (* 5 ms) (- (* 5 ms) (long reach))]]
             (film/margins f [(frame 25) (frame 5)]))
          "how long after the scanner's time each came, negative when late"))))

(deftest take-begun-test
  (let [events [(frame 0) (frame 12)]
        play (fn [opts] (draw (film/film scene events 0 (merge {:lookahead-ns 0 :chunk-ns ms} opts)) 0 35))
        [f begun] (film/take-begun (play {:trace? true}))]
    (is (= [["Beam" 0 0] ["Beam" (* 12 ms) (* 20 ms)]] begun)
        "each frame once, however often it is drawn again; the second waits for the first's end")
    (is (= [] (second (film/take-begun f))) "taken")
    (is (= [] (second (film/take-begun (play {})))) "nothing kept unless asked")))

(deftest tracing-changes-no-sample-test
  (let [events [(frame 0) (frame 12) (frame 14) (frame 31)]
        samples (fn [opts] (let [{:keys [n t x y r g b]} (timeline/samples-of events (* 60 ms) opts)]
                             [n (vec t) (vec x) (vec y) (vec r) (vec g) (vec b)]))]
    (is (= (samples {}) (samples {:trace? true})))))
