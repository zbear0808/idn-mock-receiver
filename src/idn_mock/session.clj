(ns idn-mock.session
  "What the window works on, without the window: a rig of units
   (idn-mock.rig), the scene their projectors stand in (idn-mock.sim.scene),
   the recording, and the file both are kept in between runs.

   Every output of every unit has a projector: a unit added in the window
   gets them in a row along the front, so the 3D view needs no scene file.
   A projector remembers its unit by the rig's :id (::unit), so renaming a
   unit keeps it. What the app chose itself is in the projector's :auto
   (:name, :place), and follows the rig until someone sets it.

   The setup is a scene file with one more key, :units, the rig's specs:
   sim render and sim preview read it as a scene.

   Operations on units may wait for threads to end: do! runs them one at a
   time on a thread of the session's own, and puts what goes wrong in
   :*notice. While recording, the units can't be added to, removed or
   restarted: the file's header lists them once."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [idn-mock.record :as record]
            [idn-mock.rig :as rig]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.nio.file CopyOption Files StandardCopyOption]
           [java.time LocalDateTime]
           [java.time.format DateTimeFormatter]
           [java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- home-file ^File [& names]
  (apply io/file (System/getProperty "user.home") "IdnMock" names))

(defn rig-file
  "Where the setup is kept: the idn-mock.rig-file property, or
   IdnMock/rig.edn in the home folder."
  ^File []
  (if-let [p (System/getProperty "idn-mock.rig-file")] (io/file p) (home-file "rig.edn")))

;; Projectors

(def ^:private one-output [{:id 1 :name "Laser" :default? true}])

(defn outputs
  "The services of a unit's opts, one laser output each."
  [opts]
  (or (seq (:services opts)) one-output))

(defn fixture
  "What a projector is known by here: [unit's id in the rig, service]."
  [p]
  [(::unit p) (get-in p [:unit :service])])

(defn- unit-ref [{:keys [opts]} service]
  (let [own (dissoc opts :name :kind :port :services :host :keep :on-record)]
    (cond-> {:name (:name opts) :service service}
      (not= :idn (:kind opts :idn)) (assoc :kind (:kind opts))
      (pos? (long (or (:port opts) 0))) (assoc :port (:port opts))
      (seq own) (assoc :options own))))

