(ns idn-mock.kinds
  "The unit kinds the rig can start: the built-in :idn, and those add-ons
   register (idn-mock.addons). A unit or a recording's unit without a :kind
   is :idn, as everything before kinds was."
  (:require [clojure.string :as str]
            [idn-mock.idn :as idn]
            [idn-mock.unit.api :as api]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defonce ^:private registry (atom {:idn idn/kind}))

(defn kind
  "The kind with id (nil is :idn). Throws ex-info when none is registered."
  [id]
  (let [id (or id :idn)]
    (or (get @registry id)
        (throw (ex-info (str "Unknown unit kind " id
                             " (known: " (str/join ", " (sort (map str (keys @registry)))) ")")
                        {:kind id})))))

(defn of
  "The kind of unit u (a started unit, a spec or a recording's header
   entry)."
  [u]
  (kind (:kind u)))

(defn ids [] (set (keys @registry)))

(defn all
  "Every kind, IDN first and then by name."
  []
  (sort-by (juxt #(not= :idn (:id %)) :name) (vals @registry)))

(defn- kind-label [k]
  (if (and (map? k) (:id k)) (:id k) (pr-str k)))

(defn register-all!
  "Add every kind in ks, or none, with ::addon the add-on they came from and
   ::loader its classloader (nil for the app's). Throws ex-info with
   :problems when one isn't a kind, or its id is taken or appears twice.
   Returns their ids."
  ([ks addon] (register-all! ks addon nil))
  ([ks addon loader]
   (when-let [bad (seq (for [k ks :let [p (api/kind-problems k)] :when (seq p)] [k p]))]
     (let [[k p] (first bad)]
       (throw (ex-info (str "Kind " (kind-label k) ": " (str/join ", " p)) {:problems p}))))
   (when-let [[id] (first (filter #(< 1 (long (val %))) (frequencies (map :id ks))))]
     (throw (ex-info (str "Kind id " id " appears twice in this add-on") {:problems [:twice]})))
   (swap! registry (fn [r]
                     (doseq [k ks]
                       (when-let [taken (get r (:id k))]
                         (throw (ex-info (str "Kind id " (:id k) " is already taken"
                                              (if-let [a (::addon taken)] (str " by " a) " by a built-in kind"))
                                         {:problems [:taken]}))))
                     (reduce (fn [r k] (assoc r (:id k) (assoc k ::addon addon ::loader loader))) r ks)))
   (mapv :id ks)))

(defn register!
  "Add kind k (see register-all!)."
  [k addon]
  (first (register-all! [k] addon)))

(defn loader
  "The classloader of kind k's add-on, or nil."
  [k]
  (::loader k))

(defn call-in
  "(f), (f a) or (f a b) with the thread's context classloader that of kind
   k's add-on, so that threads the add-on starts, and the resources it looks
   up, see its jar. A built-in kind's f is called as it is, and the arities
   take f's arguments rather than a closure, as the viewer calls :status
   on every pulse."
  ([k f]
   (if-let [^ClassLoader cl (::loader k)]
     (let [t (Thread/currentThread)
           before (.getContextClassLoader t)]
       (.setContextClassLoader t cl)
       (try (f) (finally (.setContextClassLoader t before))))
     (f)))
  ([k f a]
   (if-let [^ClassLoader cl (::loader k)]
     (let [t (Thread/currentThread)
           before (.getContextClassLoader t)]
       (.setContextClassLoader t cl)
       (try (f a) (finally (.setContextClassLoader t before))))
     (f a)))
  ([k f a b]
   (if-let [^ClassLoader cl (::loader k)]
     (let [t (Thread/currentThread)
           before (.getContextClassLoader t)]
       (.setContextClassLoader t cl)
       (try (f a b) (finally (.setContextClassLoader t before))))
     (f a b))))

(defn unregister! [id]
  (when-not (= :idn id)
    (swap! registry dissoc id)))
