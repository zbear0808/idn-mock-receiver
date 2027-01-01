(ns idn-mock.sim.scene-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units]))

(def ^:private minimal
  "{:projectors [{:unit {:name \"Left\"} :position [0 3 0]}]}")

(defn- problems-of [s]
  (try (scene/parse s) nil
       (catch clojure.lang.ExceptionInfo e (:problems (ex-data e)))))

(defn- paths [s] (set (map :path (problems-of s))))

(deftest defaults-test
  (let [s (scene/parse minimal)
        p (first (:projectors s))]
    (testing "a three-line scene works: everything else has a default"
      (is (= [60 60] (:scan-deg p)))
      (is (= :galvo (:mapping p)))
      (is (= 1 (get-in p [:unit :service])))
      (is (= "Left 1" (:name p)))
      (is (= 0.05 (get-in s [:haze :density])))
      (is (= [1920 1080] (get-in s [:camera :resolution])))
      (is (= {:lowres-sweeps? true :strips? true :coarse-steps? true :max-fps 60 :gpu :auto} (:render s)))
      (is (= {:lowres-sweep-px 6.0 :strips? true :step-px 1.5} (scene/render-opts s)))
      (is (= {:lowres-sweep-px 0.0 :strips? false :step-px 0.75}
             (scene/render-opts (scene/parse (str "{:render {:lowres-sweeps? false :strips? false :coarse-steps? false}" (subs minimal 1))))))
      (is (= {:lowres-sweep-px 6.0 :strips? true :step-px 1.5 :power :low-power}
             (scene/render-opts (scene/parse (str "{:render {:gpu :low-power}" (subs minimal 1))))))
      (is (= {:lowres-sweep-px 6.0 :strips? true :step-px 1.5 :power :high-performance :backend :vulkan}
             (scene/render-opts (scene/parse (str "{:render {:gpu {:power :high-performance :backend :vulkan}}" (subs minimal 1)))))))
    (testing "a value given replaces its default, and leaves the ones beside it"
      (let [p (first (:projectors (scene/parse "{:projectors [{:unit {:name \"L\"} :position [0 0 0]
                                                              :zone {:flip-x? true} :beam {:diameter-mm 2}}]}")))]
        (is (true? (get-in p [:zone :flip-x?])))
        (is (= [1 1] (get-in p [:zone :scale])))
        (is (= 2 (get-in p [:beam :diameter-mm])))
        (is (= 1.0 (get-in p [:beam :divergence-mrad])))))))

(deftest problems-test
  (testing "every check refuses its bad value, with its path"
    (is (= #{[:projectors]} (paths "{}")))
    (is (contains? (paths "{:projectors [{:position [0 0 0]}]}") [:projectors 0 :unit]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\"} :position [0 0]}]}") [:projectors 0 :position]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\" :service 0} :position [0 0 0]}]}") [:projectors 0 :unit :service]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\"} :position [0 0 0] :scan-deg [60 200]}]}") [:projectors 0 :scan-deg 1]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\"} :position [0 0 0] :mapping :fisheye}]}") [:projectors 0 :mapping]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\"} :position [0 0 0] :wavelength-nm {:r 900 :g 532 :b 460}}]}")
                   [:projectors 0 :wavelength-nm :r]))
    (is (contains? (paths "{:projectors [{:unit {:name \"L\"} :position [0 0 0] :zone {:masks [{:min [0 0] :max [0 1]}]}}]}")
                   [:projectors 0 :zone :masks 0]))
    (is (contains? (paths (str "{:haze {:anisotropy 1.5}" (subs minimal 1))) [:haze :anisotropy]))
    (is (contains? (paths (str "{:haze {:box {:min [0 0 0] :max [1 -1 1]}}" (subs minimal 1))) [:haze :box]))
    (is (contains? (paths (str "{:camera {:fov-deg 0}" (subs minimal 1))) [:camera :fov-deg]))
    (is (contains? (paths (str "{:camera {:resolution [1920]}" (subs minimal 1))) [:camera :resolution]))
    (is (contains? (paths (str "{:render {:lowres-sweeps? 1}}" (subs minimal 1))) [:render :lowres-sweeps?]))
    (is (contains? (paths (str "{:render {:strips? :yes}}" (subs minimal 1))) [:render :strips?]))
    (is (contains? (paths (str "{:render {:coarse-steps? 0}}" (subs minimal 1))) [:render :coarse-steps?]))
    (is (contains? (paths (str "{:render {:max-fps 0}}" (subs minimal 1))) [:render :max-fps]))
    (is (contains? (paths (str "{:render {:max-fps 241}}" (subs minimal 1))) [:render :max-fps]))
    (is (contains? (paths (str "{:render {:max-fps 60.5}}" (subs minimal 1))) [:render :max-fps]))
    (is (= 240 (get-in (scene/parse (str "{:render {:max-fps 240}" (subs minimal 1))) [:render :max-fps])))
    (is (contains? (paths (str "{:render {:gpu :fast}}" (subs minimal 1))) [:render :gpu]))
    (is (contains? (paths (str "{:render {:gpu {:power :auto}}}" (subs minimal 1))) [:render :gpu]))
    (is (contains? (paths (str "{:render {:gpu {:power :low-power :backend :webgpu}}}" (subs minimal 1))) [:render :gpu]))
    (is (= :low-power (get-in (scene/parse (str "{:render {:gpu :low-power}" (subs minimal 1))) [:render :gpu])))
    (is (= {:power :low-power :backend :dx12}
           (get-in (scene/parse (str "{:render {:gpu {:power :low-power :backend :dx12}}" (subs minimal 1))) [:render :gpu]))))
  (testing "all of them at once, not the first"
    (is (= 2 (count (problems-of "{:camera {:fov-deg 0 :fps 0} :projectors [{:unit {:name \"L\"} :position [0 0 0]}]}")))))
  (testing "the rig: names, services and ports"
    (let [two (fn [a b] (str "{:projectors [" a " " b "]}"))]
      (is (some #(str/includes? (:detail %) "two projectors named")
                (problems-of (two "{:name \"A\" :unit {:name \"L\"} :position [0 0 0]}"
                                  "{:name \"A\" :unit {:name \"L\" :service 2} :position [0 0 0]}"))))
      (is (some #(str/includes? (:detail %) "feeds two projectors")
                (problems-of (two "{:unit {:name \"L\"} :position [0 0 0] :name \"A\"}"
                                  "{:unit {:name \"L\"} :position [0 0 0] :name \"B\"}"))))
      (is (some #(str/includes? (:detail %) "is given ports")
                (problems-of (two "{:unit {:name \"L\" :port 7255} :position [0 0 0]}"
                                  "{:unit {:name \"L\" :port 7256 :service 2} :position [0 0 0]}"))))
      (testing "two units on one port: the rig's planner says so, as it knows what each kind binds"
        (let [s (scene/parse (two "{:unit {:name \"L\" :port 7255} :position [0 0 0]}"
                                  "{:unit {:name \"R\" :port 7255} :position [0 0 0]}"))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same address and port"
                                (units/plan (scene/unit-specs s) {})))))))
  (testing "not EDN, or not a map"
    (is (= [[]] (map :path (problems-of "{:projectors"))))
    (is (= [[]] (map :path (problems-of "[1 2]"))))))

