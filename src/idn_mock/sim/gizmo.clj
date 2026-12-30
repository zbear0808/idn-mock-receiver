(ns idn-mock.sim.gizmo
  "Taking hold of projectors in the camera's image: which one is under the
   mouse, and where a drag of so many pixels moves or aims it. Pure; pixels
   are the camera's :resolution's, from the top left."
  (:require [idn-mock.sim.optics :as optics]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private ^:const reach-px 12)

(defn pick
  "The projector whose marker is nearest to x, y, within reach, or nil."
  [camera projectors x y]
  (let [at (optics/projector camera)
        x (double x) y (double y)
        [d p] (reduce (fn [[best _ :as was] p]
                        (if-let [[px py depth] (at (:position p))]
                          (let [d (Math/hypot (- (double px) x) (- (double py) y))]
                            (if (and (pos? (double depth)) (< d (double best))) [d p] was))
                          was))
                      [Double/MAX_VALUE nil] projectors)]
    (when (<= (double d) reach-px) p)))

(defn- millimetres [v]
  (mapv #(/ (Math/round (* 1000.0 (double %))) 1000.0) v))

(defn move
  "position after a drag by dx, dy: in the plane through it that faces the
   camera, so it stays under the mouse."
  [camera position dx dy]
  (let [^doubles v (optics/view camera)
        [_ h] (:resolution camera)
        [_ _ depth] (optics/project camera position)
        k (/ (* 2.0 (double (or depth 1.0)) (Math/tan (/ (Math/toRadians (double (:fov-deg camera))) 2.0)))
             (double h))
        a (* k (double dx)) b (* -1.0 k (double dy))
        [x y z] position]
    (millimetres [(+ (double x) (* a (aget v 0)) (* b (aget v 1)))
                  (+ (double y) (* a (aget v 4)) (* b (aget v 5)))
                  (+ (double z) (* a (aget v 8)) (* b (aget v 9)))])))

(defn move-on-floor
  "position after the mouse went to x, y with the projector's marker there:
   at the height it has, where the line of sight meets it. As it was when
   the camera looks along the plane or away from it."
  [camera position x y]
  (let [^doubles v (optics/view camera)
        [w h] (:resolution camera)
        w (double w) h (double h)
        t (Math/tan (/ (Math/toRadians (double (:fov-deg camera))) 2.0))
        sx (* (- (/ (* 2.0 (double x)) w) 1.0) t (/ w h))
        sy (* (- 1.0 (/ (* 2.0 (double y)) h)) t)
        dir (fn ^double [i] (let [i (long i)] (- (+ (* sx (aget v (* 4 i))) (* sy (aget v (inc (* 4 i))))) (aget v (+ 2 (* 4 i))))))
        [cx cy cz] (:position camera)
        dy (double (dir 1))
        far (if (< (Math/abs dy) 1e-6) -1.0 (/ (- (double (second position)) (double cy)) dy))]
    (if (or (neg? far) (> far 500.0))
      position
      (millimetres [(+ (double cx) (* far (double (dir 0)))) (second position) (+ (double cz) (* far (double (dir 2))))]))))

(defn aim
  "rotation after a drag by dx, dy: a quarter of a degree a pixel, pan
   across and tilt up."
  [rotation dx dy]
  (let [turn (fn [a d] (/ (Math/round (* 100.0 (+ (double (or a 0)) (* 0.25 (double d))))) 100.0))]
    (-> rotation
        (update :pan turn dx)
        (update :tilt turn (- (double dy))))))
