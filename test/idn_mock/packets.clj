(ns idn-mock.packets
  "IDN-RT datagrams for tests, built from literal octets as the specs lay
   them out, never with the decoder's code. Not a test namespace."
  (:import [java.io ByteArrayOutputStream]))

(def xy16-rgb8
  "X P Y P R G B and a Void to pad to 32 bits (Stream §3.4.11): 7-octet
   samples."
  [0x4200 0x4010 0x4210 0x4010 0x527E 0x5214 0x51CC 0x0000])

(defn- out ^ByteArrayOutputStream [] (ByteArrayOutputStream.))

(defn- u8! [^ByteArrayOutputStream o v] (.write o (int (bit-and (long v) 0xFF))))

(defn- u16! [o v] (u8! o (bit-shift-right (long v) 8)) (u8! o v))

(defn- u32! [o v] (u16! o (bit-shift-right (long v) 16)) (u16! o v))

(defn sample
  "[x y r g b] as the 7 octets of xy16-rgb8: X and Y signed 16-bit."
  [[x y r g b]]
  (let [o (out)]
    (u16! o x) (u16! o y) (u8! o r) (u8! o g) (u8! o b)
    (vec (.toByteArray o))))

(defn message
  "A channel message (Stream §2): opts
   - :channel (0), :chunk (0x02), :ts (0)
   - :config {:cfl 0x01 :service 1 :mode 0x02 :tags xy16-rgb8} - with it the
     CCLF bit is set and the configuration header follows
   - :cclf - set the CCLF bit without a config (a sequel's last fragment)
   - :chunk-flags (0), :duration (1000) - the chunk header, for chunk types
     0x01-0x03; :chunk-header? false leaves it out
   - :data - octets after the headers"
  [{:keys [channel chunk ts config cclf chunk-flags duration data chunk-header?]
    :or {channel 0 chunk 0x02 ts 0 chunk-flags 0 duration 1000}}]
  (let [body (out)
        _ (when config
            (let [{:keys [cfl service mode tags] :or {cfl 0x01 service 1 mode 0x02 tags xy16-rgb8}} config]
              (u8! body (quot (count tags) 2)) (u8! body cfl) (u8! body service) (u8! body mode)
              (doseq [t tags] (u16! body t))))
        _ (when (if (some? chunk-header?) chunk-header? (#{0x01 0x02 0x03} chunk))
            (u8! body chunk-flags)
            (u8! body (bit-shift-right (long duration) 16)) (u16! body duration))
        _ (doseq [b data] (u8! body b))
        b (.toByteArray body)
        o (out)]
    (u16! o (+ 8 (alength b)))
    (u8! o (bit-or 0x80 (if (or config cclf) 0x40 0) channel))
    (u8! o chunk)
    (u32! o ts)
    (.write o b)
    (vec (.toByteArray o))))

(defn packet
  "A Hello packet: cmd, flags, sequence, then payload (octets)."
  ([cmd sq] (packet cmd sq []))
  ([cmd sq payload] (packet cmd 0 sq payload))
  ([cmd flags sq payload]
   (byte-array (map unchecked-byte (concat [cmd flags (bit-shift-right (long sq) 8) (bit-and (long sq) 0xFF)] payload)))))

(defn frame-samples
  "Octets of samples (xy16-rgb8) for points."
  [points]
  (vec (mapcat sample points)))

(def square
  "A dark move to the corner, then four lit corners."
  [[-16000 -16000 0 0 0]
   [-16000 -16000 255 0 0]
   [16000 -16000 0 255 0]
   [16000 16000 0 0 255]
   [-16000 16000 255 255 255]])

(defn datagram
  "As the receiver records it, from 10.0.0.2:5000 at ns."
  ([bytes] (datagram bytes 0))
  ([bytes ns] {:address "10.0.0.2" :port 5000 :ns ns :bytes bytes}))

(defn raw
  "A LaserPoint [x y r g b] (x, y in -1..1, colours 0..1) as the raw values
   of xy16-rgb8."
  [[x y r g b]]
  [(Math/round (* 32767.0 (double x))) (Math/round (* 32767.0 (double y)))
   (Math/round (* 255.0 (double r))) (Math/round (* 255.0 (double g))) (Math/round (* 255.0 (double b)))])

(defn frame-packet
  "A 0x40 packet with sequence sq carrying LaserPoints points on channel,
   the routed config of xy16-rgb8 with it (laser-show sends it every 200 ms;
   every frame is simpler and keeps the rules)."
  [sq channel ts points]
  (packet 0x40 sq (message {:channel channel :ts ts :config {}
                            :data (frame-samples (map raw points))})))

(defn dot
  "A frame's points: a jump to x on the middle line, then white there."
  [x]
  [[x 0.0 0.0 0.0 0.0] [x 0.0 1.0 1.0 1.0]])

(defn stamp!
  "Write sequence number sq (16 bits) and timestamp ts (32, in us) into the
   packet b, octets 2-3 and 8-11, so one frame-packet can be sent over and
   over as a sender's stream without building each."
  [^bytes b ^long sq ^long ts]
  (aset b 2 (unchecked-byte (bit-shift-right sq 8)))
  (aset b 3 (unchecked-byte sq))
  (dotimes [j 4] (aset b (+ 8 j) (unchecked-byte (bit-shift-right ts (* 8 (- 3 j)))))))
