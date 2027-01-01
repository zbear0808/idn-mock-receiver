(ns idn-mock.sim.scene
  "The scene: the room's haze, the camera, and the projectors, each fed by
   a unit's service. One EDN file; every key but :projectors, a projector's
   :unit (its :name) and :position has a default. The units the projectors
   name are the mock's rig (unit-specs).

   read-scene refuses a scene with problems, giving all of them, each
   {:path [...] :detail \"...\"} as the wire rules give theirs."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def haze-defaults
  {:box {:min [-15 0 -10] :max [15 12 25]}
   :density 0.05                 ; scattering per metre
   :albedo 0.9                   ; scattering / extinction
   :anisotropy 0.75              ; Henyey-Greenstein g
   :back-scatter 0.1
   :falloff-m 1.0
   :noise {:amount 0.5 :scale-m 2.0 :drift-m-s [0.3 0.05 0.0] :seed 1}})

(def camera-defaults
  {:position [0 1.7 15] :look-at [0 4 0] :fov-deg 60
   :resolution [1920 1080] :fps 30 :shutter-deg 180 :exposure 1.0
   :mode :camera :bloom 0.04 :grain 0.01 :rolling-shutter-ms 0})

(def render-defaults
  {:lowres-sweeps? true
   :strips? true
   :coarse-steps? true
   :max-fps 60
   :gpu :auto})

(defn render-opts
  "The renderer and step options for scene's :render settings."
  [{:keys [render]}]
  (let [gpu (:gpu render :auto)]
    (cond-> {:lowres-sweep-px (if (:lowres-sweeps? render true) 6.0 0.0)
             :strips? (boolean (:strips? render true))
             :step-px (if (:coarse-steps? render true) 1.5 0.75)}
      (and (keyword? gpu) (not= :auto gpu)) (assoc :power gpu)
      (and (map? gpu) (:power gpu)) (assoc :power (:power gpu))
      (and (map? gpu) (:backend gpu)) (assoc :backend (:backend gpu)))))

(def projector-defaults
  {:rotation {:pan 0 :tilt 0 :roll 0}
   :scan-deg [60 60]
   :mapping :galvo
   :zone {:scale [1 1] :offset [0 0] :rotate-deg 0 :keystone [0 0]
          :flip-x? false :flip-y? false :masks []}
   :power-w {:r 1.0 :g 1.0 :b 1.0}
   :wavelength-nm {:r 638 :g 532 :b 460}
   :beam {:diameter-mm 4 :divergence-mrad 1.0}
   :scanner {:kpps 30 :blank-move-us 100 :response-us 0 :colour-shift-us 0}
   :latency-ms 0})

(defn- deep-merge [a b]
  (cond (nil? b) a
        (and (map? a) (map? b)) (merge-with deep-merge a b)
        :else b))

(defn with-defaults [scene]
  (-> scene
      (update :haze #(deep-merge haze-defaults %))
      (update :camera #(deep-merge camera-defaults %))
      (update :render #(deep-merge render-defaults %))
      (update :projectors
              (fn [ps]
                (when (sequential? ps)
                  (mapv (fn [p]
                          (if (map? p)
                            (cond-> (deep-merge projector-defaults p)
                              (map? (:unit p)) (update :unit #(merge {:service 1} %))
                              (nil? (:name p)) (assoc :name (str (get-in p [:unit :name]) " "
                                                                 (get-in p [:unit :service] 1))))
                            p))
                        ps))))))

;; Checks

(defn- problem [path fmt & args]
  {:path path :detail (apply format fmt args)})

(defn- number-in [path v lo hi]
  (when-not (and (number? v) (<= (double lo) (double v)) (<= (double v) (double hi)))
    [(problem path "%s: a number from %s to %s" (pr-str v) lo hi)]))

(defn- numbers [path v n]
  (when-not (and (sequential? v) (= n (count v)) (every? number? v))
    [(problem path "%s: %d numbers" (pr-str v) n)]))

(defn- box-problems [path {:keys [min max] :as box}]
  (or (seq (concat (numbers (conj path :min) min 3) (numbers (conj path :max) max 3)))
      (when-not (every? true? (map < min max))
        [(problem path "%s: :min below :max on every axis" (pr-str box))])))

(defn- haze-problems [{:keys [density albedo anisotropy back-scatter falloff-m noise] :as haze}]
  (concat (box-problems [:haze :box] (:box haze))
          (number-in [:haze :density] density 0 10)
          (number-in [:haze :albedo] albedo 0.01 1)
          (number-in [:haze :anisotropy] anisotropy -0.99 0.99)
          (number-in [:haze :back-scatter] back-scatter 0 1)
          (number-in [:haze :falloff-m] falloff-m 0 100)
          (number-in [:haze :noise :amount] (:amount noise) 0 1)
          (number-in [:haze :noise :scale-m] (:scale-m noise) 0.01 1000)
          (numbers [:haze :noise :drift-m-s] (:drift-m-s noise) 3)
          (when-not (int? (:seed noise)) [(problem [:haze :noise :seed] "%s: an integer" (pr-str (:seed noise)))])))

(defn- camera-problems [{:keys [position look-at fov-deg resolution fps shutter-deg exposure mode
                                bloom grain rolling-shutter-ms]}]
  (concat (numbers [:camera :position] position 3)
          (numbers [:camera :look-at] look-at 3)
          (when (= position look-at) [(problem [:camera :look-at] "the camera looks at where it is")])
          (number-in [:camera :fov-deg] fov-deg 1 179)
          (when-not (and (sequential? resolution) (= 2 (count resolution))
                         (every? #(and (int? %) (<= 16 (long %)) (<= (long %) 8192)) resolution))
            [(problem [:camera :resolution] "%s: [width height], 16 to 8192 pixels" (pr-str resolution))])
          (number-in [:camera :fps] fps 1 240)
          (number-in [:camera :shutter-deg] shutter-deg 1 360)
          (number-in [:camera :exposure] exposure 0 1e6)
          (when-not (#{:camera :eye} mode) [(problem [:camera :mode] "%s: :camera or :eye" (pr-str mode))])
          (number-in [:camera :bloom] bloom 0 1)
          (number-in [:camera :grain] grain 0 1)
          (number-in [:camera :rolling-shutter-ms] rolling-shutter-ms 0 1000)))

(def ^:private gpu-powers #{:high-performance :low-power})
(def ^:private gpu-backends #{:metal :vulkan :dx12 :gl})

(defn- gpu-choice-valid? [gpu]
  (or (= :auto gpu)
      (contains? gpu-powers gpu)
      (and (map? gpu)
           (contains? gpu-powers (:power gpu))
           (or (nil? (:backend gpu)) (contains? gpu-backends (:backend gpu))))))

(defn- render-problems [{:keys [lowres-sweeps? strips? coarse-steps? max-fps gpu]}]
  (concat (for [[k v] [[:lowres-sweeps? lowres-sweeps?]
                       [:strips? strips?]
                       [:coarse-steps? coarse-steps?]]
                :when (not (boolean? v))]
            (problem [:render k] "%s: true or false" (pr-str v)))
          (when-not (and (int? max-fps) (<= 1 (long max-fps)) (<= (long max-fps) 240))
            [(problem [:render :max-fps] "%s: a whole number from 1 to 240" (pr-str max-fps))])
          (when-not (gpu-choice-valid? gpu)
            [(problem [:render :gpu] "%s: :auto, :high-performance, :low-power, or {:power p :backend b}" (pr-str gpu))])))

(defn- rgb-problems [path m lo hi]
  (if (and (map? m) (= #{:r :g :b} (set (keys m))))
    (mapcat #(number-in (conj path %) (get m %) lo hi) [:r :g :b])
    [(problem path "%s: {:r :g :b}" (pr-str m))]))

(defn- zone-problems [path {:keys [scale offset rotate-deg keystone masks]}]
  (concat (numbers (conj path :scale) scale 2)
          (numbers (conj path :offset) offset 2)
          (number-in (conj path :rotate-deg) rotate-deg -360 360)
          (numbers (conj path :keystone) keystone 2)
          (if (sequential? masks)
            (apply concat
                   (map-indexed (fn [i {[x0 y0 :as lo] :min [x1 y1 :as hi] :max}]
                                  (let [mp (conj path :masks i)]
                                    (or (seq (concat (numbers (conj mp :min) lo 2) (numbers (conj mp :max) hi 2)))
                                        (when-not (and (< (double x0) (double x1)) (< (double y0) (double y1)))
                                          [(problem mp "a mask's :min is below its :max")]))))
                                masks))
            [(problem (conj path :masks) "%s: a vector of {:min [x y] :max [x y]}" (pr-str masks))])))

(defn- projector-problems [i {:keys [name unit position rotation scan-deg mapping zone power-w wavelength-nm
                                     beam scanner latency-ms] :as p}]
  (let [path [:projectors i]]
    (if-not (map? p)
      [(problem path "%s: a projector is a map" (pr-str p))]
      (concat
       (when-not (and (string? name) (seq name)) [(problem (conj path :name) "%s: a name" (pr-str name))])
       (if (and (map? unit) (string? (:name unit)) (seq (:name unit)))
         (concat (when (some? (:port unit)) (number-in (conj path :unit :port) (:port unit) 1 65535))
                 (when-not (or (nil? (:options unit)) (map? (:options unit)))
                   [(problem (conj path :unit :options) "%s: the unit kind's own options, a map" (pr-str (:options unit)))])
                 (when-not (or (nil? (:kind unit)) (keyword? (:kind unit)))
                   [(problem (conj path :unit :kind) "%s: a unit kind, :idn or an add-on's (:acme/thing)" (pr-str (:kind unit)))])
                 (when-not (and (int? (:service unit)) (<= 1 (long (:service unit))) (<= (long (:service unit)) 255))
                   [(problem (conj path :unit :service) "%s: a service ID, 1 to 255 (Hello §4.2.3)" (pr-str (:service unit)))]))
         [(problem (conj path :unit) "%s: {:name \"unit\" :kind k :port n :service n :options {}}" (pr-str unit))])
       (numbers (conj path :position) position 3)
       (mapcat #(number-in (conj path :rotation %) (get rotation %) -360 360) [:pan :tilt :roll])
       (when-not (and (sequential? scan-deg) (= 2 (count scan-deg)))
         [(problem (conj path :scan-deg) "%s: [x y] degrees" (pr-str scan-deg))])
       (when (sequential? scan-deg)
         (mapcat #(number-in (conj path :scan-deg %) (get scan-deg %) 1 120) [0 1]))
       (when-not (#{:galvo :flat} mapping) [(problem (conj path :mapping) "%s: :galvo or :flat" (pr-str mapping))])
       (zone-problems (conj path :zone) zone)
       (rgb-problems (conj path :power-w) power-w 0 1000)
       (rgb-problems (conj path :wavelength-nm) wavelength-nm 380 780)
       (number-in (conj path :beam :diameter-mm) (:diameter-mm beam) 0 1000)
       (number-in (conj path :beam :divergence-mrad) (:divergence-mrad beam) 0 1000)
       (number-in (conj path :scanner :kpps) (:kpps scanner) 0.1 1000)
       (number-in (conj path :scanner :blank-move-us) (:blank-move-us scanner) 0 1e6)
       (number-in (conj path :scanner :response-us) (:response-us scanner) 0 1e5)
       (number-in (conj path :scanner :colour-shift-us) (:colour-shift-us scanner) -1e5 1e5)
       (number-in (conj path :latency-ms) latency-ms 0 60000)))))

(defn fixture
  "[unit-name service-id] of what feeds projector p (a fixture of
   idn-mock.sim.replay)."
  [p]
  [(get-in p [:unit :name]) (get-in p [:unit :service])])

(defn- rig-problems [projectors]
  (let [ps (filter map? projectors)
        dup (fn [f] (->> (map f ps) (remove nil?) frequencies (filter #(< 1 (long (val %)))) (map key)))]
    (concat
     (for [n (dup :name)] (problem [:projectors] "two projectors named %s" (pr-str n)))
     (for [[u s] (dup #(when (map? (:unit %)) (fixture %)))]
       (problem [:projectors] "unit %s service %s feeds two projectors" (pr-str u) s))
     (for [[u ports] (group-by first (distinct (keep #(when (get-in % [:unit :port]) [(get-in % [:unit :name]) (get-in % [:unit :port])]) ps)))
           :when (< 1 (count ports))]
       (problem [:projectors] "unit %s is given ports %s" (pr-str u) (pr-str (mapv second ports))))
     (for [[u kinds] (group-by first (distinct (map #(vector (get-in % [:unit :name]) (get-in % [:unit :kind] :idn)) (filter #(map? (:unit %)) ps))))
           :when (< 1 (count kinds))]
       (problem [:projectors] "unit %s is given kinds %s" (pr-str u) (pr-str (mapv second kinds)))))))

(defn problems
  "What's wrong with scene (after its defaults), [] when nothing."
  [scene]
  (let [ps (:projectors scene)]
    (vec (concat (when-not (and (sequential? ps) (seq ps))
                   [(problem [:projectors] "a scene has a vector of projectors, at least one")])
                 (haze-problems (:haze scene))
                 (camera-problems (:camera scene))
                 (render-problems (:render scene))
                 (when (sequential? ps)
                   (concat (apply concat (map-indexed projector-problems ps))
                           (rig-problems ps)))))))

(defn parse
  "The scene in EDN text s, with its defaults; throws ex-info with
   :problems when it has any."
  [s]
  (let [raw (try (edn/read-string s)
                 (catch Exception e
                   (throw (ex-info (str "The scene isn't EDN: " (.getMessage e))
                                   {:problems [(problem [] "not EDN: %s" (.getMessage e))]}))))
        _ (when-not (map? raw)
            (throw (ex-info "A scene is a map" {:problems [(problem [] "a scene is a map")]})))
        scene (with-defaults raw)
        found (problems scene)]
    (when (seq found)
      (throw (ex-info (str "The scene has " (count found) (if (= 1 (count found)) " problem" " problems") ": "
                           (pr-str (:path (first found))) " " (:detail (first found))
                           (when (< 1 (count found)) ", ..."))
                      {:problems found})))
    scene))

(defn read-scene
  "The scene in the file at path (see parse)."
  [path]
  (parse (slurp (io/file path))))

(defn unit-specs
  "The units the scene's projectors name, as idn-mock.units specs, in the
   order they first appear: each unit's services are its projectors'
   (named after them), the first the default; a unit's :options (its
   kind's own) are under its spec."
  [{:keys [projectors]}]
  (let [names (distinct (map #(get-in % [:unit :name]) projectors))]
    (vec (for [n names
               :let [ps (sort-by #(get-in % [:unit :service]) (filter #(= n (get-in % [:unit :name])) projectors))
                     port (some #(get-in % [:unit :port]) ps)
                     kind (some #(get-in % [:unit :kind]) ps)
                     options (apply merge (keep #(get-in % [:unit :options]) ps))]]
           (cond-> (merge options
                          {:name n
                           :services (vec (map-indexed (fn [i p] {:id (get-in p [:unit :service]) :name (:name p) :default? (zero? (long i))})
                                                       ps))})
             port (assoc :port port)
             (and kind (not= :idn kind)) (assoc :kind kind))))))

(defn fixtures
  "{[unit-name service-id] projector}: which projector each unit's service
   feeds (the fixtures of idn-mock.sim.replay)."
  [{:keys [projectors]}]
  (into {} (map (juxt fixture identity)) projectors))
