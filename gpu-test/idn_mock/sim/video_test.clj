(ns idn-mock.sim.video-test
  "A recording made here, on loopback, rendered to a video and to PNGs."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.net :as net]
            [idn-mock.packets :as p]
            [idn-mock.receiver :as rx]
            [idn-mock.record :as record]
            [idn-mock.sim.main :as sim]
            [idn-mock.sim.render :as render]
            [idn-mock.sim.scene :as scene]
            [idn-mock.sim.video :as video]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.lang ProcessHandle]
           [java.net DatagramSocket]
           [java.util.concurrent ArrayBlockingQueue]
           [javax.imageio ImageIO]))

(def ^:private scene-file "docs/scenes/example.edn")

(defn- temp-dir ^File []
  (doto (.toFile (java.nio.file.Files/createTempDirectory "idn-mock-video" (make-array java.nio.file.attribute.FileAttribute 0)))
    (.deleteOnExit)))

(defn- circle [n r g b]
  (into [[0.4 0.0 0 0 0]]
        (for [i (range (inc n))]
          (let [a (* 2 Math/PI (/ i (double n)))]
            [(* 0.4 (Math/cos a)) (* 0.4 (Math/sin a)) r g b]))))

(defn- packet [sq service ts points]
  (p/packet 0x40 sq (p/message {:channel 0 :ts ts :duration 16000 :config {:service service}
                                :data (p/frame-samples (map p/raw points))})))

