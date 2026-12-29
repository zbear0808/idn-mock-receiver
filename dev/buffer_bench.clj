(ns buffer-bench
  "How often a channel's buffer runs dry, by its size in ms: a sender streams
   at each frame rate, and every size is worked out from the same arrivals,
   so sizes are compared on the same run.

     clj -M:<platform>:buffer-bench                        # loopback, both ends here
     clj -M:<platform>:buffer-bench --mode receive --host 0.0.0.0    # one machine
     clj -M:<platform>:buffer-bench --mode send --host ADDRESS       # another

   [--fps 30,60,120] [--seconds 30] [--points 500] [--port 7355]
   Both ends take the same --fps and --seconds; start the receiver first. The sender sleeps until each
   frame is due, as a sender does, so its own lateness is in the numbers."
  (:require [clojure.string :as str]
            [idn-mock.buffer :as buffer]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]
           [java.nio ByteBuffer]))

(set! *warn-on-reflection* true)

(def ^:private sizes [1 2 5 10 15 20 30 50 100])

(defn- send! [{:keys [host port seconds points]} fps]
  (let [pts (into [[0.0 0.0 0.0 0.0 0.0]] (repeat (dec points) [0.5 0.5 1.0 1.0 1.0]))
        ^bytes b (p/frame-packet 1 0 0 pts)
        address (InetAddress/getByName host)
        interval (quot 1000000000 (long fps))]
    (with-open [s (DatagramSocket.)]
      (let [start (System/nanoTime)]
        (dotimes [i (* (long fps) (long seconds))]
          (let [wait (- (+ start (* i interval)) (System/nanoTime))]
            (when (pos? wait) (Thread/sleep (quot wait 1000000) (int (mod wait 1000000)))))
          (let [sq (inc i)
                ts (quot (- (System/nanoTime) start) 1000)]
            (aset b 2 (unchecked-byte (bit-shift-right sq 8)))
            (aset b 3 (unchecked-byte sq))
            (dotimes [j 4] (aset b (+ 8 j) (unchecked-byte (bit-shift-right ts (* 8 (- 3 j))))))
            (.send s (DatagramPacket. b (alength b) address (int port)))))))))

(defn- lateness
  "How late each frame came, [ms ns-it-came-at], in order: against a steady
   schedule by its sequence number (16 bits, unwrapped), counted from the
   earliest one. The most is the buffer that would never have run dry.
   (Running dry puts off all that follows, so a buffer that is too small
   runs dry less often than frames are late.)"
  [fps arrivals]
  (let [interval (quot 1000000000 (long fps))
        nth-frame (reductions (fn [n [[_ _ a] [_ _ b]]]
                                (+ (long n) (long (unchecked-short (- (long b) (long a))))))
                              0 (map vector arrivals (rest arrivals)))
        late (mapv (fn [[ns] n] (- (long ns) (* (long n) interval))) arrivals nth-frame)
        earliest (long (apply min late))]
    (mapv (fn [l [ns]] [(/ (- (long l) earliest) 1e6) ns]) late arrivals)))

(defn- worst
  "The k worst spikes, [ms ns], at most one a second."
  [k late]
  (loop [out [] more (sort-by (comp - first) late)]
    (if (or (= k (count out)) (empty? more))
      out
      (let [[_ at :as spike] (first more)]
        (recur (conj out spike) (remove (fn [[_ ns]] (< (abs (- (long ns) (long at))) 1000000000)) more))))))

