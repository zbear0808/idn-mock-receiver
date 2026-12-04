(ns idn-mock.wire-test
  "The decoder and the rules, on datagrams built from literal octets
   (idn-mock.packets), one spec rule at a time."
  (:require [clojure.test :refer [deftest is testing]]
            [idn-mock.packets :as p]
            [idn-mock.wire :as wire]))

(def ^:private ms 1000000)

(defn- rules [msgs] (set (map :rule (mapcat :problems msgs))))

(defn- decode [& packets]
  (wire/decode-all (map-indexed (fn [i b] (p/datagram b (* i ms))) packets)))

(def ^:private opened
  "A routed config and a square frame on channel 0, sequence 1."
  (p/packet 0x40 1 (p/message {:config {} :data (p/frame-samples p/square)})))

(deftest a-routed-frame-is-drawn-test
  (let [[msg] (decode opened)]
    (is (:frame? msg))
    (is (= [] (:problems msg)))
    (is (= 5 (count (wire/points msg))))
    (testing "x and y scaled by 32767, colours by 255"
      (is (= [(/ -16000 32767.0) (/ -16000 32767.0) 1.0 0.0 0.0] (second (wire/points msg)))))))


;; Fragments (Stream §2.1, §6): the chunk header only in the first, sequels
;; timestamped first + 1, 2, …, the last with CCLF set

(defn- fragmented [& {:keys [sequel-chunk-header? skip-ts]}]
  (let [octets (p/frame-samples p/square)
        [a b c] [(subvec octets 0 10) (subvec octets 10 24) (subvec octets 24)]
        sequel (fn [sq ts part last?]
                 (p/packet 0x40 sq (p/message (cond-> {:chunk 0xC0 :ts ts :data part :cclf last?}
                                                sequel-chunk-header? (assoc :chunk-header? true)))))]
    [(p/packet 0x40 1 (p/message {:chunk 0x03 :ts 5000 :config {} :data a}))
     (sequel 2 (or skip-ts 5001) b false)
     (sequel 3 5002 c true)]))

(deftest a-fragmented-frame-is-reassembled-test
  (let [msgs (apply decode (fragmented))
        [first-msg middle last-msg] msgs]
    (testing "a sample may straddle two fragments"
      (is (= [] (mapcat :problems msgs)))
      (is (not (:frame? first-msg)))
      (is (not (:frame? middle))))
    (testing "the last fragment's CCLF bit ends the frame: it is no configuration"
      (is (:last-fragment? last-msg))
      (is (nil? (:tags last-msg)))
      (is (:frame? last-msg))
      (is (= 3 (:fragments last-msg)))
      (is (= (wire/points (first (decode opened))) (wire/points last-msg))))
    (testing "the frame takes the first fragment's timestamp and duration"
      (is (= [5000 1000] ((juxt :timestamp :duration-us) last-msg))))))

(deftest a-lost-fragment-is-a-fault-test
  (let [msgs (apply decode (fragmented :skip-ts 5007))]
    (is (contains? (rules msgs) :fragments))
    (is (not-any? :frame? msgs))))

(deftest sequels-carry-no-chunk-header-test
  ;; Stream §6, §6.2: the chunk, header and samples, is what is split, so
  ;; only the first fragment has the header. A sender that writes one into
  ;; each sequel too leaves 4 octets too many in the frame
  (let [msgs (apply decode (fragmented :sequel-chunk-header? true))]
    (is (contains? (rules msgs) :frame))))


;; Malformed packets (Hello §6.1): discarded, never fatal

(deftest malformed-messages-are-discarded-test
  (doseq [[what payload] {"config bit, no config" [0x00 0x08 0xC0 0x02 0 0 0 0]
                          "SCWC past the end" [0x00 0x0C 0xC0 0x02 0 0 0 0 0x09 0x01 1 2]
                          "frame with no chunk header" [0x00 0x08 0x80 0x02 0 0 0 0]
                          "total size wrong" [0x00 0x20 0x80 0x00 0 0 0 0]
                          "too short" [0x00 0x04 0x80]}]
    (testing what
      (let [[msg] (decode (p/packet 0x40 1 payload))]
        (is (:malformed? msg))
        (is (contains? (rules [msg]) :message-size))))))


;; The tag array (Stream §3.4)

