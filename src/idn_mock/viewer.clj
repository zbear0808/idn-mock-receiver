(ns idn-mock.viewer
  "A window with one square canvas per stream the receiver sees, each
   redrawn on the FX pulse from the receiver's :streams atom, never through
   cljfx state: the receiver thread swaps the newest frame in, and a canvas
   draws it when it is a new one (the pattern of laser-show's clock-view).
   cljfx state holds only which streams there are."
  (:require [cljfx.api :as fx]
            [idn-mock.render :as render])
  (:import [javafx.animation AnimationTimer]
           [javafx.scene.canvas Canvas]))

(def ^:private side 420.0)

(defn- caption [[address port channel] {:keys [points fps frames service-id depths closed? fragmented? problems]}]
  (cond-> [(str address ":" port "  channel " channel (when service-id (str "  service " service-id)))
           (str (count points) " points  " (format "%.1f fps" (double (or fps 0.0))) "  " frames " frames"
                (when fragmented? "  (fragmented)"))]
    depths (conj (str "XY " (:x depths) " bit, RGB " (:r depths) " bit"))
    (= :closed closed?) (conj "closed")
    (= :timed-out closed?) (conj "timed out: nothing for 1 s")
    (seq problems) (conj (str (count problems) " problems, last: " (:detail (peek problems))))))

(defn- start-timer! [^Canvas canvas streams k]
  (let [last-drawn (volatile! ::never)
        timer (proxy [AnimationTimer] []
                (handle [_]
                  (let [s (get @streams k)]
                    (when-not (identical? s @last-drawn)
                      (vreset! last-drawn s)
                      (render/draw-frame canvas (:points s) (cond (nil? k) "Waiting for IDN frames" (:closed? s) "Dark" :else "No frame yet"))
                      (when k (render/draw-caption canvas (caption k s)))))))]
    (.put (.getProperties canvas) ::timer timer)
    (.start timer)))

(defn- stop-timer! [^Canvas canvas]
  (when-let [^AnimationTimer t (.remove (.getProperties canvas) ::timer)]
    (.stop t)))

(defn- stream-canvas [streams k]
  {:fx/type fx/ext-on-instance-lifecycle
   :fx/key (or k ::none)
   :on-created #(start-timer! % streams k)
   :on-deleted stop-timer!
   :desc {:fx/type :canvas :width side :height side}})

(defn- root [{:keys [title status stream-keys streams on-close]}]
  {:fx/type :stage
   :showing true
   :title title
   :width (+ 40 (* 2 side))
   :height (+ 80 side)
   :on-close-request (fn [_] (on-close))
   :scene {:fx/type :scene
           :fill "#121212"
           :root {:fx/type :border-pane
                  :style "-fx-background-color: #121212;"
                  :top {:fx/type :label
                        :text status
                        :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 8 6 8;"}
                  :center {:fx/type :scroll-pane
                           :fit-to-width true
                           :style "-fx-background: #121212; -fx-background-color: #121212;"
                           :content {:fx/type :flow-pane
                                     :hgap 8 :vgap 8
                                     :padding 8
                                     :style "-fx-background-color: #121212;"
                                     :children (mapv #(stream-canvas streams %)
                                                     (or (seq stream-keys) [nil]))}}}}})

(defn- status [rx]
  (let [{:keys [host port unit]} rx]
    (str "Listening on " host ":" port " as \"" (:name unit) "\"   "
         (count @(:hellos rx)) " Hello requests answered   "
         @(:arrived rx) " stream datagrams")))

(defn show!
  "Open the viewer on receiver rx. on-close is called when the window is
   closed. Returns a function that closes it."
  [rx on-close]
  (let [*ui (atom {:title (str "IDN Mock Receiver: " (get-in rx [:unit :name]))
                   :status (status rx)
                   :stream-keys []
                   :streams (:streams rx)
                   :on-close on-close})
        refresh! (fn [_ _ _ _]
                   (let [ks (vec (sort-by str (keys @(:streams rx))))
                         st (status rx)]
                     (when (or (not= ks (:stream-keys @*ui)) (not= st (:status @*ui)))
                       (swap! *ui assoc :stream-keys ks :status st))))
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    ;; The status line counts datagrams, so it is refreshed at most every 250 ms
    (add-watch (:streams rx) ::viewer (let [last-at (volatile! 0)]
                                        (fn [& args]
                                          (let [now (System/currentTimeMillis)]
                                            (when (> (- now (long @last-at)) 250)
                                              (vreset! last-at now)
                                              (apply refresh! args))))))
    (add-watch (:hellos rx) ::viewer refresh!)
    (fx/mount-renderer *ui renderer)
    (fn []
      (remove-watch (:streams rx) ::viewer)
      (remove-watch (:hellos rx) ::viewer)
      (fx/unmount-renderer *ui renderer))))
