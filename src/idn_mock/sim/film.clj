(ns idn-mock.sim.film
  "A recording and a scene to what each video frame draws: for frame k the
   shutter is open over [start + k/fps, start + k/fps + shutter), and each
   projector's scanner (timeline, track) gives the samples in it, which
   beams/steps makes into the steps the renderer draws.

   Frames go forward one at a time: the scanners keep their state from one
   frame to the next, as the real ones do."
  (:require [idn-mock.record :as record]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.playback :as playback]
            [idn-mock.sim.replay :as replay]
            [idn-mock.sim.runs :as runs]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.timeline :as timeline]
            [idn-mock.sim.track :as track])
  (:import [java.util.concurrent Callable ExecutionException ForkJoinPool]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private ^:const eye-ms
  ;; How long the eye holds a scanned image, about: what someone in the room
  ;; sees of a scan
  40)

(defn shutter-ns
  "How long the camera's shutter is open, in ns."
  ^long [{:keys [mode fps shutter-deg]}]
  (if (= :eye mode)
    (* eye-ms 1000000)
    (long (/ (* 1e9 (/ (double shutter-deg) 360.0)) (double fps)))))

(defn- scanner-opts [{:keys [scanner latency-ms]} {:keys [trace?]}]
  {:trace? (boolean trace?)
   :latency-ns (long (* 1e6 (double latency-ms)))
   :blank-ns (long (* 1e3 (double (:blank-move-us scanner))))
   :sample-ns (long (/ 1e6 (double (:kpps scanner))))})

(defn- fixture [p] [(get-in p [:unit :name]) (get-in p [:unit :service])])

(defn- new-track [p events track-opts]
  (track/track (timeline/feed (timeline/timeline (scanner-opts p track-opts)) events)
               (merge {:galvo-ns (long (* 1e3 (double (get-in p [:scanner :response-us]))))} track-opts)))

(defn film
  "A film of scene from events (playback/events, every fixture's), its time 0
   at start-ns. Projectors no event feeds stay dark. track-opts go to each
   projector's track (track/track); with :trace? true the film says when
   frames' scans start (take-begun)."
  ([scene events start-ns] (film scene events start-ns {}))
  ([scene events start-ns track-opts]
   (let [by (replay/by-fixture events)]
     {:scene scene
      :start-ns (long start-ns)
      :track-opts track-opts
      :tracks (mapv (fn [p] (new-track p (get by (fixture p) []) track-opts)) (:projectors scene))})))

(defn feed
  "film with more events (in time order, after those it has), live."
  [film events]
  (let [by (replay/by-fixture events)]
    (update film :tracks
            (fn [trs] (mapv (fn [tr p] (if-let [evs (get by (fixture p))] (track/feed tr evs) tr))
                            trs (get-in film [:scene :projectors]))))))

(defn margins
  "What feeding events to film now would find: for each frame {:fixture :ns
   :playing?}, and of a scanner that is scanning, :left-ns, how long before
   what it has already worked out the frame arrived (negative: past it), and
   :late?, whether the scan it could have been in has begun. Between the two
   the frame isn't late: a scanner takes a new one only as a scan ends.
   :left-ns doesn't count the projector's own :latency-ms, which is on top.
   A frame its unit's buffer holds counts from when it plays; its :ns is
   still its arrival."
  [film events]
  (let [by (replay/by-fixture events)]
    (into [] (mapcat (fn [[tr p]]
                       (let [{:keys [mode t t0 opts]} (:tl tr)
                             playing? (and (= :playing mode) (some? t))]
                         (for [e (get by (fixture p)) :when (= :frame (:type e))
                               :let [ns (long (:ns e))]]
                           (cond-> {:fixture (fixture p) :ns (long (or (:arrived-ns e) ns)) :playing? playing?}
                             playing? (assoc :left-ns (- ns (long t))
                                             :late? (<= (+ ns (long (:latency-ns opts))) (long t0))))))))
          (map vector (:tracks film) (get-in film [:scene :projectors])))))

(defn take-begun
  "[film' begun]: the frames whose first scan has started since the last
   take, as [fixture arrival-ns scan-start-ns]; none without :trace?."
  [film]
  (let [taken (mapv (fn [tr] (timeline/take-begun (:tl tr))) (:tracks film))]
    [(assoc film :tracks (mapv (fn [tr [tl]] (assoc tr :tl tl)) (:tracks film) taken))
     (into [] (mapcat (fn [[p [_ begun]]] (map (fn [[ns t0]] [(fixture p) ns t0]) begun)))
           (map vector (get-in film [:scene :projectors]) taken))]))

