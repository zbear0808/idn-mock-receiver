(ns idn-mock.sim.timeline
  "A projector's scanner: which point it draws when, from the frames sent to
   it. Pure; the frames come from a recording (idn-mock.sim.replay) or, live,
   from the units.

   Discrete graphic mode, Stream §3.3: frames are drawn one after another, and
   a frame that started is finished. When it finishes, the newest frame that
   has arrived is next, and the older ones waiting are dropped (an overrun).
   With none newer, the last one is drawn again, unless its Once bit is set:
   then the scanners go home (0, 0) and wait for the next (§6.2, Once).

   Within a frame (§6.2): the first sample is the start point and invisible,
   and isn't counted in the timing, so of n samples, sample i (1 <= i < n) is
   drawn at t0 + i * duration / (n - 1). The remaining samples are the ends
   of the segments, each with its segment's colour. An empty frame voids the
   frame buffer: dark until the next. When a frame's start isn't where the
   scanners are (the end of the frame before, or of the same one repeated),
   the consumer inserts a hidden movement (§6.2), here a blanked move taking
   :blank-ns.

   A frame becomes available :latency-ns after it arrived. A :dark event
   (the channel closed, its link timed out) stops the output at once.

   Samples come out of advance in primitive arrays, {:n :t long[] :x :y :r :g
   :b double[]}, for the renderer: a time in ns, x and y in -1..1, colours in
   0..1.")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- frame-arrays
  "Points [[x y r g b] ...] as one double[] of 5 values a point."
  ^doubles [points]
  (let [n (count points)
        a (double-array (* 5 n))]
    (dotimes [i n]
      (let [p (nth points i)]
        (dotimes [j 5]
          (aset a (+ (* 5 i) j) (double (nth p j 0.0))))))
    a))

(defn timeline
  "A scanner with nothing to draw yet. opts:
   - :latency-ns - from arrival to available (default 0)
   - :blank-ns - a hidden movement's time (default 100 us)
   - :sample-ns - a sample's time when a frame gives no duration (default
     1/30000 s)
   - :trace? - keep when each new frame's first scan starts, for take-begun"
  ([] (timeline {}))
  ([opts]
   {:opts (merge {:latency-ns 0 :blank-ns 100000 :sample-ns 33333} opts)
    :pending clojure.lang.PersistentQueue/EMPTY
    :t nil
    :mode :idle
    :pos [0.0 0.0]}))

(defn feed
  "tl with events (idn-mock.sim.replay's :frame and :dark events, in time
   order) waiting their turn."
  [tl events]
  (let [latency (long (get-in tl [:opts :latency-ns]))
        sample-ns (long (get-in tl [:opts :sample-ns]))]
    (reduce (fn [tl {:keys [type ns arrived-ns points duration-us once?]}]
              (let [avail (+ (long ns) latency)]
                (update tl :pending conj
                        (if (= :dark type)
                          {:dark? true :avail avail}
                          (let [a (frame-arrays points)
                                n (quot (alength a) 5)]
                            {:avail avail
                             :ns (or arrived-ns ns)
                             :points a
                             :n n
                             :duration-ns (if (and duration-us (pos? (long duration-us)))
                                            (* 1000 (long duration-us))
                                            (* (max 1 (dec n)) sample-ns))
                             :once? (boolean once?)})))))
            tl events)))

;; Samples as they're made: growable primitive arrays
(deftype Out [^:unsynchronized-mutable ^longs t
              ^:unsynchronized-mutable ^doubles v
              ^:unsynchronized-mutable ^long n]
  clojure.lang.IDeref
  (deref [_]
    (let [cols (fn [j] (let [a (double-array n)]
                         (dotimes [i n] (aset a i (aget v (+ (* 5 i) (long j)))))
                         a))]
      {:n n :t (java.util.Arrays/copyOf t (int n))
       :x (cols 0) :y (cols 1) :r (cols 2) :g (cols 3) :b (cols 4)}))
  clojure.lang.IFn
  (invoke [this ts x y r g b]
    (when (= n (alength t))
      (set! t (java.util.Arrays/copyOf t (int (* 2 (max 16 n)))))
      (set! v (java.util.Arrays/copyOf v (int (* 10 (max 16 n))))))
    (aset t n (long ts))
    (let [k (* 5 n)]
      (aset v k (double x)) (aset v (+ k 1) (double y))
      (aset v (+ k 2) (double r)) (aset v (+ k 3) (double g)) (aset v (+ k 4) (double b)))
    (set! n (inc n))
    this))

(defn- out [] (Out. (long-array 64) (double-array 320) 0))

(defn- sample-time ^long [f ^long t0 ^long i]
  (let [n (long (:n f))]
    (if (zero? i)
      t0
      (+ t0 (quot (* i (long (:duration-ns f))) (dec n))))))

(defn- start-pos [f]
  (let [^doubles a (:points f)] [(aget a 0) (aget a 1)]))

