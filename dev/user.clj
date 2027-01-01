(ns user
  "REPL helpers for running the app from a connected REPL (e.g. Calva):
   (start), (stop), (session).

   No top-level requires or imports: aliases like :test and :e2e-report put
   dev/ on the classpath without JavaFX or wanting to load the viewer at
   startup.")

(defonce ^:private *app (atom nil))

(defn- keep-fx-alive!
  "Keep JavaFX running after the window closes so (start) can reopen it in
   the same REPL."
  []
  (-> (Class/forName "javafx.application.Platform")
      (.getMethod "setImplicitExit" (into-array Class [Boolean/TYPE]))
      (.invoke nil (object-array [false]))))

(defn session
  "The running idn-mock.session, or nil."
  []
  (:session @*app))

(defn stop
  "Close the window and stop the running session."
  []
  (if-let [{:keys [session close-window!]} (first (reset-vals! *app nil))]
    (do
      (println "\nStopping IDN Mock Receiver...")
      (try
        (when close-window! (close-window!))
        (catch Exception e
          (println "Error closing window:" (.getMessage e))))
      (try
        (when session ((requiring-resolve 'idn-mock.session/close!) session))
        (catch Exception e
          (println "Error closing session:" (.getMessage e))))
      (println "Stopped."))
    (println "No app is running.")))

(defonce ^:private shutdown-hook
  (delay
    (.addShutdownHook
     (Runtime/getRuntime)
     (Thread. (fn []
                (when @*app
                  (when-let [f (resolve 'user/stop)]
                    (f))))))))

(defn start
  "Start the IDN Mock Receiver window.

   With no arguments, restores the kept setup (~/IdnMock/rig.edn) in the 3D
   view, matching `clj -M:<platform>:run`. Pass an options map to override:
   :view (:3d or :scope), :host, :port, :name, :services, :buffer-ms,
   :addons, :scene, or :unit-specs."
  ([] (start {}))
  ([opts]
   (if @*app
     (println "App already started. Use (stop) first to restart.")
     (let [load-all! (requiring-resolve 'idn-mock.addons/load-all!)
           describe-addon (requiring-resolve 'idn-mock.addons/describe)
           hello-port @(requiring-resolve 'idn-mock.hello/hello-port)
           rig-file (requiring-resolve 'idn-mock.session/rig-file)
           restore! (requiring-resolve 'idn-mock.session/restore!)
           start-session! (requiring-resolve 'idn-mock.session/start!)
           close-session! (requiring-resolve 'idn-mock.session/close!)
           summary (requiring-resolve 'idn-mock.session/summary)
           show! (requiring-resolve 'idn-mock.viewer/show!)]
       (println "\nStarting IDN Mock Receiver...")
       (run! (comp println describe-addon) (load-all! {:files (:addons opts)}))
       (let [defaults (merge {:keep 64 :host "0.0.0.0" :port hello-port :name "IDN Mock"}
                             (select-keys opts [:host :port :name :services :buffer-ms]))
             s (cond
                 (:scene opts)
                 (let [read-scene (requiring-resolve 'idn-mock.sim.scene/read-scene)
                       unit-specs (requiring-resolve 'idn-mock.sim.scene/unit-specs)
                       sc (read-scene (:scene opts))]
                   (start-session! (unit-specs sc) defaults sc))

                 (:unit-specs opts)
                 (start-session! (:unit-specs opts) defaults)

                 :else
                 (restore! (rig-file) defaults))]
         (run! println (summary s))
         (force shutdown-hook)
         (let [on-close (fn []
                          ;; Run off the FX thread: closing waits on the GPU executor and session worker.
                          (doto (Thread. (fn [] (stop)) "idn-mock-repl-close")
                            (.setDaemon true)
                            (.start)))
               close-window! (try
                               (show! s on-close {:view (or (:view opts) :3d)})
                               (catch Throwable t
                                 (try (close-session! s) (catch Exception _))
                                 (throw t)))]
           (keep-fx-alive!)
           (reset! *app {:session s :close-window! close-window!})
           (println "Ready.")))))))

(comment
  (start)
  (start {:view :scope})
  (start {:port 7260 :name "Scratch"})
  (session)
  (stop)
  )
