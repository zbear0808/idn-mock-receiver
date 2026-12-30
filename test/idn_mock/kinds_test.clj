(ns idn-mock.kinds-test
  "Units of another kind in the rig beside IDN ones: started, shown,
   recorded and replayed through their kind, with the mock knowing nothing
   of their wire."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [idn-mock.buffer :as buffer]
            [idn-mock.fx :as ui]
            [idn-mock.kinds :as kinds]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.record :as record]
            [idn-mock.sim.playback :as playback]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.replay :as replay]
            [idn-mock.toy-kind :as toy]
            [idn-mock.unit.api :as api]
            [idn-mock.units :as units]
            [idn-mock.viewer :as viewer])
  (:import [java.io DataOutputStream File]
           [java.net DatagramPacket DatagramSocket InetAddress]
           [java.nio.charset StandardCharsets]))

(use-fixtures :each (fn [t]
                      (kinds/register! toy/kind :test)
                      (try (t) (finally (kinds/unregister! :toy/points)))))

(defn- client ^DatagramSocket []
  (DatagramSocket. 0 (InetAddress/getLoopbackAddress)))

(defn- send! [^DatagramSocket s u ^bytes b]
  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port u)))))

(def ^:private square [[-0.5 -0.5 0.0 0.0 0.0] [0.5 -0.5 1.0 0.0 0.0] [0.5 0.5 1.0 0.0 0.0]])

