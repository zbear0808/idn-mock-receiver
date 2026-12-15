(ns idn-mock.kinds
  "The unit kinds the rig can start: the built-in :idn, and those add-ons
   register (idn-mock.addons). A unit or a recording's unit without a :kind
   is :idn, as everything before kinds was."
  (:require [clojure.string :as str]
            [idn-mock.idn :as idn]
            [idn-mock.unit.api :as api]))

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

(defn register!
  "Add kind k, with ::addon the add-on it came from. Throws ex-info with
   :problems when k isn't a kind or its id is taken."
  [k addon]
  (let [problems (api/kind-problems k)]
    (when (seq problems)
      (throw (ex-info (str "Kind " (if (map? k) (:id k) k) ": " (str/join ", " problems))
                      {:problems problems})))
    (swap! registry (fn [r]
                      (if-let [taken (get r (:id k))]
                        (throw (ex-info (str "Kind id " (:id k) " is already taken"
                                             (if-let [a (::addon taken)] (str " by " a) " by a built-in kind"))
                                        {:problems [:taken]}))
                        (assoc r (:id k) (assoc k ::addon addon)))))
    (:id k)))

(defn unregister! [id]
  (when-not (= :idn id)
    (swap! registry dissoc id)))
