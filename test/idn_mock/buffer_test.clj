(ns idn-mock.buffer-test
  "The buffer's bookkeeping, on made-up arrival times, and on a
   receiver."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.buffer :as buffer]
            [idn-mock.fx :as ui]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx])
  (:import [javafx.scene.control Spinner]))

(defn- ms [n] (long (* 1000000 (double n))))

(defn- play
  "A buffer of size ms after frames [arrival-ms timestamp-ms], each drawn in
   draw-ms."
  [size draw-ms arrivals]
  (reduce (fn [b [at ts]] (buffer/frame b (ms at) (* 1000 (long ts)) (* 1000 (long draw-ms))))
          (buffer/buffer size) arrivals))

(defn- steady
  "n frames 20 ms apart, frame i late by (late i) ms."
  [n late]
  (for [i (range n)] [(+ (* 20 i) (late i)) (* 20 i)]))

(deftest a-steady-sender-test
  (testing "frames that draw faster than they come are repeated, no underrun"
    (let [b (play 10 5 (steady 500 (constantly 0)))]
      (is (= 0 (:dry-count b)))
      (is (= 0 (:dropped b)))
      (is (= 0 (:dry-ns b)))
      (is (= (ms 10) (:spare b)) "each frame comes with the whole buffer left"))))

(deftest a-late-frame-test
  (testing "a frame may be as late as the buffer is long, at any frame rate"
    (doseq [every [8 20 33]
            :let [arrivals (for [i (range 100)] [(+ (* every i) (if (= i 50) 7 0)) (* every i)])]]
      (is (= 1 (:dry-count (play 6 1 arrivals))) (str every " ms apart"))
      (is (= 0 (:dry-count (play 7 1 arrivals))) (str every " ms apart")))))

(deftest a-stalled-sender-test
  (testing "a stall in the sender's own timestamps too is an underrun"
    (let [stall (fn [[at ts]] (if (>= ts 1000) [(+ at 200) (+ ts 200)] [at ts]))
          b (play 30 5 (map stall (steady 100 (constantly 0))))]
      (is (= 1 (:dry-count b)))
      ;; The last frame, at 980, is over at 1030; the next comes at 1200 and
      ;; waits for 30
      (is (= (ms 200) (:dry-ns b)) "dry until the next frame has waited")
      (is (= (ms 30) (:spare b)) "then full again"))
    (testing "one it can ride out isn't"
      (let [stall (fn [[at ts]] (if (>= ts 1000) [(+ at 50) (+ ts 50)] [at ts]))]
        (is (= 0 (:dry-count (play 60 5 (map stall (steady 100 (constantly 0)))))))))))

(deftest catching-up-test
  (testing "a sender that stalls, then sends what it owes at once, each frame stamped as it goes"
    (let [arrivals (for [i (range 300)] (let [at (if (<= 100 i 112) (+ 900 (* 0.1 (- i 100))) (* 8 i))] [at at]))
          b (reduce (fn [b [at ts]] (buffer/frame b (ms at) (long (* 1000 (double ts))) 1000)) (buffer/buffer 105) arrivals)]
      (is (= 0 (:dry-count b)) "100 ms late at most, so 105 ms rides it out")
      (is (< (ms 7.9) (:period b) (ms 8.1)))
      (is (< (ms 100) (:spare b) (ms 110)) "and it's as full as before"))))

(deftest overrun-test
  (testing "frames that take longer to draw than they come are dropped"
    (let [b (play 60 40 (steady 100 (constantly 0)))]
      (is (= 0 (:dry-count b)))
      (is (< 40 (:dropped b) 55) "about every other one")))
  (testing "a burst fills it to twice its size"
    (let [b (play 60 5 (concat (steady 50 (constantly 0)) (for [i (range 10)] [981 (+ 1000 (* 20 i))])))]
      (is (< (ms 120) (:spare b) (ms 141)))
      (is (pos? (:dropped b))))))

(deftest a-new-frame-rate-test
  (testing "a slower sender stops being an underrun once its rate is known"
    (let [slow (fn [n] (for [i (range 1 n)] [(+ 980 (* 100 i)) (+ 980 (* 100 i))]))
          at (fn [n] (:dry-count (play 20 5 (concat (steady 50 (constantly 0)) (slow n)))))]
      (is (pos? (at 20)))
      (is (= (at 20) (at 200))))))

(deftest timestamps-wrap-test
  (let [b (reduce (fn [b i] (buffer/frame b (ms (* 20 i)) (bit-and (+ 0xFFFFF000 (* 20000 (long i))) 0xFFFFFFFF) 5000))
                  (buffer/buffer 10) (range 100))]
    (is (= (ms 20) (:period b)))
    (is (= 0 (:dry-count b)))))

