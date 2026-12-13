(ns idn-mock.sim.main
  "clj -M:<platform>:sim render --scene SCENE --recording FILE --out OUT.mp4
   The simulator's command line."
  (:require [idn-mock.sim.film :as film]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.video :as video])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(def ^:private usage
  "clj -M:<platform>:sim render [options]

  --scene FILE         the scene (docs/scenes/example.edn)
  --recording FILE     a recording (the mock's --record)
  --out FILE           .mp4 or .mov through ffmpeg; a directory for PNGs
  --from S --to S      seconds from the recording's start (default: all)
  --fps N              the scene camera's, overridden
  --resolution WxH     the same
  --audio FILE         muxed in; --audio-offset S shifts it (+ later)
  --crf N              x264 quality (default 16)
  --ffmpeg PATH        default: ffmpeg on the PATH")

(defn- fail! [& msg]
  (binding [*out* *err*] (apply println msg) (println usage))
  (System/exit 2))

(defn- parse-args [args]
  (loop [[a b & more] args
         opts {}]
    (let [num (fn [] (or (parse-double (str b)) (fail! a "takes a number, not" b)))]
      (case a
        nil opts
        "--scene" (recur more (assoc opts :scene b))
        "--recording" (recur more (assoc opts :recording b))
        "--out" (recur more (assoc opts :out b))
        "--from" (recur more (assoc opts :from (num)))
        "--to" (recur more (assoc opts :to (num)))
        "--fps" (recur more (assoc opts :fps (num)))
        "--resolution" (let [[_ w h] (or (re-matches #"(\d+)x(\d+)" (str b)) (fail! "--resolution is WxH, not" b))]
                         (recur more (assoc opts :resolution [(parse-long w) (parse-long h)])))
        "--audio" (recur more (assoc opts :audio b))
        "--audio-offset" (recur more (assoc opts :audio-offset (num)))
        "--crf" (recur more (assoc opts :crf (long (num))))
        "--ffmpeg" (recur more (assoc opts :ffmpeg b))
        (fail! "Unknown option:" a)))))

(defn render-video!
  "Render the recording in the scene to opts's :out. Returns the number of
   frames written. :progress? prints a line as it goes."
  [opts]
  (let [{:keys [scene recording out from to fps resolution ffmpeg progress?] :as opts}
        (merge {:crf 16 :ffmpeg "ffmpeg"} opts)
        s (film/with-camera (film/read-scene scene) {:fps fps :resolution resolution})
        [f length-s] (film/of-recording s recording)
        cam (:camera s)
        [width height] (:resolution cam)
        from (double (or from 0.0))
        to (double (min length-s (or to length-s)))
        ;; 0.5 s at 10 fps is 5 frames, though (0.7 - 0.2) * 10 is 4.99...
        n (max 0 (long (Math/floor (+ 1e-6 (* (- to from) (double (:fps cam)))))))
        ffmpeg (when (video/ffmpeg-available? ffmpeg) ffmpeg)
        w (video/writer (assoc opts :ffmpeg ffmpeg :width width :height height :fps (:fps cam) :out out))
        r (render/renderer {:width width :height height})
        ;; The CPU's half of frame k+1 (scanners, steps) while the GPU draws k
        jobs (ArrayBlockingQueue. 3)
        producer (future
                   (loop [f f k 0]
                     (when (< k n)
                       (let [[f job] (film/frame f k from)]
                         (.put jobs job)
                         (recur f (inc k))))))
        started (System/nanoTime)]
    (try
      (dotimes [k n]
        (let [job (loop []
                    (or (.poll jobs 100 TimeUnit/MILLISECONDS)
                        (if (realized? producer) (do @producer (throw (ex-info "the frames stopped coming" {}))) (recur))))]
          ((:write! w) (render/frame! r job))
          (when (and progress? (or (= k (dec n)) (zero? (mod k (max 1 (long (:fps cam)))))))
            (let [secs (/ (- (System/nanoTime) started) 1e9)
                  rate (/ (inc k) secs)]
              (binding [*out* *err*]
                (print (format "\rframe %d/%d  %.2f s into the show  %.1f frames/s  %.0f s left   "
                               (inc k) n (+ from (/ k (double (:fps cam)))) rate (/ (- n k 1) rate)))
                (flush))))))
      ((:close! w))
      (when progress? (binding [*out* *err*] (println)))
      n
      (finally
        (future-cancel producer)
        (render/close! r)))))

(defn -main [& [cmd & args]]
  (case cmd
    "render" (let [opts (parse-args args)]
               (doseq [k [:scene :recording :out]]
                 (when-not (get opts k) (fail! (str "--" (name k)) "is needed")))
               (let [n (render-video! (assoc opts :progress? true))]
                 (println "Rendered" n "frames to" (:out opts))))
    (fail! (if cmd (str "Unknown command: " cmd) "A command is needed")))
  (shutdown-agents)
  (System/exit 0))
