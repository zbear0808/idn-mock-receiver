(ns idn-mock.rig
  "The units while the app runs: added, removed and changed one at a time,
   where idn-mock.units starts a fixed set. A unit that can't start (its
   port taken) stays in the rig with its :error, and the others go on.

   :entries is an atom of the units in order, each {:id :opts :unit :error}:
   :id stays the same through restarts, :opts are what it was started with
   (idn-mock.units/plan's), :unit is the started unit, or nil with :error
   saying why not. A restart gives an entry a new :unit, so a new :streams.

   What a unit receives can be tapped while it runs (tap!, untap!): a
   recording or the 3D view comes and goes, the unit's :on-record stays.

   A unit that stops joins its threads, up to a second, and changes wait
   for each other: call these off the FX thread, but for set-live!."
  (:require [clojure.string :as str]
            [idn-mock.kinds :as kinds]
            [idn-mock.units :as units])
  (:import [java.net BindException]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private ^:const port-tries
  "How many ports past those in use are tried for a unit that wasn't given
   one."
  32)

;; Taps

(defn- tapped
  "One function of a datagram that calls each of fs, or nil for none."
  [fs]
  (reduce (fn [a b] (if a (fn [d] (a d) (b d)) b)) nil (remove nil? fs)))

(defn- set-tap! [{:keys [taps]} {:keys [tap] :as entry}]
  (when tap
    (reset! tap (tapped (mapv #(% entry) (vals @taps))))))

(defn tap!
  "Give each unit's datagrams (idn-mock.unit.api's recording hook's) to
   (make entry), a function that only queues, or nil for none: for the units
   there are now, and for each that starts later, before it starts (its
   entry then has no :unit). k names the tap; the same k again replaces it."
  [{:keys [lock taps entries] :as rig} k make]
  (locking lock
    (swap! taps assoc k make)
    (run! #(set-tap! rig %) @entries)))

(defn untap! [{:keys [lock taps entries] :as rig} k]
  (locking lock
    (swap! taps dissoc k)
    (run! #(set-tap! rig %) @entries)))

;; Names, ports and options

(defn kind-of
  "The kind of a unit's opts, or nil when it isn't loaded: a rig kept from
   an earlier run may name one."
  [opts]
  (try (kinds/of opts) (catch clojure.lang.ExceptionInfo _ nil)))

(defn- binds [opts]
  (when-let [k (kind-of opts)]
    (units/bind-keys k opts)))

(defn- check-options!
  "Throw ex-info when an option of kind k has a value it can't."
  [k opts]
  (doseq [{:keys [key label type choices] lo :min hi :max} (:options k)
          :let [v (get opts key)]
          :when (some? v)]
    (when-not (case type
                :int (and (int? v) (or (nil? lo) (<= (long lo) (long v))) (or (nil? hi) (<= (long v) (long hi))))
                :bool (boolean? v)
                :choice (some #{v} choices)
                (string? v))
      (throw (ex-info (str label
                           (case type
                             :int (cond (and lo hi) (str " is " lo " to " hi)
                                        lo (str " is " lo " or more")
                                        :else " is a whole number")
                             :bool " is on or off"
                             :choice (str " is one of " (str/join ", " choices))
                             " is text")
                           ", not " (pr-str v))
                      {:option key})))))

(defn- own-numbers
  "opts with a number of its own for each :unique? option that another unit
   of its kind has too."
  [others {:keys [kind] :as opts} k]
  (reduce (fn [opts {:keys [key default]}]
            (let [taken (into #{} (comp (map :opts) (filter #(= kind (:kind %))) (map #(get % key default))) others)
                  v (get opts key default)]
              (if (and (int? v) (contains? taken v))
                (assoc opts key (first (remove taken (iterate inc v))))
                opts)))
          opts (filter :unique? (:options k))))

(defn- check-clash!
  "Throw ex-info when opts has a name or would bind a port of others'."
  [others opts]
  (when (some #(= (:name opts) (get-in % [:opts :name])) others)
    (throw (ex-info (str "There is already a unit named " (pr-str (:name opts))) {:name (:name opts)})))
  (let [mine (set (binds opts))]
    (doseq [{o :opts} others
            [_ proto port :as b] (binds o)
            :when (contains? mine b)]
      (throw (ex-info (str (str/upper-case (name proto)) " port " port " is " (pr-str (:name o)) "'s")
                      {:port port :unit (:name o)})))))

(defn- free-name [others base]
  (let [taken (into #{} (map #(get-in % [:opts :name])) others)]
    (if (contains? taken base)
      (first (remove taken (map #(str base " " %) (iterate inc 2))))
      base)))

(defn- free-ports
  "The ports from (:port opts) on that no other unit binds; just 0 for 0."
  [others opts]
  (let [port (long (or (:port opts) 0))
        taken (into #{} (mapcat (comp binds :opts)) others)]
    (if (zero? port)
      [0]
      (filterv (fn [p] (not-any? taken (binds (assoc opts :port p))))
               (range port (min 65536 (+ port (count others) (long port-tries))))))))

;; Starting and stopping

(defn- why [^Throwable t]
  (or (.getMessage t) (str t)))

(defn- port-taken? [t]
  (some #(instance? BindException %) (take-while some? (iterate ex-cause t))))

(defn- start-entry
  "entry with its unit started, or its :error."
  [rig {:keys [opts tap] :as entry}]
  (let [entry (dissoc entry :unit :error :port-taken?)]
    (set-tap! rig entry)
    (try
      (assoc entry :unit (units/start-unit! (assoc opts :on-record (fn [d] (when-let [f @tap] (f d))))))
      ;; A kind may assert on its options, and that isn't an Exception
      (catch Throwable t
        (let [taken? (boolean (port-taken? t))]
          (assoc entry :port-taken? taken?
                 :error (if taken? (str "Another program has port " (:port opts) " (" (why t) ")") (why t))))))))

(defn- stop-entry! [{:keys [unit]}]
  (when unit
    (try (units/stop-unit! unit)
         (catch Throwable t
           (binding [*out* *err*]
             (println (str "Unit \"" (units/unit-name unit) "\" didn't stop cleanly: " (why t))))))))

(defn- next-id! [{:keys [ids]}]
  (swap! ids (fn [n] (inc (long n)))))

(defn- new-entry [rig opts]
  {:id (next-id! rig) :opts opts :tap (atom nil)})

(defn- entry-of [{:keys [entries]} id]
  (or (some #(when (= id (:id %)) %) @entries)
      (throw (ex-info (str "No unit " id " in the rig") {:id id}))))

(defn- empty-rig [defaults]
  {:entries (atom []) :defaults defaults :taps (atom {}) :ids (atom 0) :lock (Object.)})

(defn start!
  "A rig of specs' units (none for []), with defaults under the IDN ones as
   for idn-mock.units/plan, which throws for specs that clash. A unit that
   doesn't start is in the rig with its :error."
  [specs defaults]
  (let [rig (empty-rig defaults)]
    (doseq [opts (when (seq specs) (units/plan specs defaults))]
      (swap! (:entries rig) conj (start-entry rig (new-entry rig opts))))
    rig))

(defn of-units
  "A rig around units already started (idn-mock.units or a receiver), which
   whoever started them stops. They have no taps until they're restarted."
  [us]
  (let [rig (empty-rig {})]
    (reset! (:entries rig)
            (mapv (fn [{:keys [unit host port kind buffer-size] :as u}]
                    {:id (next-id! rig)
                     :unit u
                     :opts (cond-> (merge (select-keys unit [:name :services]) {:kind (or kind :idn) :host host :port port})
                             buffer-size (assoc :buffer-ms @buffer-size))})
                  us))
    rig))

(defn add!
  "Start a unit of spec (idn-mock.units/plan's: {} is an IDN one) beside
   the others. One without a :name is named after its kind; one without a
   :port takes its kind's, or when another unit of the rig has that, the next
   free one. The kind's own port is never passed over because another
   program has it: that unit is where scans look, so its :error says so.
   Throws ex-info, and adds nothing, for an unknown kind or a :name or
   :port of another unit's. Returns the entry."
  [{:keys [lock entries defaults] :as rig} spec]
  (locking lock
    (let [k (kinds/of spec)
          others @entries
          base (units/base-opts k defaults)
          opts (own-numbers others
                            (merge base spec {:kind (:id k)
                                              :name (or (:name spec) (free-name others (units/base-name k defaults)))})
                            k)
          _ (check-options! k opts)
          ports (if (:port spec) [(:port spec)] (free-ports others opts))
          _ (when (empty? ports)
              (throw (ex-info (str "No free port for another " (:name k)) {:kind (:id k)})))
          _ (check-clash! others (assoc opts :port (first ports)))
          entry (new-entry rig opts)
          entry (loop [[p & more] ports]
                  (let [e (start-entry rig (assoc-in entry [:opts :port] p))]
                    (if (and (:port-taken? e) more (not= p (:port base)))
                      (recur more)
                      e)))]
      (swap! entries conj entry)
      entry)))

(defn restore!
  "A rig of specs kept from another run (specs): as start!, but whatever is
   wrong with one, a kind that isn't loaded or a clash with the one before,
   is its entry's :error."
  [specs defaults]
  (let [rig (empty-rig defaults)]
    (doseq [spec specs]
      (try (add! rig spec)
           (catch clojure.lang.ExceptionInfo e
             (swap! (:entries rig) conj (assoc (new-entry rig (merge {:kind :idn :name "?"} spec)) :error (why e))))))
    rig))

(defn duplicate!
  "Add a unit like unit id, its name numbered on (\"Left\", \"Left 2\"), on
   a port of its own. Returns the entry."
  [{:keys [lock entries] :as rig} id]
  (locking lock
    (let [{:keys [opts]} (entry-of rig id)
          base (str/replace (:name opts) #" \d+$" "")]
      (add! rig (assoc (dissoc opts :port) :name (free-name @entries base))))))

(defn remove!
  "Stop unit id and take it out of the rig."
  [{:keys [lock entries] :as rig} id]
  (locking lock
    (let [e (entry-of rig id)]
      (swap! entries (fn [es] (filterv #(not= id (:id %)) es)))
      (stop-entry! e))))

(defn- live-change?
  "Can a running unit take changes without a restart, by its kind's
   :set-option!?"
  [{:keys [unit opts]} changes]
  (let [live (into #{} (comp (filter :live?) (map :key)) (:options (kind-of opts)))]
    (and unit (seq changes) (every? live (keys changes)))))

(defn set-live!
  "Change a :live? option of unit id at once, without waiting for a
   restart that's going on elsewhere, so the FX thread can. Throws ex-info
   for a value it can't have."
  [{:keys [entries] :as rig} id key value]
  (let [{:keys [unit opts]} (entry-of rig id)
        k (kinds/of opts)]
    (check-options! k {key value})
    (when unit (kinds/call-in k #((:set-option! k) unit key value)))
    (swap! entries (fn [es] (mapv #(if (= id (:id %)) (assoc-in % [:opts key] value) %) es)))))

(defn change!
  "Give unit id the options in changes over its own. Its kind's :live?
   ones change while it runs (an IDN unit's buffer); anything else stops it
   and starts it again, so its senders have to connect again, as with a DAC
   given another address. With nothing changed a running unit is left
   alone, and one that didn't start is tried again. Throws ex-info, and
   changes nothing, for another unit's name or port, or a value an option
   can't have. Returns the entry."
  [{:keys [lock entries] :as rig} id changes]
  (locking lock
    (let [{:keys [opts unit] :as e} (entry-of rig id)
          changes (into {} (remove (fn [[k v]] (and (contains? opts k) (= v (get opts k))))) changes)
          opts (merge opts changes)
          k (kinds/of opts)
          put! (fn [e] (swap! entries (fn [es] (mapv #(if (= id (:id %)) e %) es))) e)]
      (when (contains? changes :kind)
        (throw (ex-info "A unit's kind can't change: add another" {:id id})))
      (check-options! k opts)
      (check-clash! (remove #(= id (:id %)) @entries) opts)
      (cond
        (and unit (empty? changes)) e
        (live-change? e changes) (do (doseq [[key v] changes] (set-live! rig id key v))
                                     (entry-of rig id))
        :else (do (stop-entry! e)
                  (put! (start-entry rig (assoc e :tap (or (:tap e) (atom nil)) :opts opts))))))))

(defn close!
  "Stop every unit and empty the rig."
  [{:keys [lock entries]}]
  (locking lock
    (let [[es] (reset-vals! entries [])]
      (run! stop-entry! es))))

(defn units-by-id
  "{id unit} of those of entries that run."
  [entries]
  (into {} (keep (fn [{:keys [id unit]}] (when unit [id unit]))) entries))

(defn specs
  "The rig as specs that start! makes it from again, without what
   its defaults and the process gave (the host, how much is kept)."
  [{:keys [entries defaults]}]
  (mapv (fn [{:keys [opts]}]
          (into {} (remove (fn [[k v]] (and (#{:host :keep} k) (= v (get defaults k))))) opts))
        @entries))