(defn- layout-of [tags] (wire/field-layout tags))

(deftest tags-that-describe-no-octet-test
  (testing "a Space Modifier (category 1) has no octet"
    (is (= 3 (count (:fields (layout-of [0x1155 0x4200 0x4210 0x527E]))))))
  (testing "a Void with parameter 2 skips two suffix words"
    (is (= [:x :y :r] (map :field (:fields (layout-of [0x0002 0xBEEF 0xBEEF 0x4200 0x4210 0x527E]))))))
  (testing "two precision tags make a 3-octet field"
    (is (= [3 1 1] (map :octets (:fields (layout-of [0x4200 0x4010 0x4010 0x4210 0x527E])))))))

(deftest an-undefined-tag-aborts-test
  (is (= 0x2000 (:abort (layout-of [0x4200 0x4210 0x527E 0x2000]))))
  (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:tags [0x4200 0x4210 0x527E 0x2000]}
                                                  :data [0 0 0 1 1 1]})))]
    (is (contains? (rules msgs) :config))
    (is (not-any? :frame? msgs))))

(deftest a-first-sample-lit-in-any-colour-test
  ;; deep blue 445 nm (0x51BD, Stream §3.4.10) is light too
  (let [tags [0x4200 0x4210 0x527E 0x51BD]
        [msg] (decode (p/packet 0x40 1 (p/message {:config {:tags tags} :data [0 0 0 9 5 5 0 0]})))]
    (is (some #(re-find #"first sample is lit" (:detail %)) (:problems msg)))))


;; Channels (Stream §2.2)

(deftest a-void-keepalive-needs-no-channel-test
  (is (= #{} (rules (decode (p/packet 0x40 1 (p/message {:chunk 0x00})))))))

(deftest data-on-a-closed-channel-test
  (let [msgs (decode (p/packet 0x40 1 (p/message {:data (p/frame-samples p/square)})))]
    (is (contains? (rules msgs) :config))
    (is (not-any? :frame? msgs))))

(deftest a-config-without-routing-opens-nothing-test
  (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:cfl 0x00 :service 0 :mode 0 :tags []}
                                                  :chunk 0x00}))
                     (p/packet 0x40 2 (p/message {:ts 10 :data (p/frame-samples p/square)})))]
    (is (not (:frame? (second msgs))))))

(deftest sdm-and-scm-test
  (testing "SDM with Routing is fine, and a matching SCM draws"
    (let [[msg] (decode (p/packet 0x40 1 (p/message {:config {:cfl 0x11} :chunk-flags 0x10
                                                     :data (p/frame-samples p/square)})))]
      (is (= [] (:problems msg)))
      (is (:frame? msg))))
  (testing "an SCM that doesn't match voids the channel"
    (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:cfl 0x11} :chunk-flags 0x20
                                                    :data (p/frame-samples p/square)}))
                       (p/packet 0x40 2 (p/message {:ts 10 :data (p/frame-samples p/square)})))]
      (is (contains? (rules msgs) :scm))
      (is (not-any? :frame? msgs))))
  (testing "reserved CFL bits"
    (is (contains? (rules (decode (p/packet 0x40 1 (p/message {:config {:cfl 0x05} :chunk 0x00}))))
                   :unused-bits))))

(deftest a-close-forgets-the-configuration-test
  (let [msgs (decode opened
                     (p/packet 0x40 2 (p/message {:ts 10 :config {:cfl 0x03} :chunk 0x00}))
                     (p/packet 0x40 3 (p/message {:ts 20 :data (p/frame-samples p/square)})))]
    (is (= [0] (:closed-channels (second msgs))))
    (is (not (:frame? (nth msgs 2))))
    (is (contains? (rules [(nth msgs 2)]) :config))))

