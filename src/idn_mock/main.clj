(ns idn-mock.main
  "clj -M:<platform>:run [options]: a mock IDN DAC that other software
   discovers and streams to, with a window showing what it receives."
  (:require [clojure.edn]
            [clojure.string :as str]
            [idn-mock.addons :as addons]
            [idn-mock.buffer :as buffer]
            [idn-mock.hello :as hello]
            [idn-mock.kinds :as kinds]
            [idn-mock.record :as record]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units])
  (:gen-class))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private usage
  "Options:
  --host ADDRESS   address to bind (default 0.0.0.0, every interface)
  --port N         UDP port (default 7255, where IDN-Hello servers listen)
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

(defn- parse-args [args]
  (loop [[a b & more] args
         opts {:host "0.0.0.0" :port hello/hello-port :name "IDN Mock"}]
    (case a
      nil opts
      "--host" (recur more (assoc opts :host b))
      "--port" (recur more (assoc opts :port (parse-long b)))
      "--name" (recur more (assoc opts :name b))
      "--services" (recur more (assoc opts :services (services b)))
      "--buffer" (let [n (parse-long (str b))]
                   (when-not (buffer/valid-ms? n) (fail! "--buffer takes 0 to 1000 ms, not" b))
                   (recur more (assoc opts :buffer-ms n)))
      "--units" (let [n (parse-long (str b))]
                  (when-not (and n (<= 1 (long n)) (<= (long n) 64)) (fail! "--units takes 1 to 64, not" b))
                  (recur more (assoc opts :units n)))
      "--unit" (recur more (update opts :unit-specs (fnil conj []) (parse-unit (str b))))
      "--unit-options" (let [o (try (clojure.edn/read-string (str b)) (catch Exception _ nil))]
                         (cond
                           (empty? (:unit-specs opts)) (fail! "--unit-options goes after the --unit it's for")
                           (not (map? o)) (fail! "--unit-options takes an EDN map, not" b)
                           :else (recur more (update opts :unit-specs (fn [v] (conj (pop v) (merge o (peek v))))))))
      "--record" (recur more (assoc opts :record b))
      "--scene" (recur more (assoc opts :scene b))
      "--addon" (recur more (update opts :addons (fnil conj []) b))
      "--headless" (recur (cons b more) (assoc opts :headless? true))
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
  (doseq [[k {:keys [points fps closed? problems] :as s}] (sort-by (comp str key) @(:streams r))]
    (println (format "  %s: %d points, %.1f fps%s%s"
                     (let [kind (kinds/of r)]
                       (if-let [label (:stream-label kind)] (kinds/call-in kind label k s) (pr-str k)))
                     (count points) (double (or fps 0.0))
                     (case closed? :closed ", closed" :timed-out ", timed out" "")
                     (if (seq problems) (str ", last problem: " (:detail (peek problems))) "")))
    (when-let [b (:buffer s)]
      (println (str "    " (str/join "; " (buffer/lines b)))))))

(defn -main [& args]
  (let [opts (parse-args args)
        _ (run! (comp println addons/describe) (addons/load-all! {:files (:addons opts)}))
        rec (when-let [path (:record opts)] (record/recorder path))
        u (try (units/start! (cond->> (unit-specs opts)
                               rec (map-indexed (fn [i spec] (assoc spec :on-record (record/hook rec i)))))
                             ;; The app reads only :streams: a few datagrams are kept
                             (merge {:keep 64} (select-keys opts [:host :port :name :services :buffer-ms])))
               (catch Exception e
                 (println (.getMessage e))
                 (System/exit 1)))
        done (promise)]
    (doseq [r (:units u)]
      (println (str (:name (kinds/of r)) " mock \"" (units/unit-name r) "\" listening on " (:host r) ":" (:port r))))
    (when rec
      (record/start! rec (:units u))
      (println "Recording to" (:path rec)))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(do (units/stop! u)
                                                         (when rec (record/close! rec)))))
    (if (:headless? opts)
      (loop []
        (when-not (deref done 1000 nil)
          (run! print-status (:units u))
          (recur)))
      (let [show! (requiring-resolve 'idn-mock.viewer/show!)]
        (show! (if (= 1 (count (:units u))) (first (:units u)) u) #(deliver done true))
        @done))
    (System/exit 0)))
