(ns idn-mock.idn
  "The built-in unit kind, :idn: an IDN receiver (idn-mock.receiver) as a
   unit of the rig, and its recordings replayed by idn-mock.sim.replay."
  (:require [idn-mock.buffer :as buffer]
            [idn-mock.receiver :as rx]
            [idn-mock.sim.replay :as replay]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- start! [{:keys [on-record on-datagram] :as opts}]
  (assoc (rx/start! (cond-> (dissoc opts :on-record :kind)
                      on-record (assoc :on-datagram (if on-datagram
                                                      (fn [d] (on-datagram d) (on-record (assoc d :tag 0)))
                                                      (fn [d] (on-record (assoc d :tag 0)))))))
         :kind :idn))

(defn status
  "The status line for receiver rx."
  [rx]
  (let [{:keys [host port unit]} rx]
    (str "Listening on " host ":" port " as \"" (:name unit) "\"   "
         (count @(:hellos rx)) " Hello requests answered   "
         @(:arrived rx) " stream datagrams")))

(defn totals
  "What several receivers had, together."
  [rxs]
  (str (reduce + (map #(count @(:hellos %)) rxs)) " Hello requests answered   "
       (reduce + (map #(deref (:arrived %)) rxs)) " stream datagrams"))

(defn stream-label
  "A channel's caption line: its sender, channel and service."
  [[address port channel] {:keys [service-id]}]
  (str address ":" port "  channel " channel (when service-id (str "  service " service-id))))

(def kind
  {:id :idn
   :name "IDN"
   :ports (fn [{:keys [port]}] [[:udp (or port 0)]])
   :start! start!
   :stop! rx/stop!
   :status status
   :totals totals
   :brief (fn [rx] (str (:host rx) ":" (:port rx) " " @(:arrived rx) " datagrams"))
   :stream-label stream-label
   :waiting "Waiting for IDN frames"
   :options [{:key :buffer-ms :label "Buffer" :type :int :min 0 :max buffer/max-ms :default 0 :unit "ms" :live? true
              :hint "How late a frame may come before the picture freezes, and how far behind it runs. 0 shows each frame as it arrives."}]
   :set-option! (fn [rx k v] (when (= :buffer-ms k) (reset! (:buffer-size rx) v)))
   :replay {:step replay/step :idle replay/idle :finish replay/finish}})
