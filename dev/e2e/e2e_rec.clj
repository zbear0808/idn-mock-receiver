(ns e2e-rec
  "Tables of longs that cost the garbage collector nothing while a run fills
   them, dumped as big-endian binary at its end."
  (:import [java.util.concurrent.atomic AtomicInteger]))
(set! *warn-on-reflection* true)
;; One preallocated long[] a table: nothing for the GC to trace or promote
(defn table [^long rows ^long cols] {:a (long-array (* rows cols)) :n (AtomicInteger.) :rows rows :cols cols})
(defn slot ^long [t]
  (let [i (.getAndIncrement ^AtomicInteger (:n t))]
    (if (< i (long (:rows t))) (* i (long (:cols t))) -1)))
(defmacro rec! [t & xs]
  (let [tt (gensym "t") i (gensym "i") a (with-meta (gensym "a") {:tag 'longs})]
    `(let [~tt ~t ~i (slot ~tt) ~a (:a ~tt)]
       (when-not (neg? ~i)
         ~@(map-indexed (fn [j x] `(aset ~a (+ ~i ~j) (long ~x))) xs)))))
(defn dump [^String path t]
  (let [^longs a (:a t) c (long (:cols t)) n (min (long (:rows t)) (.get ^AtomicInteger (:n t)))]
    (with-open [o (java.io.DataOutputStream. (java.io.BufferedOutputStream. (java.io.FileOutputStream. path) 1048576))]
      (dotimes [i (* n c)] (.writeLong o (aget a i))))
    (println path n (when (= n (:rows t)) "TABLE FULL"))))
