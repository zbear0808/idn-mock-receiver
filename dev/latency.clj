(ns latency
  "The mock's own latency, on loopback: from a datagram leaving a sender to
   (a) its frame in the unit's :streams, what the viewer draws, and (b) its
   event in the live feed, what the preview draws. For the built-in IDN
   kind and for a kind as an add-on brings one (the toy). Ping-style (one
   frame in flight) for latency, then a blast for throughput, with the
   receiving threads' allocation.

   clj -M:<platform>:latency [--seconds S] [--points N] [--units N]
   [--buffer MS]: --buffer gives the IDN unit a buffer to keep account of"
  (:require [idn-mock.kinds :as kinds]
            [idn-mock.packets :as p]
            [idn-mock.sim.live :as live]
            [idn-mock.record :as record]
            [idn-mock.toy-kind :as toy]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.lang.management ManagementFactory]
           [java.net DatagramPacket DatagramSocket InetAddress]))

(set! *warn-on-reflection* true)

(defn- pct [sorted q]
  (let [n (count sorted)]
    (when (pos? n) (nth sorted (min (dec n) (long (Math/floor (* q n))))))))

(defn- summary [label us]
  (let [s (vec (sort us))]
    (format "%-34s n=%6d  p50 %7.1f  p99 %7.1f  p99.9 %7.1f  max %8.1f µs"
            label (count s) (double (or (pct s 0.5) 0)) (double (or (pct s 0.99) 0))
            (double (or (pct s 0.999) 0)) (double (or (peek s) 0)))))