(deftest kind-contract-test
  (testing "the toy and the built-in kind keep the contract"
    (is (= [] (api/kind-problems toy/kind)))
    (is (= [] (api/kind-problems (kinds/kind :idn)))))
  (testing "what breaks it"
    (is (= ["not a map"] (api/kind-problems 3)))
    (is (some #{"missing :start!"} (api/kind-problems (dissoc toy/kind :start!))))
    (is (some #{":id must be a qualified keyword"} (api/kind-problems (assoc toy/kind :id :points))))
    (is (some #{"missing :replay :finish"} (api/kind-problems (update toy/kind :replay dissoc :finish)))))
  (testing "options that couldn't be shown"
    (is (= [] (api/kind-problems (assoc toy/kind :options [{:key :serial :label "Serial" :type :int}]))))
    (is (= ["option :a's :type is :float, not one of [:bool :choice :file :int :text]" "option :b is :live?, but there's no :set-option!"]
           (api/kind-problems (assoc toy/kind :options [{:key :a :label "A" :type :float} {:key :b :label "B" :type :int :live? true}])))))
  (testing "an id is taken once"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already taken by :test" (kinds/register! toy/kind :other)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already taken by a built-in" (kinds/register! (assoc toy/kind :id :idn) :other))))
  (testing "an unknown kind fails before anything binds"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown unit kind :acme/none"
                          (units/plan [{:kind :acme/none}] {})))))

(deftest plan-test
  (let [plan (units/plan [{} {:kind :toy/points} {} {:kind :toy/points :port 9000} {:kind :toy/points}]
                         {:port 7255 :name "Bench" :services [{:id 1 :name "A"}]})]
    (testing "ports follow on within a kind; a kind's default port is its own"
      (is (= [7255 0 7256 9000 9001] (map :port plan))))
    (testing "unnamed units are numbered within their kind"
      (is (= ["Bench 1" "Toy 1" "Bench 2" "Toy 2" "Toy 3"] (map :name plan))))
    (testing "the IDN defaults are IDN's: another kind has its own services"
      (is (= [{:id 1 :name "Laser" :default? true}] (:services (second plan))))))
  (testing "ports clash across kinds only on the same protocol"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same address and port"
                          (units/plan [{:name "A" :port 9100} {:name "B" :kind :toy/points :port 9100}] {})))))

(deftest a-mixed-rig-test
  (let [file (doto (File/createTempFile "idn-mock" ".idnrec") (.deleteOnExit))
        rec (record/recorder file)
        u (units/start! (map-indexed (fn [i s] (assoc s :on-record (record/hook rec i)))
                                     [{:name "Left"} {:name "Bench" :kind :toy/points}]))
        u (update-in u [:units 1] assoc :record-options {:serial 7})
        [l b] (:units u)
        s (client)]
    (record/start! rec (:units u))
    (try
      (send! s l (p/frame-packet 1 0 0 square))
      (send! s b (toy/datagram square))
      (send! s b (toy/datagram (take 2 square)))
      (is (api/wait-for! #(and (= 2 (some-> @(:streams b) first val :frames))
                               (some-> @(:streams l) first val :points seq))
                         3000))
      (testing "each unit has its kind, and its streams"
        (is (= [:idn :toy/points] (map :kind (:units u))))
        (is (= [[-0.5 -0.5 0.0 0.0 0.0] [0.5 -0.5 1.0 0.0 0.0]] (-> @(:streams b) first val :points))))
      (testing "the status line is the kind's"
        (is (str/starts-with? (units/status b) "Toy on 127.0.0.1:"))
        (is (str/includes? (units/totals (:units u)) "2 units   0 Hello requests answered   1 stream datagrams")))
      (testing "a caption's first line is the kind's"
        (let [[k st] (first @(:streams b))]
          (is (str/starts-with? (first (viewer/caption (:stream-label toy/kind) k st)) "toy from 127.0.0.1:"))
          (testing "and a timeout says the kind's reason"
            (is (some #{"timed out: nothing for 3 s"}
                      (viewer/caption (:stream-label toy/kind) k (assoc (api/darken st :timed-out) :dark-reason "nothing for 3 s")))))))
      (finally (.close s) (units/stop! u) (record/close! rec)))
    (testing "the recording names each unit's kind, and keeps its :record-options"
      (is (= [:idn :toy/points] (map :kind (:units (record/header file)))))
      (is (= [nil {:serial 7}] (map :options (:units (record/header file))))))
    (testing "and replays each through its kind"
      (let [by (replay/by-fixture (playback/events file))]
        (is (= [3 2] (map (comp count :points) (filter :points (get by ["Bench" 1])))))
        (is (= :dark (:type (peek (get by ["Bench" 1])))))
        (is (= [3] (map (comp count :points) (filter :points (get by ["Left" 1])))))))
    (testing "a recording whose kind isn't loaded replays its other units"
      (kinds/unregister! :toy/points)
      (let [by (replay/by-fixture (playback/events file))]
        (is (= #{["Left" 1]} (set (keys by))))))))

(deftest reads-version-1-recordings-test
  (let [file (doto (File/createTempFile "idn-mock-v1" ".idnrec") (.deleteOnExit))
        ^bytes header (.getBytes (pr-str {:units [{:name "Old" :host "127.0.0.1" :port 7255 :services [{:id 1 :name "Laser" :default? true}]}]
                                          :started-ns 0 :started-at "then"})
                                 StandardCharsets/UTF_8)
        ^bytes d (p/frame-packet 1 0 0 square)
        ^bytes a (.getBytes "127.0.0.1" StandardCharsets/UTF_8)]
    (with-open [out (DataOutputStream. (java.io.FileOutputStream. file))]
      (.write out (.getBytes "IDNREC01" StandardCharsets/US_ASCII))
      (.writeInt out (alength header))
      (.write out header)
      (.writeByte out 0)
      (.writeLong out 5)
      (.writeByte out (alength a))
      (.write out a)
      (.writeShort out 40000)
      (.writeInt out (alength d))
      (.write out d))
    (is (= [:idn] (map :kind (:units (record/header file)))) "every unit IDN")
    (is (= [{:unit 0 :tag 0 :ns 5 :address "127.0.0.1" :port 40000}]
           (map #(dissoc % :bytes) (into [] (record/records file)))))
    (is (= [3] (map (comp count :points) (filter :points (playback/events file)))))))

(deftest the-viewer-shows-another-kind-test
  (ui/with-units-viewer [u [{:name "Left"} {:name "Bench" :kind :toy/points}]]
    (let [b (second (:units u))
          s (client)]
      (try
        (testing "an empty unit's placeholder says what it waits for"
          (is (rx/wait-for! #(= 2 (count (ui/canvases))) 3000)))
        (send! s b (toy/datagram square))
        (is (rx/wait-for! #(some (fn [[k _]] (and (vector? k) (= "Bench" (first k)) (second k))) (ui/canvases)) 3000)
            "the toy's stream gets a canvas under its unit")
        (testing "its details are its kind's"
          (ui/select! "Bench")
          (ui/press! "details-toggle")
          (is (rx/wait-for! #(some-> (ui/text "details") (str/starts-with? "Toy on 127.0.0.1:")) 3000)))
        (finally (.close s))))))

(deftest add-problems-keeps-the-last-20-test
  (is (= (range 15 35) (map :n (:problems (api/add-problems {:problems (mapv #(hash-map :n %) (range 20))}
                                                             (mapv #(hash-map :n %) (range 20 35))))))))

(deftest live-replay-test
  (let [throwing (assoc toy/kind :id :toy/throws
                        :replay (assoc (:replay toy/kind) :step (fn [_ _ _] (throw (ex-info "broken decoder" {})))))
        seen (promise)
        noting (assoc toy/kind :id :toy/notes
                      :replay (assoc (:replay toy/kind) :step (fn [u header r] (deliver seen header) ((:step (:replay toy/kind)) u header r))))]
    (kinds/register! throwing :test)
    (kinds/register! noting :test)
    (try
      (let [f (live/feed)
            hooks [(live/hook f 0) (live/hook f 1)]
            d {:tag 0 :address "127.0.0.1" :port 5 :ns 1 :bytes (toy/datagram square)}]
        ;; Queued before the feed starts, as a unit's first datagrams can be
        ((first hooks) d)
        ((second hooks) d)
        (live/start! f [{:kind :toy/throws :name "Broken"}
                        {:kind :toy/notes :name "Fine" :options {:serial 7} :port 4000}])
        (try
          ((second hooks) (assoc d :ns 2))
          (testing "the units' header entries are the ones start! was given, :options too"
            (is (= {:serial 7} (:options (deref seen 2000 nil)))))
          (testing "a kind that throws stops its own unit only"
            (is (api/wait-for! #(= 2 (count (filter (fn [e] (= ["Fine" 1] (:fixture e))) @(:events f)))) 2000))
            ;; Broken's thread may say so after Fine's events are in
            (is (api/wait-for! #(= 1 (count @(:errors f))) 2000))
            (is (str/includes? (first @(:errors f)) "\"Broken\"")))
          (finally (live/stop! f))))
      (finally
        (kinds/unregister! :toy/throws)
        (kinds/unregister! :toy/notes)))))

(deftest live-plays-the-buffer-out-test
  (let [ms (fn [n] (long (* 1e6 n)))
        frame (fn [at ts] {:type :frame :fixture ["U" 1] :channel :c :ns (ms at) :timestamp (* 1000 ts) :duration-us 5000})
        arrivals [(frame 0 0) (frame 20 20) (frame 85 40) (frame 86 60)]
        times (fn [size lead evs] (map (fn [e] [(:type e) (/ (:ns e) 1e6)]) (second (live/play-out {} size (ms lead) evs))))]
    (testing "none: as they came, the same events"
      (is (identical? arrivals (second (live/play-out {} 0 (ms 50) arrivals)))))
    (testing "each frame when it plays, a late one after the buffer has filled again"
      (is (= [[:frame 30.0] [:frame 50.0] [:frame 115.0] [:frame 135.0]] (times 30 0 arrivals))))
    (testing "a trace still has when each arrived"
      (is (= (map :ns arrivals) (map :arrived-ns (second (live/play-out {} 30 0 arrivals))))))
    (testing "the view's own delay isn't on top of it"
      (is (= [[:frame 0.0] [:frame 20.0]] (take 2 (times 30 50 arrivals)))))
    (testing "as the receiver's own buffer has it"
      (is (= (rest (reductions (fn [b e] (buffer/frame b (:ns e) (:timestamp e) 5000)) (buffer/buffer 30) arrivals))
             (map #(get-in (first (live/play-out {} 30 0 (take % arrivals))) [:c :b]) (range 1 5)))))
    (testing "another size clears what was still to play"
      (let [[bufs _] (live/play-out {} 500 0 (take 2 arrivals))]
        (is (= [:dark :frame] (map :type (second (live/play-out bufs 5 0 [(frame 40 40)])))))
        (is (= [{} [:dark :frame]] (update (live/play-out bufs 0 0 [(frame 40 40)]) 1 (partial mapv :type))))))))

(deftest live-units-come-and-go-test
  (let [feed (live/feed)
        unit {:name "Bench" :kind :toy/points :services [{:id 1}]}
        d (fn [] {:address "a" :port 1 :ns (System/nanoTime) :bytes (toy/datagram square)})
        got (atom [])
        types (fn [n] (rx/wait-for! #(do (swap! got into (live/take-events! feed)) (<= n (count @got))) 3000) (mapv :type @got))]
    (try
      ((live/hook feed 7) (d))
      (live/start-unit! feed 7 unit)
      (is (= [:frame] (types 1)))
      (live/stop-unit! feed 7)
      (is (= [:frame :dark] (types 2)) "its projector goes dark with it")
      (let [h (live/hook feed 7)]
        (live/start-unit! feed 7 unit)
        (h (d))
        (is (= [:frame :dark :frame] (types 3)) "and the same number again is a new unit"))
      (finally (live/stop! feed)))))

(deftest dark-reasons-test
  (let [s (api/darken (api/with-frame {} square 1 {}) :closed "stop record")]
    (is (some #{"closed: stop record"} (viewer/caption (:stream-label toy/kind) ["a" 1] s)))
    (is (nil? (:dark-reason (api/with-frame s square 2 {}))) "a new frame clears it")
    (is (nil? (:dark-reason (api/darken (assoc s :dark-reason "x") :closed))))))

(deftest finish-at-test
  (let [ends (promise)
        k (assoc toy/kind :id :toy/ends
                 :replay (assoc (:replay toy/kind) :finish-at (fn [u end-ns] (deliver ends end-ns) ((:finish (:replay toy/kind)) u))))
        file (doto (File/createTempFile "idn-mock" ".idnrec") (.deleteOnExit))]
    (kinds/register! k :test)
    (try
      (let [rec (record/recorder file)
            u (units/start! [{:name "A" :kind :toy/ends :on-record (record/hook rec 0)}])
            s (client)]
        (record/start! rec (:units u))
        (try
          (send! s (first (:units u)) (toy/datagram square))
          (is (api/wait-for! #(seq @(:streams (first (:units u)))) 2000))
          (finally (.close s) (units/stop! u) (record/close! rec))))
      (is (= 2 (count (playback/events file))))
      (is (= (:ns (first (into [] (record/records file)))) (deref ends 0 nil)) "finish-at is told the recording's end")
      (finally (kinds/unregister! :toy/ends)))))

(deftest live-calls-idle-when-due-test
  (let [at (promise)
        k (assoc toy/kind :id :toy/due
                 :replay (assoc (:replay toy/kind)
                                :step (fn [u _ _] [(assoc u :due-at (+ (System/nanoTime) 20000000)) []])
                                :due :due-at
                                :idle (fn [u now] (when (and (:due-at u) (>= (long now) (long (:due-at u)))) (deliver at now)) [(dissoc u :due-at) []])))]
    (kinds/register! k :test)
    (try
      (let [f (live/feed)
            h (live/hook f 0)]
        (live/start! f [{:kind :toy/due :name "D"}])
        (try
          (let [t0 (System/nanoTime)]
            (h {:tag 0 :address "a" :port 1 :ns t0 :bytes (byte-array 0)})
            (let [t (deref at 1000 nil)]
              (is t "idle runs when due")
              (is (< (- (long t) t0) 80000000) "at its due time (20 ms), not the next 100 ms tick")))
          (finally (live/stop! f))))
      (finally (kinds/unregister! :toy/due)))))

(deftest a-kinds-functions-run-in-its-loader-test
  ;; An add-on's kind, registered with its loader as idn-mock.addons does:
  ;; every function the mock calls sees that loader as the thread's context
  ;; one, on whichever thread calls it
  (let [loader (java.net.URLClassLoader. (make-array java.net.URL 0) (.getContextClassLoader (Thread/currentThread)))
        seen (atom {})
        note (fn [k f] (fn [& args] (swap! seen assoc k (.getContextClassLoader (Thread/currentThread))) (apply f args)))
        r (:replay toy/kind)
        k (-> (assoc toy/kind :id :toy/loader)
              (update :ports #(note :ports %))
              (update :start! #(note :start! %))
              (update :stop! #(note :stop! %))
              (update :status #(note :status %))
              (assoc :brief (note :brief (fn [_] "toy")))
              (assoc :totals (note :totals (fn [us] (str (count us) " toys"))))
              (update :stream-label #(note :stream-label %))
              (assoc :replay (assoc r :step (note :step (:step r)) :idle (note :idle (:idle r)) :finish (note :finish (:finish r)))))
        file (doto (File/createTempFile "idn-mock" ".idnrec") (.deleteOnExit))]
    (kinds/register-all! [k] :test loader)
    (try
      (let [rec (record/recorder file)
            u (units/start! [{:name "L" :kind :toy/loader :on-record (record/hook rec 0)}])
            unit (first (:units u))
            s (client)]
        (record/start! rec (:units u))
        (try
          (send! s unit (toy/datagram square))
          (is (api/wait-for! #(seq @(:streams unit)) 2000))
          (units/status unit)
          (units/brief unit)
          (units/totals [unit])
          (let [[sk st] (first @(:streams unit))]
            ((#'viewer/stream-label (kinds/of unit)) sk st))
          (finally (.close s) (units/stop! u) (record/close! rec))))
      (testing "the unit, the window and playback"
        (is (seq (playback/events file)))
        (is (= #{:ports :start! :stop! :status :brief :totals :stream-label :step :finish} (set (keys @seen))))
        (is (every? #(identical? loader %) (vals @seen))
            (str "not in its loader: " (keys (remove #(identical? loader (val %)) @seen)))))
      (reset! seen {})
      (testing "the live feed's thread"
        (let [f (live/feed)]
          (live/start! f [{:kind :toy/loader :name "L"}])
          (try
            ((live/hook f 0) {:tag 0 :address "127.0.0.1" :port 5 :ns 1 :bytes (toy/datagram square)})
            (is (api/wait-for! #(contains? @seen :idle) 2000))
            (finally (live/stop! f))))
        (is (= #{:step :idle} (set (keys @seen))))
        (is (every? #(identical? loader %) (vals @seen))))
      (finally (kinds/unregister! :toy/loader)))))