(deftest the-configuration-is-resent-test
  (let [frame #(p/packet 0x40 %1 (p/message {:ts %2 :data (p/frame-samples p/square)}))]
    (is (= #{} (rules (decode opened (frame 2 200000) (frame 3 250000)))))
    (is (= #{:config} (rules (decode opened (frame 2 250001)))))))


;; The connection (Hello §6, §7.2)

(deftest sequence-numbers-test
  (is (= #{} (rules (decode opened (p/packet 0x40 2 (p/message {:chunk 0x00 :ts 1}))))))
  (is (= #{:sequence} (rules (decode opened (p/packet 0x40 5 (p/message {:chunk 0x00 :ts 1}))))))
  (testing "a close ends the connection: the next one starts anywhere, timestamps too"
    (is (= #{} (rules (decode opened (p/packet 0x44 2) (p/packet 0x40 900 (p/message {:config {} :ts 0 :chunk 0x00}))))))))

(deftest a-close-carries-a-message-test
  ;; Hello §6.2.2: the message is processed, then the connection closed
  (let [[msg] (decode (p/packet 0x44 1 (p/message {:config {} :data (p/frame-samples p/square)})))]
    (is (:frame? msg))
    (is (= [0] (:closed-channels msg)))))

(deftest abort-test
  (let [[_ msg] (decode opened (p/packet 0x46 2))]
    (is (= [] (:problems msg)))
    (is (= [0] (:closed-channels msg))))
  (is (= #{:hello-header} (rules (decode opened (p/packet 0x46 2 [1 2]))))))

(deftest acknowledged-commands-test
  (testing "0x41 is a channel message, acknowledged: a new connection, channel routed"
    (let [[msg] (decode (p/packet 0x41 1 (p/message {:config {} :data (p/frame-samples p/square)})))]
      (is (:frame? msg))
      (is (= {:result 0x00 :input-flags 0x0001 :pipeline-flags 0x0001 :status-flags 0x01} (:ack msg)))))
  (testing "0x45 closes and acknowledges: the New event not yet acknowledged, no message so no channel fields, none open"
    (let [[_ msg] (decode opened (p/packet 0x45 2))]
      (is (= {:result 0x00 :input-flags 0x0001 :pipeline-flags 0 :status-flags 0} (:ack msg)))))
  (testing "an empty 0x45 without a connection: result 0xEB"
    (is (= 0xEB (:result (:ack (first (decode (p/packet 0x45 1)))))))))

(deftest the-link-times-out-after-a-second-test
  (let [[_ msg] (wire/decode-all [(p/datagram opened 0)
                                  (p/datagram (p/packet 0x40 2 (p/message {:ts 1 :data (p/frame-samples p/square)}))
                                              (* 1001 ms))])]
    (is (:timed-out? msg))
    (is (= [0] (:closed-channels msg)))
    (is (not (:frame? msg)) "the channel went with the connection")))

(deftest other-commands-on-the-stream-test
  (is (= #{:hello-header} (rules (decode (p/packet 0x47 1)))))
  (is (= #{:hello-header} (rules (decode (p/packet 0x30 1)))) "0x30 is no command")
  (is (= #{} (rules (decode (p/packet 0x10 1)))) "a scan request is Hello's, not the stream's")
  (is (= #{} (rules (decode (p/packet 0x00 1)))) "0x00 is Void: no action"))


;; points (Stream §3.4.6-3.4.9)

(deftest hints-and-intensity-test
  (testing "a format 1 hint with SHT clear closes the shutter"
    (let [tags [0x4200 0x4210 0x527E 0x4101]
          [msg] (decode (p/packet 0x40 1 (p/message {:config {:tags tags} :data [0 0 0 0x01 10 10 255 0x00]})))]
      (is (= [0.0 0.0 0.0] (subvec (second (wire/points msg)) 2)))))
  (testing "CSCL 1 divides colours by 4"
    (let [tags [0x4200 0x4210 0x527E 0x4100]
          [msg] (decode (p/packet 0x40 1 (p/message {:config {:tags tags} :data [0 0 0 0x40 10 10 200 0x40]})))]
      (is (== (/ 50 255.0) (nth (second (wire/points msg)) 2)))))
  (testing "an intensity of 0 blanks the beam"
    (let [tags [0x4200 0x4210 0x527E 0x5C10]
          [msg] (decode (p/packet 0x40 1 (p/message {:config {:tags tags} :data [0 0 0 0 10 10 255 0]})))]
      (is (= 0.0 (nth (second (wire/points msg)) 2))))))


;; What the second review found

(deftest a-malformed-close-closes-nothing-test
  ;; Hello §6.1: a malformed packet doesn't reach the session
  (let [msgs (decode opened
                     (p/packet 0x44 2 [0x00 0x08 0xC0 0x02 0 0 0 0])
                     (p/packet 0x40 3 (p/message {:ts 10 :data (p/frame-samples p/square)})))]
    (is (nil? (:closed-channels (second msgs))))
    (is (:frame? (nth msgs 2)))))

(deftest a-late-packet-is-not-lost-ones-test
  (let [void #(p/packet 0x40 %1 (p/message {:chunk 0x00 :ts %2}))
        msgs (decode opened (void 2 1) (void 3 2) (void 5 4) (void 4 3) (void 6 5))]
    (is (= ["5, expected 4: packets missing (Hello §6)" "4, expected 6: late (Hello §6)"]
           (map :detail (filter #(= :sequence (:rule %)) (mapcat :problems msgs)))))))

(deftest a-duplicate-is-discarded-test
  (let [msgs (decode opened opened)]
    (is (:duplicate? (second msgs)))
    (is (not (:frame? (second msgs))))))

(deftest only-break-moves-to-the-next-head-test
  (is (= [:x :y :r] (map :field (:fields (wire/field-layout [0x1010 0x4200 0x4210 0x527E]))))))

(deftest intensity-is-no-colour-test
  (testing "X, Y and intensity lack the mandatory colour"
    (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:tags [0x4200 0x4210 0x5C10 0x0000]}
                                                    :data [0 0 0 5 5 255]})))]
      (is (contains? (rules msgs) :config))
      (is (not-any? :frame? msgs))))
  (testing "a red first sample with intensity 0 is dark, not lit"
    (let [[msg] (decode (p/packet 0x40 1 (p/message {:config {:tags [0x4200 0x4210 0x527E 0x5C10]}
                                                     :data [0 0 255 0 5 5 255 255]})))]
      (is (= [] (:problems msg))))))

(deftest new-tags-alone-are-no-new-route-test
  ;; Acknowledged first, so its routing is no event of the second
  (let [msgs (decode (p/packet 0x41 1 (p/message {:config {} :data (p/frame-samples p/square)}))
                     (p/packet 0x41 2 (p/message {:ts 200000 :chunk 0x00
                                                  :config {:tags [0x4200 0x4210 0x527E 0x0000]}})))]
    (is (zero? (bit-and 0x0001 (long (:pipeline-flags (:ack (second msgs)))))))))

(deftest data-without-a-decoder-is-a-cfg-err-test
  (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:tags [0x4200 0x4210 0x0000 0x0000]} :chunk 0x00}))
                     (p/packet 0x41 2 (p/message {:ts 10 :data [0 0 0 0]})))]
    (is (pos? (bit-and 0x0080 (long (:pipeline-flags (:ack (second msgs)))))))))

(deftest only-0xC0-is-a-frame-sequel-test
  (let [octets (p/frame-samples p/square)
        msgs (decode (p/packet 0x40 1 (p/message {:chunk 0x03 :ts 5000 :config {} :data (subvec octets 0 10)}))
                     (p/packet 0x40 2 (p/message {:chunk 0xD5 :ts 5001 :data (subvec octets 10) :cclf true})))]
    (is (not-any? :frame? msgs))
    (is (contains? (rules msgs) :chunk-type))))

(deftest void-mode-ignores-data-test
  (let [msgs (decode (p/packet 0x40 1 (p/message {:config {:mode 0x00} :data (p/frame-samples p/square)})))]
    (is (not-any? :frame? msgs))
    (is (not (contains? (rules msgs) :chunk-type)))))

(deftest a-content-id-that-is-no-channel-message-test
  (let [[msg] (decode (p/packet 0x41 1 [0x00 0x08 0x12 0x34 0 0 0 0]))]
    (is (= #{:content-id} (rules [msg])))
    (is (= 0x00 (:result (:ack msg))))
    (is (pos? (bit-and 0x0100 (long (:input-flags (:ack msg)))))) "MVErr"))

(deftest a-frame-unfinished-when-the-stream-ends-test
  (let [octets (p/frame-samples p/square)
        first-only [(p/datagram (p/packet 0x40 1 (p/message {:chunk 0x03 :ts 5000 :config {} :data (subvec octets 0 10)})))]]
    (is (= [:fragments] (map :rule (wire/check first-only))))
    (is (= [] (wire/check (map-indexed (fn [i b] (p/datagram b (* i ms))) (fragmented)))))))
