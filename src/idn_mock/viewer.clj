(ns idn-mock.viewer
  "A window with one square canvas per channel the receiver sees, each
   redrawn on the FX pulse from the receiver's :streams atom, never through
   cljfx state: the receiver thread swaps the newest frame in, and a canvas
   draws it when it is a new one (the pattern of laser-show's clock-view).
   The status line updates itself on the pulse the same way. cljfx state
   holds only which channels there are.

   For tests: the status label has the id status, and each channel's canvas
   the style class stream with its [address port channel] as user data (nil
   for the placeholder shown before any)."
  (:require [cljfx.api :as fx]
            [clojure.string :as str]
            [idn-mock.render :as render])
  (:import [javafx.animation AnimationTimer]
           [javafx.scene Node]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label]))

(def ^:private side 420.0)

(def ^:private caption-width
  "Characters on a caption line before it wraps, for the 420-pixel canvas."
  54)

(defn- wrap-line [^String s]
  (if (<= (count s) caption-width)
    [s]
    (let [cut (let [i (.lastIndexOf s " " (int caption-width))] (if (pos? i) i caption-width))]
      (into [(subs s 0 cut)] (wrap-line (str "  " (str/triml (subs s cut))))))))

(defn caption
  "The lines drawn on channel k's canvas for its state."
  [[address port channel] {:keys [points fps frames service-id depths closed? fragmented? problems]}]
  (->> (cond-> [(str address ":" port "  channel " channel (when service-id (str "  service " service-id)))
                (str (count points) " points  " (format "%.1f fps" (double (or fps 0.0))) "  " (or frames 0) " frames"
                     (when fragmented? "  (fragmented)"))]
         depths (conj (str "XY " (:x depths) " bit, RGB " (:r depths) " bit"))
         (= :closed closed?) (conj "closed")
         (= :timed-out closed?) (conj "timed out: nothing for 1 s")
         (seq problems) (conj (str (count problems) (if (= 1 (count problems)) " problem" " problems")
                                   ", last: " (:detail (peek problems)))))
       (mapcat wrap-line)
       vec))

(defn- on-pulse!
  "Start an AnimationTimer on node that calls (draw!) on each pulse, kept in
   the node's properties so stop-pulse! can stop it."
  [^Node node draw!]
  (let [timer (proxy [AnimationTimer] []
                (handle [_] (draw!)))]
    (.put (.getProperties node) ::timer timer)
    (.start timer)))

(defn- stop-pulse! [^Node node]
  (when-let [^AnimationTimer t (.remove (.getProperties node) ::timer)]
    (.stop t)))

(defn- start-canvas! [^Canvas canvas streams k]
  (let [last-drawn (volatile! ::never)]
    (on-pulse! canvas
               (fn []
                 (let [s (get @streams k)]
                   (when-not (identical? s @last-drawn)
                     (vreset! last-drawn s)
                     (render/draw-frame canvas (:points s) (cond (nil? k) "Waiting for IDN frames"
                                                                 (:closed? s) "Dark"
                                                                 :else "No frame yet"))
                     (when k (render/draw-caption canvas (caption k s)))))))))

(defn- stream-canvas [streams k]
  {:fx/type fx/ext-on-instance-lifecycle
   :fx/key (or k ::none)
   :on-created #(start-canvas! % streams k)
   :on-deleted stop-pulse!
   :desc {:fx/type :canvas :width side :height side
          :style-class ["stream"]
          :user-data k}})

(defn status
  "The status line for receiver rx."
  [rx]
  (let [{:keys [host port unit]} rx]
    (str "Listening on " host ":" port " as \"" (:name unit) "\"   "
         (count @(:hellos rx)) " Hello requests answered   "
         @(:arrived rx) " stream datagrams")))

(defn- start-status! [^Label label rx]
  (on-pulse! label (fn []
                     (let [text (status rx)]
                       (when-not (= text (.getText label))
                         (.setText label text))))))

(defn- root [{:keys [title rx stream-keys on-close showing]}]
  {:fx/type :stage
   :showing showing
   :title title
   :width (+ 40 (* 2 side))
   :height (+ 80 side)
   :on-close-request (fn [_] (on-close))
   :scene {:fx/type :scene
           :fill "#121212"
           :root {:fx/type :border-pane
                  :style "-fx-background-color: #121212;"
                  :top {:fx/type fx/ext-on-instance-lifecycle
                        :on-created #(start-status! % rx)
                        :on-deleted stop-pulse!
                        :desc {:fx/type :label
                               :id "status"
                               :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 8 6 8;"}}
                  :center {:fx/type :scroll-pane
                           :fit-to-width true
                           :style "-fx-background: #121212; -fx-background-color: #121212;"
                           :content {:fx/type :flow-pane
                                     :hgap 8 :vgap 8
                                     :padding 8
                                     :style "-fx-background-color: #121212;"
                                     :children (mapv #(stream-canvas (:streams rx) %)
                                                     (or (seq stream-keys) [nil]))}}}}})

(defn- stream-keys [streams]
  (vec (sort-by str (keys streams))))

(defn show!
  "Open the viewer on receiver rx. on-close is called when the window is
   closed. Returns a function that closes it."
  [rx on-close]
  (let [*ui (atom {:title (str "IDN Mock Receiver: " (get-in rx [:unit :name]))
                   :rx rx
                   :showing true
                   :stream-keys (stream-keys @(:streams rx))
                   :on-close on-close})
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    ;; Every frame swaps :streams, but the canvases change only with the channels
    (add-watch (:streams rx) ::viewer
               (fn [_ _ old new]
                 (when-not (= (count old) (count new) (count (merge old new)))
                   (swap! *ui assoc :stream-keys (stream-keys new)))))
    (fx/mount-renderer *ui renderer)
    (fn []
      (remove-watch (:streams rx) ::viewer)
      (swap! *ui assoc :showing false)
      (fx/unmount-renderer *ui renderer))))