(deftest stop-test
  (let [b (play 30 5 (steady 50 (constantly 0)))]
    (is (= 0 (:dry-count (buffer/stop b))) "a close isn't an underrun")
    (is (= 1 (:dry-count (buffer/stop (buffer/advance b (ms 3000))))) "silence is")))

(deftest play-at-test
  (let [at (fn [size arrivals] (mapv (fn [n] (/ (:play-at (play size 5 (take n arrivals))) 1e6)) (range 1 (inc (count arrivals)))))]
    (testing "a steady sender's frames play one after another, the size after they came"
      (is (= [10.0 30.0 50.0 70.0] (at 10 (steady 4 (constantly 0))))))
    (testing "one that is late, but within the size, plays on time"
      (is (= [10.0 30.0 50.0 70.0 90.0] (at 10 (steady 5 #(if (= 3 %) 8 0))))))
    (testing "one later than that finds it dry, and plays once it has waited the size again"
      (is (= [10.0 30.0 50.0 95.0] (at 10 (steady 4 #(if (= 3 %) 25 0))))))
    (testing "one that finds it full doesn't play"
      (is (some neg? (at 60 (concat (steady 50 (constantly 0)) (for [i (range 10)] [981 (+ 1000 (* 20 i))]))))))))

(deftest shown-test
  (let [frames (reduce (fn [q [at p]] (buffer/queued q (ms at) p (ms (- at 25)))) buffer/no-frames [[10 :a] [30 :b] [50 :c]])
        at (fn [t] (buffer/shown {:points :newest :queued frames} (ms t)))]
    (is (= [:a :a :b :c :c] (map at [20 29.9 30 50 5000])) "the latest that is due, repeated until the next")
    (is (nil? (buffer/shown {:points :newest :queued (buffer/queued buffer/no-frames (ms 10) :a 0)} (ms 5)))
        "nothing before the first")
    (is (= :newest (buffer/shown {:points :newest} 0)) "without a buffer, as it arrives")
    (is (= [:c :d] (map :points (buffer/queued frames (ms 70) :d (ms 60)))) "those that are over go")))

(deftest a-receiver's-buffer-test
  (let [r (rx/start! {:buffer-ms 20})
        s (net/sender)
        stream #(some-> @(:streams r) first val)
        frame! (fn [sq] (net/send! s r (p/packet 0x40 sq (p/message {:ts (* 1000 (long sq)) :config {} :data (p/frame-samples p/square)}))))]
    (try
      (frame! 1)
      (is (rx/wait-for! #(some-> (:buffer (stream)) buffer/size-ms (= 20)) 2000))
      (testing "another size starts over with the next frame"
        (reset! (:buffer-size r) 50)
        (frame! 2)
        (is (rx/wait-for! #(= [50 0] ((juxt buffer/size-ms :active-ns) (:buffer (stream)))) 2000)))
      (testing "0 is none"
        (reset! (:buffer-size r) 0)
        (frame! 3)
        (is (rx/wait-for! #(and (= 3 (:frames (stream))) (nil? (:buffer (stream)))) 2000)))
      (testing "a silent sender's buffer runs dry"
        (reset! (:buffer-size r) 1)
        (frame! 4)
        (frame! 5)
        (is (rx/wait-for! #(= :timed-out (:closed? (stream))) 3000))
        (is (pos? (:dry-count (:buffer (stream))))))
      (is (= [] @(:errors r)))
      (finally (.close s) (rx/stop! r)))))

(deftest the-window's-control-test
  (ui/with-viewer [r {:name "Bench" :buffer-ms 20}]
    (ui/select! "Bench")
    (let [spinner (fn [] (ui/control "buffer-ms"))]
      (is (rx/wait-for! spinner 3000))
      (let [^Spinner sp (spinner)]
        (is (= 20 (ui/fx! #(.getValue sp))))
        (ui/fx! #(.increment sp 2))
        (is (= 30 @(:buffer-size r)))
        (testing "a new channel's canvas doesn't put it back"
          (let [s (net/sender)]
            (try
              (net/send! s r (p/frame-packet 1 0 0 [[0 0 0 0 0] [0.5 0.5 1 0 0]]))
              (is (rx/wait-for! #(some first (keys (ui/canvases))) 3000))
              (is (= 30 (ui/fx! #(.getValue sp))))
              (is (= 30 (buffer/size-ms (:buffer (val (first @(:streams r)))))))
              (ui/screenshot! "viewer-buffer.png")
              (finally (.close s)))))))))

(deftest lines-test
  (is (str/includes? (first (buffer/lines (play 30 5 (steady 50 (constantly 0))))) "buffer 30/30 ms")))
