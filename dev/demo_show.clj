(ns demo-show
  "A show to record and render without laser-show: patterns streamed to the
   units a scene names, as one sender with a connection to each unit, 30k
   points a second, 60 frames a second.

     clj -M:<platform>:run --host 127.0.0.1 --scene docs/scenes/example.edn --record show.idnrec
     clj -M:demo docs/scenes/example.edn 10      # seconds; another terminal
     clj -M:<platform>:sim render --scene docs/scenes/example.edn --recording show.idnrec --out show.mp4

   Not a test: the frames come from idn-mock.packets, which builds them from
   literal octets as the spec lays them out."
  (:require [idn-mock.packets :as p]
            [idn-mock.sim.scene :as scene]
            [idn-mock.units :as units])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]))

(def ^:private pps 30000)
(def ^:private fps 60)
(def ^:private per-frame (quot pps fps))

(defn- hold
  "n samples at x, y in colour c, after a dark move there."
  [n x y c]
  (into [(into [x y] [0 0 0])] (repeat n (into [x y] c))))

(defn- fan
  "k beams across the scan, swinging with t."
  [t k c]
  (let [n (quot per-frame k)]
    (vec (mapcat (fn [i]
                   (let [x (+ (* 0.7 (- (/ (* 2.0 i) (dec k)) 1.0)) (* 0.25 (Math/sin (* 1.3 t))))]
                     (hold (dec n) (max -1.0 (min 1.0 x)) (+ 0.15 (* 0.1 (Math/sin (* 2.1 t)))) c)))
                 (range k)))))

(defn- cone
  "A circle: a cone in the haze, breathing with t."
  [t c]
  (let [r (+ 0.15 (* 0.1 (Math/sin (* 1.7 t))))]
    (into [[r 0.2 0 0 0]]
          (for [i (range per-frame)]
            (let [a (* 2 Math/PI (/ i (double (dec per-frame))))]
              (into [(* r (Math/cos a)) (+ 0.2 (* r (Math/sin a)))] c))))))

(defn- sheet
  "A line across, rising and falling: a sheet of light."
  [t c]
  (let [y (* 0.4 (Math/sin (* 0.9 t)))]
    ;; The start point is where the first lit sample is: the segment to that
    ;; sample has its colour (Stream §6.2)
    (into [[0.6 y 0 0 0]]
          (for [i (range per-frame)]
            (let [u (/ i (double (dec per-frame)))
                  x (- (* 1.2 (Math/abs (- (* 2 u) 1.0))) 0.6)]
              (into [x y] c))))))

(def ^:private colours [[1.0 0.1 0.05] [0.1 1.0 0.2] [0.2 0.4 1.0] [1.0 0.8 0.1]])

(defn- pattern [t i]
  (let [c (colours (mod i (count colours)))]
    (case (long (mod (quot (long t) 3) 3))
      0 (fan t 5 c)
      1 (cone (+ t i) c)
      2 (sheet (+ t (* 0.5 i)) c))))

(defn -main [& [scene-file seconds host]]
  (let [s (scene/read-scene (or scene-file "docs/scenes/example.edn"))
        ports (mapv :port (units/plan (scene/unit-specs s) {:port 7255}))
        addr (InetAddress/getByName (or host "127.0.0.1"))
        units-by-name (zipmap (map :name (scene/unit-specs s)) ports)
        targets (mapv (fn [pr] [(units-by-name (get-in pr [:unit :name])) (get-in pr [:unit :service])]) (:projectors s))
        sockets (into {} (for [port (distinct (map first targets))] [port (DatagramSocket.)]))
        seqs (atom {})
        frames (* fps (long (or (some-> seconds parse-long) 10)))
        start (System/nanoTime)]
    (println "Streaming to" (pr-str (distinct (map first targets))) "for" (quot frames fps) "s")
    (dotimes [k frames]
      (let [t (/ k (double fps))]
        (doseq [[i [port svc]] (map-indexed vector targets)]
          (let [sq (get (swap! seqs update port (fnil inc 0)) port)
                pts (mapv (fn [[x y r g b]] [x y r g b]) (pattern t i))
                ^bytes b (p/packet 0x40 sq (p/message {:channel (dec svc) :ts (long (* t 1e6)) :duration (quot 1000000 fps)
                                                       :config {:service svc}
                                                       :data (p/frame-samples (map p/raw pts))}))]
            (.send ^DatagramSocket (sockets port) (DatagramPacket. b (alength b) addr (int port))))))
      ;; Paced by the clock: frame k goes out at k/fps
      (let [due (+ start (long (/ (* 1e9 (inc k)) fps)))
            wait (- due (System/nanoTime))]
        (when (pos? wait) (Thread/sleep (quot wait 1000000) (int (mod wait 1000000))))))
    (run! #(.close ^DatagramSocket %) (vals sockets))
    (println "Done")))
