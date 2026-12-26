(ns e2e.report-test
  "The end-to-end report (dev/e2e/report.clj) on made-up recordings: 60
   frames a second from one laser, each step a known time after the last."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [e2e.report :as report]))

(def ^:private ms 1000000)
(def ^:private frame-ns 16666667)

(defn- frame
  "Frame i's events in each recording, its packet sent at its time in the
   run; decode-ms and left-ms as given."
  [i {:keys [decode-ms left-ms] :or {decode-ms 1 left-ms 25}}]
  (let [t (+ (* 1000 ms) (* i frame-ns))
        arrived (+ t (* 5 ms))
        taken (+ arrived (* (+ decode-ms 6) ms))
        start (+ taken (* 20 ms))]
    {:app {:ticks {:tick i :startNs t :publishedNs (+ t ms)}
           :sends {:projector "p0" :tick i :takenNs (+ t (* 2 ms)) :sentNs (+ t (* 4 ms))}
           :packets {:projector "p0" :tick i :fromPort 5000 :sequence (bit-and i 0xFFFF)
                     :encodeNs (+ t (* 3 ms)) :socketNs (+ t (* 4 ms)) :sentNs (+ t (* 4 ms))}}
     :sim {:arrivals {:unit "U0" :fromPort 5000 :sequence (bit-and i 0xFFFF) :arrivedNs arrived :decodedNs (+ arrived (* decode-ms ms))}
           :fed {:projector "P0" :arrivedNs arrived :takenNs taken :leftNs (* left-ms ms)}
           :scans {:projector "P0" :arrivedNs arrived :scanNs (- start (* 40 ms))}
           :drawn {:render i :startNs start :windowEndNs (- start (* 30 ms)) :geometryNs (+ start (* 2 ms))
                   :gpuStartNs (+ start (* 3 ms)) :submittedNs (+ start (* 5 ms)) :imageNs (+ start (* 9 ms))}
           :shown {:render i :shownNs (+ start (* 12 ms))}}}))

(defn- recordings
  "[app sim] of n frames, odd ones as odd ({i opts}) says, without the kinds
   lost ({i #{kind}}) names."
  [n & [{:keys [odd lost sim-pauses app-pauses]}]]
  (let [frames (map (fn [i] [i (frame i (get odd i {}))]) (range n))
        of (fn [side] (into {} (for [k (keys (side (second (first frames))))]
                                 [k (vec (for [[i f] frames :when (not (contains? (get lost i #{}) k))] (get-in f [side k])))])))]
    [(assoc (of :app) :pauses (vec app-pauses)) (assoc (of :sim) :pauses (vec sim-pauses))]))

(defn- summary [[app sim]]
  (report/summary app sim {:tag "t" :lasers 1 :latency-ms 30 :warm-up-s 0}))

(deftest stages-add-up-test
  (let [{:keys [stages total frames buffer after]} (summary (recordings 200))]
    (is (= {:sent 170 :lost 0 :drawn 170 :not-drawn 0} frames) "the last half second isn't counted: it may not be drawn yet")
    (is (= [1.0 1.0 1.0 1.0 1.0 1.0 6.0 20.0 2.0 1.0 2.0] (map (comp :p50 second) stages)))
    (is (= 37.0 (:mean total) (reduce + (map (comp :mean second) stages))))
    (is (= [4.0 3.0] [(:p50 (:image after)) (:p50 (:window after))]))
    (is (= [5.0 25.0 0] [(get-in buffer [:used :max]) (get-in buffer [:left :min]) (:late buffer)]))))

(deftest a-lost-frame-is-counted-test
  (let [{:keys [frames]} (summary (recordings 200 {:lost {20 #{:arrivals :fed :scans} 40 #{:scans}}}))]
    (is (= {:sent 170 :lost 1 :drawn 168 :not-drawn 1} frames) "one never came, one was replaced before it was scanned")))

(deftest a-sequence-number-that-comes-round-again-test
  (let [[app sim] (recordings 65700 {:lost {10 #{:arrivals}}})
        rows (report/follow app sim)]
    (is (nil? (:arrival (nth rows 10))) "the packet 65536 later has its number, 18 minutes on")
    (is (= (:socketNs (:packet (nth rows 65546))) (- (:arrivedNs (:arrival (nth rows 65546))) ms)))))

(deftest a-spike-names-its-pause-test
  (let [at (fn [i] (+ (* 1000 ms) (* i frame-ns)))
        run {:odd {100 {:left-ms 12} 300 {:left-ms 15} 500 {:left-ms -2 :decode-ms 4}}
             :sim-pauses [{:start-ns (- (at 100) (* 3 ms)) :end-ns (+ (at 100) (* 4 ms)) :why "G1New, Humongous"}]}
        {:keys [buffer spikes pauses]} (summary (recordings 700 run))]
    (is (= {:gc-sim 1 :unknown 1 :decode-late 1} (get-in spikes [:buffer :counts]))
        "a pause just before the first; the third was decoded late; nothing explains the second, so nothing is named")
    (is (= [32.0 18.0 15.0] (map :ms (get-in spikes [:buffer :worst]))))
    (is (= 1 (:late buffer)))
    (is (= {5 3 8 3 10 3 12 3 15 2 20 1 25 1 30 1 40 0} (:late-at buffer)) "what each smaller setting would have made late")
    (is (= [["G1New, Humongous" 1 7.0]] (map (juxt :why (comp :n :pauses) (comp :max :pauses)) (:sim pauses))))))

(deftest chance-is-said-test
  (let [run {:odd {600 {:left-ms 10}}
             :sim-pauses (for [i (range 2000)] {:start-ns (* i 10 ms) :end-ns (* (+ (* i 10) 2) ms) :why "often"})}
        {:keys [counts chance]} (get-in (summary (recordings 1200 run)) [:spikes :buffer])]
    (is (= {:gc-sim 1} counts))
    (is (< 0.9 (:count chance)) "pauses are everywhere, so finding one says nothing")))

(deftest late-packets-name-the-app-test
  (let [[app sim] (recordings 600)
        ;; Tick 200 came 14 ms late, with all it led to; tick 400's packet alone came late
        late (fn [rows i ks by] (update rows i (fn [r] (reduce #(update %1 %2 + (* by ms)) r ks))))
        app (-> app (update :ticks late 200 [:startNs :publishedNs] 14) (update :sends late 200 [:takenNs :sentNs] 14)
                (update :packets late 200 [:encodeNs :socketNs :sentNs] 14))
        sim (-> sim (update :arrivals late 200 [:arrivedNs :decodedNs] 14) (update :arrivals late 400 [:arrivedNs :decodedNs] 14))]
    (is (= {:tick-late 1 :unknown 1} (get-in (summary [app sim]) [:spikes :arrivals :counts])))
    (is (= {:gc-app 1 :unknown 1}
           (get-in (summary [(assoc app :pauses [{:start-ns (+ (* 1000 ms) (* 199.5 frame-ns)) :end-ns (+ (* 1000 ms) (* 200.5 frame-ns)) :why "z"}]) sim])
                   [:spikes :arrivals :counts])))))

(deftest clocks-that-drift-test
  (let [nano (report/on-nano-time [[1000 0] [2000 1000] [3100 2000]])]
    (is (= [500 1500 2050] (map nano [1500 2500 3150])) "by the anchor before it")
    (is (= -100 (nano 900)) "or the first")))

(deftest the-report-reads-test
  (let [a (summary (recordings 200)) b (assoc (summary (recordings 200 {:odd {50 {:left-ms -1}}})) :tag "u" :latency-ms 20)]
    (is (str/includes? (report/text a) "Frames: 170 sent, 0 lost, 170 drawn"))
    (let [t (report/compare-text a b)]
      (is (str/includes? t "latency-ms: 30 → 20"))
      (is (re-find #"late frames +0 → 1" t)))))
