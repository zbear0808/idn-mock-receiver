(ns idn-mock.viewer
  "A window with one square canvas per channel (stream) a unit sees, each
   redrawn on the FX pulse from the unit's :streams atom, never through
   cljfx state: the receiver thread swaps the newest frame in, and a canvas
   draws it when it is a new one (the pattern of laser-show's clock-view).
   The status line updates itself on the pulse the same way. cljfx state
   holds only which channels there are.

   It shows one receiver, or several units (idn-mock.units), each under its
   own status line. A unit's kind (idn-mock.kinds) gives its status line
   and its captions' first line.

   For tests: the status label has the id status, each unit's status line
   (with several) the style class unit-status, and each channel's canvas
   the style class stream with its stream key ([address port channel] for
   IDN) as user data (nil
   for the placeholder shown before any); with several units, [unit-name
   key]."
  (:require [cljfx.api :as fx]
            [clojure.string :as str]
            [idn-mock.buffer :as buffer]
            [idn-mock.idn :as idn]
            [idn-mock.kinds :as kinds]
            [idn-mock.render :as render]
            [idn-mock.units :as units])
  (:import [javafx.animation AnimationTimer]
           [javafx.scene Node]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private ^:const side 420.0)

(def ^:private ^:const caption-width
  "Characters on a caption line before it wraps, for the 420-pixel canvas."
  54)

(defn- wrap-line [^String s]
  (if (<= (count s) caption-width)
    [s]
    (let [cut (let [i (.lastIndexOf s " " (int caption-width))] (if (pos? i) i caption-width))]
      (into [(subs s 0 cut)] (wrap-line (str "  " (str/triml (subs s cut))))))))

(defn caption
  "The lines drawn on stream k's canvas for its state; label gives the
   first line (an IDN channel's by default)."
  ([k s] (caption idn/stream-label k s))
  ([label k {:keys [points fps frames depths closed? fragmented? problems] :as s}]
   (->> (cond-> [(label k s)
                (str (count points) " points  " (format "%.1f fps" (double (or fps 0.0))) "  " (or frames 0) " frames"
                     (when fragmented? "  (fragmented)"))]
         (:buffer s) (into (buffer/lines (:buffer s)))
         depths (conj (str "XY " (:x depths) " bit, RGB " (:r depths) " bit"))
         (= :closed closed?) (conj (str "closed" (when-let [why (:dark-reason s)] (str ": " why))))
         (= :timed-out closed?) (conj (str "timed out: " (or (:dark-reason s) "nothing for 1 s")))
         (seq problems) (conj (str (count problems) (if (= 1 (count problems)) " problem" " problems")
                                   ", last: " (:detail (peek problems)))))
       (mapcat wrap-line)
       vec)))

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

(defn- stream-label
  "Kind's :stream-label, called with its add-on's classloader, or the key."
  [kind]
  (if-let [l (:stream-label kind)]
    (fn [k s] (kinds/call-in kind l k s))
    (fn [k _] (pr-str k))))

(defn- start-canvas! [^Canvas canvas streams k kind]
  (let [last-drawn (volatile! [::never])
        label (stream-label kind)
        waiting (or (:waiting kind) "Waiting for frames")]
    (on-pulse! canvas
               (fn []
                 (let [s (get @streams k)
                       points (buffer/shown s (System/nanoTime))
                       now [s points]]
                   (when-not (and (identical? s (first @last-drawn)) (identical? points (second @last-drawn)))
                     (vreset! last-drawn now)
                     (render/draw-frame canvas points (cond (nil? k) waiting
                                                                 (:closed? s) "Dark"
                                                                 :else "No frame yet"))
                     (when k (render/draw-caption canvas (caption label k s)))))))))

(defn- stream-canvas [streams k unit-name kind]
  {:fx/type fx/ext-on-instance-lifecycle
   :fx/key (or k ::none)
   :on-created #(start-canvas! % streams k kind)
   :on-deleted stop-pulse!
   :desc {:fx/type :canvas :width side :height side
          :style-class ["stream"]
          :user-data (if unit-name [unit-name k] k)}})

(defn units-status
  "The status line over several units: their count and each kind's totals."
  ([rxs] (units-status rxs (group-by kinds/of rxs)))
  ([rxs by-kind]
   (str/join "   " (cons (str (count rxs) " units")
                         (for [[k us] by-kind
                               :when (:totals k)]
                           (kinds/call-in k (:totals k) us))))))

(defn- start-status! [^Label label text-fn]
  (on-pulse! label (fn []
                     (let [text (text-fn)]
                       (when-not (= text (.getText label))
                         (.setText label text))))))

(defn- status-label [id-or-class text-fn]
  {:fx/type fx/ext-on-instance-lifecycle
   :on-created #(start-status! % text-fn)
   :on-deleted stop-pulse!
   :desc (cond-> {:fx/type :label
                  :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 8 6 8;"}
           (= :status id-or-class) (assoc :id "status")
           (= :unit-status id-or-class) (assoc :style-class ["unit-status"]))})

(defn- status-row
  "A status line, and for a unit with a buffer the control that sets
   its size in ms (style class buffer-size; 0 for none)."
  [label buffer-size]
  (if buffer-size
    {:fx/type :h-box
     :alignment :center-left
     :children [label
                {:fx/type :label :text "Buffer (ms, 0 = off)"
                 :style "-fx-text-fill: #aaaaaa; -fx-padding: 6 6 6 12;"
                 :min-width :use-pref-size}
                {:fx/type :spinner
                 :style-class ["spinner" "buffer-size"]
                 :pref-width 80
                 :min-width :use-pref-size
                 :value-factory {:fx/type :integer-spinner-value-factory
                                 :min 0 :max buffer/max-ms :amount-to-step-by 5 :value @buffer-size}
                 :on-value-changed #(reset! buffer-size (long %))}]}
    label))

(defn- canvases
  "The flow of canvases for one receiver's channels. A canvas's user data is
   the stream key, or [unit-name key] when unit-name is given."
  [rx unit-name stream-keys]
  {:fx/type :flow-pane
   :hgap 8 :vgap 8
   :padding 8
   :style "-fx-background-color: #121212;"
   :children (mapv #(stream-canvas (:streams rx) % unit-name (kinds/of rx))
                   (or (seq stream-keys) [nil]))})

(defn- root [{:keys [title rxs stream-keys on-close showing]}]
  (let [several? (< 1 (count rxs))]
    {:fx/type :stage
     :showing showing
     :title title
     :width (+ 40 (* 2 side))
     ;; Two units' rows fit a 1080-pixel screen; more scroll
     :height (+ 40 (* (min 2 (count rxs)) (+ side (if several? 40 0))) (if several? 0 40))
     :on-close-request (fn [_] (on-close))
     :scene {:fx/type :scene
             :fill "#121212"
             :root {:fx/type :border-pane
                    :style "-fx-background-color: #121212;"
                    :top (status-row
                          (status-label :status (if several?
                                                 (let [by-kind (group-by kinds/of rxs)]
                                                   #(units-status rxs by-kind))
                                                 #(units/status (first rxs))))
                          (when-not several? (:buffer-size (first rxs))))
                    :center {:fx/type :scroll-pane
                             :fit-to-width true
                             :style "-fx-background: #121212; -fx-background-color: #121212;"
                             :content (if several?
                                        {:fx/type :v-box
                                         :style "-fx-background-color: #121212;"
                                         :children (vec (mapcat (fn [rx keys]
                                                                  [(status-row (status-label :unit-status #(units/status rx)) (:buffer-size rx))
                                                                   (canvases rx (get-in rx [:unit :name]) keys)])
                                                                rxs stream-keys))}
                                        (canvases (first rxs) nil (first stream-keys)))}}}}))

(defn- stream-keys [streams]
  (vec (sort-by str (keys streams))))

(defn show!
  "Open the viewer on x, a receiver or a units map (idn-mock.units): each
   unit's status line and channels, under one status line for all of them.
   on-close is called when the window is closed. Returns a function that
   closes it."
  [x on-close]
  (let [rxs (units/receivers x)
        *ui (atom {:title (str "IDN Mock Receiver: " (str/join ", " (map #(get-in % [:unit :name]) rxs)))
                   :rxs rxs
                   :showing true
                   :stream-keys (mapv #(stream-keys @(:streams %)) rxs)
                   :on-close on-close})
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    ;; Every frame swaps :streams, but the canvases change only with the
    ;; channels. The watch runs on the unit's receiving thread for every
    ;; frame: it walks the keys, and copies nothing unless they changed
    (doseq [[i rx] (map-indexed vector rxs)]
      (add-watch (:streams rx) ::viewer
                 (fn [_ _ old new]
                   (when-not (and (= (count old) (count new))
                                  (reduce-kv (fn [_ k _] (if (contains? old k) true (reduced false))) true new))
                     (swap! *ui assoc-in [:stream-keys i] (stream-keys new))))))
    (fx/mount-renderer *ui renderer)
    (fn []
      (doseq [rx rxs] (remove-watch (:streams rx) ::viewer))
      (swap! *ui assoc :showing false)
      (fx/unmount-renderer *ui renderer))))
