(ns e2e.report
  "Where a frame's time went, from the Flight Recorder files dev/e2e/run.sh
   leaves: laser-show's (app.jfr) and sim preview's (sim.jfr), recorded on
   one machine, so on one System/nanoTime.

     clojure -M:e2e-report DIR            print DIR's report, write DIR/summary.edn
     clojure -M:e2e-report compare A B    two runs' summaries side by side

   An event is a map of its fields, times in ns. The JVM's own events are put
   on nanoTime through the emittedNs of ours nearest in time."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [java.nio.file Path]
           [java.time Instant]
           [java.util ArrayList Arrays Random]
           [jdk.jfr.consumer RecordedEvent RecordingFile]))

(set! *warn-on-reflection* true)

;; Reading

(defn- epoch-ns ^long [^Instant i]
  (+ (* 1000000000 (.getEpochSecond i)) (.getNano i)))

(defrecord Tick [tick startNs publishedNs])
(defrecord Render [renderNs points])
(defrecord Send [projector tick takenNs sentNs])
(defrecord Packet [projector tick fromPort sequence encodeNs socketNs sentNs])
(defrecord Arrival [fixture fromPort sequence points arrivedNs decodedNs])
(defrecord Fed [fixture arrivedNs takenNs playing leftNs late])
(defrecord Scan [fixture arrivedNs scanNs])
(defrecord Drawn [render startNs windowEndNs geometryNs gpuStartNs submittedNs imageNs])
(defrecord Shown [render shownNs])

(def ^:private kinds
  {"laser_show.Tick" [:ticks map->Tick] "laser_show.Render" [:renders map->Render]
   "laser_show.Send" [:sends map->Send] "laser_show.IdnPacket" [:packets map->Packet]
   "idn_mock.Arrival" [:arrivals map->Arrival] "idn_mock.Fed" [:fed map->Fed] "idn_mock.Scan" [:scans map->Scan]
   "idn_mock.Drawn" [:drawn map->Drawn] "idn_mock.Shown" [:shown map->Shown]})

(defn- record-fields
  "The fields of a record that make-record fills."
  [make-record]
  (mapv (fn [k] [k (name k)]) (keys (make-record {}))))

(defn on-nano-time
  "The function that puts an epoch time in ns on nanoTime, from anchors,
   [epoch-ns nano-ns] in any order: by the nearest at or before it, since the
   two clocks drift apart."
  [anchors]
  (let [sorted (sort-by first anchors)
        times (long-array (map first sorted))
        offsets (long-array (map (fn [[e n]] (- (long e) (long n))) sorted))]
    (fn [^long epoch]
      (let [i (Arrays/binarySearch times epoch)
            i (if (neg? i) (max 0 (- (- i) 2)) i)]
        (- epoch (aget offsets i))))))

(defn read-recording
  "The events of a .jfr file: {:ticks :sends … (kinds) in time order, :pauses
   [{:start-ns :end-ns :why}]}."
  [file]
  (let [rows (into {} (map (fn [[k _]] [k (ArrayList.)])) (vals kinds))
        fields (update-vals kinds (fn [[_ make]] (record-fields make)))
        anchors (ArrayList.) pauses (ArrayList.) causes (volatile! {})]
    (with-open [f (RecordingFile. (Path/of (str file) (make-array String 0)))]
      (while (.hasMoreEvents f)
        (let [^RecordedEvent e (.readEvent f)
              event-name (.getName (.getEventType e))]
          (if-let [[k make] (get kinds event-name)]
            (let [^ArrayList out (get rows k)]
              (.add out (make (into {} (map (fn [[field ^String n]] [field (.getValue e n)])) (get fields event-name))))
              (.add anchors [(epoch-ns (.getStartTime e)) (.getLong e "emittedNs")]))
            (case event-name
              "jdk.GarbageCollection" (vswap! causes assoc (.getValue e "gcId") (str (.getString e "name") ", " (.getString e "cause")))
              "jdk.GCPhasePause" (.add pauses [(epoch-ns (.getStartTime e)) (epoch-ns (.getEndTime e)) (.getValue e "gcId")])
              nil)))))
    (when (empty? anchors)
      (throw (ex-info (str file " has none of our events: was the program recorded?") {:file (str file)})))
    (let [nano (on-nano-time anchors)
          order {:ticks :startNs :sends :takenNs :packets :socketNs :arrivals :arrivedNs :fed :arrivedNs :scans :arrivedNs
                 :drawn :windowEndNs}]
      (-> (into {} (map (fn [[k v]] [k (if-let [by (order k)] (vec (sort-by by v)) (vec v))])) rows)
          (assoc :pauses (vec (sort-by :start-ns (for [[from to id] pauses]
                                                   {:start-ns (nano from) :end-ns (nano to)
                                                    :why (get @causes id "unnamed")}))))))))

