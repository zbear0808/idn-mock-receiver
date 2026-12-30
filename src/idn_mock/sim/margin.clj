(ns idn-mock.sim.margin
  "How low the preview's buffer (--latency-ms) got in the last minute: each
   second's least time left and late frames. Pure.")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private ^:const seconds 60)
(def ^:private ^:const low-ns 5000000)

(defn- second-of ^long [now-ns] (quot (long now-ns) 1000000000))

(defn add
  "margins (from {}) with frames found at now-ns, film/margins' {:left-ns
   :late?}. Seconds over a minute old go."
  [margins now-ns frames]
  (if (empty? frames)
    margins
    (let [s (second-of now-ns)
          margins (if (contains? margins s)
                    margins
                    (into {} (remove (fn [[k]] (<= (long k) (- s (long seconds))))) margins))]
      (update margins s (fn [[least late]]
                          (reduce (fn [[least late] {:keys [left-ns late?]}]
                                    [(min (long least) (long left-ns)) (if late? (inc (long late)) late)])
                                  [(or least Long/MAX_VALUE) (or late 0)]
                                  frames))))))

(defn worst
  "[least-ns late-frames] of the minute before now-ns, or nil with no frame
   in it."
  [margins now-ns]
  (let [from (- (second-of now-ns) (long seconds))
        recent (vals (filter (fn [[k]] (< from (long k))) margins))]
    (when (seq recent)
      [(reduce min (map first recent)) (reduce + (map second recent))])))

(defn text
  "worst's result as the status line has it, for a buffer of size-ms."
  [[least late] size-ms]
  (format "buffer: %.0f of %d ms left at worst, %d late (last minute)"
          (/ (double least) 1e6) size-ms late))

(defn low?
  "Is worst's result worth a line in the log: a late frame, or under 5 ms
   left?"
  [[least late]]
  (or (pos? (long late)) (< (long least) (long low-ns))))
