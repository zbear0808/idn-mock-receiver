(ns snapshot
  "Open the viewer headless, stream laser-show frames into the mock, and save
   the window as a PNG, to see that it draws:
   clj -M:<platform>:test:interop:dev:snapshot out.png"
  (:require [clojure.java.io :as io]
            [idn-mock.fx :as ui]
            [idn-mock.receiver :as rx]
            [idn-mock.viewer :as viewer]
            [laser-show.animation.frame :as frame]
            [laser-show.idn.driver :as idn-driver]
            [laser-show.idn.output-config :as output-config])
  (:import [javafx.embed.swing SwingFXUtils]
           [javafx.scene Scene]
           [javax.imageio ImageIO]))

(defn- shape
  "A laser-show Frame (the driver takes no vectors) of n points of f, in colour."
  [n f colour]
  (frame/from-vectors
   (into [[0.0 0.0 0.0 0.0 0.0]]
         (for [i (range (inc n))]
           (into (f (* 2 Math/PI (/ i (double n)))) colour)))))

(defn- drawn?
  "Are both channels' beams on their canvases?"
  []
  (let [canvases (vals (dissoc (ui/canvases) nil))]
    (and (= 2 (count canvases)) (every? #(< 100 (ui/coloured-pixels %)) canvases))))

(defn -main [& [path]]
  (let [r (rx/start!)
        close (viewer/show! r (fn []))
        {:keys [open send-frame! close!]} idn-driver/driver
        connect (fn [channel id]
                  (open {:host "127.0.0.1" :port (:port r) :channel-id channel :service-id 1
                         :output-config output-config/default-config} {:id id :scan-rate 30000 :fps 60}))
        a (connect 0 :a)
        b (connect 1 :b)
        star (shape 200 (fn [t] [(* 0.8 (Math/cos t) (+ 0.6 (* 0.4 (Math/cos (* 5 t)))))
                                 (* 0.8 (Math/sin t) (+ 0.6 (* 0.4 (Math/cos (* 5 t)))))])
                    [1.0 0.2 0.2])
        lissajous (shape 300 (fn [t] [(* 0.8 (Math/sin (* 3 t))) (* 0.8 (Math/sin (* 2 t)))]) [0.1 0.6 1.0])
        ;; Until the window has drawn them: a channel that stops goes dark
        sending (future
                  (while (not (Thread/interrupted))
                    ;; The engine's per-frame ctx; the IDN driver doesn't read it
                    (send-frame! a star {})
                    (send-frame! b lissajous {})
                    (Thread/sleep 16)))
        ok? (boolean (rx/wait-for! drawn? 30000))]
    (when ok?
      (let [stage (ui/stage)
            img (ui/fx! #(.snapshot ^Scene (.getScene stage) nil))]
        (ImageIO/write (SwingFXUtils/fromFXImage img nil) "png" (io/file path))))
    (future-cancel sending)
    (close! a) (close! b) (close) (rx/stop! r)
    (println (if ok? (str "wrote " path) "The window didn't draw both channels within 30 s: nothing written"))
    (System/exit (if ok? 0 1))))