(defn- report [fps seconds arrivals]
  (let [n (count arrivals)
        timed (lateness fps arrivals)
        late (vec (sort (map first timed)))
        start (long (ffirst arrivals))
        up (- (System/nanoTime) (* 1000000 (.getUptime (java.lang.management.ManagementFactory/getRuntimeMXBean))))
        gaps (vec (sort (map (fn [[a _] [b _]] (/ (- (long b) (long a)) 1e6)) arrivals (rest arrivals))))
        pct (fn [v q] (nth v (min (dec (count v)) (long (* (double q) (count v))))))]
    (println (format "%d fps: %d of %d frames; time between them p50 %.1f, p99 %.1f, p99.9 %.1f, max %.1f ms"
                     fps n (* (long fps) (long seconds)) (pct gaps 0.5) (pct gaps 0.99) (pct gaps 0.999) (peek gaps)))
    (println (format "  late by p50 %.1f, p99 %.1f, p99.9 %.1f, max %.1f ms"
                     (pct late 0.5) (pct late 0.99) (pct late 0.999) (peek late)))
    (println (str "  worst (ms late @ s into the run, s of JVM uptime): "
                  (str/join ", " (for [[ms at] (worst 8 timed)]
                                   (format "%.1f @ %.1f (%.1f)" ms (/ (- (long at) start) 1e9) (/ (- (long at) up) 1e9))))))
    (doseq [ms sizes]
      (let [b (reduce (fn [b [ns ts _]] (buffer/frame b ns ts nil)) (buffer/buffer ms) arrivals)]
        (println (format "  %4d ms: %s" ms (second (buffer/lines b))))))
    (flush)))

(defn- rate
  "Which of rates the stream is, by the sender's timestamps."
  [rates arrivals]
  (let [ds (vec (sort (map (fn [[_ a _] [_ b _]] (- (long b) (long a))) arrivals (rest arrivals))))]
    (apply min-key #(abs (- (/ 1e6 (double %)) (double (nth ds (quot (count ds) 2))))) rates)))

(defn- receive!
  "Wait for a stream to start and to fall silent, and report it; a shorter
   one is the sender's warm-up, and the next is waited for."
  [r arrivals rates seconds]
  (loop []
    (when-not (rx/wait-for! #(seq @arrivals) 300000)
      (throw (ex-info "No sender within 5 minutes" {})))
    (rx/wait-for! #(> (- (System/nanoTime) (long (first (peek @arrivals)))) 1500000000) (* 1000 (+ 30 (long seconds))))
    (let [[got _] (reset-vals! arrivals [])]
      (if (< (- (long (first (peek got))) (long (ffirst got))) (* 700000000 (long seconds)))
        (do (println "(a stream of" (count got) "frames, too short: the warm-up)") (recur))
        (report (rate rates got) seconds got))))
  (when (seq @(:errors r)) (println "  errors:" @(:errors r))))

(defn -main [& args]
  (let [raw (into {} (for [[k v] (partition 2 args)] [(keyword (subs k 2)) v]))
        int-opt (fn [k default] (if-let [v (get raw k)] (parse-long v) default))
        opts {:host (:host raw "127.0.0.1") :port (int-opt :port 7355)
              :seconds (int-opt :seconds 30) :points (int-opt :points 500)}
        rates (mapv parse-long (str/split (:fps raw "30,60,120") #","))
        mode (:mode raw "both")
        arrivals (atom [])
        ;; The frame's own timestamp, octets 8-11: after Hello's 4 and 4 of the message
        r (when-not (= "send" mode)
            (rx/start! {:host (:host opts) :port (:port opts) :keep 64 :buffer-ms 20
                        :on-datagram (fn [{:keys [ns bytes]}] (swap! arrivals conj (let [b (ByteBuffer/wrap ^bytes bytes)]
                                                                                   [ns (bit-and 0xFFFFFFFF (.getInt b 8)) (bit-and 0xFFFF (.getShort b 2))])))}))]
    (println (str "Java " (System/getProperty "java.version") ", " (System/getProperty "os.name") " "
                  (System/getProperty "os.arch") ", " mode))
    (if (= "receive" mode)
      (println "Listening on" (:port r))
      (do (send! (assoc opts :seconds (min 20 (quot (long (:seconds opts)) 3))) 60) (Thread/sleep 4000)))
    (flush)
    (reset! arrivals [])
    (doseq [fps rates]
      (case mode
        "send" (do (send! opts fps) (Thread/sleep 4000))
        "receive" (receive! r arrivals rates (:seconds opts))
        (let [f (future (send! opts fps))] (receive! r arrivals rates (:seconds opts)) @f)))
    (when r (rx/stop! r))
    (shutdown-agents)
    (System/exit 0)))