(deftest units-test
  (let [s (scene/read-scene "docs/scenes/example.edn")]
    (testing "the example reads without problems"
      (is (= 4 (count (:projectors s)))))
    (testing "a unit per unit name, its services its projectors', named after them"
      (is (= [{:name "Left" :port 7255
               :services [{:id 1 :name "Outer left" :default? true} {:id 2 :name "Inner left" :default? false}]}
              {:name "Right" :port 7256
               :services [{:id 1 :name "Inner right" :default? true} {:id 2 :name "Outer right" :default? false}]}]
             (scene/unit-specs s))))
    (testing "units/plan takes them as they are"
      (is (= [7255 7256] (map :port (units/plan (scene/unit-specs s) {})))))
    (testing "a unit's kind, and the kind's own :options, go into its spec"
      (let [s (scene/parse (str "{:projectors [{:name \"B\" :unit {:name \"Bench\" :kind :acme/thing :options {:serial 7}}"
                                " :position [0 0 0]}]}"))]
        (is (= [{:name "Bench" :kind :acme/thing :serial 7 :services [{:id 1 :name "B" :default? true}]}]
               (scene/unit-specs s)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"own options, a map"
                              (scene/parse "{:projectors [{:name \"B\" :unit {:name \"Bench\" :options 3} :position [0 0 0]}]}")))))
    (testing "fixtures: each unit's service to its projector"
      (is (= "Inner right" (:name (get (scene/fixtures s) ["Right" 1])))))))
