(ns idn-mock.sim.film
  "A recording and a scene to what each video frame draws: for frame k the
   shutter is open over [start + k/fps, start + k/fps + shutter), and each
   projector's scanner (timeline, track) gives the samples in it, which
   beams/steps makes into the steps the renderer draws.

   Frames go forward one at a time: the scanners keep their state from one
   frame to the next, as the real ones do."
  (:require [idn-mock.record :as record]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.replay :as replay]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.timeline :as timeline]
            [idn-mock.sim.track :as track]))

(def ^:private eye-ms
  ;; How long the eye holds a scanned image, about: what someone in the room
  ;; sees of a scan
  40)

(defn shutter-ns
  "How long the camera's shutter is open, in ns."
  ^long [{:keys [mode fps shutter-deg]}]
  (if (= :eye mode)
    (* eye-ms 1000000)
    (long (/ (* 1e9 (/ (double shutter-deg) 360.0)) (double fps)))))

(defn- scanner-opts [{:keys [scanner latency-ms]}]
  {:latency-ns (long (* 1e6 (double latency-ms)))
   :blank-ns (long (* 1e3 (double (:blank-move-us scanner))))
   :sample-ns (long (/ 1e6 (double (:kpps scanner))))})

(defn film
  "A film of scene from events (replay/events, every fixture's), its time 0
   at start-ns. Projectors no event feeds stay dark."
  [scene events start-ns]
  (let [by (replay/by-fixture events)]
    {:scene scene
     :start-ns (long start-ns)
     :tracks (mapv (fn [p]
                     (let [f [(get-in p [:unit :name]) (get-in p [:unit :service])]]
                       (track/track (timeline/feed (timeline/timeline (scanner-opts p)) (get by f []))
                                    {:galvo-ns (long (* 1e3 (double (get-in p [:scanner :response-us]))))})))
                   (:projectors scene))}))

(defn of-recording
  "The film of the recording at path in scene, its time 0 the recording's
   start. Also returns its length: [film seconds]."
  [scene path]
  (let [{:keys [started-ns]} (record/header path)
        events (replay/events path)
        last-ns (reduce max (long started-ns) (map :ns events))]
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

(defn frame
  "[film' job]: video frame k (from from-s seconds in), as render/frame!
   takes it."
  [{:keys [scene tracks] :as film} k from-s]
  (let [[t0 t1] (frame-window film k from-s)
        cam (:camera scene)
        opts {:camera cam :box (get-in scene [:haze :box]) :project (optics/projector cam)}
        [tracks projectors] (reduce (fn [[trs ps] [tr p]]
                                      (let [[tr samples] (track/window tr t0 t1)]
                                        [(conj trs tr)
                                         (conj ps (assoc (beams/steps p samples t0 t1 opts)
                                                         :beam (:beam p) :wavelength-nm (:wavelength-nm p)))]))
                                    [[] []]
                                    (map vector tracks (:projectors scene)))]
    [(assoc film :tracks tracks)
     {:camera cam :haze (:haze scene) :projectors projectors
      :shutter-s (/ (shutter-ns cam) 1e9) :rolling-s (/ (rolling-ns cam) 1e9)
      :time-s (/ (- t0 (long (:start-ns film))) 1e9) :frame-number k}]))

(defn with-camera
  "scene with camera settings overridden (nil ones left as they are)."
  [scene overrides]
  (update scene :camera merge (into {} (remove (comp nil? val)) overrides)))

(defn read-scene [path] (scene/read-scene path))
