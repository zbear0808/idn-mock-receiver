(ns idn-mock.unit.api
  "What an add-on may use of the mock: the unit kind contract and a few
   helpers. The only idn-mock namespace an add-on requires; everything else
   can change. docs/ADDONS.md is the guide.

   A kind is a map:

     :id           qualified keyword, unique (:idn is the built-in)
     :name         shown in the window and in errors
     :start!       (fn [opts] unit): binds, starts its threads; throws when
                   it can't (a port taken)
     :stop!        (fn [unit]): closes, joins its threads (bounded)
     :ports        (fn [opts] [[:udp n] [:tcp n] ...]): what start! binds,
                   for the rig's clash check; port 0 is a free one
     :status       (fn [unit] string): its line in the window (called on
                   every frame of the window) and in --headless (once a
                   second); keep it cheap
     optional:
     :defaults     options a unit has when its spec doesn't give them
     :stream-label (fn [key state] string): the first line about a stream
     :brief        (fn [unit] string): a short status (the preview's line)
     :totals       (fn [units] string): --headless's first line, for this
                   kind's units together
     :waiting      the text on an empty canvas
     :options      the kind's own options the window shows, in order:
                   [{:key :serial :label \"Serial\" :type :int}], :type
                   :int, :text, :bool, :choice (of :choices) or :file, and
                   optional :min and :max (:int), :default (shown when the
                   spec has none), :hint, :unit (\"ms\"), :unique? (units of
                   the kind each get their own: the next number is taken),
                   :live? (:set-option! changes it while the unit runs; any
                   other restarts it)
     :set-option!  (fn [unit key value]): change a :live? option
     :replay       {:step (fn [ustate unit-header record] [ustate events])
                    :idle (fn [ustate now-ns] [ustate events])
                    :finish (fn [ustate] events)
                    :finish-at (fn [ustate end-ns] events)  ; optional,
                   used instead of :finish when given: end-ns is the last
                   record's arrival, any unit's
                    :due (fn [ustate] ns-or-nil)}  ; optional: when :idle
                   next has something to do (a FIFO running dry), so the
                   live preview calls it then and not on its 100 ms tick

   start! gets :name :host :port :services (each a laser output, [{:id
   :name :default?}]) and :on-record (the recording hook, or nil), plus
   whatever else the unit's spec gives, the kind's own options.

   A unit is a map with at least :kind (the kind's :id), :unit {:name
   :services}, :host, :port and :streams, an atom {key state}: key a vector
   unique in the unit, state
   {:points [[x y r g b] ...] :service-id :closed? :frames :fps :problems
   :duration-us}, x and y in -1..1 (+x right, +y up), colours 0..1.
   :points is nil once the output is dark; :closed? nil, :closed or
   :timed-out, and :dark-reason what made it so (\"stop record\",
   \"nothing for 2 s\");
   :problems the last few {:rule :detail}. The viewer reads
   :streams on the FX pulse and redraws a canvas when its state isn't
   identical? to the last one drawn: swap in a new state per frame, and
   none when nothing changed.

   The recording hook takes {:tag :address :port :ns :bytes}: :tag 0-255 is
   the kind's own (a socket, a direction). It only queues, keeping :bytes
   as given: pass an array of its own, exact length, never written again
   (Arrays/copyOf the receive buffer). A unit's
   :record-options, an EDN map, goes in the recording's header entry for it
   as :options, for its replay.

   Replay events:
     {:type :frame :fixture [unit-name service-id] :ns arrival
      :points [[x y r g b] ...] :duration-us d :once? bool :channel key}
     {:type :dark :fixture [unit-name service-id] :ns when}")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private required-fns [:start! :stop! :ports :status])

(def ^:private optional-fns [:stream-label :brief :totals :set-option!])

(def ^:private option-types #{:int :text :bool :choice :file})

(defn- option-problems [{:keys [key label type choices live?] :as o} set-option!]
  (if-not (and (map? o) (keyword? key))
    [(str "an option without a keyword :key: " (pr-str o))]
    (cond-> []
      (not (string? label)) (conj (str "option " key " has no :label"))
      (not (option-types type)) (conj (str "option " key "'s :type is " (pr-str type) ", not one of " (vec (sort option-types))))
      (and (= :choice type) (empty? choices)) (conj (str "option " key " has no :choices"))
      (and live? (not set-option!)) (conj (str "option " key " is :live?, but there's no :set-option!")))))

(defn kind-problems
  "What's wrong with kind k as a unit kind: a vector of strings, empty when
   nothing is."
  [k]
  (if-not (map? k)
    ["not a map"]
    (let [{:keys [id name defaults waiting replay options]} k]
      (vec (concat
            (when-not (qualified-keyword? id)
              (if (= :idn id) [] [":id must be a qualified keyword"]))
            (when-not (and (string? name) (seq name)) [":name must be a string"])
            (for [f required-fns
                  :when (not (ifn? (get k f)))]
              (str (if (contains? k f) "not a function: " "missing ") f))
            (for [f optional-fns
                  :when (and (contains? k f) (not (ifn? (get k f))))]
              (str "not a function: " f))
            (when (and (some? defaults) (not (map? defaults))) [":defaults must be a map"])
            (when (and (some? waiting) (not (string? waiting))) [":waiting must be a string"])
            (when (some? options)
              (if (vector? options)
                (mapcat #(option-problems % (:set-option! k)) options)
                [":options must be a vector"]))
            (when (some? replay)
              (if (map? replay)
                (concat (for [f [:step :idle :finish]
                              :when (not (ifn? (get replay f)))]
                          (str "missing :replay " f))
                        (for [f [:finish-at :due]
                              :when (and (contains? replay f) (not (ifn? (get replay f))))]
                          (str "not a function: :replay " f)))
                [":replay must be a map"])))))))

(defn add-problems
  "A stream state's :problems with problems added, the last 20 kept."
  [state problems]
  (if (seq problems)
    (assoc state :problems (vec (take-last 20 (concat (:problems state) problems))))
    state))

(defn fps-ema
  "Frames per second, smoothed over about ten frames: old the last
   estimate (or nil), dt-ns the time since the last frame."
  [old dt-ns]
  (let [now (if (pos? (long dt-ns)) (/ 1e9 (double dt-ns)) 0.0)]
    (if old (+ (* 0.9 (double old)) (* 0.1 now)) now)))

(defn with-frame
  "Stream state s after a frame of points arrived at ns: :points, :frames,
   :fps and :last-ns, :closed? cleared, and the keys of extra merged in
   (:duration-us, :service-id ...)."
  [s points ns extra]
  (let [{:keys [last-ns fps frames]} s]
    (merge (assoc (dissoc s :dark-reason)
                  :points points
                  :closed? nil
                  :frames (inc (long (or frames 0)))
                  :last-ns ns
                  :fps (when last-ns (fps-ema fps (- (long ns) (long last-ns)))))
           extra)))

(defn darken
  "Stream state s gone dark: why is :closed or :timed-out, reason (optional)
   says more on its canvas (\"stop record\", \"nothing for 2 s\")."
  ([s why] (darken s why nil))
  ([s why reason]
   (cond-> (assoc s :points nil :closed? why)
     reason (assoc :dark-reason reason)
     (nil? reason) (dissoc :dark-reason))))

(defn wait-for!
  "Call pred every few ms until it returns truthy or timeout-ms passes.
   Returns pred's value, or nil on timeout."
  [pred timeout-ms]
  (let [deadline (+ (System/nanoTime) (* (long timeout-ms) 1000000))]
    (loop []
      (or (pred)
          (when (< (System/nanoTime) deadline)
            (Thread/sleep 5)
            (recur))))))
