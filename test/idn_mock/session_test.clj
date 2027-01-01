(ns idn-mock.session-test
  "The window's model without the window: projectors that follow the units,
   the setup kept in a file, recording, and the 3D view's feed."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.fx :as ui]
            [idn-mock.net :as net]
            [idn-mock.receiver :as rx]
            [idn-mock.record :as record]
            [idn-mock.session :as session]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.playback :as playback]
            [idn-mock.sim.scene :as scene])
  (:import [java.io File]))

(def ^:private local {:host "127.0.0.1" :port 0})

(defn- temp ^File [suffix]
  (doto (File/createTempFile "idn-mock" suffix) (.delete) (.deleteOnExit)))

(defmacro ^:private with-session [[s started] & body]
  `(let [~s ~started] (try ~@body (finally (session/close! ~s)))))

(defn- entries [s] @(:entries (:rig s)))
(defn- projectors [s] (:projectors @(:*scene s)))
(defn- names [s] (map :name (projectors s)))

(deftest projectors-follow-the-units-test
  (with-session [s (session/start! [{:name "Left"}] local)]
    (let [[left] (entries s)
          k (session/fixture (first (projectors s)))]
      (is (= ["Left"] (names s)))
      (testing "a unit with two outputs gets two, in a row with the others"
        (session/add! s {:name "Right" :services [{:id 1 :name "Beam" :default? true} {:id 2 :name "Graphics"}]})
        (is (= ["Left" "Right Beam" "Right Graphics"] (names s)))
        (is (= [-4.0 0.0 4.0] (map #(first (:position %)) (projectors s)))))
      (testing "one that was placed stays where it is, through a rename and more units"
        (session/mark! s)
        (session/place! s k #(assoc % :position [9 9 9]))
        (session/change! s (:id left) {:name "Centre"})
        (session/add! s {})
        (is (= "Centre" (first (names s))))
        (is (= [9 9 9] (:position (first (projectors s)))))
        (is (= "Centre" (get-in (first (projectors s)) [:unit :name]))))
      (testing "undo puts it back in the row"
        (session/undo! s)
        (is (= [-6.0 -2.0 2.0 6.0] (map #(first (:position %)) (projectors s)))))
      (testing "and a removed unit's go"
        (session/remove! s (:id left))
        (is (not-any? #{"Centre"} (names s))))
      (is (= [] (scene/problems @(:*scene s)))))))

(deftest the-setup-is-kept-test
  (let [file (temp ".edn")
        saved (fn [pred] (rx/wait-for! #(when (.exists file) (pred (session/read-setup file))) 3000))]
    (with-session [s (session/restore! file local)]
      (testing "eight IDN lasers to begin with, the right half the left's mirror image"
        (is (= (map #(str "Laser " %) (range 1 9)) (names s)))
        (is (every? #(= :idn (:kind (:unit %))) (entries s)))
        (is (= [-7.0 -5.0 -3.0 -1.0 1.0 3.0 5.0 7.0] (map #(first (:position %)) (projectors s))))
        (let [pans (map #(get-in % [:rotation :pan]) (projectors s))]
          (is (= [14.0 10.0 6.0 2.0] (take 4 pans)) "turned in")
          (is (= pans (map - (reverse pans))))))
      (doseq [{:keys [id]} (rest (entries s))] (session/remove! s id))
      (session/change! s (:id (first (entries s))) {:name "Left" :buffer-ms 20
                                                    :services [{:id 1 :name "Beam" :default? true} {:id 2 :name "Graphics"}]})
      (session/place! s (session/fixture (second (projectors s))) #(assoc % :position [1.5 2 3]))
      (swap! (:*scene s) assoc-in [:haze :density] 0.12)
      (swap! (:*scene s) assoc-in [:render :lowres-sweeps?] false)
      (swap! (:*scene s) assoc-in [:render :max-fps] 240)
      (swap! (:*scene s) assoc-in [:render :gpu] :low-power)
      (is (saved #(and (= 0.12 (get-in % [:scene :haze :density]))
                       (false? (get-in % [:scene :render :lowres-sweeps?]))
                       (= 240 (get-in % [:scene :render :max-fps]))
                       (= :low-power (get-in % [:scene :render :gpu])))) "soon after it changes"))
    (testing "the next run has it"
      (with-session [s (session/restore! file local)]
        (let [{:keys [opts unit]} (first (entries s))]
          (is (= ["Left" 20 ["Beam" "Graphics"]] [(:name opts) @(:buffer-size unit) (map :name (:services opts))])))
        (is (= [1.5 2 3] (:position (second (projectors s)))))
        (is (= 0.12 (get-in @(:*scene s) [:haze :density])))
        (is (= {:lowres-sweeps? false :strips? true :coarse-steps? true :max-fps 240 :gpu :low-power} (:render @(:*scene s))))
        (session/remove! s (:id (first (entries s))))))
    (testing "without any units too"
      (with-session [s (session/restore! file local)]
        (is (= [] (entries s) (projectors s)))
        (session/add! s {:name "Again"})
        (is (= ["Again"] (names s)))))
    (testing "as a scene, for the simulator"
      (is (= ["Again"] (map :name (scene/unit-specs (scene/read-scene file))))))
    (testing "one that can't be read is put aside"
      (spit file "{:projectors [")
      (with-session [s (session/restore! file local)]
        (is (= 8 (count (entries s))))
        (is (:error? @(:*notice s))))
      (is (= "{:projectors [" (slurp (str file ".bad"))))
      (io/delete-file (str file ".bad")))
    (.delete file)))

(deftest a-scene-file-test
  (let [file (temp ".edn")]
    (spit file "{:projectors [{:name \"Far\" :unit {:name \"A\" :service 2 :options {:buffer-ms 30}} :position [5 5 5]}
                              {:name \"Near\" :unit {:name \"A\"} :position [1 1 1]}]}")
    (with-session [s (session/start! [{:name "Old"}] local)]
      (session/open! s file)
      (is (= ["A"] (map #(get-in % [:opts :name]) (entries s))))
      (is (= {"Far" [5 5 5] "Near" [1 1 1]} (into {} (map (juxt :name :position)) (projectors s))))
      (is (= 30 @(:buffer-size (:unit (first (entries s)))))))
    (.delete file)))

(deftest recording-test
  (let [file (temp ".idnrec")
        sock (net/sender)]
    (try
      (with-session [s (session/start! [{:name "Left"} {:name "Right"}] local)]
        (let [[l r] (entries s)]
          (ui/frame! sock r 1)
          (is (rx/wait-for! #(seq @(:streams (:unit r))) 3000))
          (session/record! s file)
          (testing "the units are fixed meanwhile, but for a buffer"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Stop recording first" (session/add! s {})))
            (is (false? (deref (session/do! s #(session/remove! s (:id l))) 3000 nil)))
            (is (:error? @(:*notice s)) "the window's thread is told"))
          (ui/frame! sock r 2)
          (is (rx/wait-for! #(= 1 @(:written (:rec @(:*recording s)))) 3000))
          (is (= 1 (:records (session/stop-recording! s))) "what came before it isn't in it")
          (is (= [["Right" 1]] (distinct (map :fixture (playback/events file)))))
          (is (= ["Left" "Right"] (map :name (:units (record/header file)))))
          (testing "it's rendered in this scene, or the one kept beside it once its units are gone"
            (is (identical? @(:*scene s) (session/scene-for s file)))
            (session/remove! s (:id r))
            (is (= #{"Left" "Right"} (set (map :name (:projectors (session/scene-for s file)))))))))
      (finally (.close sock)
               (.delete file)
               (io/delete-file (str (subs (str file) 0 (- (count (str file)) 7)) ".scene.edn") true)))))

(deftest feed-test
  (with-session [s (session/start! [{:name "Left"}] local)]
    (let [sock (net/sender)
          feed (session/open-feed! s 0)
          got (atom [])
          wait-for (fn [e] (rx/wait-for! #(do (swap! got into (map (juxt :type :fixture) (live/take-events! feed)))
                                              (some #{e} @got)) 3000))
          [l] (entries s)]
      (try
        (ui/frame! sock l 1)
        (is (wait-for [:frame ["Left" 1]]))
        (testing "a unit added while it runs"
          (ui/frame! sock (session/add! s {:name "Right"}) 1)
          (is (wait-for [:frame ["Right" 1]])))
        (testing "one restarted under another name"
          (let [e (session/change! s (:id l) {:name "Centre"})]
            (is (wait-for [:dark ["Left" 1]]))
            (ui/frame! sock e 1)
            (is (wait-for [:frame ["Centre" 1]]))))
        (testing "and one removed"
          (session/remove! s (:id l))
          (is (wait-for [:dark ["Centre" 1]])))
        (finally (.close sock))))))
