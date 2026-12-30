(ns idn-mock.hello
  "The IDN-Hello answers a DAC gives (Hello §2.1, §3, §4): a ping echo, a
   client group response, a scan response and a service map response, each
   built from its own literal words. laser-show's hello.clj has only the
   client side (it sends the requests and parses these replies), so nothing
   here is copied from it; test-resources/idn-reference holds real units'
   replies to compare with.

   The constants are the values the §2.1 tables give, named after
   Wireshark's IDN dissector (epan/dissectors/packet-idn.c) where it has
   them."
  (:import [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]
           [java.util Arrays]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; Hello §2.1's command table, and packet-idn.c's names
(def ^:const cmd-ping-request 0x08)          ; "Ping request", IDNCMD_PING_REQUEST
(def ^:const cmd-ping-response 0x09)         ; "Ping response", IDNCMD_PING_RESPONSE
(def ^:const cmd-client-group-request 0x0C)  ; "Client group: Mask retrieval and modification" (not in packet-idn.c)
(def ^:const cmd-client-group-response 0x0D) ; "Client group: Result and current mask"
(def ^:const cmd-scan-request 0x10)          ; "Discovery: Scan network for units", IDNCMD_SCAN_REQUEST
(def ^:const cmd-scan-response 0x11)         ; "Discovery: Result, unit identification and status", IDNCMD_SCAN_RESPONSE
(def ^:const cmd-servicemap-request 0x12)    ; "Discovery: Ask unit for services", IDNCMD_SERVICEMAP_REQUEST
(def ^:const cmd-servicemap-response 0x13)   ; "Discovery: Result, map of supported services", IDNCMD_SERVICEMAP_RESPONSE
(def ^:const cmd-ack-response 0x47)          ; "Acknowledge" (§6.3.3), IDNCMD_RT_ACKNOWLEDGE
(def ^:const service-type-laser 0x80)        ; Stream §1.2: a standard laser projector

(def ^:const hello-port 7255)                ; Hello §7.1: servers listen on UDP 7255

(def ^:private requests
  #{cmd-ping-request cmd-client-group-request cmd-scan-request cmd-servicemap-request})

(defn- request-problems
  "What in a request breaks Hello's rules, though it is answered anyway: the
   flags' upper four bits are 0000 (§2.1), and a scan or service map request
   has nothing after the header (§4.1.1, §4.2.1)."
  [cmd flags ^bytes payload]
  (cond-> []
    (not (zero? (bit-and (long flags) 0xF0)))
    (conj (format "flags 0x%02X: bits 7-4 are not 0000" flags))

    (and (#{cmd-scan-request cmd-servicemap-request} cmd) (pos? (alength payload)))
    (conj (str (alength payload) " octets after the header"))))

(defn request
  "{:cmd :client-group :seq :payload :problems} of a datagram that is a
   Hello request (ping, client group, scan or service map), else nil.
   Datagrams shorter than the 4-octet header are never requests (§2.1:
   servers discard them)."
  [^bytes b]
  (when (>= (alength b) 4)
    (let [cmd (bit-and (aget b 0) 0xFF)
          flags (bit-and (aget b 1) 0xFF)]
      (when (requests cmd)
        (let [payload (Arrays/copyOfRange b 4 (alength b))]
          {:cmd cmd
           :client-group (bit-and flags 0x0F)
           :seq (bit-or (bit-shift-left (bit-and (aget b 2) 0xFF) 8) (bit-and (aget b 3) 0xFF))
           :payload payload
           :problems (request-problems cmd flags payload)})))))

(defn- header!
  "The 4-octet header, the request's client group and sequence copied in
   (§2.1: a server copies the group of a request into its response)."
  [^ByteBuffer buf cmd {:keys [client-group seq]}]
  (doto buf
    (.put (unchecked-byte cmd))
    (.put (unchecked-byte (bit-and (long client-group) 0x0F)))
    (.putShort (unchecked-short seq))))

(defn- utf8-prefix
  "s's UTF-8 octets, cut to n at a character boundary."
  ^bytes [^String s n]
  (let [b (.getBytes s StandardCharsets/UTF_8)]
    (if (<= (alength b) (long n))
      b
      (loop [end (long n)]
        ;; 10xxxxxx continues a character: back off to where one starts
        (if (and (pos? end) (= 0x80 (bit-and (aget b end) 0xC0)))
          (recur (dec end))
          (Arrays/copyOf b end))))))

(defn- name! [^ByteBuffer buf ^String s]
  ;; §4.1.2, §4.2.3: a non-terminated UTF-8 string of 20 octets, padded with
  ;; binary zeros
  (let [b (utf8-prefix (or s "") 20)
        out (byte-array 20)]
    (System/arraycopy b 0 out 0 (alength b))
    (.put buf out)))

(defn unit-id
  "A 16-octet unit ID (§4.1.2): length 7, category 0x01 (EUI-48), then a
   locally administered EUI-48 made from seed, then zeros. Seed it with
   something that tells units apart (§4.1.2: the unit ID uniquely identifies
   a unit), such as the name and the port. A unit ID that is all zeros or
   all 0xFF counts as none to laser-show, so this never is one."
  ^bytes [seed]
  (let [h (long (hash (str seed)))
        out (byte-array 16)]
    (aset-byte out 0 7)
    (aset-byte out 1 1)
    (aset-byte out 2 (unchecked-byte 0x02))
    (aset-byte out 3 (unchecked-byte 0x1D))
    (dotimes [i 4]
      (aset-byte out (+ 4 i) (unchecked-byte (bit-shift-right h (* 8 (- 3 i))))))
    out))

(defn ping-response
  "The reply to a ping: an exact copy of its payload, an empty one included
   (§3.1.1)."
  ^bytes [{:keys [^bytes payload] :as req}]
  (let [buf (ByteBuffer/allocate (+ 4 (alength payload)))]
    (header! buf cmd-ping-response req)
    (.put buf payload)
    (.array buf)))

(defn client-group-response
  "The reply to a client group request (§3.2.1, §3.2.2): struct size 4, a
   result and the group mask, which is always all 16 groups (§3.2: all are
   allowed by default). Get (0x01) succeeds (0x00); set (0x02) is not
   supported (0xFE); a request whose struct is short or whose operation is
   unknown is invalid (0xFF)."
  ^bytes [{:keys [^bytes payload] :as req}]
  ;; §3.2.1: later versions may add fields, so the struct is 16 octets or more
  (let [size (when (pos? (alength payload)) (bit-and (aget payload 0) 0xFF))
        valid? (and size (>= (long size) 16) (>= (alength payload) (long size)))
        result (if valid? (case (bit-and (aget payload 1) 0xFF) 0x01 0x00 0x02 0xFE 0xFF) 0xFF)
        buf (doto (ByteBuffer/allocate 8) (.order ByteOrder/BIG_ENDIAN))]
    (header! buf cmd-client-group-response req)
    (.put buf (unchecked-byte 4))
    (.put buf (unchecked-byte result))
    (.putShort buf (unchecked-short 0xFFFF))
    (.array buf)))

(defn scan-response
  "The 44-octet reply to a scan request (§4.1.2): struct size 40, protocol
   version 0.1 (§1.4), status RT and the unit ID and host name. A reply
   shorter than 44 octets breaks laser-show's parser."
  ^bytes [req {:keys [name ^bytes unit-id]}]
  (let [buf (doto (ByteBuffer/allocate 44) (.order ByteOrder/BIG_ENDIAN))]
    (header! buf cmd-scan-response req)
    (.put buf (unchecked-byte 40))   ; struct size
    (.put buf (unchecked-byte 0x01)) ; §1.4: this version of the spec reports 0.1
    (.put buf (unchecked-byte 0x01)) ; status: RT alone, the server offers IDN-RT
    (.put buf (unchecked-byte 0))    ; reserved
    (.put buf unit-id 0 16)
    (name! buf name)
    (.array buf)))

(defn valid-services?
  "Is services ([{:id :name :type :default?}]) one a service map can hold:
   1 to 255 of them, distinct IDs in 1..255 (§4.2.3: 0 is not valid), and at
   most one default per service type (§4.2.3)?"
  [services]
  (and (<= 1 (count services)) (<= (count services) 255)
       (every? #(and (int? (:id %)) (<= 1 (long (:id %))) (<= (long (:id %)) 255)) services)
       (apply distinct? (map :id services))
       (every? #(<= (count %) 1)
               (vals (group-by #(or (:type %) service-type-laser) (filter :default? services))))))

(defn servicemap-response
  "The reply to a service map request (§4.2.2, §4.2.3): no relays, and one
   24-octet entry per service {:id :name :type :default?}, type 0x80 unless
   given. laser-show keeps only services of type 0x80."
  ^bytes [req services]
  {:pre [(valid-services? services)]}
  (let [n (count services)
        buf (doto (ByteBuffer/allocate (+ 8 (* 24 n))) (.order ByteOrder/BIG_ENDIAN))]
    (header! buf cmd-servicemap-response req)
    (.put buf (unchecked-byte 4))  ; struct size
    (.put buf (unchecked-byte 24)) ; entry size
    (.put buf (unchecked-byte 0))  ; relays
    (.put buf (unchecked-byte n))
    (doseq [{:keys [id type default?] service-name :name} services]
      (.put buf (unchecked-byte id))
      (.put buf (unchecked-byte (or type service-type-laser)))
      (.put buf (unchecked-byte (if default? 1 0)))
      (.put buf (unchecked-byte 0)) ; relay 0: a root service (§4.2.3)
      (name! buf service-name))
    (.array buf)))

(defn ack-response
  "The 16-octet acknowledgement (Hello §6.3.3) of the packet with request
   req's sequence and client group: struct size 12, the result code, the
   input and pipeline event flags, the status flags, link quality 0 and
   latency 0 (both unknown)."
  ^bytes [req {:keys [result input-flags pipeline-flags status-flags]}]
  (let [buf (doto (ByteBuffer/allocate 16) (.order ByteOrder/BIG_ENDIAN))]
    (header! buf cmd-ack-response req)
    (.put buf (unchecked-byte 12))
    (.put buf (unchecked-byte result))
    (.putShort buf (unchecked-short input-flags))
    (.putShort buf (unchecked-short pipeline-flags))
    (.put buf (unchecked-byte status-flags))
    (.put buf (unchecked-byte 0)) ; link quality: unknown
    (.putInt buf 0)               ; latency: unknown
    (.array buf)))

(defn response
  "The reply to request req (see request) for a unit {:name :unit-id
   :services}, or nil."
  [{:keys [cmd] :as req} unit]
  (condp = cmd
    cmd-ping-request (ping-response req)
    cmd-client-group-request (client-group-response req)
    cmd-scan-request (scan-response req unit)
    cmd-servicemap-request (servicemap-response req (:services unit))
    nil))