(defn- recording!
  "A second of every projector in the example scene drawing a circle,
   recorded to a file; returns it."
  []
  (let [file (doto (File/createTempFile "idn-mock" ".idnrec") (.deleteOnExit))
        specs (mapv #(assoc % :port 0) (scene/unit-specs (scene/read-scene scene-file)))
        rec (record/recorder file)
        u (units/start! (map-indexed (fn [i s] (assoc s :on-datagram (record/hook rec i))) specs))
        socks (vec (repeatedly 4 net/sender))
        targets (vec (for [r (:units u) svc [1 2]] [r svc]))]
    (record/start! rec (:units u))
    (try
      (dotimes [i 60]
        (doseq [[k [r svc]] (map-indexed vector targets)]
          (net/send! (socks k) r (packet (inc i) svc (* i 16667) (circle 120 (if (odd? k) 0.0 1.0) (if (odd? k) 1.0 0.2) 0.2))))
        ;; Pacing the sender at 60 frames a second, not waiting on the receiver
        (Thread/sleep 16))
      (rx/wait-for! #(= (* 60 4) (reduce + (map (fn [r] @(:arrived r)) (:units u)))) 3000)
      (finally
        (run! #(.close ^DatagramSocket %) socks)
        (units/stop! u)
        (record/close! rec)))
    file))

(defn- frames [^File f]
  (let [p (.start (ProcessBuilder. ^java.util.List ["ffprobe" "-v" "error" "-count_frames" "-select_streams" "v:0"
                                                    "-show_entries" "stream=nb_read_frames" "-of" "csv=p=0" (str f)]))]
    (.waitFor p)
    (parse-long (str/trim (slurp (.getInputStream p))))))

(defn- lit-pixels [^File png]
  (let [img (ImageIO/read png)]
    (count (for [x (range (.getWidth img)) y (range (.getHeight img))
                 :let [c (.getRGB img x y)]
                 :when (< 40 (max (bit-and (bit-shift-right c 16) 0xFF) (bit-and (bit-shift-right c 8) 0xFF) (bit-and c 0xFF)))]
             true))))

(def ^:private recorded (delay (recording!)))

(deftest to-pngs-test
  (let [dir (temp-dir)
        n (sim/render-video! {:scene scene-file :recording @recorded :out (str dir "/") :fps 10 :resolution [192 108]
                              :to 0.9})]
    (testing "a PNG a frame, of the size asked for"
      (is (= 9 n))
      (let [pngs (sort (.listFiles dir))]
        (is (= 9 (count pngs)))
        (is (= [192 108] (let [i (ImageIO/read ^File (nth pngs 4))] [(.getWidth i) (.getHeight i)])))
        (testing "and the beams are in them"
          (is (< 20 (lit-pixels (nth pngs 4)))))))))

(deftest to-a-video-test
  (if-not (video/ffmpeg-available? "ffmpeg")
    (println "ffmpeg isn't installed: to-a-video-test skipped")
    (let [out (io/file (temp-dir) "show.mp4")]
      (testing "ffmpeg's video has a frame for each"
        (is (= 10 (sim/render-video! {:scene scene-file :recording @recorded :out (str out) :fps 10
                                      :resolution [64 36] :to 1.0})))
        (is (= 10 (frames out))))
      (testing "--from and --to give the frames they say"
        (is (= 5 (sim/render-video! {:scene scene-file :recording @recorded :out (str out) :fps 10
                                     :resolution [64 36] :from 0.2 :to 0.7}))))
      (testing "ffmpeg failing is an error with its message"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ffmpeg exited"
                              (sim/render-video! {:scene scene-file :recording @recorded :out (str out) :fps 10
                                                  :resolution [64 36] :to 0.5 :crf "not a number"})))))))

(defn- ffmpegs
  "The ffmpegs this process has running."
  []
  (filter #(str/ends-with? (.orElse (.command (.info ^ProcessHandle %)) "") "ffmpeg")
          (iterator-seq (.iterator (.descendants (ProcessHandle/current))))))

(deftest a-failed-render-leaves-no-ffmpeg-test
  (if-not (video/ffmpeg-available? "ffmpeg")
    (println "ffmpeg isn't installed: a-failed-render-leaves-no-ffmpeg-test skipped")
    (let [out (io/file (temp-dir) "show.mp4")
          render! #(sim/render-video! {:scene scene-file :recording @recorded :out (str out) :fps 10
                                       :resolution [64 36] :to 0.5})
          broken (fn [& _] (throw (ex-info "broken" {})))]
      (testing "when a frame fails"
        (with-redefs [render/frame-pipelined! broken]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken" (render!))))
        (is (empty? (ffmpegs))))
      (testing "when the renderer can't start"
        (with-redefs [render/renderer broken]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken" (render!))))
        (is (empty? (ffmpegs))))
      (testing "so the same file can be rendered again"
        (is (= 5 (render!)))
        (is (= 5 (frames out)))))))

(deftest the-last-job-isnt-lost-test
  ;; The producer puts its last job and ends just as a wait for one runs out
  (let [producer (promise)
        polls (atom 0)
        jobs (proxy [ArrayBlockingQueue] [3]
               (poll [_ _]
                 (if (= 1 (swap! polls inc))
                   (do (deliver producer nil) nil)
                   :last)))]
    (is (= :last (#'sim/next-job jobs producer))))
  (testing "a producer that ended without it is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stopped coming"
                          (#'sim/next-job (ArrayBlockingQueue. 3) (doto (promise) (deliver nil)))))))

(deftest encoders-test
  (if-not (video/ffmpeg-available? "ffmpeg")
    (println "ffmpeg isn't installed: encoders-test skipped")
    (let [out (io/file (temp-dir) "show.mp4")
          render! (fn [opts] (sim/render-video! (merge {:scene scene-file :recording @recorded :out (str out) :fps 10
                                                        :resolution [64 36] :to 0.5}
                                                       opts)))]
      (testing "x264 at another preset"
        (is (= 5 (render! {:preset "medium"})))
        (is (= 5 (frames out))))
      (testing "an encoder there isn't is refused, naming the ones there are"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No encoder :nope" (render! {:encoder :nope}))))
      (when (str/includes? (str/lower-case (System/getProperty "os.name")) "mac")
        (testing "macOS's hardware encoder"
          (is (= 5 (render! {:encoder :videotoolbox :resolution [192 108]})))
          (is (= 5 (frames out))))))))

