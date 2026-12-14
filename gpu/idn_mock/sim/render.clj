(ns idn-mock.sim.render
  "Beams in haze on the GPU (beams.wgsl), to an 8-bit frame.

   A renderer owns a WebGPU device and a thread of its own: jWebGPU's
   descriptors are process-wide, so every call into it comes from that one
   thread (idn-mock.gpu), and the callers' threads (the video writer, the
   preview's) hand it work and wait.

   Light adds up in an rgba32float target (float32-blendable): the spike
   found rgba16float losing light where beams stack (docs/plans/simulator/
   02-gpu-spike.md). A GPU without that feature is refused for now.

   Wide sweeps at half size (:lowres-sweep-px): nearly all of a big rig's
   fragments are sweeps', overlapping a hundred deep (09-performance.md).
   Adjacent sweeps add up to a wash of light that a quarter of the pixels
   draw nearly as well, into a second target the tone map and the bloom add
   back, bilinear: twice the frames a second for a softer edge where a
   sweep's light starts or stops. Still beams, steps and sweeps narrow from
   end to end stay at full size, sharp.

   Exposure: the light of a step is in joules. A beam's pixel value is
   scaled by exposure-per-watt / shutter seconds, so a camera's :exposure
   1.0 shows a still 1 W beam near full brightness at ten-odd metres in the
   default haze, whatever the shutter."
  (:require [clojure.java.io :as io]
            [idn-mock.gpu :as gpu]
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.light :as light]
            [idn-mock.sim.optics :as optics])
  (:import [com.github.xpenatan.webgpu WGPUBuffer WGPUComputePassEncoder WGPUIndexFormat WGPURenderPassEncoder]
           [java.nio ByteBuffer]
           [java.util.concurrent Callable ExecutorService Executors ExecutionException ThreadFactory]))

(set! *warn-on-reflection* true)

(def ^:const exposure-per-watt
  ;; Chosen by eye on docs/scenes/example.edn: a still 1 W beam ~15 m from
  ;; the camera comes out bright but not white
  4000.0)

(def ^:private frame-octets 240)
(def ^:private projector-octets 80)
(def ^:private step-octets
  ;; beams.wgsl's Step
  48)
(def ^:private strip-octets
  ;; beams.wgsl's StripStep
  128)

(defn- on-gpu
  "(f) on the renderer's thread; its value, or what it threw."
  [{:keys [^ExecutorService executor]} f]
  (try
    (.get (.submit executor ^Callable f))
    (catch ExecutionException e (throw (or (.getCause e) e)))))

(defn- shader-source [file]
  (slurp (or (io/resource (str "idn_mock/sim/" file))
             (throw (ex-info (str "no shader " file " on the classpath") {:file file})))))