(defn- thread-bytes
  "{thread-name bytes allocated so far} of the threads whose names start
   with prefixes."
  [prefixes]
  (let [mx (ManagementFactory/getThreadMXBean)]
    (into {} (for [^Thread t (keys (Thread/getAllStackTraces))
                   :when (some #(.startsWith (.getName t) ^String %) prefixes)]
               [(.getName t) (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean mx (.getId t))]))))

(def ^:private templates (atom {}))

(defn- frame-of
  "Datagram i for kind k with n points. An IDN frame is one built once per
   n, with frame i's sequence number and timestamp written in, so the
   sender's own cost isn't the mock's and the decoder sees a sender's
   sequence."
  ^bytes [k i n]
  (let [template (fn [build] (or (get @templates [k n])
                                 (let [pts (into [[0.0 0.0 0.0 0.0 0.0]] (repeat (dec n) [0.5 0.5 1.0 1.0 1.0]))]
                                   ((swap! templates assoc [k n] (build pts)) [k n]))))]
    (case k
      :idn (let [^bytes t (template #(p/frame-packet 1 0 0 %))
                 b (aclone t)
                 sq (bit-and (long i) 0xFFFF)
                 ts (bit-and (* (long i) 1000) 0xFFFFFFFF)]
             (aset b 2 (unchecked-byte (bit-shift-right sq 8)))
             (aset b 3 (unchecked-byte sq))
             (dotimes [j 4] (aset b (+ 8 j) (unchecked-byte (bit-shift-right ts (* 8 (- 3 j))))))
             b)
      :toy/points (template toy/datagram))))

(defn- run [k {:keys [seconds points buffer]}]
  (let [file (doto (File/createTempFile "latency" ".idnrec") (.deleteOnExit))
        rec (record/recorder file)
        feed (live/feed)
        u (units/start! [(cond-> {:name "U" :host "127.0.0.1" :port 0 :keep 64
                                  :buffer-ms (long (or buffer 0))
                                  :on-record (let [a (record/hook rec 0) b (live/hook feed 0)] (fn [d] (a d) (b d)))}
                           (not= :idn k) (assoc :kind k))])
        r (first (:units u))
        _ (record/start! rec (:units u))
        _ (live/start! feed (map record/unit-entry (:units u)))
        seen (atom 0)
        seen-ns (atom 0)
        live-seen (atom 0)
        live-ns (atom 0)
        _ (add-watch (:streams r) ::bench
                     (fn [_ _ _ new]
                       (let [f (long (or (some-> new first val :frames) 0))]
                         (when (> f (long @seen)) (reset! seen-ns (System/nanoTime)) (reset! seen f)))))
        _ (add-watch (:events feed) ::bench
                     (fn [_ _ old new]
                       (when (> (count new) (count old))
                         (reset! live-ns (System/nanoTime)) (swap! live-seen + (- (count new) (count old))))))
        s (DatagramSocket. 0 (InetAddress/getLoopbackAddress))
        send! (fn [^bytes b]
                (let [pkt (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r)))]
                  ;; macOS refuses a send when the socket's buffer is full: try again
                  (loop [] (when-not (try (.send s pkt) true (catch java.net.SocketException _ false))
                             (Thread/onSpinWait) (recur)))))
        wait-until (fn [pred] (let [d (+ (System/nanoTime) 1000000000)]
                                (loop [] (cond (pred) true (> (System/nanoTime) d) false :else (do (Thread/onSpinWait) (recur))))))
        ;; One count of frames across the run: IDN sequence numbers and
        ;; timestamps go on, as a sender's do
        counter (atom 0)
        ping (fn [n]
               (loop [m 0 a [] b []]
                 (if (= m n)
                   [a b]
                   (let [i (swap! counter inc)
                         pkt (frame-of k i points) f @seen l @live-seen t0 (System/nanoTime)]
                     (send! pkt)
                     (let [ok1 (wait-until #(> (long @seen) (long f)))
                           ok2 (wait-until #(> (long @live-seen) (long l)))]
                       (recur (inc m)
                              (if ok1 (conj a (/ (- (long @seen-ns) t0) 1e3)) a)
                              (if ok2 (conj b (/ (- (long @live-ns) t0) 1e3)) b)))))))]
    (try
      (ping 3000)                                            ; JIT warm-up
      (let [n (long (* 1000 (double seconds)))
            [a b] (ping n)]
        (println (summary (str (name k) ": to :streams") a))
        (println (summary (str (name k) ": to the live feed") b)))
      ;; Throughput: as fast as the sender can, for `seconds`
      (let [prefixes ["idn-mock"]
            bytes0 (thread-bytes prefixes)
            f0 @seen t0 (System/nanoTime)
            deadline (+ t0 (long (* 1e9 (double seconds))))
            sent (loop [i 0] (if (< (System/nanoTime) deadline) (do (send! (frame-of k (swap! counter inc) points)) (recur (inc i))) i))
            _ (wait-until #(>= (long @seen) (+ (long f0) (long sent))))
            dt (/ (- (System/nanoTime) t0) 1e9)
            got (- (long @seen) (long f0))]
        (println (format "%-34s sent %d, drawn %d (%.0f frames/s, %.1f Mpts/s); bytes allocated a frame: %s"
                         (str (name k) ": blast, " points " points") sent got (/ got dt) (/ (* got points) dt 1e6)
                         (pr-str (into (sorted-map) (for [[t b] (thread-bytes prefixes)]
                                                      [t (long (/ (double (- (long b) (long (get bytes0 t 0)))) (max 1 got)))]))))))
      (finally
        (.close s)
        (units/stop! u)
        (live/stop! feed)
        (record/close! rec)))))

(defn -main [& args]
  (let [opts (merge {:seconds 5 :points 200}
                    (into {} (for [[k v] (partition 2 args)] [(keyword (subs k 2)) (parse-double v)])))]
    (kinds/register! toy/kind :bench)
    (println (str "Java " (System/getProperty "java.version") ", " (System/getProperty "os.arch")
                  ", " (.availableProcessors (Runtime/getRuntime)) " cores"))
    (run :idn opts)
    (run :toy/points opts)
    (shutdown-agents)
    (System/exit 0)))