(defn- placed
  "ps with those that are :auto placed in a row along the front, the same to
   the left and the right of the middle, and turned in towards it by 2
   degrees a metre. Eight are 2 m apart; the scene's camera sees them all."
  [ps]
  (let [n (count (filter #(contains? (:auto %) :place) ps))
        gaps (max 1 (dec n))
        gap (min 4.0 (/ (min 24.0 (max 14.0 (* 2.0 gaps))) gaps))]
    (loop [[p & more] ps i 0 out []]
      (cond
        (nil? p) out
        (contains? (:auto p) :place)
        (let [x (* gap (- i (/ (dec n) 2.0)))]
          (recur more (inc i) (conj out (assoc p :position [x 3.0 0.0]
                                               :rotation {:pan (- 0.0 (* 2.0 x)) :tilt 10 :roll 0}))))
        :else (recur more i (conj out p))))))

(defn- named
  "ps with those that are :auto named after their unit, and its output when
   it has several; no two the same, as a scene file wants."
  [ps labels]
  (first
   (reduce (fn [[out taken] [p label]]
             (let [n (if (contains? (:auto p) :name)
                       (first (remove taken (cons label (map #(str label " (" % ")") (iterate inc 2)))))
                       (:name p))]
               [(conj out (assoc p :name n)) (conj taken n)]))
           [[] (into #{} (comp (remove #(contains? (:auto %) :name)) (map :name)) ps)]
           (map vector ps labels))))

(defn- sync-projectors
  "The projectors of the rig's entries, in their order: those there were,
   and new ones for outputs without."
  [projectors entries]
  (let [by-id (into {} (comp (filter ::unit) (map (juxt fixture identity))) projectors)
        by-name (into {} (comp (remove ::unit) (map (juxt (juxt #(get-in % [:unit :name]) #(get-in % [:unit :service])) identity))) projectors)
        found (for [{:keys [id opts] :as e} entries
                    {service :id :as s} (outputs opts)]
                [(assoc (or (get by-id [id service])
                            (get by-name [(:name opts) service])
                            (assoc scene/projector-defaults :auto #{:name :place}))
                        ::unit id :unit (unit-ref e service))
                 (if (next (outputs opts)) (str (:name opts) " " (:name s)) (:name opts))])]
    (named (placed (mapv first found)) (map second found))))

;; The file

(defn- setup-edn
  "The session as a scene file's map."
  [{:keys [rig *scene]}]
  (-> (update @*scene :projectors (partial mapv #(dissoc % ::unit)))
      (assoc :units (rig/specs rig))))

(defn- write-atomically! [^File file text]
  (let [file (.getAbsoluteFile file)
        _ (io/make-parents file)
        tmp (File/createTempFile (.getName file) ".tmp" (.getParentFile file))]
    (spit tmp text)
    (Files/move (.toPath tmp) (.toPath file) (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))

(defn save-as!
  "Write the setup to file."
  [session file]
  (write-atomically! (io/file file)
                     (str ";; An IDN Mock Receiver setup: a scene (docs/scenes/example.edn) and its :units\n"
                          (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
                            (with-out-str (pprint/pprint (setup-edn session)))))))

(defn read-setup
  "{:scene :specs} of a setup or scene file. Throws ex-info, with :problems
   for a scene that has any."
  [file]
  (let [text (slurp (io/file file))
        raw (edn/read-string text)
        ;; A rig emptied in the window has no projectors, which a scene must
        scene (if (and (map? raw) (contains? raw :units) (empty? (:projectors raw)))
                (assoc (scene/with-defaults raw) :projectors [])
                (scene/parse text))]
    {:scene (dissoc scene :units)
     :specs (or (:units scene) (scene/unit-specs scene))}))

(defn- save-soon!
  "Save within half a second, unless that's already coming: dragging a
   projector changes it on every move."
  [{:keys [file *saving *notice ^ScheduledExecutorService worker] :as session}]
  (when (and file (compare-and-set! *saving false true) (not (.isShutdown worker)))
    (.schedule worker
               ^Runnable (fn []
                           (reset! *saving false)
                           (try (save-as! session file)
                                (catch Exception e
                                  (reset! *notice {:error? true :text (str "The setup wasn't saved: " (.getMessage e))}))))
               500 TimeUnit/MILLISECONDS)))

;; The session

(defn- of-rig [the-rig scene file]
  (let [session {:rig the-rig
                 :*scene (atom (-> (scene/with-defaults (or scene {}))
                                   (update :projectors sync-projectors @(:entries the-rig))))
                 :*recording (atom nil)
                 :*notice (atom nil)
                 :*undo (atom ())
                 :*feed (atom nil)
                 :*saving (atom false)
                 :file file
                 :worker (Executors/newSingleThreadScheduledExecutor
                          (reify ThreadFactory
                            (newThread [_ r] (doto (Thread. r "idn-mock-session") (.setDaemon true)))))}]
    (add-watch (:entries the-rig) ::scene
               (fn [_ _ _ entries]
                 (swap! (:*scene session) update :projectors sync-projectors entries)))
    (add-watch (:*scene session) ::save (fn [_ _ old new] (when (not= old new) (save-soon! session))))
    (add-watch (:entries the-rig) ::save (fn [_ _ _ _] (save-soon! session)))
    session))

(defn start!
  "A session of specs' units in scene (a scene's map, or nil for the
   default). Throws as idn-mock.units/plan for specs that clash; a unit that
   doesn't start is there with its :error. It isn't kept in a file."
  [specs defaults & [scene]]
  (of-rig (rig/start! specs defaults) scene nil))

(defn of-units
  "A session around units that run already (rig/of-units)."
  [us]
  (assoc (of-rig (rig/of-units us) nil nil) :no-3d "These units were started without a tap for the 3D view"))

(def first-specs
  "The units there are before anyone has set any up: eight IDN DACs, a
   laser each."
  (vec (for [i (range 1 9)] {:name (str "Laser " i)})))

(defn restore!
  "The session kept in file, or one of first-specs when there is none,
   saved there as it changes. A file that can't be read is put aside, as
   FILE.bad."
  [file defaults]
  (let [^File file (io/file file)
        [setup problem] (when (.exists file)
                          (try [(read-setup file) nil]
                               (catch Exception e
                                 (let [bad (io/file (str file ".bad"))]
                                   (io/copy file bad)
                                   [nil (str "The setup couldn't be read, and is kept as " bad ": " (.getMessage e))]))))
        s (of-rig (rig/restore! (if setup (:specs setup) first-specs) defaults) (:scene setup) file)]
    (when problem (reset! (:*notice s) {:error? true :text problem}))
    s))

(defn do!
  "Run (f) on the session's thread. What it throws is the session's
   notice; when it's done, an older error is gone. Returns a promise of
   true, or false when it threw."
  [{:keys [*notice ^ScheduledExecutorService worker]} f]
  (let [done (promise)]
    (.execute worker (fn []
                       (deliver done (try (f)
                                          (swap! *notice #(when-not (:error? %) %))
                                          true
                                          (catch Throwable t
                                            (reset! *notice {:error? true :text (or (.getMessage t) (str t))})
                                            false)))))
    done))

;; Units

(defn- check-not-recording! [{:keys [*recording]}]
  (when @*recording
    (throw (ex-info "Stop recording first: a recording's units are fixed" {}))))

(defn add! [{:keys [rig] :as session} spec]
  (check-not-recording! session)
  (rig/add! rig spec))

(defn duplicate! [{:keys [rig] :as session} id]
  (check-not-recording! session)
  (rig/duplicate! rig id))

(defn remove! [{:keys [rig] :as session} id]
  (check-not-recording! session)
  (rig/remove! rig id))

(defn change! [{:keys [rig] :as session} id changes]
  (check-not-recording! session)
  (rig/change! rig id changes))

(defn entry [{:keys [rig]} id]
  (some #(when (= id (:id %)) %) @(:entries rig)))

(defn output-names
  "A unit's services from the names typed for them, \"Beam, Graphics\": as
   many as there were keep their IDs."
  [opts text]
  (let [names (remove str/blank? (map str/trim (str/split text #",")))
        old (outputs opts)
        ids (if (= (count names) (count old)) (map :id old) (iterate inc 1))]
    (when (empty? names)
      (throw (ex-info "A DAC has at least one output" {})))
    (vec (map-indexed (fn [i [id n]] {:id id :name n :default? (zero? (long i))}) (map vector ids names)))))

(defn open!
  "Replace the units and the scene with those of a setup or scene file."
  [{:keys [rig *scene *undo] :as session} file]
  (check-not-recording! session)
  (let [{:keys [scene specs]} (read-setup file)]
    (rig/close! rig)
    (reset! *undo ())
    (reset! *scene (assoc scene :projectors []))
    (doseq [spec specs]
      (try (rig/add! rig spec)
           (catch clojure.lang.ExceptionInfo e
             (reset! (:*notice session) {:error? true :text (str (:name spec) ": " (.getMessage e))}))))
    ;; Each unit's projectors are the file's, by its name
    (swap! *scene assoc :projectors (sync-projectors (:projectors scene) @(:entries rig)))))

;; The scene

(defn mark!
  "Remember where the projectors are, for undo!: before a drag, or a value
   that is typed."
  [{:keys [*scene *undo]}]
  (swap! *undo #(take 100 (conj % (:projectors @*scene)))))

(defn place!
  "Projector k (fixture's) with f of it, no longer placed by the app."
  [{:keys [*scene]} k f]
  (swap! *scene update :projectors
         (partial mapv (fn [p] (if (= k (fixture p)) (update (f p) :auto #(disj (or % #{}) :place)) p)))))

(defn undo!
  "The projectors where they were at the last mark!."
  [{:keys [*scene *undo]}]
  (let [[[before]] (swap-vals! *undo rest)
        were (into {} (map (juxt fixture identity)) before)]
    (when before
      (swap! *scene update :projectors
             (fn [ps]
               (placed (mapv (fn [p]
                               (if-let [was (get were (fixture p))]
                                 (merge p (select-keys was [:position :rotation :scan-deg :power-w])
                                        {:auto (cond-> (disj (or (:auto p) #{}) :place)
                                                 (contains? (:auto was) :place) (conj :place))})
                                 p))
                             ps)))))))

;; The 3D view's feed

(defn open-feed!
  "Start decoding what the units receive, for a view that shows it
   latency-ns late (idn-mock.sim.live): the running units, and those that
   start later. Returns the feed, whose events someone has to take. There
   is one at a time."
  [{:keys [rig *feed]} latency-ns]
  (let [feed (live/feed {:latency-ns latency-ns})
        started (atom {})
        lock (Object.)
        follow! (fn [entries]
                  (locking lock
                    (let [now (rig/units-by-id entries)]
                      (doseq [[id unit] @started :when (not (identical? unit (get now id)))]
                        ;; Restarted: its new hook has cleared the old one away
                        (when-not (contains? now id) (live/stop-unit! feed id))
                        (swap! started dissoc id))
                      (doseq [[id unit] now :when (not (contains? @started id))]
                        (live/start-unit! feed id (record/unit-entry unit) (:buffer-size unit))
                        (swap! started assoc id unit)))))]
    (rig/tap! rig ::live (fn [{:keys [id]}]
                           (live/stop-unit! feed id)
                           (live/hook feed id)))
    (add-watch (:entries rig) ::live (fn [_ _ _ entries] (follow! entries)))
    (follow! @(:entries rig))
    (reset! *feed feed)
    feed))

(defn close-feed! [{:keys [rig *feed]}]
  (when-let [feed (first (reset-vals! *feed nil))]
    (rig/untap! rig ::live)
    (remove-watch (:entries rig) ::live)
    (live/stop! feed)))

;; Recording

(defn new-recording-file
  "A file for a recording that starts now."
  ^File []
  (home-file "recordings" (str (.format (LocalDateTime/now) (DateTimeFormatter/ofPattern "yyyy-MM-dd HH.mm.ss")) ".idnrec")))

(defn file-beside
  "The file beside the recording at path that has ext for its .idnrec."
  ^File [path ext]
  (io/file (str (str/replace (str path) #"\.idnrec$" "") ext)))

(defn- scene-file-of
  "The scene kept beside a recording, as its units and projectors were."
  ^File [path]
  (file-beside path ".scene.edn"))

(defn record!
  "Record what the running units receive to path."
  [{:keys [rig *recording] :as session} path]
  (check-not-recording! session)
  (let [running (filterv :unit @(:entries rig))
        numbers (into {} (map-indexed (fn [i e] [(:id e) i])) running)
        _ (when (empty? running) (throw (ex-info "There is no running DAC to record" {})))
        _ (io/make-parents (.getAbsoluteFile (io/file path)))
        rec (record/recorder path)]
    (rig/tap! rig ::record (fn [{:keys [id]}] (when-let [i (numbers id)] (record/hook rec i))))
    (try (record/start! rec (mapv :unit running))
         (catch Exception e
           (rig/untap! rig ::record)
           (throw (ex-info (str "Can't record to " path ": " (.getMessage e)) {:path (str path)} e))))
    (reset! *recording {:rec rec :path (str path) :started-ns (System/nanoTime)})))

(defn stop-recording!
  "Close the recording, and keep the scene beside it. Returns {:path
   :seconds :records}, or nil when there's none."
  [{:keys [rig *recording] :as session}]
  (when-let [{:keys [rec path started-ns]} @*recording]
    (rig/untap! rig ::record)
    (record/close! rec)
    (reset! *recording nil)
    (save-as! session (scene-file-of path))
    {:path path :records @(:written rec) :seconds (/ (- (System/nanoTime) (long started-ns)) 1e9)}))

(defn scene-for
  "The scene to render the recording at path in: this session's when it
   has every unit of the recording, so that what was moved since shows,
   otherwise the one kept beside it."
  [{:keys [*scene]} path]
  (let [scene @*scene
        there (into #{} (map #(get-in % [:unit :name])) (:projectors scene))
        beside (scene-file-of path)]
    (cond
      (every? there (map :name (:units (record/header path)))) scene
      (.exists beside) (:scene (read-setup beside))
      :else (throw (ex-info (str "The recording's DACs aren't in this setup, and there is no " (.getName beside) " beside it")
                            {:path (str path)})))))

(defn fps
  "Stream s's frames a second, 0 until it has had two."
  ^double [s]
  (double (or (:fps s) 0.0)))

(defn status
  "Entry e for the list: {:state :waiting, :live, :problem or :failed,
   :text}."
  [{:keys [unit error] :as e}]
  (if-not unit
    {:state :failed :text (cond (nil? error) "stopped"
                                (:port-taken? e) "port taken"
                                :else "not running")}
    (let [streams (vals @(:streams unit))
          live (remove :closed? streams)]
      (if (empty? live)
        {:state :waiting :text (if (seq streams) "dark" "waiting")}
        {:state (if (some #(seq (:problems %)) live) :problem :live)
         :text (format "%.0f fps" (double (reduce (fn [a s] (max (double a) (fps s))) 0.0 live)))}))))

(defn close!
  "Stop everything and save. The units of of-units are whoever's started
   them."
  [{:keys [rig file no-3d ^ScheduledExecutorService worker] :as session}]
  (close-feed! session)
  (stop-recording! session)
  (remove-watch (:entries rig) ::scene)
  (remove-watch (:entries rig) ::save)
  (remove-watch (:*scene session) ::save)
  (.shutdown worker)
  (.awaitTermination worker 2 TimeUnit/SECONDS)
  (when file (save-as! session file))
  (when-not no-3d (rig/close! rig)))

(defn summary
  "A line for each unit, for the terminal."
  [{:keys [rig]}]
  (for [{:keys [opts unit error]} @(:entries rig)]
    (if unit
      (str "\"" (units/unit-name unit) "\" listening on " (:host unit) ":" (:port unit))
      (str "\"" (:name opts) "\" didn't start on port " (:port opts) ": " error))))
