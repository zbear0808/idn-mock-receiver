(ns idn-mock.sim.main
  "clj -M:<platform>:sim render --scene SCENE --recording FILE --out OUT.mp4
   The simulator's command line."
  (:require [idn-mock.addons :as addons]
            [idn-mock.record :as record]
            [idn-mock.sim.film :as film]
            [idn-mock.sim.live :as live]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.video :as video]
            [idn-mock.units :as units])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private usage
  "clj -M:<platform>:sim preview --scene FILE [--record FILE] [--host ADDRESS]
                                [--size WxH] [--latency-ms N] [--max-fps N] [--snapshot PNG --after S]
                                [--lowres-sweep-px P] [--along-pieces K] [--along-pieces-half K]
                                [--pass-lists on|off] [--support-sigmas K] [--method M]
                                [--strips on|off]

  Starts the units the scene names (on --host, default 0.0.0.0), and shows
  what they're sent, live, in the scene. Saving the scene file updates it.
  Drag to orbit, scroll to zoom, shift-drag to pan; C: the scene's camera,
  O: the overlay, P: copy the camera. --max-fps (default 60) caps the
  render; 0 renders as fast as it can, and the status line shows the
  headroom. --lowres-sweep-px, --along-pieces, --along-pieces-half,
  --pass-lists, --support-sigmas, --method and --strips as for render,
  but no pieces by default: at the preview's size (half the camera's)
  they cost more than the half size leaves them to save.

Both load the add-ons in the add-ons folder (as the mock does), and
--addon FILE, repeated for each, as well: a scene's units, and a
recording's, may be of their kinds.

