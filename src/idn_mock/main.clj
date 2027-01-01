(ns idn-mock.main
  "clj -M:<platform>:run [options]: a mock IDN DAC that other software
   discovers and streams to, with a window to run it from."
  (:require [clojure.edn]
            [clojure.string :as str]
            [idn-mock.addons :as addons]
            [idn-mock.buffer :as buffer]
            [idn-mock.hello :as hello]
            [idn-mock.kinds :as kinds]
            [idn-mock.record :as record]
            [idn-mock.session :as session]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units])
  (:gen-class))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private usage
  "The window keeps its DACs and their settings from one run to the next, in
~/IdnMock/rig.edn (or the idn-mock.rig-file property). The options that
say which units there are, or change them (--port, --name, --services,
--buffer, --units, --unit, --scene), are for one run and leave it alone.

Options:
  --host ADDRESS   address to bind (default 0.0.0.0, every interface)
  --port N         UDP port (default 7255, where IDN-Hello servers listen;
                   0 for a free one)
  --name NAME      the unit's name in scan replies (default \"IDN Mock\")
  --services A,B   one laser service per name (default one, \"Laser\")
  --buffer N       give each IDN channel a buffer of N ms (0-1000; default 0,
                   none), and show how often it runs dry; the
                   window can change it
  --units N        N units on consecutive ports from --port, named
                   \"<name> 1\" ... \"<name> N\", each with --services
  --unit [KIND:]NAME[@PORT][=A,B]
                   a unit of its own: its kind (default idn; an add-on's,
                   such as acme/thing), name, port (default: the one after
                   the unit of its kind before) and laser services; repeat
                   it for each unit
  --unit-options EDN
                   the unit kind's own options for the --unit before it,
                   an EDN map: --unit-options '{:serial 512345}'
  --scene FILE     the units a simulator scene's projectors name
  --record FILE    record every unit's stream datagrams to FILE, to replay
                   and render later
  --addon FILE     load the add-on jar FILE, as well as those in the
                   add-ons folder (~/IdnMock/addons, or the
                   idn-mock.addons-dir property); repeat it for each
  --scope          open the window on Scope, not 3D
  --headless       no window: print what arrives once a second

Several units share one address, on their own ports: a broadcast scan
finds the one on 7255, and a sender reaches the others by their port.")

(defn- services [names]
  (vec (map-indexed (fn [^long i s] {:id (inc i) :name s :default? (zero? i)})
                    (str/split names #","))))

(defn- fail! [& msg]
  (apply println msg)
  (println usage)
  (System/exit 2))

(defn- parse-unit [s]
  (if-let [[_ kind unit-name port svcs] (re-matches #"(?:([^:@=\s]+):)?([^@=]+)(?:@(\d+))?(?:=(.+))?" s)]
    (cond-> {:name unit-name}
      (and kind (not= "idn" kind)) (assoc :kind (keyword kind))
      port (assoc :port (parse-long port))
      svcs (assoc :services (services svcs)))
    (fail! "Not a unit ([KIND:]NAME[@PORT][=A,B]):" s)))

(def ^:private takes-value
  #{"--host" "--port" "--name" "--services" "--buffer" "--units" "--unit" "--unit-options" "--record" "--scene"
    "--addon"})

(defn- parse-args [args]
  (loop [[a b & more] args
         opts {:host "0.0.0.0" :port hello/hello-port :name "IDN Mock"}]
    (when (and (takes-value a) (or (nil? b) (str/starts-with? b "--")))
      (fail! a "takes a value"))
    (case a
      nil opts
      "--host" (recur more (assoc opts :host b))
      "--port" (let [n (parse-long b)]
                 (when-not (and n (<= 0 (long n)) (<= (long n) 65535)) (fail! "--port takes 0 to 65535, not" b))
                 (recur more (assoc opts :port n :own? true)))
      "--name" (recur more (assoc opts :name b :own? true))
      "--services" (recur more (assoc opts :services (services b) :own? true))
      "--buffer" (let [n (parse-long b)]
                   (when-not (buffer/valid-ms? n) (fail! "--buffer takes 0 to 1000 ms, not" b))
                   (recur more (assoc opts :buffer-ms n :own? true)))
      "--units" (let [n (parse-long b)]
                  (when-not (and n (<= 1 (long n)) (<= (long n) 64)) (fail! "--units takes 1 to 64, not" b))
                  (recur more (assoc opts :units n)))
      "--unit" (recur more (update opts :unit-specs (fnil conj []) (parse-unit b)))
      "--unit-options" (let [o (try (clojure.edn/read-string (str b)) (catch Exception _ nil))]
                         (cond
                           (empty? (:unit-specs opts)) (fail! "--unit-options goes after the --unit it's for")
                           (not (map? o)) (fail! "--unit-options takes an EDN map, not" b)
                           :else (recur more (update opts :unit-specs (fn [v] (conj (pop v) (merge o (peek v))))))))
      "--record" (recur more (assoc opts :record b))
      "--scene" (recur more (assoc opts :scene b))
      "--addon" (recur more (update opts :addons (fnil conj []) b))
      "--headless" (recur (cons b more) (assoc opts :headless? true))
      "--scope" (recur (cons b more) (assoc opts :scope? true))
      ("-h" "--help") (do (println usage) (System/exit 0))
      (fail! "Unknown option:" a))))

(defn- unit-specs
  "The units to start: a scene's, --unit's, --units' many, or one."
  [{:keys [units unit-specs] scene-file :scene}]
  (cond
    (< 1 (count (filter some? [units unit-specs scene-file]))) (fail! "--scene, --units and --unit don't mix")
    scene-file (try (scene/unit-specs (scene/read-scene scene-file))
                    (catch Exception e
                      (println (.getMessage e))
                      (doseq [{:keys [path detail]} (:problems (ex-data e))]
                        (println " " (pr-str path) detail))
                      (System/exit 1)))
    unit-specs unit-specs
    units (vec (repeat units {}))
    :else [{}]))

(defn- print-status [r]
  (println (str (units/unit-name r) ": " (units/status r)))
  (doseq [[k {:keys [points closed? problems] :as s}] (sort-by (comp str key) @(:streams r))]
    (println (format "  %s: %d points, %.1f fps%s%s"
                     (let [kind (kinds/of r)]
                       (if-let [label (:stream-label kind)] (kinds/call-in kind label k s) (pr-str k)))
                     (count points) (session/fps s)
                     (case closed? :closed ", closed" :timed-out ", timed out" "")
                     (if (seq problems) (str ", last problem: " (:detail (peek problems))) "")))
    (when-let [b (:buffer s)]
      (println (str "    " (str/join "; " (buffer/lines b)))))))

(defn- fail-start! [^Exception e]
  (println (.getMessage e))
  (System/exit 1))

(defn- run-headless!
  "The units, and a status line a second, until the process is killed."
  [{:keys [record]} specs defaults]
  (let [rec (when record (record/recorder record))
        u (try (units/start! (cond->> specs
                               rec (map-indexed (fn [i spec] (assoc spec :on-record (record/hook rec i)))))
                             defaults)
               (catch Exception e (fail-start! e)))]
    (doseq [r (:units u)]
      (println (str (:name (kinds/of r)) " mock \"" (units/unit-name r) "\" listening on " (:host r) ":" (:port r))))
    (when rec
      (record/start! rec (:units u))
      (println "Recording to" (:path rec)))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(do (units/stop! u)
                                                         (when rec (record/close! rec)))))
    (loop []
      (Thread/sleep 1000)
      (when (next (:units u)) (println (units/totals (:units u))))
      (run! print-status (:units u))
      (recur))))

(defn- kept?
  "Does this run use the kept setup? Not when the command line says which
   units there are, or changes them: that run is its own, and leaves the
   file alone."
  [opts]
  (not-any? #(contains? opts %) [:units :unit-specs :scene :own?]))

(defn- run-window! [{:keys [record] scene-file :scene :as opts} defaults]
  (let [s (try (if (kept? opts)
                 (session/restore! (session/rig-file) defaults)
                 (session/start! (unit-specs opts) defaults (when scene-file (scene/read-scene scene-file))))
               (catch Exception e (fail-start! e)))
        done (promise)
        close! (delay (session/close! s))]
    (run! println (session/summary s))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(force close!)))
    (when record
      (try (session/record! s record)
           (println "Recording to" record)
           (catch Exception e (fail-start! e))))
    (let [close-window! ((requiring-resolve 'idn-mock.viewer/show!) s #(deliver done true)
                         {:view (if (:scope? opts) :scope :3d)})]
      @done
      (close-window!)
      (force close!))))

(defn -main [& args]
  (let [opts (parse-args args)
        _ (run! (comp println addons/describe) (addons/load-all! {:files (:addons opts)}))
        ;; The app reads only :streams: a few datagrams are kept
        defaults (merge {:keep 64} (select-keys opts [:host :port :name :services :buffer-ms]))]
    (if (:headless? opts)
      (run-headless! opts (unit-specs opts) defaults)
      (run-window! opts defaults))
    (System/exit 0)))
