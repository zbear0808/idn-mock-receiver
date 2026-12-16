;; docs/ADDONS.md §7 shows this file, renamed (addons-test checks it)
(ns idn-mock.toy-kind
  "A unit kind with no IDN in it, as an add-on would bring one: UDP
   datagrams of big-endian float32 x y r g b quintets, each a frame for
   service 1. It uses only idn-mock.unit.api from the mock."
  (:require [idn-mock.unit.api :as api])
  (:import [java.net DatagramPacket DatagramSocket InetAddress InetSocketAddress
            SocketException SocketTimeoutException]
           [java.nio ByteBuffer]
           [java.util Arrays]))

(set! *warn-on-reflection* true)

(defn points
  "A datagram's quintets as LaserPoints. A loop over the buffer: this runs
   for every frame, on the receiving thread (docs/ADDONS.md §8)."
  [^bytes b]
  (let [bb (ByteBuffer/wrap b)
        n (quot (alength b) 20)]
    (loop [i 0 out (transient [])]
      (if (< i n)
        (recur (inc i) (conj! out [(double (.getFloat bb)) (double (.getFloat bb)) (double (.getFloat bb))
                                   (double (.getFloat bb)) (double (.getFloat bb))]))
        (persistent! out)))))

(defn datagram
  "LaserPoints as a datagram, for tests."
  ^bytes [pts]
  (let [bb (ByteBuffer/allocate (* 20 (count pts)))]
    (doseq [p pts v p] (.putFloat bb (float v)))
    (.array bb)))

(def ^:private frame-us
  ;; Every frame takes 1 ms to draw: the toy has no point rate
  1000)

(defn- start! [{:keys [host port on-record] :as opts}]
  (let [address (if host (InetAddress/getByName host) (InetAddress/getLoopbackAddress))
        s (DatagramSocket. nil)
        _ (try
            ;; A large receive buffer, so a burst isn't dropped while a frame
            ;; is decoded; the timeout only lets the loop see the socket close
            (doto s (.setSoTimeout 50) (.setReceiveBufferSize (* 4 1024 1024))
                    (.bind (InetSocketAddress. address (int port))))
            (catch Exception e (.close s) (throw e)))
        streams (atom {})
        arrived (atom 0)
        t (doto (Thread.
                 (fn []
                   (let [buf (byte-array 65536) pkt (DatagramPacket. buf (alength buf))]
                     (while (not (.isClosed s))
                       (try
                         (.setLength pkt (alength buf))
                         (.receive s pkt)
                         (let [b (Arrays/copyOf buf (.getLength pkt))
                               ns (System/nanoTime)
                               k [(.getHostAddress (.getAddress pkt)) (.getPort pkt)]]
                           (when on-record
                             (on-record {:tag 0 :address (first k) :port (second k) :ns ns :bytes b}))
                           (swap! arrived inc)
                           (swap! streams update k api/with-frame (points b) ns {:service-id 1 :duration-us frame-us}))
                         (catch SocketTimeoutException _)
                         (catch SocketException _)))))
                 "idn-mock-toy-rx")
            (.setDaemon true)
            (.start))]
    {:kind :toy/points :unit (select-keys opts [:name :services])
     :host (.getHostAddress address) :port (.getLocalPort s)
     :streams streams :arrived arrived :socket s :thread t}))

(defn- stop! [{:keys [^DatagramSocket socket ^Thread thread]}]
  (.close socket)
  (.join thread 1000))

(defn- step [ustate unit {:keys [address port ns bytes]}]
  (let [f [(:name unit) 1]]
    [(assoc-in ustate [:last-ns f] ns)
     [{:type :frame :fixture f :ns ns :points (points bytes) :duration-us frame-us
       :once? false :channel [address port]}]]))

(def kind
  {:id :toy/points
   :name "Toy"
   :defaults {:port 0 :services [{:id 1 :name "Laser" :default? true}]}
   :ports (fn [{:keys [port]}] [[:udp port]])
   :start! start!
   :stop! stop!
   :status (fn [u] (str "Toy on " (:host u) ":" (:port u) "   " @(:arrived u) " datagrams"))
   :stream-label (fn [[address port] _] (str "toy from " address ":" port))
   :waiting "Waiting for toy frames"
   :replay {:step step
            :idle (fn [ustate _] [ustate []])
            :finish (fn [ustate] (for [[f ns] (:last-ns ustate)] {:type :dark :fixture f :ns (+ (long ns) 1)}))}})
