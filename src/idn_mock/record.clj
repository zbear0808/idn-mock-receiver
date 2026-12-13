(ns idn-mock.record
  "A recording of what every unit receives, to replay later
   (idn-mock.sim.replay): the stream datagrams as the receivers keep them,
   not the Hello requests they answered.

   The file, big-endian:

     \"IDNREC01\"                    magic and version
     u32 n, n octets of UTF-8 EDN   the header: {:units [{:name :host :port
                                    :services}] :started-ns :started-at}
     then records to the end:
       u8 unit index, u64 ns (System/nanoTime at arrival, the clock every
       unit in a process shares), u8 n + n octets of the sender's address,
       u16 sender port, u32 n + n octets of the datagram

   Binary, so a show stays small: eight projectors at 30k points a second of
   7-octet samples are about 2 MB a second.

   A receiver's :on-datagram (hook) only queues; a writer thread drains the
   queue to the file, so a slow disk never holds up a receiver or its
   acknowledgements. A file cut short (the process killed) reads up to its
   last whole record."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import [java.io BufferedInputStream BufferedOutputStream DataInputStream DataOutputStream
            EOFException]
           [java.nio.charset StandardCharsets]
           [java.time Instant]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def ^:private ^String magic "IDNREC01")

(defn recorder
  "A recorder for path. Datagrams given to its hooks wait in its queue until
   start! writes the header and starts the writer."
  [path]
  {:path (str path)
   :queue (LinkedBlockingQueue.)
   :started-ns (System/nanoTime)
   :started-at (str (Instant/now))
   :written (atom 0)
   :thread (promise)})

(defn hook
  "The :on-datagram function for unit number i (its place in the header's
   :units)."
  [{:keys [^LinkedBlockingQueue queue]} i]
  (let [i (long i)]
    (fn [d] (.put queue (assoc d :unit i)))))

(defn- write-record! [^DataOutputStream out {:keys [unit ns address port ^bytes bytes]}]
  (let [^bytes a (.getBytes (str address) StandardCharsets/UTF_8)]
    (.writeByte out (int unit))
    (.writeLong out (long ns))
    (.writeByte out (alength a))
    (.write out a)
    (.writeShort out (int port))
    (.writeInt out (alength bytes))
    (.write out bytes)))

(defn- unit-info [r]
  (merge (select-keys (:unit r) [:name :services])
         (select-keys r [:host :port])))

(defn start!
  "Write the header for receivers rxs (in the order of the hooks' unit
   numbers) and start writing what the hooks queue. Returns rec."
  [{:keys [path ^LinkedBlockingQueue queue started-ns started-at written thread] :as rec} rxs]
  (let [out (DataOutputStream. (BufferedOutputStream. (io/output-stream (io/file path)) 65536))
        ^bytes header (.getBytes (pr-str {:units (mapv unit-info rxs)
                                          :started-ns started-ns
                                          :started-at started-at})
                                 StandardCharsets/UTF_8)]
    (.write out (.getBytes magic StandardCharsets/US_ASCII))
    (.writeInt out (alength header))
    (.write out header)
    (deliver thread
             (doto (Thread.
                    (fn []
                      (try
                        (loop []
                          (let [d (.poll queue 100 TimeUnit/MILLISECONDS)]
                            (cond
                              (= ::stop d) nil
                              (nil? d) (do (.flush out) (recur))
                              :else (do (write-record! out d)
                                        (swap! written inc)
                                        (recur)))))
                        (finally (.close out))))
                    "idn-mock-recorder")
               (.setDaemon true)
               (.start)))
    rec))

(defn close!
  "Write what is queued, and close the file."
  [{:keys [^LinkedBlockingQueue queue thread]}]
  (.put queue ::stop)
  (when (realized? thread)
    (.join ^Thread @thread 10000)))

(defn- read-header [^DataInputStream in path]
  (let [m (byte-array 8)]
    (.readFully in m)
    (when-not (= magic (String. m StandardCharsets/US_ASCII))
      (throw (ex-info (str path ": not an IDN mock recording") {:path path})))
    (let [b (byte-array (.readInt in))]
      (.readFully in b)
      (edn/read-string (String. b StandardCharsets/UTF_8)))))

(defn- read-record [^DataInputStream in]
  (try
    (let [unit (.readUnsignedByte in)
          ns (.readLong in)
          a (byte-array (.readUnsignedByte in))
          _ (.readFully in a)
          port (.readUnsignedShort in)
          b (byte-array (.readInt in))]
      (.readFully in b)
      {:unit unit :ns ns :address (String. a StandardCharsets/UTF_8) :port port :bytes b})
    ;; The end, or a record cut short
    (catch EOFException _ nil)))

(defn- in ^DataInputStream [path]
  (DataInputStream. (BufferedInputStream. (io/input-stream (io/file path)) 65536)))

(defn header
  "The recording's header."
  [path]
  (with-open [i (in path)]
    (read-header i path)))

(defn records
  "The recording's records, {:unit :ns :address :port :bytes}, in the order
   written, as something to reduce (into, run!, transduce): the file is open
   only while it is reduced."
  [path]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (with-open [i (in path)]
        (read-header i path)
        (loop [acc init]
          (if-let [r (read-record i)]
            (let [acc (f acc r)]
              (if (reduced? acc) @acc (recur acc)))
            acc))))))

(defrecord Reader [header ^DataInputStream in]
  java.io.Closeable
  (close [_] (.close in)))

(defn reader
  "The recording's records one at a time: next-record! returns the next, or
   nil at the end. Close it with with-open. Its :header is the header."
  ^java.io.Closeable [path]
  (let [i (in path)]
    (try
      (->Reader (read-header i path) i)
      (catch Exception e (.close i) (throw e)))))

(defn next-record!
  [^Reader r]
  (read-record (:in r)))

(defn datagrams
  "Unit number i's records as receiver datagrams {:address :port :ns :bytes},
   in a vector."
  [path i]
  (into [] (comp (filter #(= i (:unit %))) (map #(dissoc % :unit))) (records path)))