(defn with-scene
  "film showing scene instead: a projector fed by the same unit and service
   as before keeps its scanner, as if it had been moved; the others start
   dark."
  [film scene]
  (let [old (zipmap (map fixture (get-in film [:scene :projectors])) (:tracks film))]
    (assoc film :scene scene
           :tracks (mapv (fn [p] (or (get old (fixture p)) (new-track p [] (:track-opts film))))
                         (:projectors scene)))))

(defn of-recording
  "The film of the recording at path in scene, its time 0 the recording's
   start. Also returns its length: [film seconds]."
  [scene path]
  (let [{:keys [started-ns]} (record/header path)
        events (playback/events path)
        last-ns (long (reduce max (long started-ns) (map :ns events)))]
    [(film scene events started-ns) (/ (- last-ns (long started-ns)) 1e9)]))

(defn rolling-ns
  "How much later the bottom row's shutter opens than the top's."
  ^long [{:keys [rolling-shutter-ms]}]
  (long (* 1e6 (double (or rolling-shutter-ms 0)))))

(defn frame-window
  "[t0 t1] of video frame k, in ns, from from-s seconds into the film: from
   the top row's shutter opening to the bottom row's closing."
  [{:keys [scene start-ns]} k from-s]
  (let [cam (:camera scene)
        t0 (+ (long start-ns) (long (* 1e9 (double from-s))) (long (/ (* 1e9 (double k)) (double (:fps cam)))))]
    [t0 (+ t0 (shutter-ns cam) (rolling-ns cam))]))

(declare frame-at)

(defn frame
  "[film' job]: video frame k (from from-s seconds in), as render/frame!
   takes it."
  [film k from-s]
  (let [[t0 t1] (frame-window film k from-s)]
    (frame-at film t0 t1 k)))

(defn frame-at
  "[film' job]: the frame whose window is [t0, t1) (ns, on the units'
   clock), numbered k. Windows go forward. The film's :step-px, when it has
   one, is beams/steps's (the preview's is coarser than a video's).

   Each projector's scanner and steps on a core of its own: they share
   nothing, and a frame waits for the slowest rather than for all of them.
   With the film's :runs? true, its steps' runs too (idn-mock.sim.runs),
   which the renderer otherwise makes across the cores as it starts the
   frame: there they overlap the GPU's last frame, here they hold up the
   next (09-performance.md, Pass lists)."
  [{:keys [scene tracks] :as film} t0 t1 k]
  (let [t0 (long t0) t1 (long t1)
        cam (:camera scene)
        opts (cond-> {:camera cam :box (get-in scene [:haze :box])}
               (:step-px film) (assoc :step-px (:step-px film)))
        shutter-s (/ (shutter-ns cam) 1e9)
        rolling-s (/ (rolling-ns cam) 1e9)
        height (second (:resolution cam))
        runs? (true? (:runs? film))
        one (fn [tr p]
              (let [[tr samples] (track/window tr t0 t1)
                    s (beams/steps p samples t0 t1 opts)]
                [tr (cond-> (assoc s :beam (:beam p) :wavelength-nm (:wavelength-nm p))
                      runs? (merge (runs/runs s rolling-s shutter-s height)))]))
        done (if (next tracks)
               ;; The common pool's threads are daemons: nothing to shut down
               (let [pool (ForkJoinPool/commonPool)
                     tasks (mapv (fn [tr p] (.submit pool ^Callable (fn [] (one tr p)))) tracks (:projectors scene))]
                 (mapv (fn [^java.util.concurrent.Future f]
                         (try (.get f) (catch ExecutionException e (throw (or (.getCause e) e)))))
                       tasks))
               (mapv one tracks (:projectors scene)))]
    [(assoc film :tracks (mapv first done))
     {:camera cam :haze (:haze scene) :projectors (mapv second done)
      :shutter-s shutter-s :rolling-s rolling-s
      :time-s (/ (- t0 (long (:start-ns film))) 1e9) :frame-number k}]))

(defn with-camera
  "scene with camera settings overridden (nil ones left as they are)."
  [scene overrides]
  (update scene :camera merge (into {} (remove (comp nil? val)) overrides)))

(defn read-scene [path] (scene/read-scene path))
