(ns idn-mock.rig-test
  "Units added, changed and removed while the others run."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [idn-mock.fx :as ui]
            [idn-mock.kinds :as kinds]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.rig :as rig]
            [idn-mock.toy-kind :as toy])
  (:import [java.net DatagramSocket InetAddress InetSocketAddress]))

(use-fixtures :each (fn [t]
                      (kinds/register! toy/kind :test)
                      (try (t) (finally (kinds/unregister! :toy/points)))))

(defn- hold
  "A socket on port of loopback (0: a free one), as another program's."
  ^DatagramSocket [port]
  (doto (DatagramSocket. nil) (.bind (InetSocketAddress. (InetAddress/getLoopbackAddress) (int port)))))

(defn- free-run
  "The first of n free ports in a row."
  [n]
  (loop [tries 50]
    (let [p (with-open [s (hold 0)] (.getLocalPort s))
          ok? (try (dotimes [i n] (.close (hold (+ p i)))) true (catch Exception _ false))]
      (cond ok? p
            (pos? tries) (recur (dec tries))
            :else (throw (ex-info "No free ports in a row" {}))))))

(defn- start! [specs defaults]
  (rig/start! specs (merge {:host "127.0.0.1"} defaults)))

(defmacro ^:private with-rig [[r started] & body]
  `(let [~r ~started]
     (try ~@body (finally (rig/close! ~r)))))

(defn- ports [r] (mapv #(get-in % [:unit :port]) @(:entries r)))
(defn- names [r] (mapv #(get-in % [:opts :name]) @(:entries r)))

(defn- frame! [s e sq]
  (ui/send! s (:unit e) (p/frame-packet sq 0 (* 1000 (long sq)) [[0 0 0 0 0] [0.5 0.5 1 0 0]])))

(defn- frames [e] (some-> @(:streams (:unit e)) first val :frames))

(deftest adding-test
  (let [port (free-run 4)]
    (with-rig [r (start! [] {:port port :name "Mock"})]
      (testing "from none: the kind's own name and port, then the next"
        (dotimes [_ 3] (rig/add! r {}))
        (is (= ["Mock" "Mock 2" "Mock 3"] (names r)))
        (is (= [port (+ port 1) (+ port 2)] (ports r))))
      (testing "a removed unit's name and port are free again"
        (rig/remove! r (:id (second @(:entries r))))
        (rig/add! r {})
        (is (= ["Mock" "Mock 3" "Mock 2"] (names r)))
        (is (= [port (+ port 2) (+ port 1)] (ports r))))
      (testing "another kind, beside them"
        (is (= "Toy" (get-in (rig/add! r {:kind :toy/points}) [:opts :name]))))
      (testing "another unit's name or port is refused, and nothing is added"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already a unit named" (rig/add! r {:name "Mock"})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is \"Mock\"'s" (rig/add! r {:port port})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown unit kind" (rig/add! r {:kind :acme/none})))
        (is (= 4 (count @(:entries r))))))))

(deftest a-taken-port-test
  (let [port (free-run 3)]
    (testing "the kind's own port, held by another program, is said, not passed over"
      (with-open [_ (hold port)]
        (with-rig [r (start! [{} {}] {:port port})]
          (let [[a b] @(:entries r)]
            (is (nil? (:unit a)))
            (is (string? (:error a)))
            (is (= (+ port 1) (:port (:unit b))) "the others start"))
          (is (= 1 (count (keep :unit @(:entries r))))))))
    (testing "and tried again once it's free"
      (let [held (hold port)]
        (with-rig [r (start! [{}] {:port port})]
          (let [{:keys [id error]} (first @(:entries r))]
            (is error)
            (.close held)
            (is (= port (get-in (rig/change! r id {}) [:unit :port])))
            (is (nil? (:error (first @(:entries r)))))))))
    (testing "a later unit takes the next one that's free"
      (with-open [_ (hold (+ port 1))]
        (with-rig [r (start! [{}] {:port port})]
          (is (= (+ port 2) (:port (:unit (rig/add! r {}))))))))))

(deftest duplicate-test
  (with-rig [r (start! [{:name "Left" :port (free-run 3) :buffer-ms 30
                         :services [{:id 1 :name "A" :default? true} {:id 2 :name "B"}]}] {})]
    (let [a (first @(:entries r))
          b (rig/duplicate! r (:id a))
          c (rig/duplicate! r (:id b))]
      (is (= ["Left" "Left 2" "Left 3"] (names r)))
      (is (apply distinct? (ports r)))
      (is (= (:services (:unit (:unit a))) (:services (:unit (:unit c)))))
      (is (= 30 @(:buffer-size (:unit c)))))))

(deftest changing-test
  (with-rig [r (start! [{:name "Left"} {:name "Right"}] {})]
    (let [[l rt] @(:entries r)
          s (ui/sender)]
      (try
        (frame! s l 1)
        (frame! s rt 1)
        (is (rx/wait-for! #(= [1 1] (map frames [l rt])) 3000))
        (testing "the buffer changes without a restart"
          (let [e (rig/change! r (:id l) {:buffer-ms 40})]
            (is (identical? (:socket (:unit l)) (:socket (:unit e))))
            (is (= 40 @(:buffer-size (:unit e))))
            (is (= 40 (get-in e [:opts :buffer-ms])))))
        (testing "a new name restarts that unit, with the buffer it had, and no other"
          (let [e (rig/change! r (:id l) {:name "Centre"})]
            (is (= (:id l) (:id e)))
            (is (.isClosed ^DatagramSocket (:socket (:unit l))))
            (is (= "Centre" (get-in e [:unit :unit :name])))
            (is (= 40 @(:buffer-size (:unit e))))
            (is (= {} @(:streams (:unit e))))
            (frame! s rt 2)
            (is (rx/wait-for! #(= 2 (frames rt)) 3000) "the other kept its connection")))
        (testing "what can't be is refused, and the unit left running"
          (is (thrown? clojure.lang.ExceptionInfo (rig/change! r (:id l) {:name "Right"})))
          (is (thrown? clojure.lang.ExceptionInfo (rig/change! r (:id l) {:buffer-ms 5000})))
          (is (thrown? clojure.lang.ExceptionInfo (rig/change! r (:id l) {:kind :toy/points})))
          (is (not (.isClosed ^DatagramSocket (:socket (:unit (first @(:entries r))))))))
        (testing "options its kind won't start with leave it stopped, saying why"
          (let [e (rig/change! r (:id l) {:services [{:id 1 :name "A"} {:id 1 :name "B"}]})]
            (is (nil? (:unit e)))
            (is (string? (:error e))))
          (is (:unit (rig/change! r (:id l) {:services [{:id 1 :name "A" :default? true}]})) "until they're put right"))
        (finally (.close s))))))

(deftest a-kinds-own-options-test
  (kinds/register! (assoc toy/kind :id :toy/numbered :name "Numbered"
                          :options [{:key :serial :label "Serial" :type :int :min 1 :default 700 :unique? true}
                                    {:key :mode :label "Mode" :type :choice :choices ["a" "b"]}])
                   :test)
  (try
    (with-rig [r (start! [] {})]
      (let [a (rig/add! r {:kind :toy/numbered})
            b (rig/add! r {:kind :toy/numbered})
            c (rig/duplicate! r (:id b))]
        (is (= [nil 701 702] (map #(get-in % [:opts :serial]) [a b c])) "each unit has a serial of its own")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Serial is 1 or more, not 0" (rig/change! r (:id a) {:serial 0})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Mode is one of a, b" (rig/change! r (:id a) {:mode "c"})))
        (is (= "b" (get-in (rig/change! r (:id a) {:mode "b"}) [:opts :mode])))))
    (finally (kinds/unregister! :toy/numbered))))

(deftest a-rig-from-another-run-test
  (let [port (free-run 2)]
    (with-rig [r (rig/restore! [{:name "Left" :port port} {:name "Gone" :kind :acme/none} {:name "Left" :port (inc port)}]
                               {:host "127.0.0.1"})]
      (is (= [nil true true] (map #(when (:error %) true) @(:entries r))) "what can't start says why, the rest does")
      (is (= ["Left" "Gone" "Left"] (map :name (rig/specs r))) "and is kept")
      (is (:unit (rig/add! r {})) "a unit of a kind that isn't loaded doesn't stop others being added")
      (rig/remove! r (:id (second @(:entries r))))
      (is (= 3 (count @(:entries r)))))))

(deftest taps-test
  (with-rig [r (start! [{:name "Left"}] {})]
    (let [got (atom {})
          make (fn [k] (fn [{:keys [id]}] (fn [d] (swap! got update [k id] (fnil conj []) (:tag d)))))
          s (ui/sender)
          l (first @(:entries r))
          n (fn [k e] (count (get @got [k (:id e)])))]
      (try
        (rig/tap! r :a (make :a))
        (rig/tap! r :b (make :b))
        (frame! s l 1)
        (is (rx/wait-for! #(= [1 1] [(n :a l) (n :b l)]) 3000) "a running unit's, to both")
        (let [e (rig/add! r {:name "Right"})]
          (frame! s e 1)
          (is (rx/wait-for! #(= 1 (n :a e)) 3000) "a unit added later too")
          (rig/untap! r :a)
          (frame! s e 2)
          (is (rx/wait-for! #(= 2 (n :b e)) 3000))
          (is (= 1 (n :a e)) "no more once it's taken off"))
        (testing "a restarted unit's still goes to it"
          (let [e (rig/change! r (:id l) {:name "Centre"})]
            (frame! s e 1)
            (is (rx/wait-for! #(= 2 (n :b l)) 3000))))
        (finally (.close s))))))

(deftest specs-test
  (let [port (free-run 3)
        specs (with-rig [r (start! [{:name "Left" :buffer-ms 20}] {:port port :keep 64})]
                (rig/add! r {:kind :toy/points :name "Bench"})
                (rig/specs r))]
    (is (not-any? #(some % [:host :keep :on-record]) specs))
    (with-rig [r (start! specs {:keep 64})]
      (is (= ["Left" "Bench"] (names r)))
      (is (= port (first (ports r))))
      (is (= specs (rig/specs r))))))
