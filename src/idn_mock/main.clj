(ns idn-mock.main
  "clj -M:<platform>:run [options]: a mock IDN DAC that other software
   discovers and streams to, with a window showing what it receives."
  (:require [clojure.string :as str]
            [idn-mock.hello :as hello]
            [idn-mock.receiver :as rx])
  (:gen-class))

(def ^:private usage
  "Options:
  --host ADDRESS   address to bind (default 0.0.0.0, every interface)
  --port N         UDP port (default 7255, where IDN-Hello servers listen)
  --name NAME      the unit's name in scan replies (default \"IDN Mock\")
  --services A,B   one laser service per name (default one, \"Laser\")
  --headless       no window: print what arrives once a second")

(defn- parse-args [args]
  (loop [[a b & more] args
         opts {:host "0.0.0.0" :port hello/hello-port :name "IDN Mock"}]
    (case a
      nil opts
      "--host" (recur more (assoc opts :host b))
      "--port" (recur more (assoc opts :port (parse-long b)))
      "--name" (recur more (assoc opts :name b))
      "--services" (recur more (assoc opts :services
                                      (vec (map-indexed (fn [i s] {:id (inc i) :name s :default? (zero? i)})
                                                        (str/split b #",")))))
      "--headless" (recur (cons b more) (assoc opts :headless? true))
      ("-h" "--help") (do (println usage) (System/exit 0))
      (do (println "Unknown option:" a) (println usage) (System/exit 2)))))

(defn- print-status [r]
  (println (format "%d datagrams, %d Hello requests answered" @(:arrived r) (count @(:hellos r))))
  (doseq [[[address port channel] {:keys [points fps closed? problems]}] (sort-by (comp str key) @(:streams r))]
    (println (format "  %s:%d ch %d: %d points, %.1f fps%s%s"
                     address port channel (count points) (double (or fps 0.0))
                     (case closed? :closed ", closed" :timed-out ", timed out" "")
                     (if (seq problems) (str ", last problem: " (:detail (peek problems))) "")))))

(defn -main [& args]
  (let [opts (parse-args args)
        r (rx/start! opts)
        done (promise)]
    (println (str "IDN mock \"" (:name opts) "\" listening on " (:host r) ":" (:port r)))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(rx/stop! r)))
    (if (:headless? opts)
      (loop []
        (when-not (deref done 1000 nil)
          (print-status r)
          (recur)))
      (let [show! (requiring-resolve 'idn-mock.viewer/show!)]
        (show! r #(deliver done true))
        @done))
    (System/exit 0)))
