(ns idn-mock.units
  "Several mock units in one process, as a rig has a DAC per projector: each
   is a receiver of its own (socket, thread, Hello replies, decoder state,
   :streams), with its own name, unit ID and services.

   They go on consecutive ports of one address. Hello §7.1 has servers on
   7255 so that scan broadcasts find them, and lets hosts run them on other
   ports; several units on one machine can't all have 7255 on one address,
   and a socket bound to an address alias doesn't see broadcasts. So a
   broadcast scan finds the unit on 7255 only, and a sender reaches the
   others by address and port.

   Every unit stamps its datagrams with the same System/nanoTime, so what
   arrives at different units can be lined up."
  (:require [idn-mock.receiver :as rx])
  (:import [java.net InetAddress]))

(defn- bind-key
  "The address and port a unit binds, nil for a free port (they can't
   clash)."
  [{:keys [host port]}]
  (when (and port (pos? (long port)))
    [(.getHostAddress (if host (InetAddress/getByName host) (InetAddress/getLoopbackAddress))) port]))

(defn- duplicates [xs]
  (->> (frequencies (remove nil? xs)) (filter #(< 1 (long (val %)))) (map key) sort vec))

(defn plan
  "The receiver/start! options of each unit in specs, in order: defaults
   (receiver/start!'s options) under each spec. A unit without a :port takes
   the one after the unit before it, the first defaults's :port; port 0
   stays 0, a free one each. A unit without a :name is named after the
   default name and its number, or the default name alone when it is the
   only unit. Throws ex-info, before anything is bound, when two units have
   the same name or the same address and port."
  [specs defaults]
  (let [specs (vec specs)
        base-name (:name defaults "IDN Mock")
        opts (loop [[s & more] specs
                    i 0
                    next-port (:port defaults 0)
                    out []]
               (if (nil? s)
                 out
                 (let [port (long (or (:port s) next-port))
                       o (cond-> (merge defaults s {:port port})
                           (nil? (:name s)) (assoc :name (if (= 1 (count specs)) base-name (str base-name " " (inc i)))))]
                   (recur more (inc i) (if (zero? port) 0 (inc port)) (conj out o)))))]
    (when (empty? specs)
      (throw (ex-info "No units to start" {})))
    (when-let [d (seq (duplicates (map :name opts)))]
      (throw (ex-info (str "Units with the same name: " (pr-str (vec d))) {:names (vec d)})))
    (when-let [d (seq (duplicates (map bind-key opts)))]
      (throw (ex-info (str "Units on the same address and port: " (pr-str (vec d))) {:bound (vec d)})))
    opts))

(defn start!
  "Start a receiver for each unit spec (see plan). Returns {:units [rx ...]}
   in the order given. If one fails to start, the ones already started are
   stopped before the exception goes on."
  ([specs] (start! specs {}))
  ([specs defaults]
   (loop [[o & more] (plan specs defaults)
          started []]
     (if (nil? o)
       {:units started}
       (let [r (try (rx/start! o)
                    (catch Exception e
                      (run! rx/stop! started)
                      (throw (ex-info (str "Unit \"" (:name o) "\" didn't start on port " (:port o) ": " (.getMessage e))
                                      {:unit (:name o) :port (:port o)} e))))]
         (recur more (conj started r)))))))

(defn stop!
  "Stop every unit."
  [{:keys [units]}]
  (run! rx/stop! units))

(defn receivers
  "The receivers of x, a units map or a single receiver."
  [x]
  (if (contains? x :units) (:units x) [x]))

(defn unit-name [r]
  (get-in r [:unit :name]))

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
