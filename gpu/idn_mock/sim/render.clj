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

(defn- on-gpu
  "(f) on the renderer's thread; its value, or what it threw."
  [{:keys [^ExecutorService executor]} f]
  (try
    (.get (.submit executor ^Callable f))
    (catch ExecutionException e (throw (or (.getCause e) e)))))

(defn- shader-source [file]
  (slurp (or (io/resource (str "idn_mock/sim/" file))
             (throw (ex-info (str "no shader " file " on the classpath") {:file file})))))

(defn- make-steps-buffer [ctx {:keys [bgl frame-buffer low-frame-buffer projector-buffer noise-view noise-sampler]} capacity]
  (let [b (gpu/buffer ctx "steps" (* (long capacity) step-octets) #{:storage :copy-dst})
        group (fn [label frame] (gpu/bind-group ctx label bgl [{:binding 0 :buffer frame}
                                                               {:binding 1 :buffer b}
                                                               {:binding 2 :buffer projector-buffer}
                                                               {:binding 3 :view noise-view}
                                                               {:binding 4 :sampler noise-sampler}]))]
    {:steps-buffer b
     :capacity capacity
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
                                                {:binding 4 :visibility #{:vertex :fragment} :sampler :filtering}])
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
    (merge st (make-steps-buffer ctx st 65536))))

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
   lens (09-performance.md, Both approximations). :method :gather (or a
   job's own :method) gathers the wide sweeps a pixel at a time from each
   projector's map of its light by direction (gather.wgsl) instead of
   shading their outlines: twice the frames from the side of a big rig, the
   same from in front (09-performance.md, An angular gather); a rolling
   shutter is always scattered. :gather-bins (8, at most 32) and
   :gather-column-px (2.0) are its maps' resolution. :scatter, the
   default, is the outlines."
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
        vp (let [v (optics/view camera) p (optics/projection camera)
                 m (double-array 16)]
             ;; p * v, column-major
             (dotimes [c 4]
               (dotimes [r 4]
                 (aset m (+ (* 4 c) r)
                       (double (reduce + (for [k (range 4)] (* (aget ^doubles p (+ (* 4 k) r)) (aget ^doubles v (+ (* 4 c) k)))))))))
             m)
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
   :merge? false draws every step as it is (for comparing)."
  [projectors {:keys [rolling-s shutter-s height merge?] :or {merge? true}}]
  (let [total (long (reduce + (map :count projectors)))
        per (long beams/floats-per-step)
        sw (long sweep-floats)
        out (float-array (* (max 1 total) sw))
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
                  (aset out (+ o 7) (float projector))))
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
        b (gpu/direct-buffer (* (max 1 (long n)) sw 4))]
    (.put (.asFloatBuffer b) out 0 (int (* (long n) sw)))
    (.limit b (int (* (max 1 (long n)) sw 4)))
    [b n]))

(defn- scatter! [{:keys [ctx pipeline pipeline-pieces pipeline-fans ^WGPUBuffer piece-indices hdr-view ldr ldr-view ldr-readback
                        tone-pipeline tone-group tone-params frame-buffer low-frame-buffer low-view projector-buffer bloom opts] :as st}
                {:keys [camera haze projectors shutter-s rolling-s time-s frame-number merge?] :as job}]
  (let [[data n] (steps-data projectors {:rolling-s rolling-s :shutter-s shutter-s :merge? (not= false merge?)
                                          :height (second (:resolution camera))})
        n (long n)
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
                      (.draw pass 6 (int n) 0 0))))
        st (if (> n (long (:capacity st)))
             (do (gpu/release! (:steps-buffer st) (:group st) (:low-group st))
                 (merge st (make-steps-buffer ctx st (* 2 n))))
             st)]
    (gpu/write-buffer! ctx frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                         {:wide-px wide-px :mode (if low -1 0) :pieces pieces}))
    (when low
      (gpu/write-buffer! ctx low-frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                               {:size low :wide-px wide-px :mode 1 :pieces pieces})))
    (gpu/write-buffer! ctx projector-buffer 0 (projectors-uniform projectors))
    (when (pos? n) (gpu/write-buffer! ctx (:steps-buffer st) 0 data))
    (gpu/write-buffer! ctx tone-params 0 (doto (gpu/direct-buffer 16) (put-floats! [(or frame-number 0) (:bloom camera 0) (:grain camera 0) (if low 1 0)]) (.flip)))
    (gpu/submit! ctx
                 (fn [encoder]
                   (gpu/render-pass! encoder {:target hdr-view :clear [0 0 0 0]}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (pos? n)
                                         (draw! pass (:group st)))))
                   ;; Every instance again: the vertex shader keeps the wide
                   ;; sweeps here and drops them from the pass above, which
                   ;; costs a few hundred thousand vertices, not a sort on
                   ;; the CPU by where each sweep lands on the image
                   (when low
                     (gpu/render-pass! encoder {:target low-view :clear [0 0 0 0]}
                                       (fn [^WGPURenderPassEncoder pass]
                                         (when (pos? n)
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

;; The angular gather (gather.wgsl, gather_mip.wgsl): :method :gather

(def ^:dynamic ^:private *gather-bins*
  ;; gather.wgsl's BINS: rows of theta a projector's block, one bit each of
  ;; a mask (the renderer's :gather-bins, 32 at most). The stress rig's N =
  ;; 32 frame at 8 is within 4/255 of 32's and the gather pass 22% faster
  ;; (09-performance.md): the centroid puts a bin's light where it is, and
  ;; the haze along a ray changes slowly enough
  8)

(def ^:private gather-max-columns 2048)

(def ^:private gather-max-level
  ;; gather_mip.wgsl's MAX_LEVEL: 256 columns a column at the coarsest
  8)

(def ^:private map-octets
  ;; gather.wgsl's GMap
  160)

(def ^:private atlas-width 8192)

(def ^:private tau (* 2.0 Math/PI))

(defn- v3- [[ax ay az] [bx by bz]] [(- (double ax) (double bx)) (- (double ay) (double by)) (- (double az) (double bz))])

(defn- dot3 ^double [[ax ay az] [bx by bz]]
  (+ (* (double ax) (double bx)) (* (double ay) (double by)) (* (double az) (double bz))))

(defn- cross3 [[ax ay az] [bx by bz]]
  (let [ax (double ax) ay (double ay) az (double az) bx (double bx) by (double by) bz (double bz)]
    [(- (* ay bz) (* az by)) (- (* az bx) (* ax bz)) (- (* ax by) (* ay bx))]))

(defn- unit [v] (let [n (Math/sqrt (dot3 v v))] (mapv #(/ (double %) n) v)))

(defn- wrap-pi
  "x less whole turns, in [-pi, pi)."
  ^double [^double x]
  (- x (* tau (Math/floor (/ (+ x Math/PI) tau)))))

(defn- camera-axes
  "The camera's forward, right and up, and the tangents of half its field
   across and up: the rays beams.wgsl's fragments make."
  [{:keys [position look-at fov-deg resolution]}]
  (let [[w h] resolution
        f (unit (v3- look-at position))
        [fx _ fz] f
        right (unit [(- (double fz)) 0.0 fx])
        t (Math/tan (/ (Math/toRadians (double fov-deg)) 2.0))]
    {:f f :right right :up (cross3 right f) :tx (* t (/ (double w) (double h))) :ty t}))

(defn- image-edge
  "Rays through the image's edge, in order round it."
  [{:keys [f right up tx ty]}]
  (let [k 32
        step (fn [i] (- (/ (* 2.0 i) k) 1.0))
        pts (concat (for [i (range k)] [(step i) -1.0]) (for [i (range k)] [1.0 (step i)])
                    (for [i (range k)] [(- (step i)) 1.0]) (for [i (range k)] [-1.0 (- (step i))]))]
    (mapv (fn [[x y]]
            (unit (mapv (fn [fc rc uc] (+ (double fc) (* (double x) (double tx) (double rc)) (* (double y) (double ty) (double uc))))
                        f right up)))
          pts)))

(defn- in-view? [{:keys [f right up tx ty]} v]
  (let [z (dot3 v f)]
    (and (pos? z) (<= (Math/abs (dot3 v right)) (* z (double tx))) (<= (Math/abs (dot3 v up)) (* z (double ty))))))

(defn- arc-meet
  "Where two arcs of phi ({:lo :len}, or {:full? true}) overlap, or nil; the
   shorter of them when they'd overlap at both ends."
  [a b]
  (cond (:full? a) b
        (:full? b) a
        :else (let [la (double (:len a)) lb (double (:len b)) lo (double (:lo a))
                    d (mod (- (double (:lo b)) lo) tau)]
                (cond (> (+ la lb) tau) (if (< la lb) a b)
                      (< d la) {:lo (+ lo d) :len (min (- la d) lb)}
                      (> (+ d lb) tau) {:lo lo :len (min la (- (+ d lb) tau))}
                      :else nil))))

(defn- image-arc
  "What the image's rays span around axis a (from a projector to the
   camera): the arc of phi, theta's least and most, and the most of sin
   theta. Extremes of angles from a are on the image's edge unless a or -a
   (the projector's own point) is in view."
  [axes edge a e1 e2]
  (let [epipole? (in-view? axes (mapv - a))
        anti? (in-view? axes a)
        ths (mapv #(Math/acos (max -1.0 (min 1.0 (dot3 % a)))) edge)
        phis (mapv #(Math/atan2 (dot3 % e2) (dot3 % e1)) edge)
        [lo hi] (loop [i 1 prev (double (first phis)) u prev lo u hi u]
                  (if (>= i (count phis))
                    [lo hi]
                    (let [ph (double (phis i)) u (+ u (wrap-pi (- ph prev)))]
                      (recur (inc i) ph u (min lo u) (max hi u)))))
        th-min (if anti? 0.0 (double (apply min ths)))
        th-max (if epipole? Math/PI (double (apply max ths)))]
    {:arc (if (or epipole? anti? (>= (- (double hi) (double lo)) (- tau 1e-3))) {:full? true} {:lo lo :len (- (double hi) (double lo))})
     :th-max th-max
     :max-sin (if (<= th-min (/ Math/PI 2) th-max) 1.0 (max (Math/sin th-min) (Math/sin th-max)))}))

(defn- beam-bounds
  "Over a projector's steps' directions d: the most and least of d.a, and
   the box of (d.e1, d.e2)."
  ^doubles [^floats s c a e1 e2]
  (let [c (long c)
        [ax ay az] a [px py pz] e1 [qx qy qz] e2
        ax (double ax) ay (double ay) az (double az) px (double px) py (double py) pz (double pz)
        qx (double qx) qy (double qy) qz (double qz)
        per (long beams/floats-per-step)
        out (double-array [-2.0 2.0 2.0 -2.0 2.0 -2.0])]
    (dotimes [k c]
      (let [o (* k per) x (double (aget s o)) y (double (aget s (+ o 1))) z (double (aget s (+ o 2)))
            ca (+ (* ax x) (* ay y) (* az z))
            u (+ (* px x) (* py y) (* pz z))
            v (+ (* qx x) (* qy y) (* qz z))]
        (aset out 0 (Math/max (aget out 0) ca)) (aset out 1 (Math/min (aget out 1) ca))
        (aset out 2 (Math/min (aget out 2) u)) (aset out 3 (Math/max (aget out 3) u))
        (aset out 4 (Math/min (aget out 4) v)) (aset out 5 (Math/max (aget out 5) v))))
    out))

(defn- box-arc
  "The arc of phi over a box of (d.e1, d.e2): all round if the box holds
   the axis, else the span of its corners (under half a turn)."
  [x0 x1 y0 y1]
  (if (and (<= x0 0.0 x1) (<= y0 0.0 y1))
    {:full? true}
    (let [x0 (double x0) x1 (double x1) y0 (double y0) y1 (double y1)
          mid (Math/atan2 (* 0.5 (+ y0 y1)) (* 0.5 (+ x0 x1)))
          rel (for [[x y] [[x0 y0] [x0 y1] [x1 y0] [x1 y1]]] (wrap-pi (- (Math/atan2 (double y) (double x)) mid)))
          lo (double (apply min rel))]
      {:lo (+ mid lo) :len (- (double (apply max rel)) lo)})))

(defn- pow2-at-least ^long [^double x] (loop [n 1] (if (< n x) (recur (* 2 n)) n)))

(defn- gather-map
  "A projector's map for the gather (gather.wgsl's GMap, less its place in
   the atlas), or nil when none of its light reaches the image. phi spans
   what both the image and its steps do, a little more for the Gaussian,
   in columns of column-px of the pass's pixels or less where the image is
   farthest from the projector's point; theta the steps' range, to what
   the image sees."
  [axes edge cam pa column-px {:keys [origin ^floats steps wavelength-nm] c :count}]
  (let [w (v3- cam origin) dd (Math/sqrt (dot3 w w)) c (long c)]
    (when (and (pos? c) (> dd 0.05))
      (let [a (mapv #(/ (double %) dd) w)
            e1 (unit (cross3 (if (< (Math/abs (double (second a))) 0.9) [0.0 1.0 0.0] [1.0 0.0 0.0]) a))
            e2 (cross3 a e1)
            {:keys [arc th-max max-sin]} (image-arc axes edge a e1 e2)
            bb (beam-bounds steps c a e1 e2)
            ;; Padded: a sweep runs half a step past its first and last
            ;; steps' directions (steps-data)
            b-lo (Math/acos (min 1.0 (aget bb 0)))
            b-hi (Math/acos (max -1.0 (aget bb 1)))
            pad (+ 1e-3 (* 0.02 (- b-hi b-lo)))
            th-lo (max 0.0 (- b-lo pad))
            th-hi (min (+ b-hi pad) (double th-max))
            h (/ (* (double column-px) (double pa)) (max (double max-sin) 1e-3))
            margin (* 4.0 h)
            meet (arc-meet arc (box-arc (aget bb 2) (aget bb 3) (aget bb 4) (aget bb 5)))]
        (when (and meet (< th-lo th-hi))
          (let [full? (or (:full? meet) (>= (+ (double (:len meet)) (* 2.0 margin)) tau))
                span (if full? tau (+ (double (:len meet)) (* 2.0 margin)))
                nphi (min (long gather-max-columns) (max 4 (pow2-at-least (/ span h))))]
            {:nphi nphi
             :levels (inc (min (long gather-max-level) (Long/numberOfTrailingZeros nphi)))
             :origin origin :d dd :a a :e1 e1 :e2 e2 :full? full?
             :phi-lo (if full? 0.0 (- (double (:lo meet)) margin)) :h0 (/ span nphi)
             :th-lo th-lo :dth (max 1e-6 (/ (- th-hi th-lo) (double *gather-bins*)))
             :colour (light/colour-matrix (or wavelength-nm {:r 638 :g 532 :b 460}))}))))))

(defn- gather-maps
  "Every projector's map, placed in the atlas (shelves of *gather-bins* rows,
   the widest first), as gather.wgsl's GMaps: {:data :rows (the atlas's
   rows in use) :masks (in all) :chunks (of 256 columns, the most a map
   has) :count}."
  [camera projectors [pw ph] column-px]
  (let [axes (camera-axes (assoc camera :resolution [pw ph]))
        edge (image-edge axes)
        pa (/ (* 2.0 (double (:ty axes))) (double ph))
        ;; Across the cores: a pass over every step, 10 ms serial at N = 200
        maps (vec (pmap #(gather-map axes edge (:position camera) pa column-px %) projectors))
        order (sort-by #(- (long (:nphi (maps %)))) (filter maps (range (count maps))))
        [placed rows masks]
        (loop [[i & more] order x 0 y 0 masks 0 placed {}]
          (if-not i
            [placed (if (seq placed) (+ (long y) (long *gather-bins*)) 0) masks]
            (let [nphi (long (:nphi (maps i)))
                  wraps? (> (+ (long x) nphi) (long atlas-width))
                  x (if wraps? 0 (long x))
                  y (if wraps? (+ (long y) (long *gather-bins*)) (long y))]
              (recur more (+ x nphi) y (+ (long masks) (* 2 nphi)) (assoc placed i [x y masks])))))
        b (gpu/direct-buffer (* (max 1 (count maps)) (long map-octets)))]
    (doseq [i (range (count maps))]
      (if-let [{:keys [origin d a e1 e2 th-lo phi-lo h0 dth full? colour nphi levels]} (maps i)]
        (let [[x y base] (placed i)]
          (put-floats! b (concat origin [d] a [th-lo] e1 [phi-lo] e2 [h0]
                                 [dth (/ 1.0 (double dth)) (/ 1.0 (double h0)) (if full? 1 0)]))
          (doseq [j (range 3)] (put-floats! b (concat (subvec colour (* 3 j) (* 3 (inc j))) [0])))
          (doseq [v [x y nphi levels base 0 0 0]] (.putInt b (int v))))
        (dotimes [_ (quot (long map-octets) 4)] (.putInt b 0))))
    (when (empty? maps) (dotimes [_ (quot (long map-octets) 4)] (.putInt b 0)))
    {:data (.flip b) :rows rows :masks masks :count (count maps)
     :chunks (quot (+ (long (reduce max 0 (keep :nphi maps))) 255) 256)}))

(defn- gather-targets
  "The atlas (level 0, drawn into), its levels (written by gather_mip.wgsl)
   and the masks, for rows of the atlas and masks masks, and the bind
   groups that hold them."
  [{:keys [ctx]} {:keys [gather-bgl mip-bgl maps params counts] :as g} rows masks]
  (doseq [k [:atlas :atlas-view :levels :levels-view :mask-buffer :gather-group :mip-group]]
    (when-let [o (get g k)] (gpu/release! o)))
  (let [atlas (gpu/texture ctx "gather atlas" atlas-width rows :rgba32float #{:render-attachment :texture-binding})
        levels (gpu/texture ctx "gather levels" atlas-width rows :rgba32float #{:storage-binding :texture-binding})
        atlas-view (gpu/view ctx atlas)
        levels-view (gpu/view ctx levels)
        mask-buffer (gpu/buffer ctx "gather masks" (* 4 (long masks)) #{:storage})]
    (assoc g :rows rows :mask-capacity masks
           :atlas atlas :atlas-view atlas-view :levels levels :levels-view levels-view :mask-buffer mask-buffer
           :gather-group (gpu/bind-group ctx "gather" gather-bgl [{:binding 0 :buffer maps} {:binding 1 :buffer params}
                                                                  {:binding 2 :buffer mask-buffer}
                                                                  {:binding 3 :view atlas-view} {:binding 4 :view levels-view}])
           :mip-group (gpu/bind-group ctx "gather levels" mip-bgl [{:binding 0 :buffer maps} {:binding 1 :view atlas-view}
                                                                   {:binding 2 :view levels-view} {:binding 3 :buffer mask-buffer}
                                                                   {:binding 4 :buffer counts}]))))

(defn- gather-setup
  "The gather's pipelines and buffers, made the first time a frame wants
   them. Its shaders are beams.wgsl and gather.wgsl as one module: the
   scatter passes keep beams.wgsl's own, so they're as they were."
  [{:keys [ctx bgl opts] :as st}]
  (let [module (gpu/shader ctx "gather.wgsl" (str (shader-source "beams.wgsl") "\n"
                                                    (.replace ^String (shader-source "gather.wgsl") "const BINS: u32 = 8u;"
                                                              (str "const BINS: u32 = " *gather-bins* "u;"))))
        mip-module (gpu/shader ctx "gather_mip.wgsl" (shader-source "gather_mip.wgsl"))
        splat-bgl (gpu/bind-group-layout ctx "gather splat" [{:binding 0 :visibility #{:vertex :fragment} :buffer :read-only-storage}
                                                             {:binding 1 :visibility #{:vertex :fragment} :buffer :uniform}])
        gather-bgl (gpu/bind-group-layout ctx "gather" [{:binding 0 :visibility #{:vertex :fragment} :buffer :read-only-storage}
                                                        {:binding 1 :visibility #{:vertex :fragment} :buffer :uniform}
                                                        {:binding 2 :visibility #{:fragment} :buffer :read-only-storage}
                                                        {:binding 3 :visibility #{:fragment} :texture :unfilterable-float}
                                                        {:binding 4 :visibility #{:fragment} :texture :unfilterable-float}])
        mip-bgl (gpu/bind-group-layout ctx "gather levels" [{:binding 0 :visibility #{:compute} :buffer :read-only-storage}
                                                            {:binding 1 :visibility #{:compute} :texture :unfilterable-float}
                                                            {:binding 2 :visibility #{:compute} :storage-texture :rgba32float}
                                                            {:binding 3 :visibility #{:compute} :buffer :storage}
                                                            {:binding 4 :visibility #{:compute} :buffer :uniform}])
        maps (gpu/buffer ctx "gather maps" (* (long (:max-projectors opts)) (long map-octets)) #{:storage :copy-dst})
        params (gpu/buffer ctx "gather params" 16 #{:uniform :copy-dst})
        counts (gpu/buffer ctx "gather counts" 16 #{:uniform :copy-dst})
        mip-layout (gpu/pipeline-layout ctx "gather levels" [mip-bgl])
        g {:gather-bgl gather-bgl :mip-bgl mip-bgl :maps maps :params params :counts counts
           :rest (gpu/render-pipeline ctx {:label "gather: the rest" :module module
                                           :layout (gpu/pipeline-layout ctx "gather: the rest" [bgl])
                                           :vertex "vs_rest" :targets [{:format :rgba32float :blend :additive}]})
           :splat (gpu/render-pipeline ctx {:label "gather splat" :module module
                                            :layout (gpu/pipeline-layout ctx "gather splat" [bgl splat-bgl])
                                            :vertex "vs_splat" :fragment "fs_splat"
                                            :targets [{:format :rgba32float :blend :additive}]})
           :gather (gpu/render-pipeline ctx {:label "gather" :module module
                                             :layout (gpu/pipeline-layout ctx "gather" [bgl gather-bgl])
                                             :vertex "vs_full" :fragment "fs_gather"
                                             :targets [{:format :rgba32float :blend :additive}]})
           :clear (gpu/compute-pipeline ctx {:label "gather masks clear" :module mip-module :layout mip-layout :entry "clear"})
           :build (gpu/compute-pipeline ctx {:label "gather levels" :module mip-module :layout mip-layout :entry "build"})
           :splat-bgl splat-bgl
           :splat-group (gpu/bind-group ctx "gather splat" splat-bgl [{:binding 0 :buffer maps} {:binding 1 :buffer params}])}]
    (gather-targets st g (* 4 (long *gather-bins*)) 4096)))

(defn- gather!
  "render!'s frame with the wide sweeps gathered (gather.wgsl): the full
   size drawn as scatter! draws it, the sweeps splatted into the
   projectors' maps, their levels and masks made, the wide sweeps the
   gather leaves (near the lens, fanning) drawn at half size as scatter!
   would (vs_rest), and the rest gathered a pixel at a time into the same
   target. With no half size, every sweep but those is gathered into the
   full one. Bloom, the tone map and the read-back are scatter!'s."
  [{:keys [ctx hdr-view ldr ldr-view ldr-readback tone-pipeline tone-group tone-params frame-buffer low-frame-buffer
           low-view projector-buffer bloom opts] :as st}
   {:keys [camera haze projectors shutter-s rolling-s time-s frame-number merge?]}]
  (let [[data n] (steps-data projectors {:rolling-s rolling-s :shutter-s shutter-s :merge? (not= false merge?)
                                         :height (second (:resolution camera))})
        n (long n)
        low (low-size opts)
        wide-px (when low (:lowres-sweep-px opts))
        st (if (> n (long (:capacity st)))
             (do (gpu/release! (:steps-buffer st) (:group st) (:low-group st))
                 (merge st (make-steps-buffer ctx st (* 2 n))))
             st)
        st (if (:gather st) st (assoc st :gather (gather-setup st)))
        size (or low (:resolution camera))
        {:keys [rows masks chunks] :as gm} (gather-maps camera projectors size (:gather-column-px opts 2.0))
        g (:gather st)
        g (if (or (> (long rows) (long (:rows g))) (> (long masks) (long (:mask-capacity g))))
            (gather-targets st g (max (long rows) (long (:rows g))) (max (long masks) (long (:mask-capacity g))))
            g)
        st (assoc st :gather g)
        gather-group (if low (:low-group st) (:group st))]
    (gpu/write-buffer! ctx frame-buffer 0 (frame-uniform camera haze shutter-s 0.0 (or time-s 0.0)
                                                         {:wide-px wide-px :mode (if low -1 0)}))
    (when low
      (gpu/write-buffer! ctx low-frame-buffer 0 (frame-uniform camera haze shutter-s 0.0 (or time-s 0.0)
                                                               {:size low :wide-px wide-px :mode 1})))
    (gpu/write-buffer! ctx projector-buffer 0 (projectors-uniform projectors))
    (when (pos? n) (gpu/write-buffer! ctx (:steps-buffer st) 0 data))
    (gpu/write-buffer! ctx (:maps g) 0 (:data gm))
    (gpu/write-buffer! ctx (:params g) 0 (doto (gpu/direct-buffer 16) (put-floats! [atlas-width (:rows g) (:count gm) 0]) (.flip)))
    (gpu/write-buffer! ctx (:counts g) 0 (doto (gpu/direct-buffer 16) (.putInt (int masks)) (.putInt (int (:count gm))) (.putInt 0) (.putInt 0) (.flip)))
    (gpu/write-buffer! ctx tone-params 0 (doto (gpu/direct-buffer 16) (put-floats! [(or frame-number 0) (:bloom camera 0) (:grain camera 0) (if low 1 0)]) (.flip)))
    (gpu/submit! ctx
                 (fn [encoder]
                   ;; The full size as scatter! draws it, with a half size:
                   ;; the gather has only wide sweeps
                   (gpu/render-pass! encoder {:target hdr-view :clear [0 0 0 0] :label "full size"}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (pos? n)
                                         (.setPipeline pass (if low (:pipeline st) (:rest g)))
                                         (.setBindGroup pass 0 (:group st))
                                         (.draw pass 6 (int n) 0 0))))
                   (gpu/render-pass! encoder {:target (:atlas-view g) :clear [0 0 0 0] :label "gather splat"}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (and (pos? n) (pos? (long rows)))
                                         (.setPipeline pass (:splat g))
                                         (.setBindGroup pass 0 gather-group)
                                         (.setBindGroup pass 1 (:splat-group g))
                                         (.draw pass 12 (int n) 0 0))))
                   (when (pos? (long masks))
                     (gpu/compute-pass! encoder {}
                                        (fn [^WGPUComputePassEncoder pass]
                                          (.setBindGroup pass 0 (:mip-group g))
                                          (.setPipeline pass (:clear g))
                                          (.setDispatchWorkgroups pass (int (quot (+ (long masks) 63) 64)) 1 1)
                                          (.setPipeline pass (:build g))
                                          (.setDispatchWorkgroups pass (int chunks) (int *gather-bins*) (int (:count gm))))))
                   (gpu/render-pass! encoder (if low
                                               {:target low-view :clear [0 0 0 0] :label "gather"}
                                               {:target hdr-view :load? true :label "gather"})
                                     (fn [^WGPURenderPassEncoder pass]
                                       ;; The half size's wide sweeps the gather leaves
                                       (when (and low (pos? n))
                                         (.setPipeline pass (:rest g))
                                         (.setBindGroup pass 0 gather-group)
                                         (.draw pass 6 (int n) 0 0))
                                       (.setPipeline pass (:gather g))
                                       (.setBindGroup pass 0 gather-group)
                                       (.setBindGroup pass 1 (:gather-group g))
                                       (.draw pass 3 1 0 0)))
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
                   (gpu/copy-texture-to-buffer! encoder ldr ldr-readback (:width opts) (:height opts) 4)))
    st))

(defn- render!
  "A frame, drawn as job's :method says (else the renderer's): :scatter,
   every instance's outline shaded, or :gather. A rolling shutter is
   always scattered: the gather's maps hold the whole shutter's light."
  [st job]
  (if (and (= :gather (if (contains? job :method) (:method job) (:method (:opts st))))
           (not (pos? (double (or (:rolling-s job) 0.0)))))
    (binding [*gather-bins* (:gather-bins (:opts st) 8)] (gather! st job))
    (scatter! st job)))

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
   :along-pieces and :method, the renderer's options for this frame."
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
