(ns idn-mock.receiver
  "A mock IDN DAC: a UDP socket that answers IDN-Hello ping, client group,
   scan and service map requests, acknowledges the IDN-RT packets that ask
   for it, records every other datagram, and keeps the newest frame of each
   open channel as LaserPoints for a viewer. Replies go from the socket the
   request came in on (Hello §7.1: \"Servers SHALL respond on the same port,
   a request was received\"), and laser-show takes their source port as the
   unit's.

   start! defaults to 127.0.0.1 on a free port, which is what tests want. A mock that other software discovers binds
   0.0.0.0:7255 (:host \"0.0.0.0\" :port 7255): a scan is often a broadcast
   (Hello §4.1), which a loopback-only socket never sees.

   A sender that sends nothing for a second loses its connection and its
   channels go dark (Hello §7.2).

   Waits are bounded by deadlines (wait-for!, quiet?), never fixed sleeps."
  (:require [idn-mock.buffer :as buffer]
            [idn-mock.hello :as hello]
            [idn-mock.wire :as wire])
  (:import [clojure.lang APersistentVector$SubVector]
           [idn_mock.buffer Buffer]
           [java.net DatagramPacket DatagramSocket InetAddress InetSocketAddress
            SocketException SocketTimeoutException]
           [java.util Arrays]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- conj-kept
  "v with x added, cut to its last n items (all of them when n is nil). The
   cut is a copy, so the datagrams it drops can be collected."
  [v n x]
  (let [v (conj v x)
        c (count v)]
    (if (and n (> c (long n)))
      (into [] (subvec v (- c (long n))))
      v)))

(defn- keep-last
  "v with x added, cut to its last n items, and still a vector, as callers
   subvec and nth it. The cut is a subvec, O(1); once n have been cut, the n
   kept are copied into a fresh vector, so the dropped datagrams can be
   collected: O(1) amortized, and at most 2n held."
  [v ^long n x]
  (let [v (conj v x)]
    (if (> (count v) n)
      (let [^APersistentVector$SubVector s (subvec v 1)]
        (if (>= (.-start s) n) (into [] s) s))
      v)))

(defn- fps-ema
  "Frames per second, smoothed over about ten frames."
  [old dt-ns]
  (let [now (if (pos? (long dt-ns)) (/ 1e9 (double dt-ns)) 0.0)]
    (if old (+ (* 0.9 (double old)) (* 0.1 now)) now)))

(defn- buffer-frame
  "Stream state s with a frame put in its buffer of size ms (none at 0),
   and in :queued until it plays; was is the state before it. A buffer of
   another size starts over, its counts too, from the frame that shows."
  [s was ^long size {:keys [ns timestamp duration-us]}]
  (if (zero? size)
    (if (:buffer s) (dissoc s :buffer :queued) s)
    (let [^Buffer b (:buffer s)
          same? (and b (= size (buffer/size-ms b)))
          ^Buffer b (buffer/frame (if same? b (buffer/buffer size)) ns timestamp duration-us)
          q (or (when same? (:queued s))
                (if-let [showing (buffer/shown was ns)]
                  (conj buffer/no-frames (buffer/->Queued 0 showing))
                  buffer/no-frames))]
      (assoc s :buffer b
             :queued (if (neg? (.-play-at b)) q (buffer/queued q (.-play-at b) (:points s) ns))))))

(defn- dark
  "Stream state s closed for the reason why at ns. A sender that fell silent
   (:timed-out) let its buffer run dry; one that closed didn't."
  [s why ns]
  (let [b (:buffer s)]
    (cond-> (assoc (dissoc s :queued) :closed? why :points nil)
      b (assoc :buffer (buffer/stop (if (= :timed-out why) (buffer/advance b ns) b))))))

(defn- close-streams [streams address port channels why ns]
  (reduce (fn [m ch]
            (let [k [address port ch]]
              (if (contains? m k)
                (update m k dark why ns)
                m)))
          streams channels))

(defn- stream-update
  "streams ({[address port channel] state}) after decoded message msg. A
   closed channel shows nothing: its output stops (Hello §6.2.2, §7.2).
   buffer-size is the buffer's, in ms (idn-mock.buffer), 0 for none."
  [streams {:keys [address port channel-id frame? closed-channels timed-out? ns problems] :as msg} buffer-size]
  (let [streams (cond-> streams
                  timed-out? (close-streams address port closed-channels :timed-out ns))
        k [address port channel-id]
        streams (if (and channel-id (:cmd msg))
                  (let [{:keys [last-ns fps] :as s} (get streams k)
                        s (cond-> (assoc s :messages (inc (long (:messages s 0))))
                            (:routed-service msg) (assoc :service-id (:routed-service msg) :closed? nil)
                            (seq problems) (assoc :problems (into (vec (take-last 20 (:problems s))) problems))
                            (:fragments msg) (assoc :fragmented? true)
                            frame?
                            (assoc :points (wire/points msg)
                                   :depths (:depths msg)
                                   :duration-us (:duration-us msg)
                                   :frames (inc (long (:frames s 0)))
                                   :last-ns ns
                                   :fps (when last-ns (fps-ema fps (- (long ns) (long last-ns)))))
                            frame? (buffer-frame (get streams k) buffer-size msg))]
                    (assoc streams k s))
                  streams)]
    (if (and (seq closed-channels) (not timed-out?))
      (close-streams streams address port closed-channels :closed ns)
      streams)))

(defn- answer-hello!
  [^DatagramSocket socket ^DatagramPacket pkt ^bytes bytes unit hellos]
  (when-let [req (hello/request bytes)]
    (when-let [^bytes reply (hello/response req unit)]
      ;; Kept before the reply goes, so whoever gets the reply finds it here
      (swap! hellos conj-kept 100 (cond-> {:cmd (:cmd req) :from (str (.getAddress pkt) ":" (.getPort pkt))
                                           :ns (System/nanoTime)}
                                    (seq (:problems req)) (assoc :problems (:problems req))))
      (.send socket (DatagramPacket. reply (alength reply) (.getSocketAddress pkt)))
      true)))

(defn- ack! [^DatagramSocket socket ^DatagramPacket pkt {:keys [ack seq]} ^bytes bytes acks]
  (when ack
    (let [^bytes reply (hello/ack-response {:client-group (bit-and (aget bytes 1) 0x0F) :seq seq} ack)]
      ;; Counted before it goes, as answer-hello! keeps requests
      (swap! acks inc)
      (.send socket (DatagramPacket. reply (alength reply) (.getSocketAddress pkt))))))

(defn start!
  "Bind a UDP socket and start receiving on a daemon thread. Returns the
   receiver, a map: :port (the bound one), :received (an atom of the
   datagrams not answered as Hello requests, {:address :port :ns :bytes} in
   arrival order), :arrived (a count of them), :streams (an atom
   {[address port channel] {:points :fps :frames :closed? :problems …}}, the
   newest frame of each), :hellos (the Hello requests answered) and :acks
   (how many acknowledgements were sent) and :buffer-size (an atom, the
   buffer's size in ms: reset! it to change it while running). Stop it with
   stop!.

   opts:
   - :host - the address to bind (default 127.0.0.1)
   - :port - default 0, a free one; 7255 is IDN-Hello's (Hello §7.1)
   - :keep - keep only the last n datagrams in :received (default: all)
   - :name - the unit's host name in scan replies (default \"IDN Mock\")
   - :unit-id - 16 octets; default one made from the name and the port
   - :services - [{:id :name :default?}] in service map replies (default
     one laser service, ID 1)
   - :buffer-ms - each channel's buffer (idn-mock.buffer), 0 to 1000
     ms (default 0, none); its account is the stream's :buffer, and
     buffer/shown gives the frame it plays (:points is the newest arrival)
   - :respond? - answer Hello requests and acknowledge (default true)
   - :on-datagram - (fn [d]) called on the receiver thread with each stream
     datagram as :received keeps it, before it is decoded; it must not
     block (idn-mock.record queues them)"
  ([] (start! {}))
  ([{:keys [host port respond? on-datagram buffer-ms] keep-n :keep unit-name :name :as opts
     :or {port 0 unit-name "IDN Mock" respond? true buffer-ms 0}}]
   {:pre [(or (nil? keep-n) (pos-int? keep-n))
          (buffer/valid-ms? buffer-ms)
          (or (nil? (:services opts)) (hello/valid-services? (:services opts)))
          (or (nil? (:unit-id opts)) (= 16 (alength ^bytes (:unit-id opts))))]}
   (let [address (if host (InetAddress/getByName host) (InetAddress/getLoopbackAddress))
         ^DatagramSocket socket (let [s (DatagramSocket. nil)]
                  ;; No SO_REUSEADDR: on macOS Java sets SO_REUSEPORT with it,
                  ;; and a second unit on a taken port would bind too and
                  ;; share its datagrams, rather than fail
                  (try
                    (doto s
                      (.setSoTimeout 50)
                      (.setReceiveBufferSize (* 4 1024 1024))
                      (.bind (InetSocketAddress. address (int port))))
                    (catch Exception e
                      (.close s)
                      (throw e))))
         unit {:name unit-name
               :unit-id (or (:unit-id opts) (hello/unit-id (str unit-name ":" (.getLocalPort socket))))
               :services (or (:services opts) [{:id 1 :name "Laser" :default? true}])}
         ;; Every datagram for tests; the app keeps a few (:keep), cut
         ;; without copying on each, so a long show doesn't grow the heap
         received (atom [])
         arrived (atom 0)
         streams (atom {})
         hellos (atom [])
         acks (atom 0)
         buffer-size (atom buffer-ms)
         errors (atom [])
         state (volatile! {})
         expire! (fn []
                   (let [now (System/nanoTime)
                         [st gone] (wire/expire @state now)]
                     (when (seq gone)
                       (vreset! state st)
                       (swap! streams (fn [m]
                                        (reduce-kv (fn [m [a p _ :as k] v]
                                                     (if (some #{[a p]} gone) (assoc m k (dark v :timed-out now)) m))
                                                   m m))))))
         thread (doto (Thread.
                       (fn []
                         (let [buf (byte-array 65536)
                               pkt (DatagramPacket. buf (alength buf))]
                           (while (not (.isClosed socket))
                             (try
                               (.setLength pkt (alength buf))
                               (.receive socket pkt)
                               (let [bytes (Arrays/copyOf buf (.getLength pkt))
                                     d {:address (.getHostAddress (.getAddress pkt))
                                        :port (.getPort pkt)
                                        :ns (System/nanoTime)
                                        :bytes bytes}]
                                 (when-not (and respond? (answer-hello! socket pkt bytes unit hellos))
                                   ;; Recorded first, so a datagram that breaks
                                   ;; the decoder still counts, and check sees it
                                   (if keep-n
                                     (swap! received keep-last keep-n d)
                                     (swap! received conj d))
                                   (swap! arrived inc)
                                   (when on-datagram (on-datagram d))
                                   (let [[msg st] (wire/decode-step @state d {:samples? false})]
                                     (vreset! state st)
                                     (when respond?
                                       (ack! socket pkt msg bytes acks))
                                     (swap! streams stream-update msg @buffer-size)))
                                 (expire!))
                               (catch SocketTimeoutException _ (expire!))
                               (catch SocketException _)
                               ;; Hello §6.1: a malformed packet is discarded, and
                               ;; the receiver goes on
                               (catch RuntimeException e
                                 (swap! errors conj-kept 20 (str e)))))))
                       "idn-mock-receiver")
                  (.setDaemon true)
                  (.start))]
     {:host (.getHostAddress address) :port (.getLocalPort socket) :unit unit
      :socket socket :thread thread
      :received received :arrived arrived :streams streams :hellos hellos :acks acks :errors errors
      :buffer-size buffer-size})))

(defn stop!
  "Close the socket and wait for the receiver thread to end."
  [{:keys [^DatagramSocket socket ^Thread thread]}]
  (.close socket)
  (.join thread 1000))


;; Queries

(defn messages
  "Every datagram in :received, decoded (wire/decode-all). With :since-ns,
   only those that arrived after that System/nanoTime."
  [rx & {:keys [since-ns]}]
  (cond->> (wire/decode-all @(:received rx))
    since-ns (filterv #(> (long (:ns %)) (long since-ns)))))

(defn frames
  "Frame messages only (single or reassembled). Same options as messages."
  [rx & opts]
  (filterv :frame? (apply messages rx opts)))

(defn senders
  "Source ports that sent a frame. Same options as messages."
  [rx & opts]
  (set (map :port (apply frames rx opts))))

(defn closed-senders
  "Source ports whose messages end with a graceful close (wire/closed?).
   Same options as messages. A port that closed before it sent a frame is
   here and not in senders."
  [rx & opts]
  (into #{}
        (keep (fn [[port msgs]] (when (wire/closed? msgs) port)))
        (group-by :port (apply messages rx opts))))

(defn ms-ago
  "System/nanoTime of ms milliseconds ago, for :since-ns."
  [ms]
  (- (System/nanoTime) (* (long ms) 1000000)))

(defn violations
  "wire/check on every datagram in :received (same options). With
   :commands, the Hello requests answered are problems too, when their
   command isn't one of them; and so is anything the receiver failed on
   (:errors), always."
  [rx & {:keys [commands] :as opts}]
  (vec (concat (apply wire/check @(:received rx) (mapcat identity opts))
               (when commands
                 (for [{:keys [cmd from problems]} @(:hellos rx)
                       :when (not (contains? commands cmd))]
                   {:rule :hello-header :from from
                    :detail (format "command 0x%02X, but this sender sends only %s (answered%s)"
                                    cmd (pr-str (sort (map #(format "0x%02X" %) commands)))
                                    (if (seq problems) (str ": " (first problems)) ""))}))
               (for [e @(:errors rx)]
                 {:rule :receiver :detail e}))))

(defn wait-for!
  "Call pred every few ms until it returns truthy or timeout-ms passes.
   Returns pred's value, or nil on timeout."
  [pred timeout-ms]
  (let [deadline (+ (System/nanoTime) (* (long timeout-ms) 1000000))]
    (loop []
      (or (pred)
          (when (< (System/nanoTime) deadline)
            (Thread/sleep 5)
            (recur))))))

(defn quiet?
  "True if no datagram arrives within the next ms milliseconds."
  [rx ms]
  (let [n @(:arrived rx)]
    (not (wait-for! #(> (long @(:arrived rx)) (long n)) ms))))
