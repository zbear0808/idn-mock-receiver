(ns idn-mock.sim.video
  "Frames to a video through ffmpeg, or to PNGs.

   ffmpeg reads raw RGBA frames on its stdin; its stderr is drained on a
   thread of its own (a full pipe would stall it), the last lines kept for
   when it fails. Without ffmpeg, or with a directory to write to, frames go
   out as PNGs and the command to make them a video is printed."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.awt.image BufferedImage]
           [java.io File OutputStream]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn ffmpeg-available?
  "Is there an ffmpeg at path (or on the PATH)?"
  [path]
  (try
    (let [p (.start (doto (ProcessBuilder. ^"[Ljava.lang.String;" (into-array String [(str path) "-version"]))
                      (.redirectErrorStream true)))]
      (slurp (.getInputStream p))
      (zero? (.waitFor p)))
    (catch java.io.IOException _ false)))

(def encoders
  "ffmpeg's video options for each --encoder. x264 at CRF (--crf) and
   --preset: veryfast by default, as fast as the renderer on a big rig and,
   on grainy haze, the same size as slow at the same CRF
   (09-performance.md: slow encodes 1080p at 13 fps, veryfast at 68).
   videotoolbox and hevc-videotoolbox: macOS's hardware encoders, about 120
   fps at 1080p, at a --bitrate rather than a quality."
  {:x264 (fn [{:keys [crf preset]}] ["-c:v" "libx264" "-preset" (str (or preset "veryfast")) "-crf" (str crf)])
   :videotoolbox (fn [{:keys [bitrate]}] ["-c:v" "h264_videotoolbox" "-b:v" (str (or bitrate "40M"))])
   :hevc-videotoolbox (fn [{:keys [bitrate]}] ["-c:v" "hevc_videotoolbox" "-b:v" (str (or bitrate "30M")) "-tag:v" "hvc1"])})

(defn ffmpeg-args
  [{:keys [ffmpeg width height fps audio audio-offset encoder out] :or {encoder :x264} :as opts}]
  (concat [(str ffmpeg) "-y" "-hide_banner" "-loglevel" "error"
           "-f" "rawvideo" "-pix_fmt" "rgba" "-s" (str width "x" height) "-r" (str fps) "-i" "-"]
          (when audio ["-itsoffset" (str (or audio-offset 0)) "-i" (str audio)])
          ["-map" "0:v"]
          (when audio ["-map" "1:a" "-c:a" "aac" "-shortest"])
          ((or (encoders (keyword encoder))
               (throw (ex-info (str "No encoder " encoder ": " (pr-str (sort (keys encoders)))) {:encoder encoder})))
           opts)
          ["-pix_fmt" "yuv420p" (str out)]))

(defn- drain! [in lines]
  (doto (Thread. (fn []
                   (with-open [r (io/reader in)]
                     (doseq [l (line-seq r)]
                       (swap! lines #(vec (take-last 50 (conj % l))))))))
    (.setDaemon true)
    (.start)))

(defn writer
  "A frame writer: {:write! (fn [rgba]) :close! (fn []) :abort! (fn [])}. To
   ffmpeg when opts has :ffmpeg and :out isn't a directory, else PNGs in
   :out (a directory). :abort! gives up instead of :close!: ffmpeg is gone
   when it returns, or it would hold :out open and write its end over the
   next render to it."
  [{:keys [out width height ffmpeg] :as opts}]
  (if (and ffmpeg (not (.isDirectory (io/file out))) (not (str/ends-with? (str out) "/")))
    (let [p (.start (ProcessBuilder. ^"[Ljava.lang.String;" (into-array String (ffmpeg-args opts))))
          lines (atom [])
          _ (drain! (.getErrorStream p) lines)
          _ (drain! (.getInputStream p) lines)
          ^OutputStream stdin (.getOutputStream p)
          fail (fn [why]
                 (throw (ex-info (str "ffmpeg " why ": " (str/join "\n" @lines)) {:lines @lines})))]
      {:write! (fn [^bytes rgba]
                 (try (.write stdin rgba)
                      (catch java.io.IOException _ (.waitFor p) (fail (str "exited " (.exitValue p))))))
       :close! (fn []
                 (try (.close stdin) (catch java.io.IOException _))
                 (let [code (.waitFor p)]
                   (when-not (zero? code) (fail (str "exited " code)))))
       :abort! (fn []
                 (.destroyForcibly p)
                 (.waitFor p))})
    (let [dir (doto (io/file out) (.mkdirs))
          n (atom 0)
          w (long width) h (long height)]
      {:write! (fn [^bytes rgba]
                 (let [img (BufferedImage. w h BufferedImage/TYPE_INT_RGB)
                       px (int-array (* w h))]
                   (dotimes [i (* w h)]
                     (let [k (* 4 i)]
                       (aset px i (unchecked-int (bit-or (bit-shift-left (bit-and (aget rgba k) 0xFF) 16)
                                                         (bit-shift-left (bit-and (aget rgba (+ k 1)) 0xFF) 8)
                                                         (bit-and (aget rgba (+ k 2)) 0xFF))))))
                   (.setRGB img 0 0 w h px 0 w)
                   (ImageIO/write img "png" (File. dir (format "frame-%06d.png" (swap! n inc))))))
       :close! (fn []
                 (println (str "Wrote " @n " PNGs to " dir ". A video of them: ffmpeg -framerate "
                               (:fps opts) " -i " dir "/frame-%06d.png -c:v libx264 -crf 16 -pix_fmt yuv420p out.mp4")))
       :abort! (fn [])})))
