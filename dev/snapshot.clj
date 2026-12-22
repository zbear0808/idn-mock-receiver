(ns snapshot
  "Open the viewer headless, stream laser-show frames into the mock, and save
   the window as a PNG, to see that it draws:
   clj -M:mac-arm:test:interop:dev -m snapshot out.png"
  (:require [idn-mock.receiver :as rx]
            [idn-mock.viewer :as viewer]
            [laser-show.animation.frame :as frame]
            [laser-show.idn.driver :as idn-driver]
            [laser-show.idn.output-config :as output-config])
  (:import [javafx.application Platform]
           [javafx.embed.swing SwingFXUtils]
           [javafx.stage Window]
           [javax.imageio ImageIO]))

(defn- shape
  "A laser-show Frame (the driver takes no vectors) of n points of f, in colour."
  [n f colour]
  (frame/from-vectors
   (into [[0.0 0.0 0.0 0.0 0.0]]
         (for [i (range (inc n))]
           (into (f (* 2 Math/PI (/ i (double n)))) colour)))))

(defn -main [& [path]]
  (let [r (rx/start!)
        close (viewer/show! r (fn []))
        {:keys [open send-frame! close!]} idn-driver/driver
        a (open {:host "127.0.0.1" :port (:port r) :channel-id 0 :service-id 1
                 :output-config output-config/default-config} {:id :a :scan-rate 30000 :fps 60})
        b (open {:host "127.0.0.1" :port (:port r) :channel-id 1 :service-id 1
                 :output-config output-config/default-config} {:id :b :scan-rate 30000 :fps 60})
        star (shape 200 (fn [t] [(* 0.8 (Math/cos t) (+ 0.6 (* 0.4 (Math/cos (* 5 t)))))
                                 (* 0.8 (Math/sin t) (+ 0.6 (* 0.4 (Math/cos (* 5 t)))))])
                    [1.0 0.2 0.2])
        lissajous (shape 300 (fn [t] [(* 0.8 (Math/sin (* 3 t))) (* 0.8 (Math/sin (* 2 t)))]) [0.1 0.6 1.0])]
    (dotimes [_ 30]
      ;; The engine's per-frame ctx; the IDN driver doesn't read it
      (send-frame! a star {})
      (send-frame! b lissajous {})
      (Thread/sleep 16))
    (Thread/sleep 300)
    (let [done (promise)]
      (Platform/runLater
       #(let [^Window w (first (Window/getWindows))
              img (.snapshot (.getScene w) nil)]
          (ImageIO/write (SwingFXUtils/fromFXImage img nil) "png" (java.io.File. ^String path))
          (deliver done true)))
      (deref done 5000 nil))
    (close! a) (close! b) (close) (rx/stop! r)
    (println "wrote" path)
    (System/exit 0)))