(defn- end-pos [f]
  (let [^doubles a (:points f)
        k (* 5 (dec (long (:n f))))]
    [(aget a k) (aget a (inc k))]))

(defn- begin
  "tl starting frame f at time t (or after a hidden move there when its
   start isn't where the scanners are), or waiting when f is empty."
  [tl f ^long t]
  (if (< (long (:n f)) 2)
    ;; §6.2: an empty frame voids the frame buffer (and a lone sample is no
    ;; frame, it needs a start and an end)
    (assoc tl :mode :idle :frame nil :t t)
    (let [moved? (not= (:pos tl) (start-pos f))
          t0 (if moved? (+ t (long (get-in tl [:opts :blank-ns]))) t)]
      (cond-> (assoc tl :mode :playing :frame f :t0 t0 :i 0 :t t)
        (and (:trace? (:opts tl)) (not (identical? f (:frame tl))))
        (update :begun (fnil conj []) [(:ns f) t0])))))

(defn- take-newest
  "[newest pending'] of the frames in pending available by t (dropping the
   older ones), or [nil pending]. Stops at a dark event."
  [pending ^long t]
  (loop [p pending newest nil]
    (let [e (peek p)]
      (if (and e (not (:dark? e)) (<= (long (:avail e)) t))
        (recur (pop p) e)
        [newest p]))))

(defn- play
  "tl played up to time h (no dark event before it), its samples into o."
  [tl ^long h o]
  (loop [tl tl]
    (let [t (long (:t tl))]
      (case (:mode tl)
        :playing
        (let [f (:frame tl)
              t0 (long (:t0 tl))
              n (long (:n f))
              ^doubles a (:points f)
              i (long (loop [i (long (:i tl))]
                        (if (and (< i n) (< (sample-time f t0 i) h))
                          (let [k (* 5 i)]
                            (if (zero? i)
                              (o (sample-time f t0 i) (aget a k) (aget a (inc k)) 0.0 0.0 0.0)
                              (o (sample-time f t0 i) (aget a k) (aget a (inc k))
                                 (aget a (+ k 2)) (aget a (+ k 3)) (aget a (+ k 4))))
                            (recur (inc i)))
                          i)))]
          (if (< i n)
            (assoc tl :i i :t h)
            ;; The frame is done: the next one, the same again, or home
            (let [te (sample-time f t0 (dec n))
                  tl (assoc tl :pos (end-pos f))
                  [newest pending] (take-newest (:pending tl) te)]
              (cond
                newest (recur (begin (assoc tl :pending pending) newest te))
                (:once? f) (recur (assoc tl :mode :home :frame nil :t te))
                :else (recur (begin tl f te))))))

        :home
        (if (= [0.0 0.0] (:pos tl))
          (recur (assoc tl :mode :idle))
          (let [th (+ t (long (get-in tl [:opts :blank-ns])))]
            (if (< th h)
              (do (o th 0.0 0.0 0.0 0.0 0.0)
                  (recur (assoc tl :mode :idle :pos [0.0 0.0] :t th)))
              (assoc tl :t h))))

        :idle
        (let [e (peek (:pending tl))]
          (if (and e (not (:dark? e)) (< (long (:avail e)) h))
            (let [[newest pending] (take-newest (:pending tl) (max t (long (:avail e))))]
              (recur (begin (assoc tl :pending pending) newest (max t (long (:avail newest))))))
            (assoc tl :t h)))))))

(defn advance
  "[tl' samples]: tl played up to time t1 (ns), and the samples drawn from
   where it was up to t1. The first call starts the scanner at its first
   frame."
  [tl t1]
  (let [t1 (long t1)
        o (out)
        tl (if (:t tl)
             tl
             (assoc tl :t (if-let [e (peek (:pending tl))] (min t1 (long (:avail e))) t1)))]
    (when (< t1 (long (:t tl)))
      (throw (ex-info "A timeline only goes forward" {:t (:t tl) :t1 t1})))
    (loop [tl tl]
      (let [e (first (filter :dark? (:pending tl)))]
        (if (and e (< (long (:avail e)) t1))
          ;; Played up to the dark, which stops it there; frames before it
          ;; that hadn't started never will
          (let [d (long (:avail e))
                tl (play tl (max d (long (:t tl))) o)]
            (recur (assoc tl :mode :idle :frame nil
                          :pending (loop [p (:pending tl)]
                                     (if (:dark? (peek p)) (pop p) (recur (pop p)))))))
          [(play tl t1 o) @o])))))

(defn take-begun
  "[tl' begun]: the frames whose first scan has started since the last take,
   as [arrival-ns scan-start-ns], when tl has :trace?."
  [tl]
  [(dissoc tl :begun) (:begun tl)])

(defn samples-of
  "The samples a timeline draws from events, from its start up to t1 (for
   tests and short recordings)."
  [events t1 & [opts]]
  (second (advance (feed (timeline opts) events) t1)))
