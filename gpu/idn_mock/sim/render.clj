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
            [clojure.string :as str]
            [idn-mock.gpu :as gpu]
            [idn-mock.sim.light :as light]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.runs :as runs])
  (:import [com.github.xpenatan.webgpu WGPUBuffer WGPUComputePassEncoder WGPUIndexFormat WGPURenderPassEncoder]
           [java.nio ByteBuffer]
           [java.util.concurrent Callable ExecutorService Executors ExecutionException ForkJoinPool Future ThreadFactory]))

(set! *warn-on-reflection* true)

(def ^:const exposure-per-watt
  ;; Chosen by eye on docs/scenes/example.edn: a still 1 W beam ~15 m from
  ;; the camera comes out bright but not white
  4000.0)

(def ^:private frame-octets 256)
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

(def ^:private list-group
  ;; beams.wgsl's LIST_GROUP
  256)

(defn- make-steps-buffer
  "The steps' buffer for capacity instances, and the pass lists' buffers
   to match (beams.wgsl's lists, list_local, list_blocks), with their bind
   groups."
  [ctx {:keys [bgl list-bgl list-compute-bgl frame-buffer low-frame-buffer projector-buffer noise-view noise-sampler
               list-params list-draws]} capacity]
  (let [capacity (long capacity)
        b (gpu/buffer ctx "steps" (* capacity step-octets) #{:storage :copy-dst})
        group (fn [label frame] (gpu/bind-group ctx label bgl [{:binding 0 :buffer frame}
                                                               {:binding 1 :buffer b}
                                                               {:binding 2 :buffer projector-buffer}
                                                               {:binding 3 :view noise-view}
                                                               {:binding 4 :sampler noise-sampler}]))
        lists (gpu/buffer ctx "pass lists" (* 3 4 capacity) #{:storage})
        local (gpu/buffer ctx "pass lists, per instance" (* 4 capacity) #{:storage})
        blocks (gpu/buffer ctx "pass lists, per workgroup" (* 16 (quot (+ capacity (dec (long list-group))) (long list-group))) #{:storage})]
    {:steps-buffer b
     :capacity capacity
     :group (group "beams" frame-buffer)
     ;; The same steps seen by the half-size pass, with its own Frame
     :low-group (group "beams half size" low-frame-buffer)
     :list-buffers [lists local blocks]
     :list-group (gpu/bind-group ctx "pass lists" list-bgl [{:binding 0 :buffer lists}])
     :list-compute-group (gpu/bind-group ctx "pass lists, made" list-compute-bgl
                                         [{:binding 1 :buffer list-params} {:binding 2 :buffer lists}
                                          {:binding 3 :buffer local} {:binding 4 :buffer blocks}
                                          {:binding 5 :buffer list-draws}])}))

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

(def ^:private list-draws-octets
  ;; beams.wgsl's list_draws: for each list, an indexed draw's 5 u32 and a
  ;; plain one's 4 at 32, 48 octets a list
  144)

(defn- list-draw
  "The octet in list_draws of list's (0 full size, 1 fanning, 2 half size)
   indexed draw, or its plain one."
  ^long [list indexed?]
  (+ (* 48 (long list)) (if indexed? 0 32)))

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

(defn- beam-pipelines
  "beams.wgsl's pipelines in module: per pixel, in pieces, the sweeps the
   pieces leave out (fanning out), shaded per pixel, each listed too, and
   the compute passes that make the lists. The lists are made in the
   module that draws them: their sort is then the vertex shaders' to the
   bit (09-performance.md, Pass lists)."
  [ctx {:keys [bgl listed-layout list-layout]} module label]
  (let [pipeline (fn [what layout vertex fragment]
                   (gpu/render-pipeline ctx {:label (str what label) :module module
                                             :layout (or layout (gpu/pipeline-layout ctx (str what label) [bgl]))
                                             :vertex vertex :fragment fragment
                                             :targets [{:format :rgba32float :blend :additive}]}))]
    {:module module
     :pipeline (pipeline "beams" nil "vs_main" "fs_main")
     :pipeline-pieces (pipeline "beams in pieces" nil "vs_pieces" "fs_pieces")
     :pipeline-fans (pipeline "beams fanning out" nil "vs_fans" "fs_main")
     :pipeline-listed (pipeline "beams listed" listed-layout "vs_main_listed" "fs_main")
     :pipeline-pieces-listed (pipeline "beams in pieces listed" listed-layout "vs_pieces_listed" "fs_pieces")
     :pipeline-fans-listed (pipeline "beams fanning out listed" listed-layout "vs_fans_listed" "fs_main")
     :list-pipelines (mapv #(gpu/compute-pipeline ctx {:label (str % label) :module module :layout list-layout :entry %})
                           ["cs_classify" "cs_scan" "cs_scatter"])}))

(defn- compact-pipelines
  "beam-pipelines with the compact kernel (beams.wgsl, COMPACT), made the
   first time a frame asks for it."
  [{:keys [ctx compact] :as st}]
  (or compact
      (let [src (shader-source "beams.wgsl")
            on (str/replace src "const COMPACT: bool = false;" "const COMPACT: bool = true;")]
        (when (= src on) (throw (ex-info "beams.wgsl has no COMPACT to set" {})))
        (beam-pipelines ctx st (gpu/shader ctx "beams.wgsl, compact kernel" on) ", compact kernel"))))

(defn- setup [{:keys [width height max-projectors format] :as opts}]
  (let [ctx (gpu/open)
        _ (when-not (gpu/has-feature? ctx :float32-blendable)
            (gpu/close ctx)
            (throw (ex-info "This GPU can't blend rgba32float (float32-blendable): the renderer needs it"
                            {:info (:info ctx)})))
        module (gpu/shader ctx "beams.wgsl" (shader-source "beams.wgsl"))
        ;; The pass lists' compute shaders read the frame, steps and projectors too
        bgl (gpu/bind-group-layout ctx "beams" [{:binding 0 :visibility #{:vertex :fragment :compute} :buffer :uniform}
                                                {:binding 1 :visibility #{:vertex :compute} :buffer :read-only-storage}
                                                {:binding 2 :visibility #{:vertex :compute} :buffer :read-only-storage}
                                                {:binding 3 :visibility #{:vertex :fragment} :texture :float :dimension :3d}
                                                {:binding 4 :visibility #{:vertex :fragment} :sampler :filtering}])
        list-bgl (gpu/bind-group-layout ctx "pass lists" [{:binding 0 :visibility #{:vertex} :buffer :read-only-storage}])
        list-compute-bgl (gpu/bind-group-layout ctx "pass lists, made" [{:binding 1 :visibility #{:compute} :buffer :uniform}
                                                                        {:binding 2 :visibility #{:compute} :buffer :storage}
                                                                        {:binding 3 :visibility #{:compute} :buffer :storage}
                                                                        {:binding 4 :visibility #{:compute} :buffer :storage}
                                                                        {:binding 5 :visibility #{:compute} :buffer :storage}])
        listed-layout (gpu/pipeline-layout ctx "beams listed" [bgl list-bgl])
        list-layout (gpu/pipeline-layout ctx "pass lists" [bgl list-compute-bgl])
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
            :bgl bgl :list-bgl list-bgl :list-compute-bgl list-compute-bgl
            :listed-layout listed-layout :list-layout list-layout
            :list-params (gpu/buffer ctx "pass lists' params" 16 #{:uniform :copy-dst})
            :list-draws (gpu/buffer ctx "pass lists' draws" list-draws-octets #{:storage :indirect})
            :noise noise
            :noise-view (gpu/view ctx noise :dimension :3d)
            :noise-sampler (gpu/sampler ctx "noise")
            :frame-buffer (gpu/buffer ctx "frame" frame-octets #{:uniform :copy-dst})
            :low-frame-buffer (gpu/buffer ctx "frame, half size" frame-octets #{:uniform :copy-dst})
            :low low :low-view low-view
            :projector-buffer (gpu/buffer ctx "projectors" (* (long max-projectors) projector-octets) #{:storage :copy-dst})
            :beams (beam-pipelines ctx {:bgl bgl :listed-layout listed-layout :list-layout list-layout} module "")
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

(def ^:private ripple-bound
  ;; The most a thin beam's column sums may vary with where between pixel
  ;; centres it passes, over their mean: the Gaussian's own, cut by its
  ;; outline at 2.5 sigmas and half a pixel, at a sigma of 1 to 1.2 px
  ;; (09-performance.md, A compact kernel). Under an 8-bit step at half
  ;; brightness
  0.0075)

(defn- bump
  "beams.wgsl's bump: the compact kernel at x sigmas, support k."
  ^double [^double k ^double x]
  (let [q (Math/max 0.0 (- 1.0 (/ (* x x) (* k k))))]
    (* (Math/exp (* -0.5 x x)) q q)))

(defn- ripple
  "How much the column sums of a line drawn with the bump of support r
   pixels (k sigmas) vary with where it passes between pixel centres, over
   their mean."
  ^double [^double k ^double r]
  (let [sigma (/ r k)
        sums (for [i (range 100)]
               (let [y0 (/ i 100.0)]
                 (reduce + (for [j (range (- -2 (long (Math/ceil r))) (+ 2 (long (Math/ceil r))))]
                             (bump k (/ (- (+ j 0.5) y0) sigma))))))
        mean (/ (reduce + sums) 100.0)]
    (/ (- (apply max sums) (apply min sums)) mean)))

(defn- kernel-params*
  "beams.wgsl's Frame.kernel for the compact kernel of support k sigmas, or
   zeros (the Gaussian) for nil or 0: [k, sigma's floor (px), 1 / the bump's
   integral, the endcap's beta]. The floor keeps the support to at least
   the narrowest width (px, in 0.05s) past which the ripple stays under
   ripple-bound for 2 px more (it falls with the width, unevenly), and
   sigma to at least fs_main's 0.6 px."
  [k]
  (if (or (nil? k) (zero? (double k)))
    [0.0 0.0 0.0 0.0]
    (let [k (double k)
          _ (when-not (<= 1.9 k 2.7)
              ;; The endcap's beta goes past 2 below 1.9 (it stops falling
              ;; monotonically) and under -1 above 2.74 (negative)
              (throw (ex-info ":support-sigmas is 1.9 to 2.7" {:support-sigmas k})))
          steps 4000
          h (/ (* 2.0 k) steps)
          ;; Simpson's rule
          integral (* (/ h 3.0)
                      (reduce + (for [i (range (inc steps))]
                                  (* (cond (or (zero? i) (= i steps)) 1.0 (odd? i) 4.0 :else 2.0)
                                     (bump k (+ (- k) (* i h)))))))
          widths (map #(* 0.05 %) (range 20 80))
          floor-px (first (filter (fn [r] (every? #(<= (ripple k %) ripple-bound)
                                                  (filter #(<= r % (+ r 2.0)) widths)))
                                  widths))]
      [k (max 0.6 (/ (double floor-px) k)) (/ 1.0 integral)
       (* (- (/ (Math/sqrt (/ Math/PI 2.0)) k) (/ 8.0 15.0)) (/ 105.0 8.0))])))

(def ^:private kernel-params (memoize kernel-params*))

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
   lens (09-performance.md, Both approximations). :along-pieces-half K, the
   half size's own count (the full size's being :along-pieces; 0 draws
   that pass per pixel), with the pass lists only. :pass-lists? (true),
   when either pass draws in pieces, has a compute pass sort the instances
   into each draw's own, so a vertex shader runs only its own instead of
   dropping the other's after working out its outline: the same image,
   less vertex work (09-performance.md, Pass lists). :support-sigmas K
   (1.9 to 2.7) draws each beam with a compact kernel, a Gaussian tapered
   to nothing at K sigmas, its outline no wider: fewer fragments, the same
   light (beams.wgsl, bump); nil or 0 (the default) is the Gaussian, its
   outline at 2.5 sigmas and half a pixel. It's a module of its own, with
   its own lists, so with the pieces and the lists as without. Each of
   these four a job's own overrides as well."
  [{:keys [width height] :as opts}]
  (let [executor (Executors/newSingleThreadExecutor
                  (reify ThreadFactory
                    (newThread [_ r] (doto (Thread. r "idn-mock-gpu") (.setDaemon true)))))
        r {:executor executor :width width :height height}
        st (try (on-gpu r #(setup (merge {:max-projectors 64 :format :rgba8unorm :timeout-ms 10000 :lowres-sweep-px 6.0
                                                     :pass-lists? true}
                                                    opts)))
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
   beam (0: not); kernel, Frame.kernel (kernel-params)."
  ^ByteBuffer [{:keys [position look-at fov-deg resolution exposure] :as camera} haze shutter-s rolling-s time-s
               {[vw vh] :size :keys [wide-px mode pieces kernel]}]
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
    (put-floats! b (or kernel [0 0 0 0]))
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

(def ^:private sweep-floats runs/floats-per-run)

(defn- projector-runs
  "The projectors' runs (runs/runs), in order: made across the cores, as
   frame-at makes the steps, but for those that came with them for this
   frame's key (frame-at's :runs?). Here, in pipelined frames
   (frame-pipelined!, submit-frame!) they overlap the GPU's frame before."
  [projectors rolling-s shutter-s height merge?]
  (let [k (conj (runs/key-of rolling-s shutter-s height) (boolean merge?))
        make (fn [p] (if (= k (:runs-key p)) p (runs/runs p rolling-s shutter-s height merge?)))
        todo (count (remove #(= k (:runs-key %)) projectors))]
    (if (> todo 1)
      (let [pool (ForkJoinPool/commonPool)
            tasks (mapv (fn [p] (if (= k (:runs-key p)) p (.submit pool ^Callable (fn [] (make p))))) projectors)]
        (mapv (fn [t] (if (instance? Future t)
                        (try (.get ^Future t) (catch ExecutionException e (throw (or (.getCause e) e))))
                        t))
              tasks))
      (mapv make projectors))))

(defn- steps-data
  "All the projectors' steps in one buffer, as beams.wgsl's Steps, and how
   many there are: [buffer n]. Each projector's runs (idn-mock.sim.runs),
   one after another, its number in each. :into, a direct buffer to reuse
   when it's big enough (the frame before's: the queue has copied it).
   :merge? false draws every step as it is (for comparing)."
  [projectors {:keys [rolling-s shutter-s height merge? ^ByteBuffer into] :or {merge? true}}]
  (let [rs (projector-runs projectors rolling-s shutter-s height merge?)
        sw (long sweep-floats)
        n (long (reduce + (map #(long (:run-count %)) rs)))
        octets (* (max 1 n) sw 4)
        ^ByteBuffer b (if (and into (>= (.capacity into) octets))
                        (.clear into)
                        (gpu/direct-buffer (+ octets (quot octets 4))))
        fb (.asFloatBuffer b)]
    (loop [[r & more] rs pi 0 at 0]
      (when r
        (let [m (long (:run-count r))]
          (.put fb (int (* at sw)) ^floats (:runs r) 0 (int (* m sw)))
          (dotimes [j m] (.put fb (int (+ (* (+ at j) sw) 7)) (float pi)))
          (recur more (inc pi) (+ at m)))))
    (.limit b (int octets))
    [b n]))

(defn- render! [{:keys [ctx ^WGPUBuffer piece-indices hdr-view ldr ldr-view ldr-readback list-params ^WGPUBuffer list-draws
                        tone-pipeline tone-group tone-params frame-buffer low-frame-buffer low-view projector-buffer bloom opts] :as st}
                {:keys [camera haze projectors shutter-s rolling-s time-s frame-number merge?] :as job}]
  (let [[data n] (steps-data projectors {:rolling-s rolling-s :shutter-s shutter-s :merge? (not= false merge?)
                                          :height (second (:resolution camera)) :into (:pack-buffer st)})
        n (long n)
        ;; Grown before the draws below take its bind groups
        st (assoc st :pack-buffer data)
        st (if (> n (long (:capacity st)))
             (do (apply gpu/release! (:steps-buffer st) (:group st) (:low-group st) (:list-group st) (:list-compute-group st)
                        (:list-buffers st))
                 (merge st (make-steps-buffer ctx st (* 2 n))))
             st)
        low (low-size opts)
        wide-px (:lowres-sweep-px opts)
        opt (fn [k] (if (contains? job k) (get job k) (get opts k)))
        clamp-pieces (fn ^long [k] (min (long max-pieces) (long (or k 0))))
        pieces (clamp-pieces (opt :along-pieces))
        kernel (kernel-params (opt :support-sigmas))
        compact? (pos? (double (first kernel)))
        st (if compact? (assoc st :compact (compact-pipelines st)) st)
        {:keys [pipeline pipeline-pieces pipeline-fans pipeline-listed pipeline-pieces-listed pipeline-fans-listed
                list-pipelines]} (if compact? (:compact st) (:beams st))
        blocks (quot (+ n (dec (long list-group))) (long list-group))
        ;; A dispatch's workgroups: 16M instances
        listable? (and (opt :pass-lists?) (pos? n) (<= blocks 65535))
        ;; The half size's own count needs the lists: without them each
        ;; vertex shader sorts as the other pass's would
        half-pieces (if (and listable? low (some? (opt :along-pieces-half)))
                      (clamp-pieces (opt :along-pieces-half))
                      pieces)
        ;; Fanning sweeps stay at full size whenever pieces are drawn
        fans-sharp? (or (pos? pieces) (and low (pos? half-pieces)))
        ;; Per pixel the vertices are cheap, and the lists save nothing
        ;; (09-performance.md); and vs_main_listed's sort, compiled apart
        ;; from vs_main's, puts a sweep a thousandth of a pixel either side
        ;; of :lowres-sweep-px in the other pass now and then
        lists? (and listable? fans-sharp?)
        index! (fn [^WGPURenderPassEncoder pass]
                 (.setIndexBuffer pass piece-indices WGPUIndexFormat/Uint16 0 (int (* 12 (long max-pieces)))))
        ;; One pass's draws: with pieces, its sweeps in pieces and the ones
        ;; whose image fans out per pixel (beams.wgsl, FAN), all of those
        ;; in the full size's. Unlisted, each vertex shader drops what
        ;; belongs to the other pass; listed, each draw runs its own list
        draw! (fn [^WGPURenderPassEncoder pass group low?]
                (.setBindGroup pass 0 group)
                (let [k (long (if low? half-pieces pieces))]
                  (cond
                    (and lists? low?)
                    (do (.setBindGroup pass 1 (:list-group st))
                        (if (pos? k)
                          (do (.setPipeline pass pipeline-pieces-listed) (index! pass)
                              (.drawIndexedIndirect pass list-draws (int (list-draw 2 true))))
                          (do (.setPipeline pass pipeline-listed)
                              (.drawIndirect pass list-draws (int (list-draw 2 false))))))

                    lists?
                    (do (.setBindGroup pass 1 (:list-group st))
                        (if (pos? k)
                          (do (.setPipeline pass pipeline-pieces-listed) (index! pass)
                              (.drawIndexedIndirect pass list-draws (int (list-draw 0 true))))
                          (do (.setPipeline pass pipeline-listed)
                              (.drawIndirect pass list-draws (int (list-draw 0 false)))))
                        (when fans-sharp?
                          (.setPipeline pass pipeline-fans-listed)
                          (.drawIndirect pass list-draws (int (list-draw 1 false)))))

                    (pos? k)
                    (do (.setPipeline pass pipeline-pieces) (index! pass)
                        (.drawIndexed pass (int (* 6 k)) (int n) 0 0 0)
                        (.setPipeline pass pipeline-fans)
                        (.draw pass 6 (int n) 0 0))

                    :else
                    (do (.setPipeline pass pipeline)
                        (.draw pass 6 (int n) 0 0)))))]
    (gpu/write-buffer! ctx frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                         {:wide-px wide-px :mode (if low -1 0) :pieces pieces :kernel kernel}))
    (when low
      (gpu/write-buffer! ctx low-frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                               {:size low :wide-px wide-px :mode 1 :pieces half-pieces :kernel kernel})))
    (when lists?
      (gpu/write-buffer! ctx list-params 0 (doto (gpu/direct-buffer 16)
                                             (.putInt (int n))
                                             (.putInt (int (bit-or (if low 1 0) (if fans-sharp? 2 0))))
                                             (.putInt (int (* 6 pieces)))
                                             (.putInt (int (* 6 (long half-pieces))))
                                             (.flip))))
    (gpu/write-buffer! ctx projector-buffer 0 (projectors-uniform projectors))
    (when (pos? n) (gpu/write-buffer! ctx (:steps-buffer st) 0 data))
    (gpu/write-buffer! ctx tone-params 0 (doto (gpu/direct-buffer 16) (put-floats! [(or frame-number 0) (:bloom camera 0) (:grain camera 0) (if low 1 0)]) (.flip)))
    (gpu/submit! ctx
                 (fn [encoder]
                   (when lists?
                     (gpu/compute-pass! encoder {:label "pass lists"}
                                        (fn [^WGPUComputePassEncoder pass]
                                          (.setBindGroup pass 0 (:group st))
                                          (.setBindGroup pass 1 (:list-compute-group st))
                                          (doseq [[p groups] (map vector list-pipelines [blocks 1 blocks])]
                                            (.setPipeline pass p)
                                            (.setDispatchWorkgroups pass (int groups) 1 1)))))
                   (gpu/render-pass! encoder {:target hdr-view :clear [0 0 0 0] :label "beams"}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (pos? n)
                                         (draw! pass (:group st) false))))
                   ;; Unlisted, every instance again: the vertex shader keeps
                   ;; the wide sweeps here and drops them from the pass
                   ;; above, a few hundred thousand vertices; in pieces,
                   ;; millions, which the lists save
                   (when low
                     (gpu/render-pass! encoder {:target low-view :clear [0 0 0 0] :label "beams half size"}
                                       (fn [^WGPURenderPassEncoder pass]
                                         (when (pos? n)
                                           (draw! pass (:low-group st) true)))))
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
   :along-pieces and :support-sigmas, the renderer's options for this frame."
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
