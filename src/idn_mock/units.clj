(ns idn-mock.units
  "Several mock units in one process, as a rig has a DAC per projector: each
   is a unit of its own (sockets, threads, replies, decoder state,
   :streams), with its own name and outputs. A unit is of a kind
   (idn-mock.kinds): an IDN receiver, :idn, unless its spec says otherwise.

   IDN units go on consecutive ports of one address. Hello §7.1 has servers
   on 7255 so that scan broadcasts find them, and lets hosts run them on
   other ports; several units on one machine can't all have 7255 on one
   address, and a socket bound to an address alias doesn't see broadcasts.
   So a broadcast scan finds the unit on 7255 only, and a sender reaches the
   others by address and port.

   Every unit stamps what arrives with the same System/nanoTime, so what
   arrives at different units can be lined up."
  (:require [clojure.string :as str]
            [idn-mock.kinds :as kinds])
  (:import [java.net InetAddress]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn bind-keys
  "The [address protocol port]s a unit binds, leaving out port 0 (a free
   port can't clash)."
  [kind {:keys [host] :as opts}]
  (let [address (.getHostAddress (if host (InetAddress/getByName host) (InetAddress/getLoopbackAddress)))]
    (for [[proto port] (kinds/call-in kind (:ports kind) opts)
          :when (and port (pos? (long port)))]
      [address proto port])))

(defn- duplicates [xs]
  (->> (frequencies (remove nil? xs)) (filter #(< 1 (long (val %)))) (map key) (sort-by str) vec))

(defn base-opts
  "What a unit of kind k has under its spec: defaults for an IDN unit, the
   kind's own :defaults and only defaults' :host for another."
  [k defaults]
  (if (= :idn (:id k))
    defaults
    (merge (:defaults k) (select-keys defaults [:host]))))

(defn base-name
  "What a unit of kind k without a name is named after."
  [k defaults]
  (if (= :idn (:id k)) (:name defaults "IDN Mock") (:name k)))

(defn plan
  "The start options of each unit in specs, in order. A spec's :kind picks
   its kind (default :idn). An IDN unit has defaults (idn-mock.receiver/start!'s
   options) under its spec; a unit of another kind has the kind's :defaults,
   and only defaults' :host. A unit without a :port takes the one after the
   unit of its kind before it: for IDN the first is defaults' :port, for
   another kind its :defaults' :port; port 0 stays 0, a free one each. A
   unit without a :name is named after the default name (the kind's :name
   for another kind) and its number among its kind, or the default name
   alone when it is the only one. Throws ex-info, before anything is bound,
   for an unknown kind, or when two units have the same name or would bind
   the same address and port."
  [specs defaults]
  (let [specs (vec specs)
        _ (when (empty? specs)
            (throw (ex-info "No units to start" {})))
        kinds-of (mapv kinds/of specs)
        counts (frequencies (map :id kinds-of))
        opts (loop [[[s k] & more] (map vector specs kinds-of)
                    seen {}
                    next-port {}
                    out []]
               (if (nil? s)
                 out
                 (let [id (:id k)
                       base (base-opts k defaults)
                       i (long (get seen id 0))
                       port (long (or (:port s) (get next-port id) (:port base) 0))
                       o (cond-> (merge base s {:port port :kind id})
                           (nil? (:name s)) (assoc :name (let [n (base-name k defaults)] (if (= 1 (get counts id)) n (str n " " (inc i))))))]
                   (recur more (assoc seen id (inc i)) (assoc next-port id (if (zero? port) 0 (inc port))) (conj out o)))))]
    (when-let [d (seq (duplicates (map :name opts)))]
      (throw (ex-info (str "Units with the same name: " (pr-str (vec d))) {:names (vec d)})))
    (when-let [d (seq (duplicates (mapcat bind-keys kinds-of opts)))]
      (throw (ex-info (str "Units on the same address and port: " (pr-str (vec d))) {:bound (vec d)})))
    opts))

(defn start-unit!
  "Start one unit from its options (plan's), and give it its :kind."
  [opts]
  (let [k (kinds/of opts)]
    (assoc (kinds/call-in k #((:start! k) opts)) :kind (:id k))))

(defn stop-unit! [u]
  (let [k (kinds/of u)]
    (kinds/call-in k #((:stop! k) u))))

(defn start!
  "Start a unit for each spec (see plan). Returns {:units [unit ...]} in the
   order given. If one fails to start, the ones already started are stopped
   before the exception goes on."
  ([specs] (start! specs {}))
  ([specs defaults]
   (loop [[o & more] (plan specs defaults)
          started []]
     (if (nil? o)
       {:units started}
       (let [r (try (start-unit! o)
                    (catch Exception e
                      (run! stop-unit! started)
                      (throw (ex-info (str "Unit \"" (:name o) "\" didn't start on port " (:port o) ": " (.getMessage e))
                                      {:unit (:name o) :port (:port o)} e))))]
         (recur more (conj started r)))))))

(defn stop!
  "Stop every unit."
  [{:keys [units]}]
  (run! stop-unit! units))

(defn receivers
  "The receivers of x, a units map or a single receiver."
  [x]
  (if (contains? x :units) (:units x) [x]))

(defn unit-name [r]
  (get-in r [:unit :name]))

(defn status
  "Unit r's status line, as its kind gives it."
  [r]
  (let [k (kinds/of r)]
    (kinds/call-in k (:status k) r)))

(defn brief
  "Unit r's short status: its kind's :brief, or its status line."
  [r]
  (let [k (kinds/of r)]
    (kinds/call-in k (or (:brief k) (:status k)) r)))

(defn totals
  "A line over several units: their count and each kind's :totals."
  [rs]
  (str/join "   " (cons (str (count rs) " units")
                        (for [[k us] (group-by kinds/of rs)
                              :when (:totals k)]
                          (kinds/call-in k (:totals k) us)))))

(defn unit
  "The unit named name, or nil."
  [u name]
  (some #(when (= name (unit-name %)) %) (:units u)))

(defn streams
  "Every unit's streams: {[unit-name [address port channel]] stream}."
  [u]
  (into {}
        (for [r (:units u)
              [k s] @(:streams r)]
          [[(unit-name r) k] s])))
