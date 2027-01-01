(ns idn-mock.viewer
  "The window: the DACs on the left, what they draw in the middle (3D or
   Scope), the selected one's settings on the right.

   It shows a session (idn-mock.session). cljfx state holds what changes
   when someone does something: the units, the selection, the scene. What
   changes with every frame (canvases, rates, captions) reads the units'
   :streams on the FX pulse and never goes through it.

   The 3D view is idn-mock.sim.preview, found when it's first shown: src/
   doesn't need the GPU binding, and without it, or without a GPU, the window
   shows Scope and says why.

   For tests: the list's buttons have the style class row and their unit's
   name as user data, the settings' controls the option's key as their ID;
   each stream's canvas has the style class stream and its stream key as
   user data (nil before there's any), with several units [unit-name key]."
  (:require [cljfx.api :as fx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [idn-mock.buffer :as buffer]
            [idn-mock.idn :as idn]
            [idn-mock.kinds :as kinds]
            [idn-mock.render :as render]
            [idn-mock.rig :as rig]
            [idn-mock.session :as session]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.util.concurrent Executors ExecutorService ThreadFactory TimeUnit]
           [javafx.animation AnimationTimer]
           [javafx.application Platform]
           [javafx.beans.value ChangeListener]
           [javafx.event ActionEvent]
           [javafx.scene Node]
           [javafx.scene.canvas Canvas]
           [javafx.scene.control Label TextField TextInputControl]
           [javafx.scene.input KeyCode KeyCodeCombination KeyCombination KeyCombination$Modifier KeyEvent MouseEvent]
           [javafx.scene.layout Region]
           [javafx.stage FileChooser FileChooser$ExtensionFilter Window WindowEvent]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; Captions

(def ^:private ^:const caption-width
  "Characters on a caption line before it wraps; Details wraps it again to
   its own width."
  54)

(defn- wrap-line [^String s]
  (if (<= (count s) caption-width)
    [s]
    (let [cut (let [i (.lastIndexOf s " " (int caption-width))] (if (pos? i) i caption-width))]
      (into [(subs s 0 cut)] (wrap-line (str "  " (str/triml (subs s cut))))))))

(defn- problem-count [n]
  (str n (if (= 1 n) " problem" " problems")))

(defn caption
  "The lines that tell all about stream k from its state; label gives the
   first (an IDN channel's by default)."
  ([k s] (caption idn/stream-label k s))
  ([label k {:keys [points frames depths closed? fragmented? problems] :as s}]
   (->> (cond-> [(label k s)
                 (str (count points) " points  " (format "%.1f fps" (session/fps s)) "  " (or frames 0) " frames"
                      (when fragmented? "  (fragmented)"))]
          (:buffer s) (into (buffer/lines (:buffer s)))
          depths (conj (str "XY " (:x depths) " bit, RGB " (:r depths) " bit"))
          (= :closed closed?) (conj (str "closed" (when-let [why (:dark-reason s)] (str ": " why))))
          (= :timed-out closed?) (conj (str "timed out: " (or (:dark-reason s) "nothing for 1 s")))
          (seq problems) (conj (str (problem-count (count problems)) ", last: " (:detail (peek problems)))))
        (mapcat wrap-line)
        vec)))

(defn- stream-label
  "Kind's :stream-label, called with its add-on's classloader, or the key."
  [kind]
  (if-let [l (:stream-label kind)]
    (fn [k s] (kinds/call-in kind l k s))
    (fn [k _] (pr-str k))))

(defn details
  "All there is to say about started unit u and its streams."
  [u]
  (let [label (stream-label (kinds/of u))]
    (str/join "\n" (concat (wrap-line (units/status u))
                           (mapcat (fn [[k s]] (cons "" (caption label k s)))
                                   (sort-by (comp str key) @(:streams u)))))))

;; What follows the pulse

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

(defn- pulsing [desc start!]
  {:fx/type fx/ext-on-instance-lifecycle
   :on-created start!
   :on-deleted stop-pulse!
   :desc desc})

(defn- live-label
  "A label whose text is (text-fn), looked at on every pulse. It's the
   text-fn of when the label was made: what changes, it looks up itself."
  [desc text-fn]
  (pulsing (assoc desc :fx/type :label)
           (fn [^Label label]
             (on-pulse! label (fn []
                                (let [text (str (text-fn))]
                                  (when-not (= text (.getText label))
                                    (.setText label text))))))))

(defn- state-dot
  "A dot of the colour of unit id's state."
  [session id]
  (pulsing {:fx/type :region :style-class ["dot"]}
           (fn [^Region dot]
             (on-pulse! dot (fn []
                              (let [state (name (:state (session/status (session/entry session id))))
                                    classes (.getStyleClass dot)]
                                (when-not (.contains classes state)
                                  (.setAll classes ^"[Ljava.lang.Object;" (into-array String ["dot" state])))))))))

;; The scope

(def ^:private ^:const gap 10)
(def ^:private ^:const tile-head 26)
(def ^:private ^:const smallest 200)

(defn tile-side
  "The side of n square tiles, each with its heading, that fill w x h best;
   no smaller than can be seen (then they scroll)."
  ^long [w h n]
  (let [w (double w) h (double h) n (max 1 (long n))]
    (max (long smallest)
         (long (reduce (fn [best cols]
                         (let [cols (long cols)
                               rows (quot (+ n cols -1) cols)]
                           (max (double best)
                                (min (/ (- w (* gap (+ 1.0 cols))) cols)
                                     (- (/ (- h (* gap (+ 1.0 rows))) rows) tile-head)))))
                       0.0 (range 1 (inc n)))))))

(defn- stream-of [session id k]
  (some-> (session/entry session id) :unit :streams deref (get k)))

(defn- start-canvas! [^Canvas canvas session id k]
  (let [last-drawn (volatile! nil)]
    (on-pulse! canvas
               (fn []
                 (let [{:keys [unit opts error]} (session/entry session id)
                       s (when unit (get @(:streams unit) k))
                       points (buffer/shown s (System/nanoTime))
                       message (cond error "Not running"
                                     (nil? k) (or (:waiting (rig/kind-of opts)) "Waiting for frames")
                                     (:closed? s) "Dark"
                                     (:queued s) "Filling the buffer"
                                     :else "No frame yet")
                       drawn [points message (.getWidth canvas)]
                       was @last-drawn]
                   (when-not (and was (identical? points (nth was 0)) (= message (nth was 1)) (= (nth drawn 2) (nth was 2)))
                     (vreset! last-drawn drawn)
                     (render/draw-frame canvas points message)))))))

(defn- tile-name
  "What a tile is called: its unit, and its output or place when the unit
   has several."
  [{:keys [opts]} ks k s]
  (str (:name opts)
       (when (and k (next (session/outputs opts)))
         (when-let [o (some #(when (= (:service-id s) (:id %)) %) (session/outputs opts))]
           (str " · " (:name o))))
       (when (and k (next ks)) (str " #" (inc (.indexOf ^java.util.List ks k))))))

(defn- tile-heading [{:keys [session *ui]} id k side]
  (let [stream #(stream-of session id k)]
    {:fx/type :h-box
     :alignment :center-left :spacing 8 :pref-height tile-head :max-width side
     :children [(live-label {:style-class ["label"] :min-width 0}
                            #(tile-name (session/entry session id) (get-in @*ui [:stream-keys id]) k (stream)))
                {:fx/type :region :h-box/hgrow :always}
                (live-label {:style-class ["label" "problem-count"] :min-width :use-pref-size}
                            #(let [n (count (:problems (stream)))]
                               (if (zero? n) "" (problem-count n))))
                (live-label {:style-class ["label" "quiet"] :min-width :use-pref-size}
                            #(let [s (stream)]
                               (if (and s (not (:closed? s))) (format "%.0f fps" (session/fps s)) "")))]}))

(defn- tile [{:keys [session *ui entries] :as app} {:keys [id opts]} k side solo?]
  {:fx/type :v-box
   :fx/key [id k]
   :on-mouse-clicked (fn [^MouseEvent ev]
                       (if (= 2 (.getClickCount ev))
                         (swap! *ui assoc :solo (when-not solo? [id k]))
                         (swap! *ui assoc :selected id)))
   :children [(tile-heading app id k side)
              (pulsing {:fx/type :canvas :width side :height side
                        :style-class ["stream"]
                        :user-data (if (next entries) [(:name opts) k] k)}
                       #(start-canvas! % session id k))]})

(defn- watch-size! [^Region node on-size]
  (let [tell (fn [] (on-size [(.getWidth node) (.getHeight node)]))
        l (reify ChangeListener (changed [_ _ _ _] (tell)))]
    (.addListener (.widthProperty node) l)
    (.addListener (.heightProperty node) l)
    (tell)))

(defn- scope [{:keys [*ui entries stream-keys solo size] :as app}]
  (let [tiles (for [{:keys [id] :as e} entries
                    k (or (seq (get stream-keys id)) [nil])]
                [e k])
        alone (when solo (seq (filter (fn [[e k]] (= solo [(:id e) k])) tiles)))
        shown (or alone tiles)
        [w h] size
        side (tile-side w h (count shown))]
    {:fx/type fx/ext-on-instance-lifecycle
     :on-created (fn [node] (watch-size! node #(swap! *ui assoc :size %)))
     :desc {:fx/type :scroll-pane
            :style-class ["scroll-pane" "scope"]
            :fit-to-width true :fit-to-height true
            :hbar-policy :never
            :content (if (seq shown)
                       {:fx/type :flow-pane
                        :style-class ["scope-tiles"]
                        :alignment :center
                        :hgap gap :vgap gap :padding gap
                        :children (vec (for [[e k] shown] (tile app e k side (some? alone))))}
                       {:fx/type :v-box :alignment :center :spacing 10 :style-class ["scope-tiles"]
                        :children [{:fx/type :label :style-class ["label" "quiet"]
                                    :text "No DACs. Add one with + on the left."}]})}}))

;; What the controls do

(defn- fail! [{:keys [session]} text]
  (reset! (:*notice session) {:error? true :text text}))

(defn- set-live! [{:keys [session] :as app} id key value]
  (try (rig/set-live! (:rig session) id key value)
       (catch Exception e (fail! app (.getMessage e)))))

(defn- add! [{:keys [session *ui]} spec]
  (session/do! session #(let [e (session/add! session spec)] (swap! *ui assoc :selected (:id e)))))

(defn- duplicate! [{:keys [session *ui selected]}]
  (when selected
    (session/do! session #(let [e (session/duplicate! session selected)] (swap! *ui assoc :selected (:id e))))))

(defn- remove! [{:keys [session selected]}]
  (when selected
    (session/do! session #(session/remove! session selected))))

(defn- change! [{:keys [session]} id changes]
  (session/do! session #(session/change! session id changes)))

(defn- clock [^long seconds]
  (format "%d:%02d" (quot seconds 60) (rem seconds 60)))

(defn- reveal!
  "Show file in the system's file manager."
  [path]
  (let [os (str/lower-case (System/getProperty "os.name"))
        ^File file (.getAbsoluteFile (io/file path))
        cmd (cond (str/includes? os "mac") ["open" "-R" (str file)]
                  (str/includes? os "win") ["explorer" (str "/select," file)]
                  :else ["xdg-open" (str (.getParentFile file))])]
    (try (.start (ProcessBuilder. ^java.util.List cmd))
         (catch java.io.IOException _ nil))))

(defn- choose-file
  "Ask for a file: mode :open or :save. nil when it was cancelled."
  ^File [^Window window mode title [what ext] ^File initial]
  (let [c (FileChooser.)]
    (.setTitle c title)
    (.add (.getExtensionFilters c) (FileChooser$ExtensionFilter. ^String what ^"[Ljava.lang.String;" (into-array String [(str "*" ext)])))
    (when initial
      (when (some-> (.getParentFile initial) .isDirectory) (.setInitialDirectory c (.getParentFile initial)))
      (.setInitialFileName c (.getName initial)))
    (if (= :save mode) (.showSaveDialog c window) (.showOpenDialog c window))))

(declare sync-3d!)

(def ^:private ffmpegs
  ;; An app opened from the Finder doesn't have the shell's PATH
  ["ffmpeg" "/opt/homebrew/bin/ffmpeg" "/usr/local/bin/ffmpeg"])

(defn- render-on-gpu!
  "render-video!'s work, on the GPU's thread. look is laid over the scene's
   camera; cancel is an atom, true to stop."
  [{:keys [session *ui] :as app} render! {:keys [path out ffmpeg look cancel]}]
  (try
    (let [scene (update (session/scene-for session path) :camera merge look)
          n (render! (merge {:scene scene
                             :recording (str path) :out (str out) :ffmpeg ffmpeg
                             :on-frame (fn [done total]
                                         (swap! *ui update :rendering #(when % (assoc % :done done :total total)))
                                         (not @cancel))}
                            (scene/render-opts scene)))]
      (reset! (:*notice session)
              (if @cancel
                {:text "Rendering cancelled"}
                {:text (str "Rendered " n " frames to " out) :reveal (str out)})))
    (catch Throwable t (fail! app (str "Rendering failed: " (.getMessage t))))
    (finally (swap! *ui dissoc :rendering)
             (sync-3d! app))))

(defn- render-video!
  "Render the recording at path to out, from where the 3D view looks. The
   GPU is one renderer's at a time, so the 3D view closes meanwhile."
  [{:keys [*ui ^ExecutorService gpu] :as app} path out]
  (if-let [render! (try (requiring-resolve 'idn-mock.sim.main/render-video!) (catch java.io.FileNotFoundException _ nil))]
    (let [available? (requiring-resolve 'idn-mock.sim.video/ffmpeg-available?)
          cancel (atom false)
          ffmpeg (or (some #(when (available? %) %) ffmpegs) "ffmpeg")
          {:keys [camera-of ctx]} (:view-3d @*ui)
          look (when ctx (camera-of ctx))]
      (swap! *ui assoc :rendering {:out (str out) :done 0 :total 1 :cancel cancel})
      (sync-3d! app)
      (.execute gpu #(render-on-gpu! app render! {:path path :out out :ffmpeg ffmpeg :look look :cancel cancel})))
    (fail! app "This build can't render: it has no GPU code")))

(defn- ask-render! [app window path]
  (when-let [out (choose-file window :save "Render to" ["Video" ".mp4"]
                              (session/file-beside path ".mp4"))]
    (render-video! app path out)))

(defn- toggle-recording! [{:keys [session recording]}]
  (session/do! session
               (if recording
                 #(when-let [{:keys [path seconds records]} (session/stop-recording! session)]
                    (reset! (:*notice session)
                            {:text (str "Recorded " (clock (long (double seconds))) (when (zero? (long records)) ", but nothing came") " to " path)
                             :reveal path :render (when (pos? (long records)) path)}))
                 #(do (reset! (:*notice session) nil)
                      (session/record! session (session/new-recording-file))))))

;; The list

(defn- list-row [{:keys [session *ui selected]} {:keys [id opts]}]
  {:fx/type :button
   :fx/key id
   :style-class (cond-> ["button" "row"] (= id selected) (conj "selected"))
   :max-width Double/MAX_VALUE
   :user-data (:name opts)
   :on-action (fn [_] (swap! *ui update :selected #(when-not (= id %) id)))
   :graphic {:fx/type :h-box
             :alignment :center-left :spacing 9
             :children [(state-dot session id)
                        {:fx/type :label :text (str (:name opts)) :min-width 0 :h-box/hgrow :always :max-width Double/MAX_VALUE}
                        (live-label {:style-class ["label" "quiet"] :min-width :use-pref-size}
                                    #(:text (session/status (session/entry session id))))]}})

(defn- dac-list [{:keys [entries recording] :as app}]
  {:fx/type :v-box
   :style-class ["side"]
   :pref-width 210 :min-width 210
   :children [{:fx/type :h-box
               :style-class ["bar"]
               :children [{:fx/type :label :text "DACs" :style-class ["label" "heading"] :max-width Double/MAX_VALUE :h-box/hgrow :always}
                          {:fx/type :menu-button
                           :id "add" :text "+"
                           :disable (some? recording)
                           :tooltip {:fx/type :tooltip :text "Add a DAC"}
                           :items (vec (for [{:keys [id] kind-name :name} (kinds/all)]
                                         {:fx/type :menu-item :text kind-name
                                          :on-action (fn [_] (add! app (if (= :idn id) {} {:kind id})))}))}]}
              {:fx/type :scroll-pane
               :v-box/vgrow :always :fit-to-width true :hbar-policy :never
               :content {:fx/type :v-box :children (mapv #(list-row app %) entries)}}]})

;; The settings

(def ^:private restarts
  "The hint of a setting that isn't :live?."
  "Enter applies it, and restarts this DAC.")

(defn- text-of ^String [^ActionEvent e]
  (str/trim (.getText ^TextField (.getSource e))))

(defn- field-label [text]
  {:fx/type :label :text text :style-class ["label" "quiet"] :min-width 74 :pref-width 74})

(defn- field [label control hint]
  (let [tip (when hint {:fx/type :tooltip :text hint :wrap-text true :max-width 320})]
    {:fx/type :h-box
     :alignment :center-left :spacing 8
     :children [(cond-> (field-label label)
                  tip (assoc :tooltip tip))
                (assoc control :h-box/hgrow :always)]}))

(defn- text-field [id value prompt commit!]
  {:fx/type :text-field
   :id id :text (str value) :prompt-text (str prompt)
   :max-width Double/MAX_VALUE
   :on-action (fn [e] (commit! (text-of e)))})

(defn- option-field
  "The field of a kind's own option (idn-mock.unit.api, :options)."
  [app {:keys [id opts]} {:keys [key label type choices default hint unit live?] lo :min hi :max}]
  (let [value (get opts key default)
        set-it! (fn [v] (if live? (set-live! app id key v) (change! app id {key v})))]
    (field (if unit (str label " (" unit ")") label)
           (case type
             :bool {:fx/type :check-box :id (name key) :selected (boolean value) :on-selected-changed set-it!}
             :choice {:fx/type :combo-box :id (name key) :items (vec choices) :value value :max-width Double/MAX_VALUE
                      :on-value-changed (fn [v] (when (and (some? v) (not= v value)) (set-it! v)))}
             :int (if (and live? lo hi)
                    {:fx/type :spinner
                     :id (name key) :editable true :max-width Double/MAX_VALUE
                     :value-factory {:fx/type :integer-spinner-value-factory
                                     :min lo :max hi :amount-to-step-by 5 :value (or value lo)}
                     :on-value-changed (fn [v] (when v (set-it! (long v))))}
                    (text-field (name key) value ""
                                (fn [t] (if-let [n (parse-long t)] (set-it! n) (fail! app (str label " is a whole number, not \"" t "\""))))))
             (text-field (name key) value (when (= :file type) "a file")
                         (fn [t] (set-it! (when (seq t) t)))))
           (if live? hint (str (when hint (str hint " ")) restarts)))))

(defn- number-field
  "The field of the number at path in projector p, lo to hi; tip names it."
  [{:keys [session] :as app} p [path tip lo hi]]
  {:fx/type :text-field
   :h-box/hgrow :always
   :min-width 0 :pref-width 50
   :id (str/join "-" (map #(if (keyword? %) (name %) %) path))
   :text (str/replace (format "%.2f" (double (get-in p path))) #"\.?0+$" "")
   :tooltip {:fx/type :tooltip :text tip}
   :on-action (fn [e]
                (let [n (parse-double (text-of e))]
                  (if (and n (<= (double lo) (double n)) (<= (double n) (double hi)))
                    (do (session/mark! session)
                        (session/place! session (session/fixture p) #(assoc-in % path n)))
                    (fail! app (str tip " is a number from " lo " to " hi)))))})

(defn- numbers-field
  "A row of number-fields of projector p, one for each of parts."
  [app p label parts]
  {:fx/type :h-box
   :alignment :center-left :spacing 5
   :children (into [(field-label label)] (map #(number-field app p %)) parts)})

(defn- disclosure [{:keys [*ui open]} k title]
  {:fx/type :button
   :id (str (name k) "-toggle")
   :style-class ["button" "flat"]
   :text (str (if (open k) "▾  " "▸  ") title)
   :max-width Double/MAX_VALUE :alignment :center-left
   :style "-fx-padding: 5 0 5 0;"
   :on-action (fn [_] (swap! *ui update :open #((if (% k) disj conj) % k)))})

(defn- projectors-of [projectors id]
  (filterv #(= id (first (session/fixture %))) projectors))

(defn- shown-projector
  "Which of mine, a unit's projectors, the settings are of: service's, or
   the first."
  [mine service]
  (or (some #(when (= service (second (session/fixture %))) %) mine) (first mine)))

(defn- projector-fields [{:keys [*ui service projectors open] :as app} id]
  (let [mine (projectors-of projectors id)
        p (shown-projector mine service)]
    (cond-> [(disclosure app :projector "Projector")]
      (and p (open :projector))
      (into (cond->> [(numbers-field app p "Position m" [[[:position 0] "Right" -1000 1000] [[:position 1] "Up" -1000 1000] [[:position 2] "Towards the audience" -1000 1000]])
                      (numbers-field app p "Aim °" [[[:rotation :pan] "Pan" -360 360] [[:rotation :tilt] "Tilt" -360 360] [[:rotation :roll] "Roll" -360 360]])
                      (numbers-field app p "Scan °" [[[:scan-deg 0] "Scan width" 1 120] [[:scan-deg 1] "Scan height" 1 120]])
                      (numbers-field app p "Power W" [[[:power-w :r] "Red" 0 1000] [[:power-w :g] "Green" 0 1000] [[:power-w :b] "Blue" 0 1000]])]
              (next mine) (cons (field "Output"
                                       {:fx/type :combo-box :id "output" :max-width Double/MAX_VALUE
                                        :items (mapv :name mine) :value (:name p)
                                        :on-value-changed (fn [n]
                                                            (when-let [q (some #(when (= n (:name %)) %) mine)]
                                                              (swap! *ui assoc :service (second (session/fixture q)))))}
                                       nil)))))))

(defn- unit-fields
  "The fields of unit e's options: those every unit has, then its kind's.
   Those that change while it runs have :live? in their metadata."
  [{:keys [session] :as app} {:keys [id opts] :as e}]
  (let [kind (rig/kind-of opts)]
    (concat
     [(field "Type" {:fx/type :label :text (if kind (:name kind) (str (:kind opts)))} nil)
      (field "Name" (text-field "name" (:name opts) "" #(if (seq %) (change! app id {:name %}) (fail! app "A DAC has a name"))) restarts)
      (field "Port" (text-field "port" (:port opts) ""
                                (fn [t]
                                  (let [n (parse-long t)]
                                    (if (and n (<= 0 (long n)) (<= (long n) 65535))
                                      (change! app id {:port n})
                                      (fail! app (str "A port is 0 to 65535, not \"" t "\""))))))
             restarts)
      (field "Outputs" (text-field "outputs" (str/join ", " (map :name (session/outputs opts))) ""
                                   (fn [t] (session/do! session #(session/change! session id {:services (session/output-names opts t)}))))
             (str "A name for each laser it drives, with commas between. " restarts))]
     (for [o (:options kind)] (with-meta (option-field app e o) {:live? (:live? o)})))))

(defn- settings [{:keys [session *ui recording open] :as app} {:keys [id opts error] :as e}]
  (let [fixed? (some? recording)]
    {:fx/type :v-box
     ;; A unit's fields are its own: another's don't keep what was typed
     :fx/key id
     :v-box/vgrow :always
     :id "settings"
     :style-class ["side"]
     :pref-width 290 :min-width 290
     :children
     [{:fx/type :h-box
       :style-class ["bar"]
       :children [{:fx/type :label :text (str (:name opts)) :style-class ["label" "heading"] :min-width 0 :max-width Double/MAX_VALUE :h-box/hgrow :always}
                  {:fx/type :button :text "✕" :style-class ["button" "flat"] :on-action (fn [_] (swap! *ui assoc :selected nil))}]}
      {:fx/type :scroll-pane
       :v-box/vgrow :always :fit-to-width true :hbar-policy :never
       :content
       {:fx/type :v-box
        :spacing 8 :padding {:left 10 :right 10 :top 2 :bottom 10}
        :children
        (-> (if error
              [{:fx/type :label :id "error" :text (str error) :wrap-text true :style-class ["label" "error-text"]}
               {:fx/type :button :id "retry" :text "Try again" :disable fixed? :on-action (fn [_] (change! app id {}))}]
              [])
            (into (map #(cond-> % (and fixed? (not (:live? (meta %)))) (assoc :disable true)))
                  (unit-fields app e))
            (into (projector-fields app id))
            (conj (disclosure app :details "Details"))
            (cond-> (open :details)
              (conj (live-label {:id "details" :style-class ["label" "details"] :wrap-text true}
                                #(when-let [u (:unit (session/entry session id))] (details u)))))
            (conj {:fx/type :h-box
                   :spacing 8 :padding {:top 8}
                   :children [{:fx/type :button :id "duplicate" :text "Duplicate" :disable fixed? :on-action (fn [_] (duplicate! app))}
                              {:fx/type :button :id "remove" :text "Remove" :disable fixed? :on-action (fn [_] (remove! app))}]}))}}]}))

;; The top bar, the 3D view's controls, notices

(defn- window-of ^Window [*ui] (some-> ^Node (:anchor @*ui) .getScene .getWindow))

(defn- show-view! [{:keys [*ui] :as app} view]
  (swap! *ui assoc :view view)
  (sync-3d! app))

(def ^:private settings-shortcut
  (KeyCodeCombination. KeyCode/COMMA
                       (into-array KeyCombination$Modifier [KeyCombination/SHORTCUT_DOWN])))

(defn- scene-menu-items [{:keys [session *ui no-3d recording rendering] :as app}]
  [{:fx/type :menu-item :text "Render a recording…" :disable (or (some? rendering) (some? no-3d))
    :on-action (fn [_]
                 (let [w (window-of *ui)]
                   (when-let [f (choose-file w :open "Render a recording" ["Recording" ".idnrec"] (session/new-recording-file))]
                     (ask-render! app w f))))}
   {:fx/type :separator-menu-item}
   {:fx/type :menu-item :text "Open a setup or scene…" :disable (some? recording)
    :on-action (fn [_]
                 (when-let [f (choose-file (window-of *ui) :open "Open a setup or scene" ["Scene" ".edn"] nil)]
                   (swap! *ui assoc :selected nil)
                   (session/do! session #(session/open! session f))))}
   {:fx/type :menu-item :text "Save the setup as…"
    :on-action (fn [_]
                 (when-let [f (choose-file (window-of *ui) :save "Save the setup" ["Scene" ".edn"] (io/file "setup.edn"))]
                   (session/do! session #(session/save-as! session f))))}])

(defn- menu-bar [{:keys [*ui] :as app}]
  {:fx/type :menu-bar
   :id "menu-bar"
   :menus [{:fx/type :menu
            :id "menu-file"
            :text "File"
            :items (into [{:fx/type :menu-item :id "open-settings" :text "Settings…"
                           :accelerator settings-shortcut
                           :on-action (fn [_] (swap! *ui assoc :settings-open? true))}
                          {:fx/type :separator-menu-item}]
                         (scene-menu-items app))}]})

(defn- more-menu [app]
  {:fx/type :menu-button
   :id "more" :text "⋯"
   :items (scene-menu-items app)})

(def ^:private render-setting-items
  [{:key :lowres-sweeps?
    :id "setting-lowres-sweeps"
    :label "Half-resolution wide sweeps"
    :detail "Faster for large rigs and wide beams. May soften edges or distort sweeps passing very close to the camera."}
   {:key :strips?
    :id "setting-strips"
    :label "Sweep strips"
    :detail "Draws continuous sweeps together without overlap margins. Faster for large rigs; may slightly approximate edge-on sheets."}
   {:key :coarse-steps?
    :id "setting-coarse-steps"
    :label "Coarse beam steps (1.5 px)"
    :detail "Uses fewer steps along each beam segment instead of 0.75 px. Faster, but fast moves near the camera can show separate rays."}])

(defn- settings-checkbox [session render {:keys [key id label detail]}]
  {:fx/type :v-box
   :spacing 2
   :children [{:fx/type :check-box
               :id id
               :text label
               :selected (boolean (get render key true))
               :on-selected-changed (fn [v]
                                      (swap! (:*scene session) assoc-in [:render key] (boolean v)))}
              {:fx/type :label
               :text detail
               :wrap-text true
               :style-class ["label" "quiet" "setting-detail"]}]})

(def ^:private max-fps-presets [30 60 120 144 240])

(defn- max-fps-control [session render]
  (let [current (long (or (:max-fps render) 60))
        items (vec (sort (distinct (conj max-fps-presets current))))]
    {:fx/type :v-box
     :spacing 2
     :children [{:fx/type :h-box
                 :alignment :center-left
                 :spacing 8
                 :children [{:fx/type :label :text "Frame rate limit (fps)" :max-width Double/MAX_VALUE :h-box/hgrow :always}
                            {:fx/type :combo-box
                             :id "setting-max-fps"
                             :items items
                             :value current
                             :pref-width 96
                             :on-value-changed (fn [v]
                                                 (when (and v (not= (long v) current))
                                                   (swap! (:*scene session) assoc-in [:render :max-fps] (long v))))}]}
                {:fx/type :label
                 :text "Caps the 3D view's frame rate. Defaults to 60 fps; raise it for high-refresh displays."
                 :wrap-text true
                 :style-class ["label" "quiet"]
                 :style "-fx-font-size: 12px;"}]}))

(defn- gpu-control [session render gpu-adapters gpu-info]
  (let [options (into [{:choice :auto :label "Automatic"}] gpu-adapters)
        label->choice (into {} (map (juxt :label :choice)) options)
        current (get render :gpu :auto)
        current-label (or (some #(when (= current (:choice %)) (:label %)) options) "Automatic")
        active (when gpu-info
                 (let [dev (first (remove str/blank? [(:device gpu-info) (:description gpu-info) (:vendor gpu-info)]))
                       back (:backend gpu-info)]
                   (cond (and dev (not (str/blank? back))) (str dev " (" back ")")
                         dev dev
                         :else back)))
        detail (str (when active (str "Active: " active ". "))
                    "Choose which GPU renders the 3D view and video exports.")]
    {:fx/type :v-box
     :spacing 2
     :children [{:fx/type :h-box
                 :alignment :center-left
                 :spacing 8
                 :children [{:fx/type :label :text "GPU" :max-width Double/MAX_VALUE :h-box/hgrow :always}
                            {:fx/type :combo-box
                             :id "setting-gpu"
                             :items (mapv :label options)
                             :value current-label
                             :pref-width 240
                             :on-value-changed (fn [label]
                                                 (when (and label (not= label current-label))
                                                   (when-let [choice (get label->choice label)]
                                                     (swap! (:*scene session) assoc-in [:render :gpu] choice))))}]}
                {:fx/type :label
                 :text detail
                 :wrap-text true
                 :style-class ["label" "quiet"]
                 :style "-fx-font-size: 12px;"}]}))

(defn- settings-dialog [{:keys [session *ui css render no-3d gpu-adapters gpu-info]}]
  (let [close! (fn [_] (swap! *ui assoc :settings-open? false))
        multi-gpu? (and (nil? no-3d) (> (count gpu-adapters) 1))]
    {:fx/type :stage
     :showing true
     :title "Settings"
     :resizable false
     :on-close-request (fn [^WindowEvent e] (.consume e) (close! nil))
     :scene {:fx/type :scene
             :fill "#161618"
             :stylesheets [css]
             :on-key-pressed (fn [^KeyEvent e]
                               (when (= KeyCode/ESCAPE (.getCode e))
                                 (close! nil)))
             :root {:fx/type :v-box
                    :id "settings-dialog"
                    :style-class ["settings-dialog"]
                    :spacing 14
                    :pref-width 420
                    :children (-> [{:fx/type :label :text "3D Rendering" :style-class ["label" "heading"]}
                                   {:fx/type :label
                                    :text "These optimizations speed up rendering at some cost to visual accuracy, especially close to the camera. Applies to the 3D view and video exports."
                                    :wrap-text true
                                    :style-class ["label" "quiet"]}]
                                  (into (map #(settings-checkbox session render %) render-setting-items))
                                  (conj {:fx/type :separator}
                                        (max-fps-control session render))
                                  (cond-> multi-gpu?
                                    (conj (gpu-control session render gpu-adapters gpu-info)))
                                  (conj {:fx/type :h-box
                                         :alignment :center-right
                                         :padding {:top 6}
                                         :children [{:fx/type :button :id "settings-close" :text "Close" :on-action close!}]}))}}}))

(defn- top-bar [{:keys [session *ui view no-3d recording rendering] :as app}]
  (let [segment (fn [id text place no]
                  {:fx/type :button :id (name id) :text text
                   :style-class (cond-> ["button" "segment" place] (= id view) (conj "on"))
                   :disable (some? no)
                   :on-action (fn [_] (show-view! app id))})
        spacer {:fx/type :region :h-box/hgrow :always}]
    {:fx/type fx/ext-on-instance-lifecycle
     :on-created #(swap! *ui assoc :anchor %)
     :desc
     {:fx/type :h-box
      :style-class ["bar"]
      :children [spacer
                 {:fx/type :h-box :children [(segment :3d "3D" "first" no-3d) (segment :scope "Scope" "last" nil)]}
                 spacer
                 {:fx/type :button :id "record"
                  :style-class (cond-> ["button" "record"] recording (conj "on"))
                  :disable (some? rendering)
                  :on-action (fn [_] (toggle-recording! app))
                  :graphic (live-label {}
                                       #(if-let [{:keys [started-ns]} @(:*recording session)]
                                          (str "■  " (clock (quot (- (System/nanoTime) (long started-ns)) 1000000000)))
                                          "●  Record"))}
                 (more-menu app)]}}))

(defn- slider [id label lo hi value on-change]
  [{:fx/type :label :text label :style-class ["label" "quiet"] :min-width :use-pref-size}
   {:fx/type :slider :id id :min lo :max hi :value value :pref-width 130 :min-width 50
    :on-value-changed on-change}])

(defn- bar-3d [{:keys [session *ui haze exposure guides? view-3d]}]
  (let [{:keys [ctx reset-camera! show-guides!]} view-3d
        *scene (:*scene session)]
    {:fx/type :h-box
     :style-class ["bar"]
     :children (-> (slider "haze" "Haze" 0.0 0.2 haze #(swap! *scene assoc-in [:haze :density] (double %)))
                   (into (slider "exposure" "Exposure" -3.0 3.0 (/ (Math/log (max 0.01 (double exposure))) (Math/log 2.0))
                                 #(swap! *scene assoc-in [:camera :exposure] (Math/pow 2.0 (double %)))))
                   (conj {:fx/type :button :id "reset-camera" :text "Reset camera" :min-width :use-pref-size :disable (nil? ctx)
                          :on-action (fn [_] (reset-camera! ctx))}
                         {:fx/type :button :id "guides" :text "Guides" :min-width :use-pref-size :disable (nil? ctx)
                          :style-class (cond-> ["button"] guides? (conj "on"))
                          :on-action (fn [_] (show-guides! ctx (not guides?)) (swap! *ui assoc :guides? (not guides?)))}
                         {:fx/type :region :h-box/hgrow :always}
                         (live-label {:id "rate" :style-class ["label" "quiet"] :min-width :use-pref-size}
                                     #(let [{:keys [ctx rate-of]} (:view-3d @*ui)] (when ctx (rate-of ctx))))))}))

(defn- notice-bar [{:keys [session *ui no-3d] :as app} {:keys [text error? reveal render]}]
  {:fx/type :h-box
   :id "notice"
   :style-class (cond-> ["bar" "notice"] error? (conj "error"))
   :children (cond-> [{:fx/type :label :id "notice-text" :text (str text) :wrap-text true :max-width Double/MAX_VALUE :h-box/hgrow :always}]
               (and render (not no-3d)) (conj {:fx/type :button :id "render" :text "Render video…" :min-width :use-pref-size
                                               :on-action (fn [_] (ask-render! app (window-of *ui) render))})
               reveal (conj {:fx/type :button :text "Show file" :min-width :use-pref-size :on-action (fn [_] (reveal! reveal))})
               true (conj {:fx/type :button :text "✕" :style-class ["button" "flat"] :on-action (fn [_] (reset! (:*notice session) nil))}))})

(defn- middle [{:keys [view view-3d rendering] :as app}]
  (let [message (fn [children] {:fx/type :v-box :style-class ["stage-area"] :alignment :center :spacing 12 :children children})]
    (cond
      rendering (let [{:keys [out done total cancel]} rendering
                      part (/ (double done) (max 1.0 (double total)))]
                  (message [{:fx/type :label :text (str "Rendering " (.getName (io/file out)) "   " (Math/round (* 100.0 part)) "%")}
                            {:fx/type :progress-bar :progress part :pref-width 320}
                            {:fx/type :button :text "Cancel" :on-action (fn [_] (reset! cancel true))}]))
      (= :scope view) (scope app)
      (:ctx view-3d) ((:view view-3d) (:ctx view-3d))
      :else (message [{:fx/type :label :text "Starting 3D…" :style-class ["label" "quiet"]}]))))

(defn- on-key! [{:keys [session *ui view] :as app} ^KeyEvent e]
  (let [code (.getCode e)]
    (cond
      (and (.isShortcutDown e) (= KeyCode/COMMA code))
      (do (.consume e) (swap! *ui assoc :settings-open? true))

      (not (instance? TextInputControl (.getTarget e)))
      (cond
        (and (.isShortcutDown e) (= KeyCode/D code)) (duplicate! app)
        (and (.isShortcutDown e) (= KeyCode/Z code) (= :3d view)) (session/undo! session)
        (#{KeyCode/DELETE KeyCode/BACK_SPACE} code) (remove! app)))))

(defn- root [{:keys [title showing on-close entries selected view notice rendering css settings-open?] :as app}]
  (let [e (some #(when (= selected (:id %)) %) entries)
        main {:fx/type :stage
              :showing showing
              :title title
              :width 1180 :height 760 :min-width 760 :min-height 480
              :on-close-request (fn [_] (on-close))
              :scene {:fx/type :scene
                      :fill "#161618"
                      :stylesheets [css]
                      :on-key-pressed (fn [ev] (on-key! app ev))
                      :root (cond-> {:fx/type :border-pane
                                     :top (menu-bar app)
                                     :left (dac-list app)
                                     :center {:fx/type :border-pane
                                              :min-width 0 :min-height 0
                                              :top (top-bar app)
                                              :center (middle app)
                                              :bottom {:fx/type :v-box
                                                       :children (cond-> []
                                                                   (and (= :3d view) (not rendering)) (conj (bar-3d app))
                                                                   notice (conj (notice-bar app notice)))}}}
                              e (assoc :right {:fx/type :v-box :children [(settings app e)]}))}}]
    {:fx/type fx/ext-many
     :desc (cond-> [main]
             (and showing settings-open?) (conj (settings-dialog app)))}))

;; The 3D view, opened and closed off the FX thread

(defn- resolve-3d
  "The 3D view's functions (idn-mock.sim.preview/window-view), or throws."
  []
  ((requiring-resolve 'idn-mock.sim.preview/window-view)))

(defn- close-3d! [{:keys [session *ui]} {:keys [close! ctx]}]
  (swap! *ui update :view-3d dissoc :ctx)
  (close! ctx)
  (session/close-feed! session))

(defn- why-no-3d [t]
  (if (instance? java.io.FileNotFoundException t)
    "this build has no GPU code"
    ;; A failure to load is wrapped in the compiler's
    (let [^Throwable root (last (take-while some? (iterate ex-cause t)))]
      (or (.getMessage root) (str root)))))

(defn- open-3d!
  "Open the 3D view, or show Scope and say why not."
  [{:keys [session *ui]}]
  (try
    (let [{:keys [open!] :as fns} (resolve-3d)
          ctx (open! session (:camera-state @*ui)
                     {:select! (fn [[id service]] (swap! *ui assoc :selected id :service service))
                      :on-gpu (fn [adapters info]
                                (swap! *ui (fn [ui]
                                             (cond-> (assoc ui :gpu-info info)
                                               (some? adapters) (assoc :gpu-adapters adapters)))))})]
      (swap! *ui assoc :camera-state (:camera-state ctx) :view-3d (assoc fns :ctx ctx)))
    (catch Throwable t
      (session/close-feed! session)
      (let [why (why-no-3d t)]
        (binding [*out* *err*] (println "3D isn't available:" why))
        (swap! *ui assoc :view :scope :no-3d why)
        (reset! (:*notice session) {:text (str "3D isn't available: " why)})))))

(defn- sync-3d!
  "Open or close the 3D view to match what the window shows: it holds the GPU,
   and decodes every unit's frames a second time, only while it's seen."
  [{:keys [*ui ^ExecutorService gpu] :as app}]
  (when-not (.isShutdown gpu)
    (.execute gpu
              (fn []
                (let [{:keys [view rendering showing view-3d no-3d]} @*ui
                      wanted? (and showing (= :3d view) (not rendering) (not no-3d))
                      ctx (:ctx view-3d)]
                  (cond
                    (and ctx (not wanted?)) (close-3d! app view-3d)
                    (and wanted? (not ctx)) (open-3d! app)))))))

;; Opening

(defn- show-selection!
  "Tell the 3D view which projector is selected: the settings' one."
  [{:keys [view-3d selected service projectors]}]
  (when-let [ctx (:ctx view-3d)]
    (let [p (shown-projector (projectors-of projectors selected) service)]
      ((:select! view-3d) ctx (when p (session/fixture p))))))

(defn- entry-view [e] (select-keys e [:id :opts :error]))

(defn- open-keys
  "The keys of streams to show when they change: a sender that connects
   again has a new one, and those it left dark go then."
  [streams old]
  (vec (sort-by str (remove #(and (:closed? (get streams %)) (contains? old %)) (keys streams)))))

(defn- watch-streams!
  "Keep :stream-keys in *ui to unit's streams. The watch runs on the unit's
   receiving thread for every frame: it walks the keys, and copies nothing
   unless they changed."
  [*ui id unit]
  (let [streams (:streams unit)]
    (add-watch streams ::viewer
               (fn [_ _ old new]
                 (when-not (and (= (count old) (count new))
                                (reduce-kv (fn [_ k _] (if (contains? old k) true (reduced false))) true new))
                   (swap! *ui assoc-in [:stream-keys id] (open-keys new old)))))
    (swap! *ui assoc-in [:stream-keys id] (open-keys @streams {}))))

(defn- follow-units!
  "Show the units of the rig's entries es: watch the streams of those that
   started, and forget those that stopped. *watched is {id unit} of those
   watched."
  [*ui *watched es]
  (locking *watched
    (let [now (rig/units-by-id es)]
      (doseq [[id unit] @*watched :when (not (identical? unit (get now id)))]
        (remove-watch (:streams unit) ::viewer)
        (swap! *ui update :stream-keys dissoc id))
      (doseq [[id unit] now :when (not (identical? unit (get @*watched id)))]
        (watch-streams! *ui id unit))
      (reset! *watched now)
      (swap! *ui (fn [ui]
                   (cond-> (assoc ui :entries (mapv entry-view es))
                     (not-any? #(= (:selected ui) (:id %)) es) (assoc :selected nil)))))))

(defn show!
  "Open the window on x: a session, or units already started (a receiver, or
   idn-mock.units' map), which aren't stopped with it. on-close is called
   when the window is closed. opts: :view, :scope (the default) or :3d.
   Returns a function that closes the window, and what it opened itself."
  [x on-close & [{:keys [view] :or {view :scope}}]]
  (let [own? (contains? x :rig)
        session (if own? x (session/of-units (units/receivers x)))
        entries (:entries (:rig session))
        scene-view (fn [s] {:projectors (:projectors s)
                            :haze (get-in s [:haze :density]) :exposure (get-in s [:camera :exposure])
                            :render (:render s)})
        *ui (atom nil)
        gpu (Executors/newSingleThreadExecutor
             (reify ThreadFactory (newThread [_ r] (doto (Thread. r "idn-mock-3d") (.setDaemon true)))))
        app {:session session :*ui *ui :gpu gpu}
        *watched (atom {})
        watches [[entries #(follow-units! *ui *watched %)]
                 [(:*scene session) (fn [s] (swap! *ui merge (scene-view s)))]
                 [(:*recording session) (fn [r] (swap! *ui assoc :recording (when r true)))]
                 [(:*notice session) (fn [n] (swap! *ui assoc :notice n))]]
        renderer (fx/create-renderer :middleware (fx/wrap-map-desc root))]
    (reset! *ui (merge app
                       {:title "IDN Mock Receiver"
                        :css (str (io/resource "idn_mock/window.css"))
                        :showing true :on-close on-close
                        :view view :no-3d (:no-3d session)
                        :selected nil :open #{} :size [900 600] :guides? true :settings-open? false
                        :gpu-adapters [] :gpu-info nil}
                       (scene-view @(:*scene session))))
    (doseq [[a f] watches]
      (add-watch a ::viewer (fn [_ _ old new] (when-not (identical? old new) (f new))))
      (f @a))
    (add-watch *ui ::selection (fn [_ _ old new]
                                 (when-not (and (= (:selected old) (:selected new)) (= (:service old) (:service new))
                                                (identical? (:view-3d old) (:view-3d new)))
                                   (show-selection! new))))
    (fx/mount-renderer *ui renderer)
    ;; Once the window is drawn: cljfx requires each control's namespace as it
    ;; first draws one, and would wait for the 3D view's to load
    (Platform/runLater #(sync-3d! app))
    (fn []
      (swap! *ui assoc :showing false :settings-open? false)
      (sync-3d! app)
      (.shutdown gpu)
      (.awaitTermination gpu 10 TimeUnit/SECONDS)
      (doseq [[a _] watches] (remove-watch a ::viewer))
      (doseq [unit (vals @*watched)] (remove-watch (:streams unit) ::viewer))
      (fx/unmount-renderer *ui renderer)
      (when-not own? (session/close! session)))))