;; Following frames

(defn- first-at-or-after
  "The index of the first of times (sorted) at or after t."
  ^long [^longs times ^long t]
  (loop [lo 0 hi (alength times)]
    (if (< lo hi)
      (let [mid (quot (+ lo hi) 2)]
        (if (< (aget times mid) t) (recur (inc mid) hi) (recur lo mid)))
      lo)))

(def ^:private ^:const trip-ns
  ;; A packet's sequence number comes round again after 65536: past this it's
  ;; another packet's arrival
  2000000000)

(defn follow
  "Each frame laser-show sent, once per tick and projector, from its tick to
   its image: [row …], a row {:tick :packet :arrival :fed :scan :drawn} with
   what was found of it. A frame lost, replaced before it was scanned, or
   not drawn yet lacks the rest. Two lasers' frames may arrive at one ns, so
   a frame is known by its fixture and its arrival."
  [{:keys [ticks packets]} {:keys [arrivals fed scans drawn]}]
  (let [tick-of (into {} (map (juxt :tick identity)) ticks)
        arrived (update-vals (group-by (juxt :fromPort :sequence) arrivals)
                             (fn [as] [(long-array (map :arrivedNs as)) as]))
        its (juxt :fixture :arrivedNs)
        fed-of (into {} (map (juxt its identity)) fed)
        scan-of (into {} (map (juxt its identity)) scans)
        window-ends (long-array (map :windowEndNs drawn))
        seen (volatile! (transient #{}))]
    (into []
          (keep (fn [{:keys [tick projector socketNs] :as p}]
                  (let [k [projector tick]]
                    (when (and (tick-of tick) (not (contains? @seen k)))
                      (vswap! seen conj! k)
                      (let [[^longs times as] (arrived [(:fromPort p) (:sequence p)])
                            i (if times (first-at-or-after times socketNs) 0)
                            a (when (and times (< i (alength times)) (< (- (aget times i) (long socketNs)) (long trip-ns)))
                                (nth as i))
                            f (when a (fed-of (its a)))
                            scan (when f (scan-of (its a)))
                            ;; The first image whose shutter closed after the scan started
                            j (if scan (first-at-or-after window-ends (inc (long (:scanNs scan)))) 0)
                            d (when (and scan (< j (count drawn))) (nth drawn j))]
                        {:tick (tick-of tick) :packet p :arrival a :fed f :scan scan :drawn d})))))
          packets)))

(def stages
  "[label (row → ns)] for each stage of a frame that was drawn, in order.
   They add up to total-of."
  [["tick: render, compose, publish" (fn [{:keys [tick]}] (- (:publishedNs tick) (:startNs tick)))]
   ["wake the output thread" (fn [{:keys [tick send packet]}] (- (or (:takenNs send) (:encodeNs packet)) (:publishedNs tick)))]
   ["calibrate, safety, sanitize" (fn [{:keys [send packet]}] (- (:encodeNs packet) (or (:takenNs send) (:encodeNs packet))))]
   ["encode the packet" (fn [{:keys [packet]}] (- (:socketNs packet) (:encodeNs packet)))]
   ["socket to the receiving thread" (fn [{:keys [packet arrival]}] (- (:arrivedNs arrival) (:socketNs packet)))]
   ["queue and decode" (fn [{:keys [arrival]}] (- (:decodedNs arrival) (:arrivedNs arrival)))]
   ["wait for the render loop" (fn [{:keys [arrival fed]}] (- (:takenNs fed) (:decodedNs arrival)))]
   ["held in the scanner (--latency-ms)" (fn [{:keys [fed drawn]}] (- (max (:startNs drawn) (:takenNs fed)) (:takenNs fed)))]
   ["scanner and beam geometry" (fn [{:keys [fed drawn]}] (- (:geometryNs drawn) (max (:startNs drawn) (:takenNs fed))))]
   ["wait for the GPU's thread" (fn [{:keys [drawn]}] (- (:gpuStartNs drawn) (:geometryNs drawn)))]
   ["pack, upload, submit" (fn [{:keys [drawn]}] (- (:submittedNs drawn) (:gpuStartNs drawn)))]])

(defn total-of
  "A drawn frame's time from its tick to the GPU having it, in ns."
  [{:keys [tick drawn]}]
  (- (:submittedNs drawn) (:startNs tick)))

(defn- with-sends
  "rows with the send each packet was part of."
  [rows sends]
  (let [send-of (into {} (map (juxt (juxt :projector :tick) identity)) (rseq (vec sends)))]
    (mapv (fn [{:keys [packet] :as row}] (assoc row :send (send-of [(:projector packet) (:tick packet)]))) rows)))

;; Numbers

(defn dist
  "{:n :min :p50 :p95 :p99 :p99.9 :max :mean} of ns, in ms; nil of none."
  [xs]
  (let [a (double-array xs) n (alength a)]
    (when (pos? n)
      (Arrays/sort a)
      (let [ms (fn [x] (/ (Math/round (/ (double x) 1e3)) 1e3))
            q (fn [p] (ms (aget a (min (dec n) (int (* (double p) n))))))]
        {:n n :mean (ms (/ (areduce a i acc 0.0 (+ acc (aget a i))) n))
         :min (ms (aget a 0)) :p50 (q 0.5) :p95 (q 0.95) :p99 (q 0.99) :p99.9 (q 0.999) :max (ms (aget a (dec n)))}))))

(defn- gaps [times]
  (map (fn [[a b]] [a b]) (partition 2 1 times)))

(defn overlap
  "How long of [from, to) the pauses (sorted, none overlapping) covered, in
   ns, and why: [ns why-of-the-longest]."
  [{:keys [^longs starts pauses]} ^long from ^long to]
  (loop [i (max 0 (dec (first-at-or-after starts from))) total 0 longest 0 why nil]
    (if (and (< i (alength starts)) (< (aget starts i) to))
      (let [p (nth pauses i)
            o (max 0 (- (min to (long (:end-ns p))) (max from (long (:start-ns p)))))]
        (if (> o longest)
          (recur (inc i) (+ total o) o (:why p))
          (recur (inc i) (+ total o) longest why)))
      [total why])))

(defn pause-index [pauses]
  {:pauses (vec pauses) :starts (long-array (map :start-ns pauses))})

;; Why it was late

(def ^:private ^:const near-ns
  ;; How long before a late moment something may have caused it
  20000000)

(def ^:private ^:const enough-ns
  ;; A pause this long is a cause
  1000000)

(def ^:private chance-shifts
  ;; The same question asked of other times in the run: how often would a
  ;; cause be there with nothing to do with it. Many, and none a round
  ;; number: what recurs in step with the frames would be met always or never
  (let [r (Random. 1)]
    (vec (repeatedly 200 #(* (if (.nextBoolean r) 1 -1) (+ 1000000000 (long (* 14e9 (.nextDouble r)))))))))

(defn- paused?
  [index from to]
  (<= (long enough-ns) (long (first (overlap index from to)))))

(defn moments
  "The worst of xs (maps with :at-ns and :ns), one a second: those over
   threshold ns, each the worst of its run of late ones."
  [xs ^long threshold]
  (->> xs
       (filter #(> (long (:ns %)) threshold))
       (sort-by :at-ns)
       (reduce (fn [acc x]
                 (let [prev (peek acc)]
                   (cond
                     (or (nil? prev) (> (- (long (:at-ns x)) (long (:last-ns prev))) 1000000000)) (conj acc (assoc x :last-ns (:at-ns x)))
                     (> (long (:ns x)) (long (:ns prev))) (conj (pop acc) (assoc x :last-ns (:at-ns x)))
                     :else (conj (pop acc) (assoc prev :last-ns (:at-ns x))))))
               [])))

(defn explain
  "ms (moments, each with :from-ns and :to-ns, when it lost its time) with a
   :cause each. causes is [[cause (moment → truthy)] …], the first that holds
   named; :unknown when none does. Returns {:moments :counts :chance},
   :chance {cause n}: how many of as many moments at other times of run,
   [from-ns to-ns], would be given that cause; nil when the run is too short
   to say."
  [ms [run-from run-to] causes]
  (let [cause-of (fn [m] (or (some (fn [[cause holds?]] (when (holds? m) cause)) causes) :unknown))
        found (mapv #(assoc % :cause (cause-of %)) ms)
        ;; About 20 of the moments are asked about, 200 times each
        shifted (for [m (take-nth (max 1 (quot (count ms) 20)) ms) d chance-shifts
                      :let [m (-> m (update :from-ns + d) (update :to-ns + d))]
                      :when (and (<= run-from (:from-ns m)) (<= (:to-ns m) run-to))]
                  m)
        asked (count shifted)]
    {:moments found
     :counts (frequencies (map :cause found))
     :chance (when (pos? asked)
               (update-vals (frequencies (map cause-of shifted))
                            (fn [n] (/ (Math/round (* 10.0 (count ms) (/ n (double asked)))) 10.0))))}))

(defn buffer-spikes
  "The moments a frame reached its scanner with more than threshold-ns of the
   buffer used, and why."
  [fed arrivals drawn sim-pauses run latency-ns threshold-ns]
  (let [slow (long-array (sort (map :arrivedNs (filter #(> (- (:decodedNs %) (:arrivedNs %)) 2000000) arrivals))))
        starts (long-array (sort (map :startNs drawn)))
        usual (long (* 1e6 (double (or (:p50 (dist (map (fn [[a b]] (- (long b) (long a))) (gaps starts)))) 0))))
        ms (moments (for [{:keys [arrivedNs takenNs leftNs fixture]} fed]
                      {:at-ns arrivedNs :ns (- (long latency-ns) (long leftNs)) :fixture fixture
                       :from-ns (- (long arrivedNs) (long near-ns)) :to-ns takenNs})
                    threshold-ns)]
    (explain ms run
             [[:gc-sim (fn [{:keys [from-ns to-ns]}] (paused? sim-pauses from-ns to-ns))]
              [:decode-late (fn [{:keys [from-ns to-ns]}]
                              (let [i (first-at-or-after slow from-ns)]
                                (and (< i (alength slow)) (<= (aget slow i) (long to-ns)))))]
              [:render-late (fn [{:keys [from-ns to-ns]}]
                              (let [i (first-at-or-after starts from-ns)]
                                (some (fn [^long j] (and (< 0 j (alength starts)) (<= (aget starts (dec j)) (long to-ns))
                                                         (> (- (aget starts j) (aget starts (dec j))) (* 1.5 usual))))
                                      [i (inc i) (+ i 2)])))]])))

(defn arrival-spikes
  "The gaps between a projector's packets longer than one and a half of the
   usual, as the mock got them, and why. No buffer covers them."
  [arrivals ticks sends app-pauses sim-pauses run]
  (let [by (vals (group-by (juxt :fixture :fromPort) arrivals))
        spans (mapcat (fn [as] (map (fn [[a b]] {:at-ns b :ns (- (long b) (long a)) :from-ns a :to-ns b}) (gaps (map :arrivedNs as)))) by)
        usual (long (* 1e6 (double (or (:p50 (dist (map :ns spans))) 0))))
        late? (fn [times] (let [times (long-array (sort times))]
                            (fn [{:keys [from-ns to-ns]}]
                              (loop [i (max 1 (first-at-or-after times (- (long from-ns) 5000000)))]
                                (when (and (< i (alength times)) (<= (aget times (dec i)) (long to-ns)))
                                  (or (> (- (aget times i) (aget times (dec i))) (* 1.4 usual)) (recur (inc i))))))))
        send-late (update-vals (group-by :tick sends) (fn [ss] (reduce max (map #(- (long (:sentNs %)) (long (:takenNs %))) ss))))
        ordered (long-array (sort (map :takenNs sends)))
        by-time (vec (sort-by :takenNs sends))]
    (explain (moments spans (long (* 1.5 usual))) run
             [[:gc-app (fn [{:keys [from-ns to-ns]}] (paused? app-pauses from-ns to-ns))]
              [:tick-late (late? (map :startNs ticks))]
              [:send-late (fn [{:keys [from-ns to-ns]}]
                            (loop [i (first-at-or-after ordered from-ns)]
                              (when (and (< i (alength ordered)) (< (aget ordered i) (long to-ns)))
                                (or (> (long (get send-late (:tick (nth by-time i)) 0)) 5000000) (recur (inc i))))))]
              [:gc-sim (fn [{:keys [from-ns to-ns]}] (paused? sim-pauses from-ns to-ns))]])))

(defn image-spikes
  "The gaps between images longer than one and a half of the usual, and
   why."
  [drawn sim-pauses run]
  (let [spans (map (fn [[a b]] {:at-ns b :ns (- (long b) (long a)) :from-ns a :to-ns b}) (gaps (sort (map :imageNs drawn))))
        usual (long (* 1e6 (double (or (:p50 (dist (map :ns spans))) 0))))]
    (explain (moments spans (long (* 1.5 usual))) run
             [[:gc-sim (fn [{:keys [from-ns to-ns]}] (paused? sim-pauses from-ns to-ns))]])))

;; The report

(defn missed
  "How many are missing from gaps, in ns: a gap of three of the usual is
   two."
  [gap-ns]
  (let [usual (* 1e6 (double (or (:p50 (dist gap-ns)) 0)))]
    (if (pos? usual)
      (reduce + (map #(max 0 (dec (Math/round (/ (double %) usual)))) gap-ns))
      0)))

(defn- since [k from-ns to-ns rows]
  (filterv #(<= (long from-ns) (long (k %)) (long to-ns)) rows))

(defn summary
  "What the two recordings say, leaving out the first warm-up-s: plain data,
   ms. meta is kept as it is ({:latency-ms …} is needed)."
  [app sim {:keys [latency-ms warm-up-s] :as meta}]
  (let [from (+ (long (:socketNs (first (:packets app)))) (* 1000000000 (long warm-up-s)))
        to (- (long (:socketNs (peek (:packets app)))) 500000000)
        packets (since :socketNs from to (:packets app))
        rows (with-sends (follow (assoc app :packets packets) sim) (:sends app))
        drawn-rows (filterv :drawn rows)
        fed (filterv #(= 1 (:playing %)) (since :arrivedNs from to (:fed sim)))
        arrivals (since :arrivedNs from to (:arrivals sim))
        images (since :startNs from to (:drawn sim))
        ticks (since :startNs from to (:ticks app))
        sends (since :takenNs from to (:sends app))
        latency-ns (* 1000000 (long latency-ms))
        used (map #(- latency-ns (long (:leftNs %))) fed)
        sim-pauses (since :start-ns from to (:pauses sim)) app-pauses (since :start-ns from to (:pauses app))
        sim-index (pause-index (:pauses sim)) app-index (pause-index (:pauses app))
        between (fn [times] (map (fn [[a b]] (- (long b) (long a))) (gaps times)))
        arrival-gaps (mapcat (fn [as] (between (map :arrivedNs as))) (vals (group-by (juxt :fixture :fromPort) arrivals)))
        image-gaps (between (sort (map :imageNs images)))
        undrawn (filter #(and (:arrival %) (not (:drawn %))) rows)
        empty-frame? (fn [row] (< (long (:points (:arrival row))) 2))
        shown (into {} (map (juxt :render :shownNs)) (:shown sim))
        spike (fn [{:keys [moments] :as e}]
                (-> (assoc e :count (count moments)
                           :worst (mapv (fn [m] {:at-min (/ (Math/round (/ (- (long (:at-ns m)) from) 6e8)) 100.0)
                                                 :ms (/ (Math/round (/ (long (:ns m)) 1e4)) 100.0) :cause (:cause m)})
                                        (take 12 (sort-by (comp - :ns) moments))))
                    (dissoc :moments)))
        why (fn [pauses] (->> (group-by :why pauses)
                              (map (fn [[w ps]] {:why w :pauses (dist (map #(- (long (:end-ns %)) (long (:start-ns %))) ps))}))
                              (sort-by (comp - :n :pauses)) vec))]
    (assoc meta
           :minutes (/ (Math/round (/ (- to from) 6e8)) 100.0)
           :frames {:sent (count rows) :lost (count (remove :arrival rows)) :drawn (count drawn-rows)
                    :empty (count (filter empty-frame? undrawn)) :not-drawn (count (remove empty-frame? undrawn))}
           :total (dist (map total-of drawn-rows))
           :stages (mapv (fn [[label f]] [label (dist (map f drawn-rows))]) stages)
           :after {:image (dist (map (fn [{:keys [drawn]}] (- (long (:imageNs drawn)) (long (:submittedNs drawn)))) drawn-rows))
                   :window (dist (keep (fn [{:keys [render imageNs]}] (when-let [s (shown render)] (- (long s) (long imageNs)))) images))}
           :buffer {:left (dist (map :leftNs fed)) :used (dist used)
                    :late (count (filter #(= 1 (:late %)) fed))
                    :needed-more-than (into (sorted-map) (map (fn [ms] [ms (count (filter #(> (long %) (* 1000000 (long ms))) used))]))
                                   [5 8 10 12 15 20 25 30 40])}
           :gaps {:ticks (dist (between (map :startNs ticks))) :arrivals (dist arrival-gaps) :images (dist image-gaps)}
           :missed {:arrivals (missed arrival-gaps) :images (missed image-gaps)}
           :spikes {:buffer (spike (buffer-spikes fed arrivals images sim-index [from to] latency-ns 8000000))
                    :arrivals (spike (arrival-spikes arrivals ticks sends app-index sim-index [from to]))
                    :images (spike (image-spikes images sim-index [from to]))}
           :pauses {:sim (why sim-pauses) :app (why app-pauses)})))

(def ^:private columns [:mean :p50 :p95 :p99 :p99.9 :max])

(defn- line [label d]
  (str (format "  %-36s" label)
       (if d (str/join (map #(format "%9.2f" (double (get d %))) columns)) "        -")))

(defn- spikes-text [title {:keys [count counts chance worst]}]
  (str title ": " count
       (when (pos? (long count))
         (str "\n  cause (and how many by chance): "
              (str/join ", " (map (fn [[c n]] (str (name c) " " n (when (and chance (not= :unknown c)) (format " (%.1f)" (double (get chance c 0.0))))))
                                  (sort-by (comp - val) counts)))
              "\n  worst: " (str/join ", " (map (fn [{:keys [at-min ms cause]}] (format "%.1f ms @ %.2f min (%s)" ms at-min (name cause))) (take 6 worst)))))))

(defn text
  "A summary as lines to read."
  [{:keys [frames total stages after buffer gaps missed spikes pauses minutes latency-ms] :as s}]
  (str/join "\n"
            (concat
             [(str "\n" (:tag s) ": " (:lasers s) " laser(s), --latency-ms " latency-ms ", " minutes " min measured after "
                   (:warm-up-s s) " s of warm-up")
              (str "Frames: " (:sent frames) " sent, " (:lost frames) " lost, " (:drawn frames) " drawn, "
                   (:empty frames) " empty, " (:not-drawn frames) " replaced or never drawn")
              (str (format "\n%-38s" "Tick to GPU, ms") (str/join (map #(format "%9s" (name %)) columns)))]
             (map (fn [[label d]] (line label d)) stages)
             [(line "TOTAL" total)
              (line "then: GPU draws, image comes back" (:image after))
              (line "then: image into the window" (:window after))
              (str "\nBuffer, ms (" latency-ms " set)")
              (line "used when a frame reaches its scanner" (:used buffer))
              (str "  least left " (get-in buffer [:left :min]) "; " (:late buffer) " of " (get-in buffer [:used :n]) " came too late for their scan")
              (str "  frames that used more than: " (str/join ", " (map (fn [[ms n]] (str ms " ms " n)) (:needed-more-than buffer))))
              "\nTime between, ms"
              (line "ticks" (:ticks gaps)) (line "a laser's packets arriving" (:arrivals gaps)) (line "images" (:images gaps))
              ""
              (spikes-text "Moments over 8 ms of the buffer used" (:buffer spikes))
              (str "Packets late by a frame or more, which no buffer covers: " (:arrivals missed))
              (spikes-text "Moments with a packet late by half a frame" (:arrivals spikes))
              (str "Images missed: " (:images missed))
              (spikes-text "Moments with an image late by half a frame" (:images spikes))
              "\nGarbage collection pauses, ms"]
             (for [[who ps] pauses {:keys [why pauses]} ps]
               (format "  %-4s %6d × p50 %.2f, max %.2f  %s" (name who) (:n pauses) (:p50 pauses) (:max pauses) why)))))

(defn compare-text
  "Two summaries side by side: p50, p99 and max."
  [a b]
  (let [ks [:p50 :p99 :max]
        row (fn [label x y]
              (str (format "%-38s" label)
                   (str/join (for [k ks] (format "%9s → %-8s" (if x (format "%.2f" (double (k x))) "-") (if y (format "%.2f" (double (k y))) "-"))))))
        plain (fn [label x y] (format "%-38s%9s → %s" label x y))
        settings (fn [s] (select-keys s [:lasers :latency-ms :minutes :warm-up-s :machine :java :app-commit :mock-commit :sim-opts :headless?]))
        [sa sb] (map settings [a b])]
    (str/join "\n"
              (concat
               [(str (:tag a) " → " (:tag b))]
               (for [k (keys sa) :when (not= (sa k) (sb k))] (str "  " (name k) ": " (sa k) " → " (sb k)))
               [(str (format "%-38s" "ms") (str/join (map #(format "%-21s" (str "      " (name %))) ks)))]
               (map (fn [[label d] [_ e]] (row label d e)) (:stages a) (:stages b))
               [(row "TOTAL" (:total a) (:total b))
                (row "buffer used" (get-in a [:buffer :used]) (get-in b [:buffer :used]))
                (row "time between a laser's packets" (get-in a [:gaps :arrivals]) (get-in b [:gaps :arrivals]))
                (row "time between images" (get-in a [:gaps :images]) (get-in b [:gaps :images]))
                (plain "late frames" (get-in a [:buffer :late]) (get-in b [:buffer :late]))
                (plain "moments over 8 ms of buffer" (get-in a [:spikes :buffer :count]) (get-in b [:spikes :buffer :count]))
                (plain "packets late by a frame or more" (get-in a [:missed :arrivals]) (get-in b [:missed :arrivals]))
                (plain "images missed" (get-in a [:missed :images]) (get-in b [:missed :images]))
                (plain "the simulator's GC pauses" (reduce + (map (comp :n :pauses) (get-in a [:pauses :sim])))
                       (reduce + (map (comp :n :pauses) (get-in b [:pauses :sim]))))]))))

(defn- read-edn [dir file] (edn/read-string (slurp (io/file dir file))))

(defn -main [& args]
  (if (= "compare" (first args))
    (println (compare-text (read-edn (nth args 1) "summary.edn") (read-edn (nth args 2) "summary.edn")))
    (let [dir (first args)
          s (summary (read-recording (io/file dir "app.jfr")) (read-recording (io/file dir "sim.jfr")) (read-edn dir "run.edn"))]
      (spit (io/file dir "summary.edn") (with-out-str (pprint/pprint s)))
      (println (text s))))
  (shutdown-agents))