(defn- make-steps-buffer [ctx {:keys [bgl frame-buffer low-frame-buffer projector-buffer noise-view noise-sampler]} capacity strip-capacity]
  (let [b (gpu/buffer ctx "steps" (* (long capacity) step-octets) #{:storage :copy-dst})
        sb (gpu/buffer ctx "strips" (* (long strip-capacity) strip-octets) #{:storage :copy-dst})
        group (fn [label frame] (gpu/bind-group ctx label bgl [{:binding 0 :buffer frame}
                                                               {:binding 1 :buffer b}
                                                               {:binding 2 :buffer projector-buffer}
                                                               {:binding 3 :view noise-view}
                                                               {:binding 4 :sampler noise-sampler}
                                                               {:binding 5 :buffer sb}]))]
    {:steps-buffer b
     :capacity capacity
     :strips-buffer sb
     :strip-capacity strip-capacity
     :group (group "beams" frame-buffer)
     ;; The same steps seen by the half-size pass, with its own Frame
     :low-group (group "beams half size" low-frame-buffer)}))

(def ^:private noise-size
  ;; Texels each way of noise.wgsl's texture (its SIZE)
  128)

(defn- noise-texture
  "The haze's tiling noise (noise.wgsl), made on the GPU once."
  [ctx]
  (let [n (long noise-size)
        row (* 2 n)
        ^WGPUBuffer b (gpu/buffer ctx "noise texels" (* row n n) #{:storage :copy-src})
        t (gpu/texture ctx "noise" n n :r16float #{:texture-binding :copy-dst} :depth n)
        module (gpu/shader ctx "noise.wgsl" (shader-source "noise.wgsl"))
        bgl (gpu/bind-group-layout ctx "noise" [{:binding 0 :visibility #{:compute} :buffer :storage}])
        pipeline (gpu/compute-pipeline ctx {:label "noise" :module module :layout (gpu/pipeline-layout ctx "noise" [bgl])})
        group (gpu/bind-group ctx "noise" bgl [{:binding 0 :buffer b}])]
    (gpu/submit! ctx (fn [encoder]
                       (gpu/compute-pass! encoder {}
                                          (fn [^WGPUComputePassEncoder pass]
                                            (.setPipeline pass pipeline)
                                            (.setBindGroup pass 0 group)
                                            ;; jWebGPU spells dispatchWorkgroups so
                                            (.setDispatchWorkgroups pass (int (quot (quot n 2) 64)) (int n) (int n))))
                       (gpu/copy-buffer-to-texture! encoder b t n n n row)))
    ;; Released, not destroyed: the copy may still be running, and wgpu
    ;; frees them once it's done
    (.release b)
    (gpu/release! group pipeline bgl module)
    t))

(defn- low-size
  "The half-size target's width and height, or nil when it's off. Rounded
   up: an odd size's half pixels are a little off square (by 1 in the
   width), and a sweep on the edge of :lowres-sweep-px might land in both
   passes or neither, as the two no longer differ by exactly 2x."
  [{:keys [width height lowres-sweep-px]}]
  (when (and lowres-sweep-px (pos? (double lowres-sweep-px)))
    [(quot (inc (long width)) 2) (quot (inc (long height)) 2)]))

(def ^:private max-pieces
  ;; beams.wgsl's vs_pieces takes at most this many
  64)

(defn- piece-indices
  "vs_pieces' index buffer: piece p is two triangles over the corners of
   knots p and p + 1 (vertex 2 j + side), so a knot's corners are shaded
   once for the two pieces they join. The corners are in vs_main's order
   (beams.wgsl's bit masks)."
  ^ByteBuffer []
  (let [b (gpu/direct-buffer (* 6 2 (long max-pieces)))]
    (dotimes [p max-pieces]
      (doseq [[cx cy] [[0 0] [1 0] [0 1] [0 1] [1 0] [1 1]]]
        (.putShort b (short (+ (* 2 (+ p cx)) cy)))))
    (.flip b)))

(defn- strip-indices
  "vs_strips' index buffer: a fan from vertex 0 (the hub) around the ring
   1..8 and back to 1 (beams.wgsl, vs_strips)."
  ^ByteBuffer []
  (let [b (gpu/direct-buffer 48)]
    (doseq [k (range 1 9)]
      (doseq [i [0 k (inc (mod k 8))]]
        (.putShort b (short i))))
    (.flip b)))

(defn- setup [{:keys [width height max-projectors format] :as opts}]
  (let [ctx (gpu/open)
        _ (when-not (gpu/has-feature? ctx :float32-blendable)
            (gpu/close ctx)
            (throw (ex-info "This GPU can't blend rgba32float (float32-blendable): the renderer needs it"
                            {:info (:info ctx)})))
        module (gpu/shader ctx "beams.wgsl" (shader-source "beams.wgsl"))
        bgl (gpu/bind-group-layout ctx "beams" [{:binding 0 :visibility #{:vertex :fragment} :buffer :uniform}
                                                {:binding 1 :visibility #{:vertex} :buffer :read-only-storage}
                                                {:binding 2 :visibility #{:vertex} :buffer :read-only-storage}
                                                {:binding 3 :visibility #{:vertex :fragment} :texture :float :dimension :3d}
                                                {:binding 4 :visibility #{:vertex :fragment} :sampler :filtering}
                                                {:binding 5 :visibility #{:vertex} :buffer :read-only-storage}])
        noise (noise-texture ctx)
        hdr (gpu/texture ctx "light" width height :rgba32float #{:render-attachment :texture-binding :copy-src})
        [lw lh] (or (low-size opts) [1 1])
        ;; Off, it's a texel the passes that add it find dark (WebGPU zeroes
        ;; new textures): one binding layout either way
        low (gpu/texture ctx "light, half size" lw lh :rgba32float #{:render-attachment :texture-binding :copy-src})
        low-view (gpu/view ctx low)
        ldr (gpu/texture ctx "frame" width height format #{:render-attachment :copy-src})
        tone-module (gpu/shader ctx "tonemap.wgsl" (shader-source "tonemap.wgsl"))
        tone-bgl (gpu/bind-group-layout ctx "tonemap" [{:binding 0 :visibility #{:fragment} :texture :unfilterable-float}
                                                       {:binding 1 :visibility #{:fragment} :buffer :uniform}
                                                       {:binding 2 :visibility #{:fragment} :texture :unfilterable-float}
                                                       {:binding 3 :visibility #{:fragment} :texture :unfilterable-float}])
        tone-params (gpu/buffer ctx "tonemap params" 16 #{:uniform :copy-dst})
        hdr-view (gpu/view ctx hdr)
        ;; Bloom: a quarter of the size, blurred one way into b, back into a
        qw (max 1 (quot (long width) 4)) qh (max 1 (quot (long height) 4))
        glow-a (gpu/texture ctx "glow a" qw qh :rgba16float #{:render-attachment :texture-binding})
        glow-b (gpu/texture ctx "glow b" qw qh :rgba16float #{:render-attachment :texture-binding})
        glow-a-view (gpu/view ctx glow-a)
        glow-b-view (gpu/view ctx glow-b)
        bloom-module (gpu/shader ctx "bloom.wgsl" (shader-source "bloom.wgsl"))
        bloom-bgl (gpu/bind-group-layout ctx "bloom" [{:binding 0 :visibility #{:fragment} :texture :unfilterable-float}])
        bloom-layout (gpu/pipeline-layout ctx "bloom" [bloom-bgl])
        ;; The first pass reads the half-size light too
        down-bgl (gpu/bind-group-layout ctx "bloom down" [{:binding 0 :visibility #{:fragment} :texture :unfilterable-float}
                                                          {:binding 1 :visibility #{:fragment} :texture :unfilterable-float}])
        bloom-pipeline (fn [entry layout] (gpu/render-pipeline ctx {:label (str "bloom " entry) :module bloom-module
                                                                    :layout layout :fragment entry
                                                                    :targets [{:format :rgba16float}]}))
        st {:ctx ctx :opts opts
            :bgl bgl
            :noise noise
            :noise-view (gpu/view ctx noise :dimension :3d)
            :noise-sampler (gpu/sampler ctx "noise")
            :frame-buffer (gpu/buffer ctx "frame" frame-octets #{:uniform :copy-dst})
            :low-frame-buffer (gpu/buffer ctx "frame, half size" frame-octets #{:uniform :copy-dst})
            :low low :low-view low-view
            :projector-buffer (gpu/buffer ctx "projectors" (* (long max-projectors) projector-octets) #{:storage :copy-dst})
            :pipeline (gpu/render-pipeline ctx {:label "beams" :module module
                                                :layout (gpu/pipeline-layout ctx "beams" [bgl])
                                                :targets [{:format :rgba32float :blend :additive}]})
            :pipeline-pieces (gpu/render-pipeline ctx {:label "beams in pieces" :module module
                                                       :layout (gpu/pipeline-layout ctx "beams in pieces" [bgl])
                                                       :vertex "vs_pieces" :fragment "fs_pieces"
                                                       :targets [{:format :rgba32float :blend :additive}]})
            ;; The sweeps vs_pieces leaves out, shaded as without pieces
            :pipeline-fans (gpu/render-pipeline ctx {:label "beams fanning out" :module module
                                                     :layout (gpu/pipeline-layout ctx "beams fanning out" [bgl])
                                                     :vertex "vs_fans"
                                                     :targets [{:format :rgba32float :blend :additive}]})
            :piece-indices (let [b (gpu/buffer ctx "piece indices" (* 12 (long max-pieces)) #{:index :copy-dst})]
                             (gpu/write-buffer! ctx b 0 (piece-indices))
                             b)
            ;; Runs of sweeps as strips (:strips?), shaded per pixel
            :pipeline-strips (gpu/render-pipeline ctx {:label "strips" :module module
                                                       :layout (gpu/pipeline-layout ctx "strips" [bgl])
                                                       :vertex "vs_strips" :fragment "fs_strips"
                                                       :targets [{:format :rgba32float :blend :additive}]})
            :strip-indices (let [b (gpu/buffer ctx "strip indices" 48 #{:index :copy-dst})]
                             (gpu/write-buffer! ctx b 0 (strip-indices))
                             b)
            :hdr hdr :hdr-view hdr-view
            :ldr ldr :ldr-view (gpu/view ctx ldr)
            :tone-params tone-params
            :tone-group (gpu/bind-group ctx "tonemap" tone-bgl [{:binding 0 :view hdr-view} {:binding 1 :buffer tone-params}
                                                                {:binding 2 :view glow-a-view} {:binding 3 :view low-view}])
            :bloom [{:pipeline (bloom-pipeline "fs_down" (gpu/pipeline-layout ctx "bloom down" [down-bgl])) :target glow-a-view
                     :group (gpu/bind-group ctx "bloom down" down-bgl [{:binding 0 :view hdr-view} {:binding 1 :view low-view}])}
                    {:pipeline (bloom-pipeline "fs_blur_h" bloom-layout) :target glow-b-view
                     :group (gpu/bind-group ctx "bloom h" bloom-bgl [{:binding 0 :view glow-a-view}])}
                    {:pipeline (bloom-pipeline "fs_blur_v" bloom-layout) :target glow-a-view
                     :group (gpu/bind-group ctx "bloom v" bloom-bgl [{:binding 0 :view glow-b-view}])}]
            :tone-pipeline (gpu/render-pipeline ctx {:label "tonemap" :module tone-module
                                                     :layout (gpu/pipeline-layout ctx "tonemap" [tone-bgl])
                                                     :targets [{:format format}]})
            :ldr-row (gpu/padded-row (* (long width) 4))}
        st (assoc st
                  :ldr-readback (gpu/buffer ctx "frame read-back" (* (long (:ldr-row st)) (long height)) #{:map-read :copy-dst})
                  ;; frame-pipelined!'s second, for the frame in flight
                  :ldr-readback-b (gpu/buffer ctx "frame read-back b" (* (long (:ldr-row st)) (long height)) #{:map-read :copy-dst})
                  :ldr-out (gpu/direct-buffer (* (long (:ldr-row st)) (long height))))]
    (merge st (make-steps-buffer ctx st 65536 1024))))

(defn renderer
  "A renderer for frames of width x height. opts: :max-projectors (64),
   :format of the frames, :rgba8unorm (the default) or :bgra8unorm (what
   JavaFX's images take), :timeout-ms how long a frame may take on the GPU
   before it's given up (10 s: live, a frame that slow is a hang; offline,
   a big rig's 1080p frame can take longer), :lowres-sweep-px the width
   (pixels, where its end lines are farthest apart) past which a sweep is
   drawn at half size (6; nil or 0 draws everything at full size),
   :along-pieces K: what changes along each beam (the haze's density, the
   phase function, transmittance, sigma) worked out at the ends of K
   pieces of it and interpolated, not at every pixel (beams.wgsl,
   vs_pieces): 1.4 to 1.6x faster at 16, within a few percent of the light
   (09-performance.md). nil or 0 (the default) works it out at every
   pixel. A job's own :along-pieces overrides it. The two together: each
   pass, full size and half, draws its sweeps in pieces and the ones
   fanning out per pixel, those at full size; as fast as the half size
   alone at 1080p, slower at 540p, closer to the per-pixel frame near the
   lens (09-performance.md, Both approximations). :strips? true draws runs
   of a projector's sweeps that continue each other as strips, without the
   margins between them (beams.wgsl, vs_strips; not with a rolling
   shutter), per pixel whatever :along-pieces; a job's own :strips?
   overrides it."
  [{:keys [width height] :as opts}]
  (let [executor (Executors/newSingleThreadExecutor
                  (reify ThreadFactory
                    (newThread [_ r] (doto (Thread. r "idn-mock-gpu") (.setDaemon true)))))
        r {:executor executor :width width :height height}
        st (try (on-gpu r #(setup (merge {:max-projectors 64 :format :rgba8unorm :timeout-ms 10000 :lowres-sweep-px 6.0} opts)))
                (catch Throwable t (.shutdownNow executor) (throw t)))]
    (assoc r :state (atom st) :info (get-in st [:ctx :info]))))

(defn close!
  [{:keys [^ExecutorService executor state] :as r}]
  (on-gpu r #(gpu/close (:ctx @state)))
  (.shutdown executor))

;; Uploads

(defn- put-floats! [^ByteBuffer b xs]
  (doseq [x xs] (.putFloat b (float x))))

(defn- view-proj
  "The camera's projection times its view, column-major."
  ^doubles [camera]
  (let [v (optics/view camera) p (optics/projection camera)
        m (double-array 16)]
    (dotimes [c 4]
      (dotimes [r 4]
        (aset m (+ (* 4 c) r)
              (double (reduce + (for [k (range 4)] (* (aget ^doubles p (+ (* 4 k) r)) (aget ^doubles v (+ (* 4 c) k)))))))))
    m))

(defn- frame-uniform
  "The Frame struct of beams.wgsl for camera, haze, a shutter of shutter-s
   seconds (its rolling sweep rolling-s), time-s into the film, drawn into
   a target of size [vw vh] (the camera's resolution, or the half size),
   with sweeps wider than wide-px (full-size pixels) drawn when mode is 1,
   the rest when -1, all when 0; the outline cut into pieces along the
   beam (0: not)."
  ^ByteBuffer [{:keys [position look-at fov-deg resolution exposure] :as camera} haze shutter-s rolling-s time-s
               {[vw vh] :size :keys [wide-px mode pieces]}]
  (let [[w h] resolution
        [vw vh] (if vw [vw vh] [w h])
        ;; Full-size pixels per pass pixel, upright. The light scales by its
        ;; inverse: beams.wgsl spreads a beam's light across it so that it
        ;; adds up to one pixel's worth, so at half size a pixel holds twice
        ;; the light, and covers four of the image's (light per pixel along
        ;; the line being the same): a half to put the total back
        scale (/ (double h) (double vh))
        b (gpu/direct-buffer frame-octets)
        vp (view-proj camera)
        f (let [[x y z] (map - look-at position) n (Math/sqrt (+ (* x x) (* y y) (* z z)))] [(/ x n) (/ y n) (/ z n)])
        right (let [[fx _ fz] f n (Math/hypot fx fz)] [(/ (- fz) n) 0.0 (/ fx n)])
        up (let [[rx ry rz] right [fx fy fz] f]
             [(- (* ry fz) (* rz fy)) (- (* rz fx) (* rx fz)) (- (* rx fy) (* ry fx))])
        tan-half (Math/tan (/ (Math/toRadians (double fov-deg)) 2.0))
        aspect (/ (double w) (double h))
        [x0 y0 z0] (get-in haze [:box :min])
        [x1 y1 z1] (get-in haze [:box :max])
        density (double (:density haze))]
    (put-floats! b vp)
    (put-floats! b (concat position [(or pieces 0)]))
    (put-floats! b (conj right (* tan-half aspect)))
    (put-floats! b (conj up tan-half))
    (put-floats! b (conj f scale))
    (put-floats! b [x0 y0 z0 0 x1 y1 z1 0])
    (put-floats! b [vw vh (/ (* 2.0 tan-half) (double vh)) (/ (* exposure-per-watt (double exposure)) (double shutter-s) scale)])
    (put-floats! b [density (/ density (double (:albedo haze))) (:anisotropy haze) (:back-scatter haze)])
    (let [{:keys [amount scale-m seed drift-m-s]} (:noise haze)]
      ;; The seed moves the noise along a diagonal: another haze, the same
      ;; one for the same seed. Within the texture's period (16 cells), so
      ;; the shader's coordinates stay small
      (put-floats! b [amount (/ 1.0 (double scale-m)) (mod (* 101.37 (double (mod (long seed) 1000))) 16.0) time-s])
      (put-floats! b (concat drift-m-s [(:falloff-m haze)])))
    (put-floats! b [shutter-s rolling-s (/ (double (or wide-px 0.0)) scale) (or mode 0)])
    (.flip b)))

(defn- projectors-uniform ^ByteBuffer [projectors]
  (let [b (gpu/direct-buffer (* (max 1 (count projectors)) projector-octets))]
    (doseq [{:keys [origin beam wavelength-nm]} projectors]
      (put-floats! b (concat origin [(/ (double (:diameter-mm beam 4)) 1000.0)
                                     (/ (double (:divergence-mrad beam 1)) 1000.0) 0 0 0]))
      (let [m (light/colour-matrix (or wavelength-nm {:r 638 :g 532 :b 460}))]
        (doseq [j (range 3)]
          (put-floats! b (concat (subvec m (* 3 j) (* 3 (inc j))) [0])))))
    (when (empty? projectors) (put-floats! b (repeat 20 0)))
    (.flip b)))

(defn- row-cell
  "Which rows' shutter windows a step at t (s from the window's start) falls
   in, as a number: steps with the same one are drawn in the same rows
   (beams.wgsl: row y is open over [(y + 0.5) / height * rolling, that +
   shutter)). With no rolling shutter every row is open over the whole
   window."
  ^long [^double t ^double rolling ^double shutter ^long height]
  (if (<= rolling 0.0)
    0
    (let [opened (fn ^long [^double t] (Math/max 0 (Math/min height (inc (long (Math/floor (- (/ (* t height) rolling) 0.5)))))))]
      ;; Rows opened by t, less those closed by then
      (+ (* (opened t) (inc height)) (opened (- t shutter))))))

(def ^:private sweep-floats
  ;; beams.wgsl's Step: dir t, light projector, dir1 duration
  12)

(def ^:private max-sweep
  ;; Steps in one sweep at most: beams/steps cuts them 0.75 px apart, so a
  ;; sweep turns through a dozen pixels, and the linear sweep the shader
  ;; integrates stays within a fraction of a pixel of the beam's path
  16)

(defn- sweepable?
  "Can step k (of the 8-float steps in a) extend the sweep of n steps from
   step i? The same light each, evenly spaced in time, and every direction
   within a fifth of a step's turn of the line from step i's to step k's,
   so that the beam turned steadily."
  [^floats a ^long i ^long n ^long k]
  (let [per 8
        si (* i per) sk (* k per) sl (* (+ i (dec n)) per)
        same (fn [^long o] (let [x (aget a (+ si o)) y (aget a (+ sk o))]
                             (<= (Math/abs (- x y)) (* 1e-5 (Math/max (Math/abs x) (Math/abs y))))))
        dt (if (> n 1) (- (aget a (+ si per 3)) (aget a (+ si 3))) (- (aget a (+ sk 3)) (aget a (+ si 3))))
        gap (- (aget a (+ sk 3)) (aget a (+ sl 3)))
        m (double (- k i))
        vx (/ (- (aget a sk) (aget a si)) m)
        vy (/ (- (aget a (+ sk 1)) (aget a (+ si 1))) m)
        vz (/ (- (aget a (+ sk 2)) (aget a (+ si 2))) m)
        turn (Math/sqrt (+ (* vx vx) (* vy vy) (* vz vz)))
        tol (* 0.2 turn)]
    (and (< n (long max-sweep))
         (same 4) (same 5) (same 6)
         (pos? dt) (<= (Math/abs (- gap dt)) (* 1e-3 dt))
         (pos? turn)
         (loop [j 1]
           (or (> j n)
               (let [sj (* (+ i j) per)
                     ex (- (aget a sj) (+ (aget a si) (* j vx)))
                     ey (- (aget a (+ sj 1)) (+ (aget a (+ si 1)) (* j vy)))
                     ez (- (aget a (+ sj 2)) (+ (aget a (+ si 2)) (* j vz)))]
                 (and (<= (Math/sqrt (+ (* ex ex) (* ey ey) (* ez ez))) tol)
                      (recur (inc j)))))))))

;; Strips: runs of sweeps drawn without margins between them

(def ^:private strip-floats
  ;; beams.wgsl's StripStep: a Step, its join, the strip's first direction
  ;; and which side of its plane the sweep is on, its last direction and
  ;; the first sweep's density, the strip's light before and after it, the
  ;; densities next to it and at the last sweep
  32)

(def ^:private ^:const fan-cos
  ;; beams.wgsl's FAN: a sweep whose planes are farther apart fans out
  ;; past the lens, and is drawn as it is
  0.99619)

(def ^:private ^:const max-strip-turn
  ;; The most a strip's planes turn about the camera's line to the
  ;; projector (radians): its ends' distances from a pixel stay sines of
  ;; under a radian, nothing turning back
  1.0)

(def ^:private ^:const max-strip
  ;; Sweeps a strip at most
  256)

(defn- plane!
  "The unit normal of the plane through the camera and the beam along d
   (3 floats of a from offset k) into dst, w being the camera less the
   projector's origin; the normal's length before."
  ^double [^doubles w ^floats a ^long k ^doubles dst]
  (let [dx (aget a k) dy (aget a (+ k 1)) dz (aget a (+ k 2))
        wx (aget w 0) wy (aget w 1) wz (aget w 2)
        mx (- (* wy dz) (* wz dy)) my (- (* wz dx) (* wx dz)) mz (- (* wx dy) (* wy dx))
        len (Math/sqrt (+ (* mx mx) (* my my) (* mz mz)))
        s (if (> len 1e-12) (/ 1.0 len) 0.0)]
    (aset dst 0 (* mx s)) (aset dst 1 (* my s)) (aset dst 2 (* mz s))
    len))

(defn- turn-sin
  "The sine of the angle from unit normal a to b, about the unit w both
   are square to."
  ^double [^doubles a ^doubles b ^doubles w]
  (+ (* (aget w 0) (- (* (aget a 1) (aget b 2)) (* (aget a 2) (aget b 1))))
     (* (aget w 1) (- (* (aget a 2) (aget b 0)) (* (aget a 0) (aget b 2))))
     (* (aget w 2) (- (* (aget a 0) (aget b 1)) (* (aget a 1) (aget b 0))))))

(defn- dot3 ^double [^doubles a ^doubles b]
  (+ (* (aget a 0) (aget b 0)) (* (aget a 1) (aget b 1)) (* (aget a 2) (aget b 2))))

(defn- slab-lo ^double [^double o ^double d ^double lo ^double hi]
  ;; As beams.wgsl's box_span: a direction within 1e-9 of square is 1e-9
  (let [inv (/ 1.0 (if (< (Math/abs d) 1e-9) 1e-9 d))]
    (Math/min (* (- lo o) inv) (* (- hi o) inv))))

(defn- slab-hi ^double [^double o ^double d ^double lo ^double hi]
  (let [inv (/ 1.0 (if (< (Math/abs d) 1e-9) 1e-9 d))]
    (Math/max (* (- lo o) inv) (* (- hi o) inv))))

(defn- clip-w
  "The clip w of the point r along d (3 floats of a from k) from sc's
   origin (line-ok?)."
  ^double [^doubles sc ^floats a ^long k ^double r]
  (+ (* (aget sc 12) (+ (aget sc 0) (* r (aget a k))))
     (* (aget sc 16) (+ (aget sc 1) (* r (aget a (+ k 1)))))
     (* (aget sc 20) (+ (aget sc 2) (* r (aget a (+ k 2)))))
     (aget sc 24)))

(defn- line-ok?
  "Does the beam along d (3 floats of a from offset k) have a line on the
   image as beams.wgsl's line_of finds one, with room to spare: through the
   haze box and not all behind the camera. sc: the projector's origin, the
   box's corners, whether every beam has one (sc[9] 1) and the camera's
   view-projection, 25 doubles."
  [^doubles sc ^floats a ^long k]
  (or (== 1.0 (aget sc 9))
      (let [near (Math/max (Math/max (slab-lo (aget sc 0) (aget a k) (aget sc 3) (aget sc 6))
                                 (slab-lo (aget sc 1) (aget a (+ k 1)) (aget sc 4) (aget sc 7)))
                       (Math/max (slab-lo (aget sc 2) (aget a (+ k 2)) (aget sc 5) (aget sc 8)) 0.0))
        far (Math/min (Math/min (slab-hi (aget sc 0) (aget a k) (aget sc 3) (aget sc 6))
                                (slab-hi (aget sc 1) (aget a (+ k 1)) (aget sc 4) (aget sc 7)))
                      (slab-hi (aget sc 2) (aget a (+ k 2)) (aget sc 5) (aget sc 8)))]
        (and (> far (+ near 1e-3))
             (> (Math/max (clip-w sc a k near) (clip-w sc a k far)) 0.1)))))

(defn- turn-of
  "The length of sweep o's turn (out from offset o: dir, then dir1 8 on)."
  ^double [^floats out ^long o]
  (let [x (- (aget out (+ o 8)) (aget out o))
        y (- (aget out (+ o 9)) (aget out (+ o 1)))
        z (- (aget out (+ o 10)) (aget out (+ o 2)))]
    (Math/sqrt (+ (* x x) (* y y) (* z z)))))

(defn- sweep-light
  "Sweep i's light, its channels summed."
  ^double [^floats out ^long i]
  (let [o (* i (long sweep-floats))] (+ (aget out (+ o 4)) (aget out (+ o 5)) (aget out (+ o 6)))))

(defn- join-turn
  "Does sweep i (of cx's out) go on into sweep i + 1? strip-runs' tests.
   The planes' turn of the run so far with the next sweep's (radians,
   positive) when it does, else 0; when it does, both sweeps meet at the
   direction halfway between their ends, and their turns and distances are
   kept (lens, turns). cx: strip-runs' arrays; st holds the run so far.
   Small and primitive: HotSpot compiles it, and not strip-runs as one."
  ^double [^objects cx ^long i]
  (let [^floats out (aget cx 0) ^ints counts (aget cx 1) ^objects ws (aget cx 2) ^objects scs (aget cx 3)
        ^doubles ma (aget cx 4) ^doubles mj (aget cx 5) ^doubles mb (aget cx 6) ^floats j3 (aget cx 7)
        ^doubles st (aget cx 8) ^doubles lens (aget cx 9) ^doubles turns (aget cx 10)
        sw (long sweep-floats)
        run-turn (aget st 5) run-len (long (aget st 6)) shutter (aget st 11)
        oi (* i sw) oj (+ oi sw)
        ti (aget out (+ oi 3)) duri (aget out (+ oi 11))
        tj (aget out (+ oj 3)) durj (aget out (+ oj 11))]
    (if-not (and (== (aget out (+ oi 7)) (aget out (+ oj 7)))
                 (pos? duri) (pos? durj)
                 (>= ti 0.0) (<= (+ ti duri) shutter) (>= tj 0.0) (<= (+ tj durj) shutter)
                 (< run-len (long max-strip)))
      0.0
      (let [ci (double (aget counts i)) cj (double (aget counts (inc i)))
            gap (- tj (+ ti duri))
            ti* (turn-of out oi) tj* (turn-of out oj)
            si (/ ti* ci) sj (/ tj* cj)
            gx (- (aget out oj) (aget out (+ oi 8)))
            gy (- (aget out (+ oj 1)) (aget out (+ oi 9)))
            gz (- (aget out (+ oj 2)) (aget out (+ oi 10)))
            along (/ (+ (* (- (aget out (+ oi 8)) (aget out oi)) (- (aget out (+ oj 8)) (aget out oj)))
                        (* (- (aget out (+ oi 9)) (aget out (+ oi 1))) (- (aget out (+ oj 9)) (aget out (+ oj 1))))
                        (* (- (aget out (+ oi 10)) (aget out (+ oi 2))) (- (aget out (+ oj 10)) (aget out (+ oj 2)))))
                     (Math/max (* ti* tj*) 1e-30))]
        (if-not (and (<= (Math/abs gap) (* 0.5 (Math/max (/ duri ci) (/ durj cj))))
                     (<= (Math/sqrt (+ (* gx gx) (* gy gy) (* gz gz))) (* 0.5 (Math/max si sj)))
                     (>= along 0.7))
          0.0
          (let [_ (aset j3 0 (float (* 0.5 (+ (aget out (+ oi 8)) (aget out oj)))))
                _ (aset j3 1 (float (* 0.5 (+ (aget out (+ oi 9)) (aget out (+ oj 1))))))
                _ (aset j3 2 (float (* 0.5 (+ (aget out (+ oi 10)) (aget out (+ oj 2))))))
                pk (long (aget out (+ oi 7)))
                ^doubles w (aget ws pk) ^doubles sc (aget scs pk)
                ;; Within a run, a sweep's start is the last one's meeting
                ;; point, its plane (mj) and line already found
                go-on? (> run-len 1)
                la (if go-on? (do (System/arraycopy mj 0 ma 0 3) (aget st 0)) (plane! w out oi ma))
                lj (plane! w j3 0 mj)
                lb (plane! w out (+ oj 8) mb)
                ;; Sines for angles: FAN keeps them under 5 degrees
                di (turn-sin ma mj w)
                dj (turn-sin mj mb w)
                adi (Math/abs di) adj (Math/abs dj)
                total (+ (if go-on? run-turn adi) adj)
                ;; Light per radian of turn, each channel, close; and the
                ;; same colour, as the shader spreads the light before and
                ;; after a sweep as a share of its own
                li (sweep-light out i)
                lk (sweep-light out (inc i))
                hue (* 0.02 li lk)
                ri0 (/ (aget out (+ oi 4)) adi) ri1 (/ (aget out (+ oi 5)) adi) ri2 (/ (aget out (+ oi 6)) adi)
                rj0 (/ (aget out (+ oj 4)) adj) rj1 (/ (aget out (+ oj 5)) adj) rj2 (/ (aget out (+ oj 6)) adj)
                tol (* 0.35 (Math/max (Math/max (Math/max ri0 ri1) (Math/max ri2 rj0)) (Math/max rj1 rj2)))
                ;; How far the camera is from the lines (as a share of its
                ;; distance from the projector): the light along a beam goes
                ;; as its inverse, and the shader takes the sweeps next to a
                ;; pixel's to be as bright along as its own. Coming at the
                ;; camera, they aren't
                lo (Math/min (Math/min la lj) lb) hi (Math/max (Math/max la lj) lb)
                lo (if go-on? (Math/min lo (aget st 1)) lo)
                hi (if go-on? (Math/max hi (aget st 2)) hi)
                ;; And the light per radian of turn within 1.5x over the
                ;; run: the shader's model of it on either side of a sweep
                ;; is a parabola
                rho-i (/ li adi) rho-j (/ lk adj)
                dlo (Math/min (if go-on? (aget st 3) rho-i) (Math/min rho-i rho-j))
                dhi (Math/max (if go-on? (aget st 4) rho-i) (Math/max rho-i rho-j))]
            (if (and (> (Math/min la (Math/min lj lb)) 1e-9)
                     (>= (dot3 ma mj) fan-cos) (>= (dot3 mj mb) fan-cos)
                     (> adi 1e-6) (> adj 1e-6) (pos? (* di dj))
                     ;; Not seen all but edge on: there a pixel's neighbours
                     ;; are far along the beams from its own. Their distance
                     ;; from the camera is weighed in (lens), the phase
                     ;; function and the haze aren't: a twentieth of the turn
                     ;; kept the stress rig's sheets within 1.3% of their
                     ;; sweeps' light from the side, where a quarter left
                     ;; twice the fragments
                     (>= adi (* 0.05 ti*)) (>= adj (* 0.05 tj*))
                     (<= hi (* 1.3 lo))
                     ;; Nor within a metre of the camera, where the light
                     ;; along a beam changes faster than its distance says
                     ;; (a beam crossing half a metre before the lens came
                     ;; out 1.5% too bright)
                     (>= (* lo (aget w 3)) 1.0)
                     (<= dhi (* 1.5 dlo))
                     (<= (Math/max lj la) (* 1.05 (Math/min lj la)))
                     (<= (Math/max lj lb) (* 1.05 (Math/min lj lb)))
                     (<= total max-strip-turn)
                     (<= (Math/abs (- ri0 rj0)) tol) (<= (Math/abs (- ri1 rj1)) tol) (<= (Math/abs (- ri2 rj2)) tol)
                     (pos? li) (pos? lk)
                     (<= (Math/abs (- (* (aget out (+ oi 4)) lk) (* (aget out (+ oj 4)) li))) hue)
                     (<= (Math/abs (- (* (aget out (+ oi 5)) lk) (* (aget out (+ oj 5)) li))) hue)
                     (<= (Math/abs (- (* (aget out (+ oi 6)) lk) (* (aget out (+ oj 6)) li))) hue)
                     (or go-on? (line-ok? sc out oi)) (line-ok? sc j3 0) (line-ok? sc out (+ oj 8)))
              (do (aset st 0 lj) (aset st 1 lo) (aset st 2 hi) (aset st 3 dlo) (aset st 4 dhi)
                  (aset lens i (* 0.5 (+ la lj))) (aset lens (inc i) (* 0.5 (+ lj lb)))
                  (aset turns i adi) (aset turns (inc i) adj)
                  (System/arraycopy mj 0 ^doubles (aget cx 17) (* 3 i) 3)
                  (aset out (+ oi 8) (aget j3 0)) (aset out (+ oi 9) (aget j3 1)) (aset out (+ oi 10) (aget j3 2))
                  (aset out oj (aget j3 0)) (aset out (+ oj 1) (aget j3 1)) (aset out (+ oj 2) (aget j3 2))
                  total)
              0.0)))))))

(defn- density
  "How dense sweep k's light is: per radian of the planes' turn, as bright
   as it looks (over its line's distance)."
  ^double [^floats out ^doubles lens ^doubles turns ^long k]
  (/ (/ (sweep-light out k) (aget lens k)) (Math/max (aget turns k) 1e-12)))

(defn- density-ratio
  "Sweep i's density over sweep j's, within 10x: from cx's densities, the
   run's, found as it starts (strip-runs)."
  ^double [^objects cx ^long i ^long j]
  (let [^doubles d (aget cx 16)]
    (Math/max 0.1 (Math/min 10.0 (/ (aget d i) (aget d j))))))

(defn- emit-strip!
  "Sweep i of a run as strip s, beams.wgsl's StripStep. st[7..10]: the
   run's first and last sweep, its light (as bright as it looks) and its
   light before i; ms, me the planes of its ends, ma the plane of i's
   start (mb of the last sweep's end, which it is when i isn't first)."
  [^objects cx ^long i ^long s]
  (let [^floats out (aget cx 0) ^objects ws (aget cx 2)
        ^doubles ma (aget cx 4) ^doubles mb (aget cx 6)
        ^doubles st (aget cx 8) ^doubles lens (aget cx 9)
        ^floats strips (aget cx 12) ^doubles ms (aget cx 13) ^doubles me (aget cx 14)
        sw (long sweep-floats) stf (long strip-floats)
        a (long (aget st 7)) b (long (aget st 8)) total (aget st 9) done (aget st 10)
        own (/ (sweep-light out i) (aget lens i))
        oi (* i sw) o (* s stf)
        ^doubles w (aget ws (long (aget out (+ oi 7))))]
    (System/arraycopy out oi strips o sw)
    (if (== i a)
      (do (plane! w out oi ma)
          (System/arraycopy ma 0 ms 0 3)
          (plane! w out (+ (* b sw) 8) me))
      (System/arraycopy mb 0 ma 0 3))
    ;; Its end: where it meets the next, whose plane join-turn kept, or
    ;; the run's
    (if (< i b)
      (System/arraycopy ^doubles (aget cx 17) (* 3 i) mb 0 3)
      (System/arraycopy me 0 mb 0 3))
    (let [sd (turn-sin ma mb w)]
      ;; e at the strip's start is x e0 - y e1, at its end z e1 - w e0
      ;; (beams.wgsl): as (x - y) e0 - y de and (z - w) e0 + z de, so that
      ;; the shader needn't take e0 from e1
      (when (> i a)
        (let [x (/ (turn-sin ms mb w) sd) y (/ (turn-sin ms ma w) sd)]
          (aset strips (+ o 12) (float (- x y)))
          (aset strips (+ o 13) (float y))))
      (when (< i b)
        (let [z (/ (turn-sin ma me w) sd) v (/ (turn-sin mb me w) sd)]
          (aset strips (+ o 14) (float (- z v)))
          (aset strips (+ o 15) (float z))))
      (System/arraycopy out (* a sw) strips (+ o 16) 3)
      (aset strips (+ o 19) (float (Math/signum sd)))
      (System/arraycopy out (+ (* b sw) 8) strips (+ o 20) 3)
      (aset strips (+ o 23) (float (density-ratio cx a i)))
      (aset strips (+ o 24) (float (/ done own)))
      (aset strips (+ o 25) (float (/ (- total done own) own)))
      (aset strips (+ o 26) (float (if (> i a) (density-ratio cx (dec i) i) 1.0)))
      (aset strips (+ o 27) (float (if (< i b) (density-ratio cx (inc i) i) 1.0)))
      (aset strips (+ o 28) (float (density-ratio cx b i))))
    (aset st 10 (+ done own))))

(def ^:private strip-pool
  ;; strip-runs' own threads: in sim render the next frame's frame-at keeps
  ;; the common pool busy while this one is packed, and the chunks queued
  ;; behind it (on 4 cores the video went at half the frames a second)
  (delay (java.util.concurrent.ForkJoinPool. (.availableProcessors (Runtime/getRuntime)))))

(defn- strip-runs
  "Runs of out's n sweeps (sweep-floats each, counts[i] steps in sweep i)
   that continue each other, as strips: [steps k strips m], steps the k
   instances in no run, in order, and strips the m in one as beams.wgsl's
   StripStep. Sweep i goes on into i + 1 when they're one projector's,
   one after the other in time and direction, moving the same way, inside
   the shutter, and, seen from the camera, turning their planes (through
   the camera and the beam) the same way, neither fanning out (FAN), at
   about the same light per radian of that turn, and with lines on the
   image where they meet (join-turn). Where they meet both take the
   direction halfway between their ends, so their outlines share an edge."
  [^floats out n ^ints counts projectors camera box shutter]
  (let [n (long n)
        sw (long sweep-floats) stf (long strip-floats)
        [cx cy cz] (map double (:position camera))
        ^doubles vp (view-proj camera)
        np (count projectors)
        ;; Per projector: the camera less its origin, unit, and line-ok?'s
        ws (object-array np)
        scs (object-array np)
        _ (dotimes [k np]
            (let [[ox oy oz] (map double (:origin (nth projectors k)))
                  ox (double ox) oy (double oy) oz (double oz)
                  wx (- (double cx) ox) wy (- (double cy) oy) wz (- (double cz) oz)
                  l (Math/sqrt (+ (* wx wx) (* wy wy) (* wz wz)))
                  sc (double-array 25)]
              ;; The unit vector and the distance
              (aset ws k (if (> l 1e-9) (double-array [(/ wx l) (/ wy l) (/ wz l) l]) (double-array 4)))
              (aset sc 0 ox) (aset sc 1 oy) (aset sc 2 oz)
              (dotimes [c 3]
                (aset sc (+ 3 c) (double (nth (:min box) c)))
                (aset sc (+ 6 c) (double (nth (:max box) c))))
              ;; The clip w row of the view-projection
              (dotimes [c 4] (aset sc (+ 12 (* 4 c)) (aget vp (+ 3 (* 4 c)))))
              ;; In the haze and in front of the camera, every beam starts
              ;; on the image: no need to look
              (when (and (every? (fn [c] (< (+ (aget sc (+ 3 c)) 1e-3) (aget sc c) (- (aget sc (+ 6 c)) 1e-3))) [0 1 2])
                         (> (+ (* (aget sc 12) ox) (* (aget sc 16) oy) (* (aget sc 20) oz) (aget sc 24)) 0.1))
                (aset sc 9 1.0))
              (aset scs k sc)))
        ^booleans joined (boolean-array (max 1 n))
        ;; Each joined sweep's planes' turn (sine), for its light's density,
        ;; and its line's distance from the camera, over the projector's
        shared (object-array [out counts ws scs nil nil nil nil nil (double-array (max 1 n)) (double-array (max 1 n)) joined
                              nil nil nil nil (double-array (max 1 n)) (double-array (* 3 (max 1 n)))])
        ;; Chunks of whole projectors, a few per core: runs never cross
        ;; from one projector to the next. Small frames in one: a few
        ;; thousand sweeps take a millisecond
        bounds (let [target (long (if (< n 4096) n (max 1024 (quot n 32))))]
                 (loop [i 1 start 0 acc [0]]
                   (cond (>= i n) (conj acc n)
                         (and (>= (- i start) target) (not (== (aget out (+ (* i sw) 7)) (aget out (+ (* (dec i) sw) 7)))))
                         (recur (inc i) i (conj acc i))
                         :else (recur (inc i) start acc))))
        chunks (mapv vector bounds (rest bounds))
        ;; st: the last meeting point's distance; the run's least and most
        ;; of it, and of the light per radian of turn; its turn and length;
        ;; emit-strip!'s; the shutter
        ctx-for (fn []
                  (let [c (aclone shared) st (double-array 12)]
                    (aset st 11 (double shutter))
                    (aset st 6 1.0)
                    (doseq [k [4 5 6 13 14]] (aset c (int k) (double-array 3)))
                    (aset c 7 (float-array 3))
                    (aset c 8 st)
                    c))
        in-parallel (fn [f]
                      (if (== 1 (count chunks))
                        [(apply f (first chunks))]
                        (mapv #(.get ^java.util.concurrent.Future %)
                              (.invokeAll ^java.util.concurrent.ExecutorService @strip-pool
                                          ^java.util.Collection (mapv (fn [ch] ^Callable (fn [] (apply f ch))) chunks)))))
        member? (fn [^long i] (or (aget joined i) (and (pos? i) (aget joined (dec i)))))
        ;; Each chunk's joins, and how many of its sweeps are in strips
        ms (in-parallel
            (fn [lo hi]
              (let [lo (long lo) hi (long hi) ^objects ctx (ctx-for) ^doubles st (aget ctx 8)]
                (loop [i lo]
                  (when (< i (dec hi))
                    (let [t (join-turn ctx i)]
                      (if (pos? t)
                        (do (aset joined i true) (aset st 5 t) (aset st 6 (inc (aget st 6))))
                        (do (aset st 5 0.0) (aset st 6 1.0))))
                    (recur (inc i))))
                (loop [i lo m 0] (if (< i hi) (recur (inc i) (if (member? i) (inc m) m)) m)))))
        m (long (reduce + ms))
        steps (float-array (* (max 1 (- n m)) sw))
        strips (float-array (* (max 1 m) stf))
        ^doubles lens (aget shared 9) ^doubles turns (aget shared 10) ^doubles dens (aget shared 16)]
    (aset shared 12 strips)
    (aset shared 15 steps)
    ;; Then each chunk's strips and the rest, at their places
    (let [offsets (reductions + 0 ms)]
      (in-parallel
       (fn [lo hi]
         (let [lo (long lo) hi (long hi)
               s0 (long (nth offsets (.indexOf ^java.util.List bounds lo)))
               ^objects ctx (ctx-for) ^doubles st (aget ctx 8)]
           (loop [i lo k (- lo s0) s s0]
             (when (< i hi)
               (if-not (member? i)
                 (do (System/arraycopy out (* i sw) steps (* k sw) sw)
                     (recur (inc i) (inc k) s))
                 (do (when-not (and (pos? i) (aget joined (dec i)))
                       ;; A run starts: its last sweep, its light
                       (let [b (loop [b i] (if (aget joined b) (recur (inc b)) b))]
                         (aset st 7 (double i))
                         (aset st 8 (double b))
                         (aset st 9 (double (loop [j i t 0.0] (if (<= j b) (recur (inc j) (+ t (/ (sweep-light out j) (aget lens j)))) t))))
                         (loop [j i] (when (<= j b) (aset dens j (density out lens turns j)) (recur (inc j))))
                         (aset st 10 0.0)))
                     (emit-strip! ctx i s)
                     (recur (inc i) k (inc s)))))))))
      [steps (- n m) strips m])))

(defn- steps-data
  "All the projectors' steps in one buffer, as beams.wgsl's Steps, and how
   many there are: [buffer n]. Runs of steps become one each, so the GPU
   shades each pixel once rather than once for every quad over it:
   - a beam that holds still: the steps after the first that go the same
     way, in the same rows' shutter windows, add their light to it (a
     still beam is a step a sample, a hundred quads on one line);
   - a beam that turns steadily: steps of the same light, evenly spaced,
     along a line, become a sweep from half a step before the first to
     half a step after the last.
   :merge? false draws every step as it is (for comparing).
   With :strips {:camera :box}, runs of sweeps that continue each other
   come out apart, as strips (strip-runs): [buffer n strips-buffer m]. Not
   with a rolling shutter: a row's window would cut a strip short where
   its sweeps don't know it."
  [projectors {:keys [rolling-s shutter-s height merge? strips] :or {merge? true}}]
  (let [total (long (reduce + (map :count projectors)))
        per (long beams/floats-per-step)
        sw (long sweep-floats)
        out (float-array (* (max 1 total) sw))
        counts (int-array (max 1 total))
        rolling (double (or rolling-s 0.0)) shutter (double shutter-s) height (long height)
        ;; The run of n steps from step i of a, as sweep number at in out;
        ;; still? when it's one step or a still beam's merged ones
        emit! (fn [^floats a i n still? ^doubles light at projector]
                (let [i (long i) n (long n)
                      si (* i per) sl (* (+ i (dec n)) per) o (* (long at) sw)]
                  (if still?
                    (do (dotimes [c 3]
                          (aset out (+ o c) (aget a (+ si c)))
                          (aset out (+ o 8 c) (aget a (+ si c))))
                        (aset out (+ o 3) (aget a (+ si 3)))
                        (aset out (+ o 11) (float 0.0)))
                    (let [half (/ 0.5 (double (dec n)))
                          dt (- (aget a (+ si per 3)) (aget a (+ si 3)))]
                      (dotimes [c 3]
                        (let [v (- (aget a (+ sl c)) (aget a (+ si c)))]
                          (aset out (+ o c) (float (- (aget a (+ si c)) (* half v))))
                          (aset out (+ o 8 c) (float (+ (aget a (+ sl c)) (* half v))))))
                      (aset out (+ o 3) (float (- (aget a (+ si 3)) (* 0.5 dt))))
                      (aset out (+ o 11) (float (* n dt)))))
                  (dotimes [c 3] (aset out (+ o 4 c) (float (aget light c))))
                  (aset out (+ o 7) (float projector))
                  (aset counts (long at) (int n))))
        n (loop [[p & more] projectors pi 0 at 0]
            (if-not p
              at
              (let [^floats a (:steps p)
                    c (long (:count p))
                    light (double-array 3)
                    take! (fn [^long k] (dotimes [ch 3] (aset light ch (double (aget a (+ (* k per) 4 ch))))))
                    add! (fn [^long k] (dotimes [ch 3] (aset light ch (+ (aget light ch) (aget a (+ (* k per) 4 ch))))))
                    cell (fn ^long [^long k] (row-cell (aget a (+ (* k per) 3)) rolling shutter height))
                    at (if (zero? c)
                         at
                         (do (take! 0)
                             (loop [k 1 i 0 n 1 still? true at at]
                               (if (>= k c)
                                 (do (emit! a i n still? light at pi) (inc at))
                                 (let [sk (* k per) si (* i per)
                                       same-way? (and (== (aget a sk) (aget a si))
                                                      (== (aget a (+ sk 1)) (aget a (+ si 1)))
                                                      (== (aget a (+ sk 2)) (aget a (+ si 2))))]
                                   (cond
                                     (not merge?)
                                     (do (emit! a i n still? light at pi)
                                         (take! k)
                                         (recur (inc k) k 1 true (inc at)))

                                     (and still? same-way? (== (cell k) (cell i)))
                                     (do (add! k) (recur (inc k) i (inc n) true at))

                                     (and (or (== n 1) (not still?)) (not same-way?) (sweepable? a i n k))
                                     (do (add! k) (recur (inc k) i (inc n) false at))

                                     :else
                                     (do (emit! a i n still? light at pi)
                                         (take! k)
                                         (recur (inc k) k 1 true (inc at)))))))))]
                (recur more (inc pi) (long at)))))
        pack (fn [^floats a n per]
               (let [b (gpu/direct-buffer (* (max 1 (long n)) (long per) 4))]
                 (.put (.asFloatBuffer b) a 0 (int (* (long n) (long per))))
                 (.limit b (int (* (max 1 (long n)) (long per) 4)))
                 b))]
    (if (and strips merge? (<= rolling 0.0))
      (let [[steps k runs m] (strip-runs out n counts projectors (:camera strips) (:box strips) shutter)]
        [(pack steps k sw) k (pack runs m strip-floats) m])
      [(pack out n sw) n])))

(defn- render! [{:keys [ctx pipeline pipeline-pieces pipeline-fans pipeline-strips ^WGPUBuffer piece-indices ^WGPUBuffer strip-indices
                        hdr-view ldr ldr-view ldr-readback
                        tone-pipeline tone-group tone-params frame-buffer low-frame-buffer low-view projector-buffer bloom opts] :as st}
                {:keys [camera haze projectors shutter-s rolling-s time-s frame-number merge?] :as job}]
  (let [strips? (if (contains? job :strips?) (:strips? job) (:strips? opts))
        [data n strip-data m] (steps-data projectors {:rolling-s rolling-s :shutter-s shutter-s :merge? (not= false merge?)
                                                      :height (second (:resolution camera))
                                                      :strips (when strips? {:camera camera :box (:box haze)})})
        n (long n)
        m (long (or m 0))
        low (low-size opts)
        wide-px (:lowres-sweep-px opts)
        pieces (long (min (long max-pieces) (long (or (if (contains? job :along-pieces) (:along-pieces job) (:along-pieces opts)) 0))))
        ;; One pass's draws: with pieces, its sweeps in pieces and the ones
        ;; whose image fans out per pixel (beams.wgsl, FAN), all of those
        ;; in the full size's; each vertex shader drops what belongs to the
        ;; other pass
        draw! (fn [^WGPURenderPassEncoder pass group]
                (.setBindGroup pass 0 group)
                (if (pos? pieces)
                  (do (.setPipeline pass pipeline-pieces)
                      (.setIndexBuffer pass piece-indices WGPUIndexFormat/Uint16 0 (int (* 12 (long max-pieces))))
                      (.drawIndexed pass (int (* 6 pieces)) (int n) 0 0 0)
                      (.setPipeline pass pipeline-fans)
                      (.draw pass 6 (int n) 0 0))
                  (do (.setPipeline pass pipeline)
                      (.draw pass 6 (int n) 0 0)))
                ;; The strips per pixel, in either pass: their outlines
                ;; have no margins between sweeps for vs_pieces to cut
                (when (pos? m)
                  (.setPipeline pass pipeline-strips)
                  (.setIndexBuffer pass strip-indices WGPUIndexFormat/Uint16 0 48)
                  (.drawIndexed pass 24 (int m) 0 0 0)))
        st (if (or (> n (long (:capacity st))) (> m (long (:strip-capacity st))))
             (do (gpu/release! (:steps-buffer st) (:strips-buffer st) (:group st) (:low-group st))
                 (merge st (make-steps-buffer ctx st (max (long (:capacity st)) (* 2 n)) (max (long (:strip-capacity st)) (* 2 m)))))
             st)]
    (gpu/write-buffer! ctx frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                         {:wide-px wide-px :mode (if low -1 0) :pieces pieces}))
    (when low
      (gpu/write-buffer! ctx low-frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                               {:size low :wide-px wide-px :mode 1 :pieces pieces})))
    (gpu/write-buffer! ctx projector-buffer 0 (projectors-uniform projectors))
    (when (pos? n) (gpu/write-buffer! ctx (:steps-buffer st) 0 data))
    (when (pos? m) (gpu/write-buffer! ctx (:strips-buffer st) 0 strip-data))
    (gpu/write-buffer! ctx tone-params 0 (doto (gpu/direct-buffer 16) (put-floats! [(or frame-number 0) (:bloom camera 0) (:grain camera 0) (if low 1 0)]) (.flip)))
    (gpu/submit! ctx
                 (fn [encoder]
                   (gpu/render-pass! encoder {:target hdr-view :clear [0 0 0 0]}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (or (pos? n) (pos? m))
                                         (draw! pass (:group st)))))
                   ;; Every instance again: the vertex shader keeps the wide
                   ;; sweeps here and drops them from the pass above, which
                   ;; costs a few hundred thousand vertices, not a sort on
                   ;; the CPU by where each sweep lands on the image
                   (when low
                     (gpu/render-pass! encoder {:target low-view :clear [0 0 0 0]}
                                       (fn [^WGPURenderPassEncoder pass]
                                         (when (or (pos? n) (pos? m))
                                           (draw! pass (:low-group st))))))
                   ;; No bloom, no glow to make: the tone map adds none of it
                   (doseq [{:keys [pipeline group target]} (when (pos? (double (:bloom camera 0))) bloom)]
                     (gpu/render-pass! encoder {:target target :clear [0 0 0 0]}
                                       (fn [^WGPURenderPassEncoder pass]
                                         (.setPipeline pass pipeline)
                                         (.setBindGroup pass 0 group)
                                         (.draw pass 3 1 0 0))))
                   (gpu/render-pass! encoder {:target ldr-view :clear [0 0 0 1]}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (.setPipeline pass tone-pipeline)
                                       (.setBindGroup pass 0 tone-group)
                                       (.draw pass 3 1 0 0)))
                   ;; The frame's read-back in the same submit: one trip to
                   ;; the GPU a frame, not two
                   (gpu/copy-texture-to-buffer! encoder ldr ldr-readback (:width opts) (:height opts) 4)))
    st))

(defn- read-ldr
  "The frame render! drew, once the GPU has finished it."
  [{:keys [ctx ldr-readback ^ByteBuffer ldr-out ldr-row opts]}]
  (let [{:keys [width height]} opts]
    (gpu/unpad (gpu/read-buffer! ctx ldr-readback (* (long ldr-row) (long height)) ldr-out (:timeout-ms opts))
               ldr-row (* 4 (long width)) height)))

(defn- read-float-texture
  "A width x height rgba32float texture, as float[] of RGBA a pixel."
  ^floats [{:keys [ctx opts]} texture width height]
  (let [row (gpu/padded-row (* (long width) 16))
        size (* row (long height))
        b (gpu/buffer ctx "light read-back" size #{:map-read :copy-dst})]
    (try
      (gpu/submit! ctx #(gpu/copy-texture-to-buffer! % texture b width height 16))
      (let [raw (gpu/read-buffer! ctx b size nil (:timeout-ms opts))
            out (float-array (* 4 (long width) (long height)))
            fb (.asFloatBuffer raw)]
        (dotimes [y height]
          (.position fb (int (quot (* y row) 4)))
          (.get fb out (int (* 4 y (long width))) (int (* 4 (long width)))))
        out)
      (finally (gpu/release! b)))))

(defn- add-upsampled!
  "Adds the half-size image lo (lw x lh) into img (w x h), bilinear, as
   tonemap.wgsl's upsample does."
  [^floats img w h ^floats lo lw lh]
  (let [w (long w) h (long h) lw (long lw) lh (long lh)
        at (fn ^double [^long x ^long y ^long c]
             (aget lo (+ c (* 4 (+ (Math/max 0 (Math/min (dec lw) x)) (* lw (Math/max 0 (Math/min (dec lh) y))))))))]
    (dotimes [y h]
      (let [qy (- (/ (* (+ y 0.5) lh) h) 0.5) iy (long (Math/floor qy)) fy (- qy iy)]
        (dotimes [x w]
          (let [qx (- (/ (* (+ x 0.5) lw) w) 0.5) ix (long (Math/floor qx)) fx (- qx ix)
                o (* 4 (+ x (* y w)))]
            (dotimes [c 3]
              (let [top (+ (* (- 1.0 fx) (at ix iy c)) (* fx (at (inc ix) iy c)))
                    bottom (+ (* (- 1.0 fx) (at ix (inc iy) c)) (* fx (at (inc ix) (inc iy) c)))]
                (aset img (+ o c) (float (+ (aget img (+ o c)) (* (- 1.0 fy) top) (* fy bottom))))))))))
    img))

(defn- read-hdr
  "The float image, as float[] of RGBA a pixel, rows top to bottom: what
   the tone map sees, the half-size light added."
  ^floats [{:keys [hdr low opts] :as st}]
  (let [{:keys [width height]} opts
        img (read-float-texture st hdr width height)]
    (if-let [[lw lh] (low-size opts)]
      (add-upsampled! img width height (read-float-texture st low lw lh) lw lh)
      img)))

(defn frame!
  "Render a frame: {:camera :haze (the scene's) :shutter-s :rolling-s
   :time-s :frame-number :projectors [{:origin [x y z] :beam {:diameter-mm
   :divergence-mrad} :wavelength-nm {:r :g :b} :steps float[] :count n}]}
   (beams/steps, with each projector's :beam and :wavelength-nm).
   Returns the frame as byte[] RGBA (or BGRA, see renderer), rows top to
   bottom; with :float? true,
   {:rgba byte[] :light float[]} with the float image as well. :merge?
   false draws each step on its own, not runs of them as one (steps-data);
   :along-pieces and :strips?, the renderer's options for this frame."
  [{:keys [state] :as r} {:keys [float?] :as job}]
  (on-gpu r (fn []
              (let [st (render! @state job)]
                (reset! state st)
                (if float?
                  {:rgba (read-ldr st) :light (read-hdr st)}
                  (read-ldr st))))))

(defn frame-pipelined!
  "frame!, a frame behind, for a stream of frames (sim render): draws job
   and starts its read-back, then finishes the previous frame's and returns
   it (nil the first time). So the GPU draws frame k while frame k - 1 is
   mapped and copied out; 09-performance.md measured +5 to 30%. (nil job)
   flushes: the last frame, or nil when none is in flight. The frames are
   frame!'s, without :float?; don't mix the two while a frame is in flight."
  [{:keys [state] :as r} job]
  (on-gpu r (fn []
              (let [{:keys [ctx ldr-row opts ldr-readback] :as st} @state
                    {:keys [width height timeout-ms]} opts
                    size (* (long ldr-row) (long height))
                    pending (:pipe-pending st)
                    ;; Two read-back buffers in turn: one may be mapping while
                    ;; the GPU copies the next frame into the other
                    target (if (:pipe-flip? st) (:ldr-readback-b st) ldr-readback)
                    st (if job
                         (-> (render! (assoc st :ldr-readback target) job)
                             (assoc :ldr-readback ldr-readback
                                    :pipe-pending (gpu/map-start! ctx target size)
                                    :pipe-flip? (not (:pipe-flip? st))))
                         (dissoc st :pipe-pending :pipe-flip?))
                    out (when pending
                          (gpu/unpad (gpu/map-finish! ctx pending (:ldr-out st) timeout-ms)
                                     ldr-row (* 4 (long width)) height))]
                (reset! state st)
                out))))

(defn submit-frame!
  "frame! without waiting: renders job on the renderer's thread, then calls
   (f frame gpu-ms) there, with how long the GPU's part took. Returns a
   Future of f's value, so a caller can keep one frame in flight while it
   gets the next ready."
  ^java.util.concurrent.Future [{:keys [^ExecutorService executor state]} job f]
  (.submit executor
           ^Callable (fn []
                       (let [started (System/nanoTime)
                             st (render! @state job)]
                         (reset! state st)
                         (let [frame (read-ldr st)]
                           (f frame (/ (- (System/nanoTime) started) 1e6)))))))
