(ns idn-mock.wire
  "Reading IDN-RT as a DAC does (Hello §6), in one pass over the datagrams of
   each sender: the IDN-Hello header and sequence, IDN-Stream channel
   messages and their configs, channels opened by routing and closed by a
   close, frames reassembled from fragments, samples laid out by each
   channel's tag array; and every rule a datagram breaks, as it is read.

   Grew from laser-idn-project's test/laser_show/idn/fake_dac.clj, whose
   decoder reads with its own words, as the specs give them, never with the
   encoder's constants: so a sender's mistake fails here instead of agreeing
   with itself. The outside captures in test-resources/idn-reference keep it
   honest.

   decode-step reads one datagram, decode-all a sequence of them, check
   lists the rules they break, and points turns a frame's samples into
   LaserPoints [x y r g b], x and y in -1..1, colours in 0..1.

   Spec sections: Hello is docs/IDN-Hello-2022-03-27-draft.pdf, Stream
   docs/ILDA-IDN-Stream-rev002.pdf.")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; The words a DAC reads, as the specs give them and Wireshark's IDN dissector
;; (epan/dissectors/packet-idn.c) names them

;; Hello §2.1, "Realtime Streaming (IDN-RT) Commands", and 0x00 "Void/Reserved, no action"
(def ^:const cmd-void 0x00)
(def ^:const cmd-channel-message 0x40)     ; "Channel message", IDNCMD_RT_CNLMSG
(def ^:const cmd-channel-message-ack 0x41) ; "Channel message with acknowledge request"
(def ^:const cmd-close 0x44)               ; "Graceful close", IDNCMD_RT_CNLMSG_CLOSE
(def ^:const cmd-close-ack 0x45)           ; "Graceful close with acknowledge request"
(def ^:const cmd-abort 0x46)               ; "Abort" (not in packet-idn.c)
(def ^:const cmd-ack 0x47)                 ; "Acknowledge", IDNCMD_RT_ACKNOWLEDGE

(def ^:private message-cmds #{cmd-channel-message cmd-channel-message-ack cmd-close cmd-close-ack})
(def ^:private close-cmds #{cmd-close cmd-close-ack})
(def ^:private closing-cmds #{cmd-close cmd-close-ack cmd-abort})
(def ^:private ack-cmds #{cmd-channel-message-ack cmd-close-ack})

;; Stream §2.1, the chunk types a laser projector service reads
(def ^:const chunk-void 0x00)          ; "Void (no data section)", IDNCT_VOID
(def ^:const chunk-wave 0x01)          ; "Laser Projector Wave Samples", IDNCT_LP_WAVE_SAMPLE
(def ^:const chunk-frame-samples 0x02) ; "Frame Samples (entire chunk)", IDNCT_LP_FRAME_CHUNK
(def ^:const chunk-frame-first 0x03)   ; "Frame Samples (first fragment)", IDNCT_LP_FRAME_FF
(def ^:const chunk-sequel 0xC0)        ; "Frame Samples (sequel fragment)", IDNCT_LP_FRAME_SF. 0xC0-0xFF are all
                                       ; later fragments (no config; CCLF marks the last); 0xE0-0xFF are dynamic, off by default

(def ^:private data-chunks
  "The chunks with a data chunk header (Stream §6.1, §6.2)."
  #{chunk-wave chunk-frame-samples chunk-frame-first})

;; Stream §2.2, service modes
(def ^:const mode-graphic-continuous 0x01) ; "Laser Projector Graphic (Continuous)"
(def ^:const mode-graphic-discrete 0x02)   ; "Laser Projector Graphic (Discrete)"

(def ^:private ^:const min-total-size 0x0008) ; Stream §2.1: Total Size is 0x0008-0xFF00
(def ^:private ^:const max-total-size 0xFF00)
(def ^:private ^:const tag-nop 0x4000)        ; Stream §3.4.5, IDNTAG_NOP: an octet that is ignored
(def ^:private ^:const tag-precision 0x4010)  ; Stream §3.4.5, IDNTAG_PRECISION: one more octet for the descriptor before
(def ^:private ^:const tag-intensity 0x5C10)  ; Stream §3.4.9: legacy intensity; 0 is fully blanked

(def ^:private isp-colours
  "The ISP-DB25 red, green and blue at 638, 532 and 460 nm (Stream §3.4.10,
   §3.4.11), packet-idn.c's IDNTAG_COLOR_RED, _GREEN and _BLUE: the colours
   points draws."
  {0x527E :r
   0x5214 :g
   0x51CC :b})

(def ^:private ^:const link-timeout-ns
  "Hello §7.2: by default a link times out after 1 second without a packet,
   which closes the connection and its channels."
  1000000000)

(def ^:private ^:const config-resend-us
  "Stream §2.2: on unreliable connections the configuration SHALL be present
   every 200 ms or 250 ms. The rule takes the larger, by the messages' own
   timestamps."
  250000)

(def ^:private ^:const config-change-us
  "Stream §2.2: configuration changes SHALL not be done faster than 100 ms
   per channel."
  100000)

(defn- u8 ^long [^bytes b ^long i] (bit-and (aget b (int i)) 0xFF))

(defn- u16 ^long [^bytes b i] (bit-or (bit-shift-left (u8 b i) 8) (u8 b (inc (long i)))))

(defn- u32 ^long [^bytes b i] (bit-or (bit-shift-left (u16 b i) 16) (u16 b (+ 2 (long i)))))

(defn- wrap32 ^long [^long v] (bit-and v 0xFFFFFFFF))

(defn- bit?
  "Is bit n of x set? bit-test has no inline form: it boxes both numbers on
   every call, which *warn-on-boxed* doesn't report."
  [^long x ^long n]
  (not (zero? (bit-and x (bit-shift-left 1 n)))))

(defn- before?
  "Is 32-bit timestamp a before b, wraps taken care of (Stream §2.1)?"
  [a b]
  (>= (wrap32 (- (long a) (long b))) 0x80000000))


;; The tag array (Stream §3.4)

;; What decode-samples reads of each field, in arrays, so a sample is read
;; with primitive locals: a 200-sample frame is read in microseconds, with
;; nothing allocated but the samples themselves
(def ^:private ^:const role-skip 0)
(def ^:private ^:const role-hint 1)
(def ^:private ^:const role-intensity 2)

(defrecord ^:private Plan [^long n ^longs offsets ^longs octets ^longs slots ^longs roles
                            ^booleans colour ^long size hint? intensity?])

(defn- plan ^Plan [fields]
  (let [fields (vec fields)
        n (count fields)
        offsets (long-array n)
        octets (long-array n)
        slots (long-array n)
        roles (long-array n)
        colour (boolean-array n)]
    (loop [i 0 at 0]
      (when (< i n)
        (let [{:keys [field] o :octets c :colour?} (nth fields i)]
          (aset offsets i (long at))
          (aset octets i (long o))
          (aset slots i (long (case field :x 0 :y 1 :r 2 :g 3 :b 4 -1)))
          (aset roles i (long (case field :hint role-hint :intensity role-intensity role-skip)))
          (aset colour i (boolean c))
          (recur (inc i) (+ at (long o))))))
    (->Plan n offsets octets slots roles colour
            (reduce + 0 (map :octets fields))
            (boolean (some #(= :hint (:field %)) fields))
            (boolean (some #(= :intensity (:field %)) fields)))))

(defn field-layout
  "The sample a tag array describes (Stream §3.4): {:fields [{:field
   :octets :colour? :prm} …]} with the fields in octet order, or {:abort tag}
   for a tag of a category and subcategory the spec doesn't define, which a
   decoder SHALL abort on (§3.4).

   - Category 0 (§3.4.2, Void 0x000*): no octet; skips the PRM suffix words
     after it.
   - Category 1 (§3.4.3, §3.4.4): modifiers, no octet. After a Break
     (0x100*) the octets belong to the next scan head: they are counted but
     not drawn.
   - Categories 4 and 5: one octet each (§3.4.5: every descriptor tag has
     exactly one), plus one for each Precision tag directly after it. X, Y
     (§3.4.7, parameter 0: the standard scanner), the hint (§3.4.6), the
     colours (§3.4.8) and intensity (§3.4.9) are read; the rest is skipped.
   - Categories 2, 3 and 6 to 15 (12 to 15 are dynamic and disabled by
     default, §3.4.1) abort."
  [tags]
  (loop [[tag & more] tags
         fields []
         extendable? false
         head 0]
    (if (nil? tag)
      {:fields fields :plan (plan fields)}
      (let [tag (long tag)
            cat (bit-shift-right tag 12)
            sub (bit-and (bit-shift-right tag 8) 0xF)
            id (bit-and (bit-shift-right tag 4) 0xF)
            prm (bit-and tag 0xF)
            octet (fn [field & {:as more-keys}]
                    (merge {:field (if (pos? head) :skip field) :octets 1}
                           (when (zero? head) more-keys)))]
        (cond
          (and (= tag tag-precision) extendable?)
          (recur more (update-in fields [(dec (count fields)) :octets] inc) true head)

          (= cat 0)
          (if (zero? sub)
            (recur (drop prm more) fields false head)
            {:abort tag})

          (= cat 1)
          (case sub
            ;; Only ID 0 is a Break; other IDs are tags this version doesn't
            ;; know, of a defined category, which a decoder may ignore (§3.4)
            0 (recur more fields false (if (zero? id) (inc head) head))
            1 (recur more fields false head)
            {:abort tag})

          (= cat 4)
          (case sub
            0 (recur more (conj fields (octet :skip)) (not= tag tag-nop) head)
            1 (recur more (conj fields (octet :hint :prm prm)) false head)
            2 (recur more (conj fields (octet (case [id prm] [0 0] :x [1 0] :y :skip))) true head)
            {:abort tag})

          (= cat 5)
          (cond
            (<= sub 3) (recur more (conj fields (octet (get isp-colours tag :colour) :colour? true)) true head)
            (= sub 12) (recur more (conj fields (if (= tag tag-intensity)
                                                  (octet :intensity)
                                                  (octet :skip)))
                              true head)
            :else {:abort tag})

          :else {:abort tag})))))

(defn- read-value
  "n octets at i, big-endian, as one left-aligned number (Stream §3.4.5): its
   first octet signed when signed?."
  ^long [^bytes b ^long i ^long n signed?]
  ;; One loop to the end, not a loop in a let: Clojure makes that a fn,
  ;; boxing the value for every field of every sample
  (loop [k 0 v 0]
    (if (< k n)
      (recur (inc k) (bit-or (bit-shift-left v 8) (u8 b (+ i k))))
      (let [bits (* 8 n)]
        (if (and signed? (bit? v (dec bits))) (- v (bit-shift-left 1 bits)) v)))))

(defn- colour-shift
  "Stream §3.4.6: a hint's CSCL bits (7-6) shift colours right by twice
   their value."
  ^long [hint]
  (if hint (* 2 (bit-and (bit-shift-right (long hint) 6) 3)) 0))

(defn- blanked?
  "Is a sample dark whatever its colours: a format 1 hint with SHT clear
   (Stream §3.4.6), or an intensity of 0 (§3.4.9)?"
  [hint hint-format intensity]
  (boolean (or (and hint (= 1 hint-format) (not (bit? hint 0)))
               (and intensity (zero? (long intensity))))))

(defn- read-sample!
  "Sample at octet at of b into sample (x y r g b, hint, intensity, the
   brightest colour), as plan lays it out."
  [^bytes b ^long at ^Plan plan ^longs sample]
  (java.util.Arrays/fill sample 0 5 0)
  (aset sample 5 -1)
  (aset sample 6 -1)
  (aset sample 7 0)
  (let [nf (.-n plan)
        ^longs offsets (.-offsets plan)
        ^longs octets (.-octets plan)
        ^longs slots (.-slots plan)
        ^longs roles (.-roles plan)
        ^booleans colour (.-colour plan)]
    (loop [j 0]
      (when (< j nf)
        (let [slot (aget slots j)
              v (read-value b (+ at (aget offsets j)) (aget octets j) (and (<= 0 slot) (<= slot 1)))
              role (aget roles j)]
          (when (>= slot 0) (aset sample slot v))
          (cond (== role role-hint) (aset sample 5 v)
                (== role role-intensity) (aset sample 6 v))
          (when (and (aget colour j) (> v (aget sample 7))) (aset sample 7 v))
          (recur (inc j)))))))

(defn- depths
  "{field bits} of the fields points reads."
  [{:keys [fields]}]
  (into {} (keep (fn [{:keys [field octets prm]}]
                   (case field
                     (:x :y :r :g :b :intensity) [field (* 8 (long octets))]
                     :hint [:hint-format prm]
                     nil)))
        fields))

;; The bits of a field the tags lack: it reads as 0 whatever its width, so
;; these only keep the scaling from dividing by 0
(def ^:private ^:const absent-xy-bits 16)
(def ^:private ^:const absent-colour-bits 8)

(defn- unit-signed ^double [^long v ^long bits]
  (Math/max -1.0 (Math/min 1.0 (/ (double v) (double (dec (bit-shift-left 1 (dec bits))))))))

(defn- unit-unsigned ^double [^long v ^long bits]
  (/ (double v) (double (dec (bit-shift-left 1 bits)))))

(def ^:private ^"[Ljava.lang.Object;" unit-8
  ;; An 8-bit colour as a boxed fraction, each built once: a point boxes
  ;; only what isn't one of these (Stream §3.4.8, as unit-unsigned)
  (object-array (map #(unit-unsigned % 8) (range 256))))

(defn- colour-value
  "A colour field's raw value v of bits, shifted by the hint's scale, as a
   fraction; 0.0 when dark."
  [^long v ^long shift ^long bits dark?]
  (cond dark? 0.0
        (== bits 8) (aget unit-8 (bit-shift-right v shift))
        :else (unit-unsigned (bit-shift-right v shift) bits)))

(defn- decode-points
  "The samples in octets from..to of b, laid out as layout, straight into
   LaserPoints, as points makes them from decode-samples's raw values:
   {:points [[x y r g b] …] :sample-count :first-lit? :leftover}. For the
   receiving path, which keeps only points: no raw sample is built."
  [^bytes b ^long from ^long to layout]
  (let [^Plan plan (:plan layout)
        size (.-size plan)
        {xb :x yb :y rb :r gb :g bb :b hint-format :hint-format
         :or {xb absent-xy-bits yb absent-xy-bits
              rb absent-colour-bits gb absent-colour-bits bb absent-colour-bits}} (:depths layout)
        xb (long xb) yb (long yb) rb (long rb) gb (long gb) bb (long bb)
        format-1? (= 1 hint-format)
        count-n (if (pos? size) (quot (- to from) size) 0)
        ^longs sample (long-array 8)]
    (loop [k 0 at from out (transient []) first-lit? false]
      (if (< k count-n)
        (let [_ (read-sample! b at plan sample)
              hint (aget sample 5)
              intensity (aget sample 6)
              ;; As colour-shift and blanked? read them, without boxing
              shift (if (>= hint 0) (* 2 (bit-and (bit-shift-right hint 6) 3)) 0)
              shut? (and (>= hint 0) (zero? (bit-and hint 1)))
              dark? (or (and shut? format-1?) (zero? intensity))
              lit? (and (pos? (bit-shift-right (aget sample 7) shift))
                        (not dark?))]
          (recur (inc k) (+ at size)
                 (conj! out [(unit-signed (aget sample 0) xb) (unit-signed (aget sample 1) yb)
                             (colour-value (aget sample 2) shift rb dark?)
                             (colour-value (aget sample 3) shift gb dark?)
                             (colour-value (aget sample 4) shift bb dark?)])
                 (if (zero? k) lit? first-lit?)))
        {:points (persistent! out)
         :sample-count count-n
         :first-lit? first-lit?
         :leftover (if (pos? size) (rem (- to from) size) (- to from))}))))

(defn- decode-samples
  "The samples in octets from..to of b, laid out as layout: {:samples [[x y
   r g b] …] (raw values; a field the layout lacks is 0) :hints :intensities
   (when the layout has them) :first-lit? :leftover (octets after the last
   whole sample)}. The first sample is lit when one of its colours, any
   wavelength, is after the hint's scale, and nothing blanks it (as points
   draws it)."
  [^bytes b ^long from ^long to layout]
  (let [^Plan plan (:plan layout)
        {:keys [size hint? intensity?]} plan
        size (long size)
        ;; With two hint tags, a sample's hint is the last one's octet
        ;; (read-sample!), so its format is the last tag's too, as depths
        ;; has it for points (Stream §3.4.6 doesn't say; one rule for both)
        hint-format (:hint-format (:depths layout))
        count-n (if (pos? size) (quot (- to from) size) 0)]
    ;; One scratch array for every sample: x y r g b, the hint, the
    ;; intensity (-1 when the layout has none) and the brightest colour
    (loop [k 0 at from samples (transient []) hints (transient []) intensities (transient []) first-lit? false
           ^longs sample (long-array 8)]
      (if (< k count-n)
        (let [_ (read-sample! b at plan sample)
              hint (when (>= (aget sample 5) 0) (aget sample 5))
              intensity (when (>= (aget sample 6) 0) (aget sample 6))
              lit? (and (pos? (bit-shift-right (aget sample 7) (colour-shift hint)))
                        (not (blanked? hint hint-format intensity)))]
          (recur (inc k) (+ at size)
                 (conj! samples [(aget sample 0) (aget sample 1) (aget sample 2) (aget sample 3) (aget sample 4)])
                 (if hint? (conj! hints hint) hints)
                 (if intensity? (conj! intensities intensity) intensities)
                 (if (zero? k) lit? first-lit?)
                 sample))
        (cond-> {:samples (persistent! samples)
                 :first-lit? first-lit?
                 :leftover (if (pos? size) (rem (- to from) size) (- to from))}
          hint? (assoc :hints (persistent! hints))
          intensity? (assoc :intensities (persistent! intensities)))))))


;; One channel message (Stream §2), its structure only

(defn- problem [rule fmt & args]
  {:rule rule :detail (apply format fmt args)})

(defn- parse-message
  "The headers of channel message payload (the datagram after its Hello
   header); {:malformed detail} when its sizes don't hold together (Hello
   §6.1: such packets are discarded), {:content-id id} when it isn't a
   channel message."
  [^bytes payload]
  (let [n (alength payload)]
    (if (< n min-total-size)
      {:malformed (str n " octets: a channel message has 8 at least (Stream §2.1)")}
      (let [total-size (u16 payload 0)
            cnl (u8 payload 2)
            chunk-type (u8 payload 3)
            ts (u32 payload 4)
            sequel? (>= chunk-type chunk-sequel)
            has-config? (and (not sequel?) (bit? cnl 6))
            scwc (when (and has-config? (>= n 12)) (u8 payload 8))
            ;; Stream §2.2: without Routing, SCWC is ignored by consumers
            routing? (and scwc (bit? (u8 payload 9) 0))
            data-at (if has-config? (+ 12 (if routing? (* 4 (long scwc)) 0)) 8)
            chunk-header? (data-chunks chunk-type)]
        (cond
          (not= total-size n)
          {:malformed (format "total size %d, but %d octets after the Hello header (Hello §6.1)" total-size n)}

          (> total-size max-total-size)
          {:malformed (format "total size 0x%04X is over 0xFF00 (Stream §2.1)" total-size)}

          ;; Stream §2: content IDs 0x0000-0x7FFF are other IDN standards'.
          ;; The packet is fine; the message is one this service can't take
          ;; (Hello §6.3.3: MVErr, an invalid content ID)
          (not (bit? cnl 7))
          {:content-id (u16 payload 2)}

          (and has-config? (nil? scwc))
          {:malformed "the CCLF bit says a configuration follows, but the message ends (Stream §2.1)"}

          (> data-at n)
          {:malformed (format "SCWC %d: the tag array runs past the message's end (Stream §2.2)" scwc)}

          (and chunk-header? (> (+ data-at 4) n))
          {:malformed "the data chunk header runs past the message's end (Stream §6.1, §6.2)"}

          :else
          (cond-> {:channel-id (bit-and cnl 0x3F)
                   :has-config? has-config?
                   :chunk-type chunk-type
                   :timestamp ts
                   :data-from (if chunk-header? (+ data-at 4) data-at)
                   :data-to n}
            sequel? (assoc :last-fragment? (bit? cnl 6))
            has-config? (assoc :scwc scwc
                               :cfl (u8 payload 9)
                               :service-id (u8 payload 10)
                               :service-mode (u8 payload 11)
                               :tags (if routing? (mapv #(u16 payload (+ 12 (* 2 (long %)))) (range (* 2 (long scwc)))) []))
            chunk-header? (assoc :chunk-flags (u8 payload data-at)
                                 :duration-us (bit-or (bit-shift-left (u8 payload (+ data-at 1)) 16)
                                                      (bit-shift-left (u8 payload (+ data-at 2)) 8)
                                                      (u8 payload (+ data-at 3))))))))))


;; A sender's connection and channels

(defn- frame-problems
  "Stream §6.2: a non-empty frame has at least 2 samples, a whole number of
   them, and an invisible first one."
  [{:keys [sample-count leftover first-lit?]} size]
  (cond-> []
    (pos? (long leftover))
    (conj (problem :frame "%d octets after the last whole %d-octet sample (Stream §6.2)" leftover size))

    (= 1 (long sample-count))
    (conj (problem :frame "one sample: a frame has a start and an end point (Stream §6.2)"))

    first-lit?
    (conj (problem :frame "the first sample is lit: it SHALL be invisible (Stream §6.2)"))))

(defn- frame
  "msg with the frame in octets from..to of b decoded by the channel's
   layout, its problems and events added."
  [msg ^bytes b from to {:keys [layout]}]
  (let [decoded (if (::points-only? msg)
                  (decode-points b from to layout)
                  (let [d (decode-samples b from to layout)] (assoc d :sample-count (count (:samples d)))))
        size (:size (:plan layout))
        found (frame-problems decoded size)]
    (cond-> (-> msg
                (cond-> (contains? decoded :points) (assoc :points (:points decoded))
                        (contains? decoded :samples) (assoc :samples (:samples decoded))
                        (contains? decoded :hints) (assoc :hints (:hints decoded))
                        (contains? decoded :intensities) (assoc :intensities (:intensities decoded)))
                (assoc :frame? true :depths (:depths layout))
                (cond-> (seq found) (update :problems into found)))
      (pos? (long (:leftover decoded))) (update :pipeline conj :pvl-err)
      (= 1 (long (:sample-count decoded))) (update :pipeline conj :mcl-err))))

(defn- chunk-checks
  "Problems with a wave or frame chunk's flags, mode and SCM on channel c,
   and whether it is accepted."
  [{:keys [chunk-type chunk-flags]} c]
  (let [frame-chunk? (not= chunk-type chunk-wave)
        ;; Stream §6.2 00 SCM 000 Once (frames), §6.1 00 SCM 0000 (waves)
        reserved (if frame-chunk? 0xCE 0xCF)
        scm (bit-and (bit-shift-right (long chunk-flags) 4) 3)
        mode-ok? (= (:service-mode c) (if frame-chunk? mode-graphic-discrete mode-graphic-continuous))]
    (if (zero? (long (:service-mode c 0)))
      ;; Stream §2.2: in Void mode, consumers ignore passed data chunks
      {:problems [] :pipeline #{} :accept? false}
     (cond-> {:problems [] :pipeline #{} :accept? true}
      (not (zero? (bit-and (long chunk-flags) reserved)))
      (update :problems conj (problem :unused-bits "chunk flags 0x%02X: reserved bits set (Stream §%s)"
                                      chunk-flags (if frame-chunk? "6.2" "6.1")))

      (not mode-ok?)
      (-> (update :problems conj (problem :chunk-type "chunk type 0x%02X on a channel in service mode 0x%02X (Stream §3.2, §3.3)"
                                          chunk-type (:service-mode c)))
          (update :pipeline conj :ckt-err)
          (assoc :accept? false))

      (not= scm (:sdm c))
      (-> (update :problems conj (problem :scm "SCM %d, but the configuration's SDM is %d: the channel is voided (Stream §6.7)"
                                          scm (:sdm c)))
          (update :pipeline conj :dcm-err)
          (assoc :accept? false :void? true))))))

(def ^:private ^java.util.concurrent.ConcurrentHashMap layouts
  ;; A sender repeats its configuration (Stream §2.2: present every 200 ms
  ;; or 250 ms, and a sender may send it with every message): its layout
  ;; is worked out once. A rig has a few tag arrays; the cap only bounds a
  ;; sender that keeps changing them
  (java.util.concurrent.ConcurrentHashMap.))

(defn- layout-of [tags]
  (or (.get layouts tags)
      (let [l (field-layout tags)
            ;; What route asks of a layout on every routed message, once
            l (if-let [fields (:fields l)]
                (let [names (set (map :field fields))]
                  (assoc l :depths (depths l)
                         :mandatory? (boolean (and (names :x) (names :y) (some :colour? fields)))))
                l)]
        (when (> (.size layouts) 256) (.clear layouts))
        (.put layouts tags l)
        l)))

(defn- route
  "Channel c after a routed configuration in msg, with the problems and
   events it brings."
  [c {:keys [cfl service-id service-mode tags timestamp]}]
  (let [layout (layout-of tags)
        sdm (bit-and (bit-shift-right (long cfl) 4) 3)
        config [service-id service-mode tags sdm]
        changed? (and (:open? c) (not= config (:config c)))
        fresh? (or (not (:open? c)) changed?)
        ;; Hello §6.3.3 CnlRted: routed to a new service or service mode
        rerouted? (or (not (:open? c)) (not= [service-id service-mode] (subvec (:config c) 0 2)))
        graphic? (#{mode-graphic-continuous mode-graphic-discrete} service-mode)
        mandatory? (:mandatory? layout)
        found (cond-> []
                (:abort layout)
                (conj (problem :config "tag 0x%04X is of a category the spec doesn't define: decoding SHALL abort (Stream §3.4)"
                               (:abort layout)))

                (and graphic? (not (:abort layout)) (not mandatory?))
                (conj (problem :config "the tags lack X, Y or a colour, which are mandatory (Stream §3.4)"))

                (zero? (long service-mode))
                (conj (problem :config "routed to service mode Void, which SHALL be avoided (Stream §2.2)"))

                (and service-mode (not graphic?) (pos? (long service-mode)))
                (conj (problem :config "service mode 0x%02X: this mock is a laser graphic service (Stream §2.2)"
                               service-mode))

                (and changed? (:changed-ts c)
                     (not (before? timestamp (:changed-ts c)))
                     (< (wrap32 (- (long timestamp) (long (:changed-ts c)))) config-change-us))
                (conj (problem :config "the configuration changed %d ms after the last change: not faster than 100 ms (Stream §2.2)"
                               (quot (wrap32 (- (long timestamp) (long (:changed-ts c)))) 1000))))
        usable? (and graphic? (not (:abort layout)) mandatory?)]
    {:channel (cond-> (assoc c :open? true :config config :service-id service-id :service-mode service-mode
                             :sdm sdm :config-ts timestamp
                             :layout (when usable? layout))
                fresh? (assoc :changed-ts timestamp)
                changed? (dissoc :pending))
     :problems (cond-> found
                 (and changed? (:pending c))
                 (conj (problem :fragments "the configuration changed before the fragmented frame ended (Stream §2.1)")))
     :pipeline (cond-> #{}
                 rerouted? (conj :cnl-rted)
                 (and changed? (:pending c)) (conj :frg-err)
                 (seq found) (conj :cfg-err)
                 (and service-mode (not graphic?)) (conj :sm-err))}))

(defn- cut-short
  "Problems for the channels whose fragmented frame is still waiting on its
   last fragment when why (a string) ends them (Stream §2.1)."
  [channels why]
  (for [[channel {:keys [pending]}] channels
        :when pending]
    (problem :fragments "the frame at %d on channel %d got no last fragment before %s (Stream §2.1)"
             (:first-ts pending) channel why)))

(defn- process-message
  "Message m (parse-message) on sender connection s: [msg s']."
  [msg m s]
  (let [{:keys [channel-id has-config? chunk-type timestamp cfl scwc service-id service-mode]} m
        sequel? (>= (long chunk-type) chunk-sequel)
        routing? (and has-config? (bit? cfl 0))
        close? (and has-config? (bit? cfl 1))
        c0 (get-in s [:channels channel-id] {})
        config-problems (when has-config?
                          (cond-> []
                            (not (zero? (bit-and (long cfl) 0xCC)))
                            (conj (problem :unused-bits "CFL 0x%02X: reserved bits set (Stream §2.2)" cfl))

                            (and (not routing?) (not (zero? (bit-and (long cfl) 0x30))))
                            (conj (problem :unused-bits "CFL 0x%02X: SDM set without Routing (Stream §2.2)" cfl))

                            (and (not routing?) (not (zero? (bit-or (long scwc) (long service-id) (long service-mode)))))
                            (conj (problem :unused-bits "SCWC, service ID or mode set without Routing (Stream §2.2)"))))
        {c :channel route-problems :problems route-events :pipeline}
        (if routing? (route c0 m) {:channel c0 :problems [] :pipeline #{}})
        ts-back? (and (not sequel?) (:last-ts s) (before? timestamp (:last-ts s)))
        ts-problems (when ts-back?
                      [(problem :timestamps "timestamp %d after %d: they increase monotonically on a connection (Hello §6, Stream §2.1)"
                                timestamp (:last-ts s))])
        void-chunk? (= chunk-type chunk-void)
        ;; Stream §2.2 counts from one configuration to the next, so a late
        ;; one breaks the rule too; the message that closes the channel
        ;; needs none
        gap-problems (when (and (not sequel?) (not void-chunk?) (not close?) (:open? c0) (:config-ts c0)
                                (not (before? timestamp (:config-ts c0)))
                                (> (wrap32 (- (long timestamp) (long (:config-ts c0)))) config-resend-us))
                       [(problem :config "%d µs after the last configuration: it is present every 200 or 250 ms (Stream §2.2)"
                                 (wrap32 (- (long timestamp) (long (:config-ts c0)))))])
        ;; Hello §6.3.3 CCErr: any message but a void one, on a channel not routed
        closed-channel? (and (not void-chunk?) (not (:open? c)))
        msg (-> msg
                (assoc :channel-id channel-id :has-config? has-config? :chunk-type chunk-type :timestamp timestamp)
                (cond-> (contains? m :duration-us) (assoc :duration-us (:duration-us m)))
                (cond-> has-config? (assoc :service-id service-id :service-mode service-mode
                                           :tags (:tags m) :close? close?)
                  (:chunk-flags m) (assoc :once? (and (not= chunk-type chunk-wave) (bit? (:chunk-flags m) 0)))
                  sequel? (assoc :last-fragment? (:last-fragment? m))
                  (:open? c) (assoc :routed-service (:service-id c)))
                ;; Most messages break no rule: nothing to add, no map to copy
                (cond-> (seq config-problems) (update :problems into config-problems)
                        (seq route-problems) (update :problems into route-problems)
                        (seq ts-problems) (update :problems into ts-problems)
                        (seq gap-problems) (update :problems into gap-problems)
                        (seq route-events) (update :pipeline into route-events))
                (cond-> ts-back? (update :input conj :bp-err))
                (cond-> closed-channel?
                  (-> (update :problems conj (problem :config "a message on channel %d, which isn't open: Routing opens a channel (Stream §2.2, Hello §6.3.3 CCErr)"
                                                      channel-id))
                      (update :input conj :cc-err))))
        ^bytes b (:bytes msg)
        [msg c]
        (cond
          (or void-chunk? closed-channel?) [msg c]

          (data-chunks chunk-type)
          (let [{:keys [problems pipeline accept? void?]} (chunk-checks m c)
                msg (-> msg (update :problems into problems) (update :pipeline into pipeline))
                c (cond-> c void? (assoc :open? false :layout nil :pending nil))]
            (cond
              (not accept?) [msg c]
              (nil? (:layout c)) [(-> msg
                                      (update :problems conj (problem :config "data, but no usable configuration describes it (Stream §3.4)"))
                                      (update :pipeline conj :cfg-err))
                                  c]
              (= chunk-type chunk-wave) [msg c]
              (= chunk-type chunk-frame-samples)
              [(cond-> (frame msg b (:data-from m) (:data-to m) c)
                 (:pending c)
                 (-> (update :problems conj (problem :fragments "a whole frame before the fragmented one ended (Stream §2.1)"))
                     (update :pipeline conj :frg-err)))
               (dissoc c :pending)]
              :else [(cond-> msg
                       (:pending c)
                       (-> (update :problems conj (problem :fragments "a first fragment before the last one's frame ended (Stream §2.1)"))
                           (update :pipeline conj :frg-err)))
                     (assoc c :pending {:first-ts timestamp :next 1 :duration-us (:duration-us m)
                                        :once? (bit? (:chunk-flags m) 0)
                                        :parts [(java.util.Arrays/copyOfRange b (int (:data-from m)) (int (:data-to m)))]})]))

          (= chunk-type chunk-sequel)
          (let [{:keys [pending]} c
                expected (when pending (wrap32 (+ (long (:first-ts pending)) (long (:next pending)))))]
            (cond
              (nil? pending)
              [(-> msg (update :problems conj (problem :fragments "a sequel fragment with no first fragment (Stream §2.1)"))
                   (update :pipeline conj :frg-err))
               c]

              (not= timestamp expected)
              [(-> msg (update :problems conj (problem :fragments "sequel timestamp %d, but the first fragment's plus its number is %d (Stream §2.1)"
                                                       timestamp expected))
                   (update :pipeline conj :frg-err))
               (dissoc c :pending)]

              :else
              (let [part (java.util.Arrays/copyOfRange b (int (:data-from m)) (int (:data-to m)))
                    parts (conj (:parts pending) part)]
                (if (:last-fragment? m)
                  (let [whole (byte-array (reduce + (map #(alength ^bytes %) parts)))]
                    (reduce (fn [^long at ^bytes p] (System/arraycopy p 0 whole at (alength p)) (+ at (alength p))) 0 parts)
                    [(-> (frame msg whole 0 (alength whole) c)
                         (assoc :fragments (count parts) :duration-us (:duration-us pending)
                                :once? (:once? pending) :timestamp (:first-ts pending)))
                     (dissoc c :pending)])
                  [msg (assoc c :pending (assoc pending :next (inc (long (:next pending))) :parts parts))]))))

          :else
          [(cond-> msg
             (:open? c) (-> (update :problems conj (problem :chunk-type "chunk type 0x%02X: not one a laser graphic service accepts (Stream §2.1, §3.2, §3.3)" chunk-type))
                            (update :pipeline conj :ckt-err)))
           c])
        s (cond-> (assoc-in s [:channels channel-id] c)
            (not sequel?) (assoc :last-ts timestamp))]
    (if close?
      [(-> msg
           (update :closed-channels (fnil conj []) channel-id)
           (update :problems into (cut-short {channel-id c} "its channel closed")))
       (update s :channels dissoc channel-id)]
      [msg s])))


;; Acknowledgements (Hello §6.3.3)

(def ^:private input-bits
  {:cc-err 13 :bp-err 11 :mv-err 8 :seq-type-1 4 :seq-type-2 5 :seq-type-3 6 :new 0})

(def ^:private pipeline-bits
  {:pvl-err 13 :mcl-err 11 :dcm-err 9 :ckt-err 8 :cfg-err 7 :frg-err 6 :sm-err 4 :cnl-clsd 1 :cnl-rted 0})

(defn- flags-of [bits events]
  (reduce (fn [acc e] (if-let [b (bits e)] (bit-or (long acc) (bit-shift-left 1 (long b))) acc)) 0 events))

(defn- ack
  "The acknowledgement fields for msg, with the events since the last one
   (Hello §6.3.3): result, input event flags, pipeline event flags of the
   message's channel, and the status flags."
  [msg input-events pipeline-events open-channels?]
  {:result (cond (:malformed? msg) 0xEE (:empty-close? msg) 0xEB :else 0x00)
   :input-flags (flags-of input-bits input-events)
   :pipeline-flags (flags-of pipeline-bits pipeline-events)
   :status-flags (if open-channels? 0x01 0x00)})


;; Datagrams

(defn- sequence-check
  "Hello §2.1, §6: +1 per packet on a connection, wrapping at 16 bits; the
   first packet's number is arbitrary. {:problems :events :duplicate?
   :ahead?}: ahead? when sq is the next number or later, so the connection
   keeps the highest number seen and a late packet isn't taken for lost ones
   (§6.3.3 SeqErr types: 1 not +1, 2 a duplicate, 3 missing numbers)."
  [s sq]
  (if-let [last-seq (:seq s)]
    (let [expected (bit-and (inc (long last-seq)) 0xFFFF)
          dup? (= sq last-seq)
          ahead? (< (bit-and (- (long sq) expected) 0xFFFF) 0x8000)]
      (if (= sq expected)
        {:ahead? true}
        {:problems [(problem :sequence "%d, expected %d%s (Hello §6)" sq expected
                             (cond dup? ": a duplicate, discarded" ahead? ": packets missing" :else ": late"))]
         :events (cond dup? #{:seq-type-1 :seq-type-2}
                       ahead? #{:seq-type-1 :seq-type-3}
                       :else #{:seq-type-1})
         :duplicate? dup?
         :ahead? (and ahead? (not dup?))}))
    {:ahead? true}))

(def ^:private hello-requests
  "Hello §2.1's requests a server answers outside IDN-RT: ping, client
   group, scan, service map, and the parameter requests."
  #{0x08 0x0C 0x10 0x12 0x20 0x22 0x28})

(defn decode-step
  "Read one datagram {:port :ns :bytes} (and :address when the receiver knows
   it) given state, from {} on. Returns [msg state'].

   A sender is [address port], or its port without an address: each is one
   connection (Hello §7.1). msg has :cmd and :seq, :problems (the rules it
   breaks, see check), and for a channel message its headers (any other
   command keeps its :payload, nil when empty); a frame
   (single or reassembled from fragments) has :frame? and its :samples.
   :closed-channels are those a close shut; :ack the acknowledgement to
   send for a 0x41 or 0x45 (Hello §6.3).

   opts :samples? false (default true): a frame has its :points instead of
   its raw :samples, :hints and :intensities; for a receiver, which keeps
   only points (wire/points reads either)."
  ([state d] (decode-step state d nil))
  ([state {:keys [address port ns ^bytes bytes] :as d} {:keys [samples?] :or {samples? true}}]
  (let [n (alength bytes)
        sender (if address [address port] port)
        base (assoc (dissoc d :bytes) :cmd nil :seq nil :problems [] :input #{} :pipeline #{})]
    (if (< n 4)
      [(-> base (update :problems conj (problem :hello-header "%d octets: an IDN-Hello packet has 4 at least, smaller ones are discarded (Hello §2.1)" n))
           (assoc :discarded? true))
       state]
      (let [cmd (u8 bytes 0)
            flags (u8 bytes 1)
            sq (u16 bytes 2)
            payload (java.util.Arrays/copyOfRange bytes 4 n)
            ;; A command that carries no channel message keeps its payload,
            ;; nil when it has none
            base (cond-> (assoc base :cmd cmd :seq sq)
                   (not (#{cmd-channel-message cmd-channel-message-ack} cmd))
                   (assoc :payload (when (pos? (alength payload)) payload)))
            base (cond-> base
                   (not (zero? (bit-and flags 0xF0)))
                   (update :problems conj (problem :unused-bits "Hello flags 0x%02X: bits 7-4 are 0000 (Hello §2.1)" flags)))
            s0 (get-in state [:senders sender])
            ;; A message's own timestamp, when it has one that counts (not a
            ;; sequel fragment's)
            ts (when (and (message-cmds cmd) (>= (alength payload) min-total-size) (< (u8 payload 3) chunk-sequel))
                 (u32 payload 4))
            ;; Hello §7.2: a link is timed out by a second without packets.
            ;; Recorded datagrams are judged by when they arrived, but a
            ;; receiver that stalls (a pause of the JVM it runs in) delays
            ;; them all; a sender's timestamps match when it sent (Hello §6),
            ;; so they must show the silence too
            timed-out? (and s0 ns (:last-ns s0)
                            (> (- (long ns) (long (:last-ns s0))) link-timeout-ns)
                            (or (nil? ts) (nil? (:last-ts s0))
                                (> (wrap32 (- (long ts) (long (:last-ts s0)))) (quot link-timeout-ns 1000))))
            s (when-not timed-out? s0)
            rt? (or (message-cmds cmd) (= cmd cmd-abort))]
        (cond
          (= cmd cmd-void) [base state]

          ;; Received when the receiver doesn't answer Hello requests itself
          (hello-requests cmd) [(assoc base :hello-request? true) state]

          (not rt?)
          [(update base :problems conj
                   (if (= cmd cmd-ack)
                     (problem :hello-header "command 0x47 is the acknowledgement a server sends (Hello §6.3.3), not a request")
                     (problem :hello-header "command 0x%02X: not an IDN-RT command (Hello §2.1)" cmd)))
           state]

          :else
          (let [{seq-found :problems seq-events :events :keys [duplicate? ahead?]} (sequence-check s sq)
                base (-> base
                         (update :problems into seq-found)
                         (update :input into seq-events)
                         (cond-> timed-out? (-> (assoc :closed-channels (vec (keys (:channels s0))) :timed-out? true)
                                                (update :problems into (cut-short (:channels s0) "its link timed out")))))
                parsed (when (and (message-cmds cmd) (pos? (alength payload))) (parse-message payload))
                [msg s']
                (cond
                  ;; Hello §6: the server SHOULD discard duplicates
                  duplicate?
                  [(assoc base :duplicate? true) s]

                  (= cmd cmd-abort)
                  [(cond-> (-> base
                               (update :closed-channels (fnil into []) (keys (:channels s)))
                               (update :problems into (cut-short (:channels s) "an abort")))
                     (pos? (alength payload))
                     (update :problems conj (problem :hello-header "an abort has no payload, this one %d octets (Hello §6.2.3)" (alength payload))))
                   s]

                  (and (nil? parsed) (close-cmds cmd) (nil? s))
                  [(-> base (update :problems conj (problem :hello-header "an empty close without a connection (Hello §6.2.2)"))
                       (assoc :empty-close? true))
                   nil]

                  (nil? parsed) [base (or s {})]

                  (:malformed parsed)
                  [(-> base (update :problems conj {:rule :message-size :detail (:malformed parsed)})
                       (assoc :malformed? true))
                   ;; Hello §6.1: discarded, and it opens no connection
                   s]

                  (:content-id parsed)
                  [(-> base
                       (update :problems conj (problem :content-id "content ID 0x%04X: not a channel message (CNL bit 7 clear, Stream §2, §2.1)"
                                                       (:content-id parsed)))
                       (update :input conj :mv-err))
                   (or s {})]

                  :else
                  (process-message (cond-> (assoc base :bytes payload) (not samples?) (assoc ::points-only? true))
                                   parsed (or s {})))
                msg (dissoc msg :bytes ::points-only?)
                new? (and s' (nil? s))
                msg (cond-> msg new? (-> (assoc :new-connection? true) (update :input conj :new)))
                s' (when s' (assoc s' :seq (if (or ahead? (nil? (:seq s'))) sq (:seq s'))
                                   :last-ns ns
                                   :input (into (:input s' #{}) (:input msg))))
                channel (:channel-id msg)
                pipeline (into (get-in s' [:pipeline channel] #{}) (:pipeline msg))
                s' (if (and s' channel) (assoc-in s' [:pipeline channel] pipeline) s')
                ;; Hello §6.1: a malformed packet doesn't reach the session
                closing? (and (closing-cmds cmd) (not (:malformed? msg)) (not duplicate?))
                msg (cond-> msg
                      (and closing? s') (-> (update :closed-channels (fnil into []) (keys (:channels s')))
                                            (update :problems into (when-not (= cmd cmd-abort)
                                                                     (cut-short (:channels s') "the connection closed"))))
                      (ack-cmds cmd)
                      (assoc :ack (ack msg (:input s' #{})
                                       (cond-> pipeline
                                         (and channel (or closing? (not (get-in s' [:channels channel :open?]))))
                                         (conj :cnl-clsd))
                                       (and (not closing?) (some :open? (vals (:channels s')))))))
                s' (when s'
                     (cond-> s'
                       (ack-cmds cmd) (-> (assoc :input #{}) (update :pipeline dissoc channel))))]
            [(update msg :closed-channels #(some-> % distinct vec))
             (if (or closing? (nil? s'))
               (update state :senders dissoc sender)
               (assoc-in state [:senders sender] s'))])))))))

(defn expire
  "state with the senders that sent nothing for the link timeout (Hello
   §7.2, 1 s) before now-ns dropped, and those senders: [state' senders]."
  [state now-ns]
  (let [gone (keep (fn [[sender s]] (when (> (- (long now-ns) (long (or (:last-ns s) 0))) link-timeout-ns) sender))
                   (:senders state))]
    [(update state :senders #(apply dissoc % gone)) (vec gone)]))

(defn- decode-all*
  "[messages state]: datagrams decoded in arrival order, and the state after
   the last."
  [datagrams]
  (reduce (fn [[acc state] d]
            (let [[msg state] (decode-step state d)]
              [(conj acc msg) state]))
          [[] {}]
          datagrams))

(defn decode-all
  "Decode recorded datagrams in arrival order (see decode-step)."
  [datagrams]
  (first (decode-all* datagrams)))

(defn closed?
  "Do one sender's decoded messages, in order, end with a graceful close, a
   0x44 or 0x45 that closes its connection (Hello §6.2.2)? An abort, a
   channel closed by its own message, a link that timed out, a close with
   no connection to close, and anything sent after the close are not one."
  [msgs]
  (let [{:keys [cmd empty-close?]} (last msgs)]
    (boolean (and (close-cmds cmd) (not empty-close?)))))

(defn- unfinished
  "Problems for the fragmented frames state still waits on the last fragment
   of: the stream ended first (Stream §2.1)."
  [state]
  (for [[sender {:keys [channels]}] (:senders state)
        [channel {:keys [pending]}] channels
        :when pending]
    (cond-> {:rule :fragments :channel-id channel
             :detail (format "the frame at %d got no last fragment before the stream ended (Stream §2.1)"
                             (:first-ts pending))}
      (vector? sender) (assoc :address (first sender) :port (second sender))
      (not (vector? sender)) (assoc :port sender))))

(defn unexpected-command
  "The detail of a problem with cmd, from a sender that may send only
   commands."
  [cmd commands]
  (format "command 0x%02X, but this sender sends only %s"
          cmd (pr-str (sort (map #(format "0x%02X" %) commands)))))

(defn check
  "What in datagrams ({:address :port :ns :bytes}, in arrival order) breaks
   the IDN-RT and IDN-Stream rules: [{:rule :address :port :seq :detail} …],
   empty when nothing does.
   - :hello-header: 4 octets at least, an IDN-RT command, an abort without
     payload, an empty close only on a connection (Hello §2.1, §6.2)
   - :sequence: +1 per packet on a connection, wrapping at 16 bits; a close,
     an abort or the 1 s link timeout ends the connection (Hello §2.1, §6, §7.2)
   - :message-size: total size = the packet minus its header, in
     0x0008-0xFF00, headers that fit (Hello §6.1, Stream §2.1)
   - :content-id: CNL bit 7 set, a channel message (Stream §2, §2.1)
   - :timestamps: never decrease on a connection, wrapping at 32 bits, sequel
     fragments left out (Hello §6, Stream §2.1)
   - :config: a channel is opened by a routed configuration before it gets
     data (void chunks aside); from one configuration to the next, and to
     any message after it, at most 250 ms by the messages' timestamps (the
     rule for unreliable connections, as UDP is; the message that closes the
     channel aside); changes no faster than every 100 ms; and its tags are
     defined and include X, Y and a colour (Stream §2.2, §3.4)
   - :scm: a chunk's SCM matches the configuration's SDM (Stream §6.7)
   - :chunk-type: frames on a discrete channel, waves on a continuous one
     (Stream §3.2, §3.3)
   - :fragments: a first fragment, then sequels timestamped first + 1, 2, …,
     the last with CCLF set, before any other frame on the channel and
     before the stream ends (Stream §2.1)
   - :frame: a non-empty frame has 2 samples at least, a whole number of
     them, and an invisible first one (Stream §6.2). Wave chunks aren't
     checked yet (§6.1: 20 samples at least, timestamps continuous)
   - :unused-bits: the upper Hello flags, the reserved CFL and chunk flag
     bits, and SDM, SCWC, service ID and mode without Routing are zero
     (Hello §2.1, Stream §2.2, §6.1, §6.2)
   :skip leaves out the rules a test breaks on purpose. :commands, a set,
   is every Hello command the sender may send (#{0x40 0x44} for one that
   streams and closes): any other is a :hello-header problem, Void and the
   Hello requests included.
   A link times out when the datagrams arrived a second apart and the
   sender's timestamps say so too (decode-step)."
  [datagrams & {:keys [skip commands]}]
  (let [skip (set skip)
        [msgs state] (decode-all* datagrams)
        sent (fn [{:keys [cmd] :as msg}]
               (if (and commands cmd (not (contains? commands cmd)))
                 (update msg :problems conj
                         {:rule :hello-header :detail (unexpected-command cmd commands)})
                 msg))]
    (into []
          (remove (comp skip :rule))
          (concat (mapcat (fn [{:keys [address port seq problems]}]
                            (map #(cond-> (assoc % :port port :seq seq) address (assoc :address address))
                                 problems))
                          (map sent msgs))
                  (unfinished state)))))


;; LaserPoints

(defn points
  "A frame message's samples as LaserPoints [x y r g b]: x and y in -1..1,
   colours in 0..1: its :points when decode-step made them, else from its
   raw :samples. nil when it has neither.

   Stream §3.4.7: X and Y are left-aligned signed numbers, the most negative
   -10 V, the most positive +10 V; they are scaled by 127 (8 bits) or 32767
   (16 bits) and -128 or -32768 clamped to -1. Colours are unsigned, the most
   positive full output (§3.4.8). A hint (§3.4.6) divides colours by 4 to the
   power of its CSCL bits, and in format 1 a clear SHT bit closes the
   shutter; an intensity of 0 blanks the beam (§3.4.9). Colours other than
   the ISP-DB25 red, green and blue aren't drawn."
  [{:keys [points samples depths hints intensities]}]
  (if points
    points
   (when samples
    (let [{xb :x yb :y rb :r gb :g bb :b hint-format :hint-format
           :or {xb absent-xy-bits yb absent-xy-bits
                rb absent-colour-bits gb absent-colour-bits bb absent-colour-bits}} depths
          xb (long xb) yb (long yb) rb (long rb) gb (long gb) bb (long bb)
          n (count samples)]
      (loop [i 0 out (transient [])]
        (if (< i n)
          (let [s (nth samples i)
                hint (when hints (nth hints i))
                shift (colour-shift hint)
                dark? (blanked? hint hint-format (when intensities (nth intensities i)))]
            (recur (inc i)
                   (conj! out [(unit-signed (long (nth s 0)) xb) (unit-signed (long (nth s 1)) yb)
                               (colour-value (long (nth s 2)) shift rb dark?)
                               (colour-value (long (nth s 3)) shift gb dark?)
                               (colour-value (long (nth s 4)) shift bb dark?)])))
          (persistent! out)))))))