clj -M:<platform>:sim render [options]

  --scene FILE         the scene (docs/scenes/example.edn)
  --recording FILE     a recording (the mock's --record)
  --out FILE           .mp4 or .mov through ffmpeg; a directory for PNGs
  --from S --to S      seconds from the recording's start (default: all)
  --fps N              the scene camera's, overridden
  --resolution WxH     the same
  --audio FILE         muxed in; --audio-offset S shifts it (+ later)
  --encoder E          x264 (default), videotoolbox, hevc-videotoolbox (macOS)
  --preset P           x264's preset (default veryfast; slow is smaller, slower)
  --crf N              x264 quality (default 16)
  --bitrate B          the videotoolbox encoders' (default 40M, 30M for HEVC)
  --ffmpeg PATH        default: ffmpeg on the PATH
  --lowres-sweep-px P  sweeps wider than P px drawn at half size (default 6;
                       0 draws all at full size, sharper and slower)
  --along-pieces K     the haze along each beam worked out at K pieces of it,
                       not every pixel (default 16; 0 every pixel)
  --along-pieces-half K  the half size's own count (default: --along-pieces)
  --pass-lists on|off  each pass draws only its own beams, sorted on the GPU
                       (default on: they apply with pieces, the frames the same)
  --support-sigmas K   beams drawn with a compact kernel K sigmas wide (1.9 to
                       2.7), crisper, fewer pixels shaded (default 0: the
                       Gaussian)
  --method M           scatter (default) or gather: the wide sweeps gathered
                       a pixel at a time from each projector's map of its
                       light, twice the frames from the side of a big rig;
                       the full size as scattered, what the gather leaves
                       at half size per pixel
  --strips on|off      runs of a projector's sweeps drawn as strips, without
                       the margins between them (default on: 1.6 to 4 times
                       the frames for big rigs; a fast GPU with a slow CPU
                       gains less, and may do better with --method gather
                       --support-sigmas 2, which turns strips off)")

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
        "--lowres-sweep-px" (recur more (assoc opts :lowres-sweep-px (num)))
        "--along-pieces" (recur more (assoc opts :along-pieces (long (num))))
        "--along-pieces-half" (recur more (assoc opts :along-pieces-half (long (num))))
        "--pass-lists" (recur more (assoc opts :pass-lists? (case b "on" true "off" false (fail! "--pass-lists is on or off, not" b))))
        "--support-sigmas" (recur more (assoc opts :support-sigmas (num)))
        "--method" (recur more (assoc opts :method (or (#{:scatter :gather} (keyword b)) (fail! "--method is scatter or gather, not" b))))
        "--strips" (recur more (assoc opts :strips? (case b "on" true "off" false (fail! "--strips is on or off, not" b))))
        "--crf" (recur more (assoc opts :crf (long (num))))
        "--encoder" (recur more (assoc opts :encoder (keyword b)))
        "--preset" (recur more (assoc opts :preset b))
        "--bitrate" (recur more (assoc opts :bitrate b))
        "--ffmpeg" (recur more (assoc opts :ffmpeg b))
        "--record" (recur more (assoc opts :record b))
        "--addon" (recur more (update opts :addons (fnil conj []) b))
        "--host" (recur more (assoc opts :host b))
        "--size" (let [[_ w h] (or (re-matches #"(\d+)x(\d+)" (str b)) (fail! "--size is WxH, not" b))]
                   (recur more (assoc opts :size [(parse-long w) (parse-long h)])))
        "--latency-ms" (recur more (assoc opts :latency-ms (long (num))))
        "--max-fps" (recur more (assoc opts :max-fps (long (num))))
        "--snapshot" (recur more (assoc opts :snapshot b))
        "--after" (recur more (assoc opts :after-s (num)))
        (fail! "Unknown option:" a)))))

(defn render-video!
  "Render the recording in the scene to opts's :out. Returns the number of
   frames written. :scene is a file, or a scene already read. :progress?
   prints a line as it goes; :on-frame is called with the frames done and
   their total, and stops it by returning false."
  [opts]
  (let [{:keys [scene recording out from to fps resolution ffmpeg progress? on-frame] :as opts}
        (merge {:crf 16 :ffmpeg "ffmpeg"} opts)
        s (film/with-camera (if (map? scene) scene (film/read-scene scene)) {:fps fps :resolution resolution})
        [f length-s] (film/of-recording s recording)
        cam (:camera s)
        [width height] (:resolution cam)
        from (double (or from 0.0))
        to (double (min (double length-s) (double (or to length-s))))
        ;; 0.5 s at 10 fps is 5 frames, though (0.7 - 0.2) * 10 is 4.99...
        n (max 0 (long (Math/floor (+ 1e-6 (* (- to from) (double (:fps cam)))))))
        ffmpeg (when (video/ffmpeg-available? ffmpeg) ffmpeg)
        w (video/writer (assoc opts :ffmpeg ffmpeg :width width :height height :fps (:fps cam) :out out))
        ;; Offline, a frame of a big rig may take seconds: wait a minute
        ;; Pieces as well as the half size: at 1080p as fast as the half
        ;; size alone, and closer to the per-pixel frame where beams pass
        ;; the lens (09-performance.md, "Both approximations")
        ;; And strips: 09-performance.md, "Strips"
        r (render/renderer (merge {:width width :height height :timeout-ms 60000 :along-pieces 16 :strips? true}
                                  (select-keys opts [:lowres-sweep-px :along-pieces :along-pieces-half :pass-lists?
                                                     :support-sigmas :method :strips?])))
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
      (loop [k 0]
       (when (< k n)
        (let [job (loop []
                    (or (.poll jobs 100 TimeUnit/MILLISECONDS)
                        (if (realized? producer) (do @producer (throw (ex-info "the frames stopped coming" {}))) (recur))))]
          ;; A frame behind: the GPU draws this one while the last maps
          (when-let [frame (render/frame-pipelined! r job)] ((:write! w) frame))
          (when (and progress? (or (= k (dec n)) (zero? (long (mod k (max 1 (long (:fps cam))))))))
            (let [secs (/ (- (System/nanoTime) started) 1e9)
                  rate (/ (inc k) secs)]
              (binding [*out* *err*]
                (print (format "\rframe %d/%d  %.2f s into the show  %.1f frames/s  %.0f s left   "
                               (inc k) n (+ from (/ k (double (:fps cam)))) rate (/ (- n k 1) rate)))
                (flush)))))
        (when (or (nil? on-frame) (on-frame (inc k) n))
          (recur (inc k)))))
      (when-let [frame (render/frame-pipelined! r nil)] ((:write! w) frame))
      ((:close! w))
      (when progress? (binding [*out* *err*] (println)))
      n
      (finally
        (future-cancel producer)
        (render/close! r)))))

(defn start-live!
  "The scene's units, started on host and fed to a live feed (and a
   recording when record is a path): {:units :feed :recorder}."
  [scene-file host record]
  (let [s (scene/read-scene scene-file)
        specs (scene/unit-specs s)
        feed (live/feed)
        rec (when record (record/recorder record))
        u (units/start! (map-indexed (fn [i spec]
                                       (let [to-feed (live/hook feed i)
                                             to-file (when rec (record/hook rec i))]
                                         (assoc spec :on-record (if to-file (fn [d] (to-feed d) (to-file d)) to-feed))))
                                     specs)
                        {:host host :keep 64})]
    (live/start! feed (map record/unit-entry (:units u)))
    (when rec (record/start! rec (:units u)))
    {:units u :feed feed :recorder rec}))

(defn stop-live! [{:keys [units feed recorder]}]
  (units/stop! units)
  (live/stop! feed)
  (when recorder (record/close! recorder)))

(defn- load-addons! [args]
  (binding [*out* *err*]
    (run! (comp println addons/describe)
          (addons/load-all! {:files (second (reduce (fn [[prev acc] a] [a (if (= "--addon" prev) (conj acc a) acc)]) [nil []] args))}))))

(defn -main [& [cmd & args]]
  (when (#{"preview" "render"} cmd) (load-addons! args))
  (case cmd
    "preview" (let [{:keys [scene host record] :as opts} (parse-args args)
                    _ (when-not scene (fail! "--scene is needed"))
                    l (try (start-live! scene (or host "0.0.0.0") record)
                           (catch Exception e
                             (binding [*out* *err*]
                               (println (.getMessage e))
                               (doseq [{:keys [path detail]} (:problems (ex-data e))] (println " " (pr-str path) detail)))
                             (System/exit 1)))
                    done (promise)]
                (doseq [r (:units (:units l))]
                  (println (str "Unit \"" (get-in r [:unit :name]) "\" listening on " (:host r) ":" (:port r))))
                (let [show! (requiring-resolve 'idn-mock.sim.preview/show!)
                      close (show! scene (:units l) (:feed l) #(deliver done true) (select-keys opts [:size :latency-ms :max-fps :snapshot :after-s
                                                                                                   :lowres-sweep-px :along-pieces
                                                                                                   :along-pieces-half :pass-lists? :support-sigmas :method :strips?]))]
                  @done
                  (close)
                  (stop-live! l)))
    "render" (let [opts (parse-args args)]
               (doseq [k [:scene :recording :out]]
                 (when-not (get opts k) (fail! (str "--" (name k)) "is needed")))
               (let [n (render-video! (assoc opts :progress? true))]
                 (println "Rendered" n "frames to" (:out opts))))
    (fail! (if cmd (str "Unknown command: " cmd) "A command is needed")))
  (shutdown-agents)
  (System/exit 0))
