(ns idn-mock.sim.playback
  "A recording (idn-mock.record) back into what each projector was sent:
   each unit's records through its kind's :replay (idn-mock.unit.api), in
   the order they were written. A unit whose kind has no :replay, or isn't
   loaded, gives no events, and events says so on *err*: register the kind
   first (idn-mock.addons/load-all!, idn-mock.kinds/register!)."
  (:require [idn-mock.kinds :as kinds]
            [idn-mock.record :as record]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- kind-of [unit]
  (try (kinds/of unit)
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn replay-of
  "The :replay of a recording header's unit entry, or nil."
  [unit]
  (:replay (kind-of unit)))

(defn events
  "Every event of the recording at path, in the order its records were
   written (each fixture's in time order)."
  [path]
  (let [{:keys [units]} (record/header path)
        ks (mapv kind-of units)
        replays (mapv :replay ks)
        _ (doseq [[u k r] (map vector units ks replays) :when (nil? r)]
            (binding [*out* *err*]
              (println (str "Replay skips unit \"" (:name u) "\": its kind " (:kind u)
                            (if k " has no :replay" " isn't loaded")))))
        [states evs end-ns] (reduce (fn [[states evs _] {:keys [unit ns] :as r}]
                                      (if-let [{:keys [step]} (get replays unit)]
                                        (let [[u e] (kinds/call-in (nth ks unit)
                                                                   #(step (get states unit {}) (nth units unit) (dissoc r :unit)))]
                                          [(assoc states unit u) (into evs e) ns])
                                        [states evs ns]))
                                    [{} [] nil]
                                    (record/records path))]
    (into evs (mapcat (fn [[i u]]
                        (let [{:keys [finish finish-at]} (get replays i)
                              k (nth ks i)]
                          (if finish-at (kinds/call-in k finish-at u end-ns) (kinds/call-in k finish u))))
                      states))))
