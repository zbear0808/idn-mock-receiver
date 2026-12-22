(ns idn-mock.sim.track
  "A projector's samples for one shutter window after another, for the
   renderer: every segment that overlaps [t0, t1), so the window gets the
   sample before it and the first one at or after its end. A segment runs
   from one sample to the next and takes the colour of the one it ends at
   (Stream §6.2), so a window can't be drawn without the sample after it.

   The timeline is advanced ahead in chunks until that sample exists, or up
   to :lookahead-ns: a scanner that has stopped (a Once frame gone home, a
   void frame, a close) draws nothing more until a frame comes, and a
   segment to that frame is a dark move anyway."
  (:require [idn-mock.sim.light :as light]
            [idn-mock.sim.timeline :as timeline]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn track
  "A track over timeline tl (already fed, or fed as it goes with feed).
   :galvo-ns is the galvos' time constant (light/galvo): the samples come
   out where the mirrors were, not where they were told to be."
  ([tl] (track tl {}))
  ([tl {:keys [chunk-ns lookahead-ns galvo-ns] :or {chunk-ns 5000000 lookahead-ns 1000000000 galvo-ns 0}}]
   {:tl tl :chunk-ns chunk-ns :lookahead-ns lookahead-ns
    :galvo (light/galvo galvo-ns)
    ;; Samples drawn and not yet passed: columns of vectors would box, so
    ;; chunks of the timeline's arrays, in order
    :chunks [] :until nil}))

(defn feed [tr events]
  (update tr :tl timeline/feed events))

(defn- chunk-end ^long [{:keys [n ^longs t]}]
  (if (pos? (long n)) (aget t (dec (long n))) Long/MIN_VALUE))

(defn- has-sample-from? [chunks ^long t1]
  (some #(>= (chunk-end %) t1) chunks))

(defn- concat-chunks
  "The samples of chunks as one set of arrays."
  [chunks]
  (let [n (reduce + (map :n chunks))
        t (long-array n)
        cols (into {} (map (fn [k] [k (double-array n)])) [:x :y :r :g :b])]
    (loop [[c & more] chunks at 0]
      (when c
        (let [m (long (:n c))]
          (System/arraycopy (:t c) 0 t at m)
          (doseq [k [:x :y :r :g :b]]
            (System/arraycopy (get c k) 0 (get cols k) at m))
          (recur more (+ at m)))))
    (assoc cols :n n :t t)))

(defn- cut
  "The samples from index from up to (not including) to."
  [s ^long from ^long to]
  (let [part (fn [a] (java.util.Arrays/copyOfRange ^doubles a (int from) (int to)))]
    {:n (- to from) :t (java.util.Arrays/copyOfRange ^longs (:t s) (int from) (int to))
     :x (part (:x s)) :y (part (:y s)) :r (part (:r s)) :g (part (:g s)) :b (part (:b s))}))

(defn- last-at-or-before
  "The index of the last sample at or before t, or 0."
  ^long [{:keys [n ^longs t]} ^long at]
  (loop [i (dec (long n))]
    (cond (neg? i) 0
          (<= (aget t i) at) i
          :else (recur (dec i)))))

(defn- first-at-or-after
  "The index of the first sample at or after at, or n - 1."
  ^long [{:keys [n ^longs t]} ^long at]
  (let [n (long n)]
    (loop [i 0]
      (cond (>= i n) (dec n)
            (>= (aget t i) at) i
            :else (recur (inc i))))))

(defn window
  "[tr' samples]: the samples for the window [t0, t1): the last one at or
   before t0 (when there is one), those in the window, and the first at or
   after t1 (when it comes within the lookahead). Windows go forward: t0 of
   the next is at or after this t0."
  [{:keys [tl chunks until chunk-ns lookahead-ns galvo] :as tr} t0 t1]
  (let [t0 (long t0) t1 (long t1)
        limit (+ t1 (long lookahead-ns))
        [tl chunks until] (loop [tl tl chunks chunks until (or until t0)]
                            (if (or (has-sample-from? chunks t1) (>= (long until) limit))
                              [tl chunks until]
                              (let [to (min limit (+ (max (long until) t1) (long chunk-ns)))
                                    [tl s] (timeline/advance tl to)
                                    ;; Each chunk once, in order: the galvos' state goes on
                                    s (if (pos? (long (:n s)))
                                        (let [[x y] (galvo (:t s) (:x s) (:y s) (:n s))] (assoc s :x x :y y))
                                        s)]
                                (recur tl (if (pos? (long (:n s))) (conj chunks s) chunks) to))))
        all (concat-chunks chunks)
        kept (cut all (last-at-or-before all t0) (:n all))]
    [(assoc tr :tl tl :chunks [kept] :until until)
     (if (pos? (long (:n kept)))
       (cut kept 0 (inc (first-at-or-after kept t1)))
       kept)]))
