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
            [idn-mock.sim.beams :as beams]
            [idn-mock.sim.light :as light]
            [idn-mock.sim.optics :as optics]
            [idn-mock.sim.runs :as runs])
  (:import [com.github.xpenatan.webgpu WGPUBuffer WGPUComputePassEncoder WGPUIndexFormat WGPURenderPassEncoder]
           [java.nio ByteBuffer]
           [java.util.concurrent Callable ExecutorService Executors ExecutionException ForkJoinPool Future ThreadFactory]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const exposure-per-watt
  ;; Chosen by eye on docs/scenes/example.edn: a still 1 W beam ~15 m from
  ;; the camera comes out bright but not white
  4000.0)

(def ^:private ^:const frame-octets 256)
(def ^:private ^:const projector-octets 80)
(def ^:private ^:const step-octets
  ;; beams.wgsl's Step
  48)
(def ^:private ^:const strip-octets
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

(def ^:private ^:const list-group
  ;; beams.wgsl's LIST_GROUP
  256)

(defn- pass-lists
  "The pass lists' buffers for capacity instances (beams.wgsl's lists,
   list_local, list_blocks) and their bind groups, made with params and
   draws: the steps', or the strips'."
  [ctx {:keys [list-bgl list-compute-bgl]} label capacity params draws]
  (let [capacity (long capacity)
        lists (gpu/buffer ctx label (* 3 4 capacity) #{:storage})
        local (gpu/buffer ctx (str label ", per instance") (* 4 capacity) #{:storage})
        blocks (gpu/buffer ctx (str label ", per workgroup") (* 16 (quot (+ capacity (dec (long list-group))) (long list-group))) #{:storage})]
    {:buffers [lists local blocks]
     :group (gpu/bind-group ctx label list-bgl [{:binding 0 :buffer lists}])
     :compute-group (gpu/bind-group ctx (str label ", made") list-compute-bgl
                                    [{:binding 1 :buffer params} {:binding 2 :buffer lists}
                                     {:binding 3 :buffer local} {:binding 4 :buffer blocks}
                                     {:binding 5 :buffer draws}])}))

(defn- make-steps-buffer
  "The steps' buffer for capacity instances and the strips' for
   strip-capacity, and the pass lists for each (pass-lists), with their
   bind groups."
  [ctx {:keys [bgl frame-buffer low-frame-buffer projector-buffer noise-view noise-sampler
               list-params list-draws strip-list-params strip-list-draws] :as st} capacity strip-capacity]
  (let [capacity (long capacity)
        strip-capacity (long strip-capacity)
        b (gpu/buffer ctx "steps" (* capacity step-octets) #{:storage :copy-dst})
        sb (gpu/buffer ctx "strips" (* strip-capacity strip-octets) #{:storage :copy-dst})
        group (fn [label frame] (gpu/bind-group ctx label bgl [{:binding 0 :buffer frame}
                                                               {:binding 1 :buffer b}
                                                               {:binding 2 :buffer projector-buffer}
                                                               {:binding 3 :view noise-view}
                                                               {:binding 4 :sampler noise-sampler}
                                                               {:binding 5 :buffer sb}]))
        lists (pass-lists ctx st "pass lists" capacity list-params list-draws)
        strip-lists (pass-lists ctx st "strips' pass lists" strip-capacity strip-list-params strip-list-draws)]
    {:steps-buffer b
     :capacity capacity
     :strips-buffer sb
     :strip-capacity strip-capacity
     :group (group "beams" frame-buffer)
     ;; The same steps seen by the half-size pass, with its own Frame
     :low-group (group "beams half size" low-frame-buffer)
     :list-buffers (:buffers lists)
     :list-group (:group lists)
     :list-compute-group (:compute-group lists)
     :strip-list-buffers (:buffers strip-lists)
     :strip-list-group (:group strip-lists)
     :strip-list-compute-group (:compute-group strip-lists)}))

(def ^:private ^:const noise-size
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

(def ^:private ^:const list-draws-octets
  ;; beams.wgsl's list_draws: for each list, an indexed draw's 5 u32 and a
  ;; plain one's 4 at 32, 48 octets a list
  144)

(defn- list-draw
  "The octet in list_draws of list's (0 full size, 1 fanning, 2 half size)
   indexed draw, or its plain one."
  ^long [list indexed?]
  (+ (* 48 (long list)) (if indexed? 0 32)))

(def ^:private ^:const max-pieces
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
        (.putShort b (short (+ (* 2 (+ p (long cx))) (long cy))))))
    (.flip b)))

(defn- strip-indices
  "vs_strips' index buffer: a fan from vertex 0 (the hub) around the ring
   1..8 and back to 1 (beams.wgsl, vs_strips)."
  ^ByteBuffer []
  (let [b (gpu/direct-buffer 48)]
    (doseq [k (range 1 9)]
      (doseq [i [0 k (inc (long (mod k 8)))]]
        (.putShort b (short i))))
    (.flip b)))

(defn- beam-pipelines
  "beams.wgsl's pipelines in module: per pixel, in pieces, the sweeps the
   pieces leave out (fanning out), shaded per pixel, the strips, each
   listed too, and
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
     ;; Runs of sweeps as strips (:strips?), shaded per pixel
     :pipeline-strips (pipeline "strips" nil "vs_strips" "fs_strips")
     :pipeline-strips-listed (pipeline "strips listed" listed-layout "vs_strips_listed" "fs_strips")
     :list-pipelines (mapv #(gpu/compute-pipeline ctx {:label (str % label) :module module :layout list-layout :entry %})
                           ["cs_classify" "cs_scan" "cs_scatter"])}))

(defn- beams-source
  "beams.wgsl, with the compact kernel (COMPACT) when compact?."
  [compact?]
  (let [src (shader-source "beams.wgsl")]
    (if compact?
      (let [on (str/replace src "const COMPACT: bool = false;" "const COMPACT: bool = true;")]
        (when (= src on) (throw (ex-info "beams.wgsl has no COMPACT to set" {})))
        on)
      src)))

(defn- compact-pipelines
  "beam-pipelines with the compact kernel (beams.wgsl, COMPACT), made the
   first time a frame asks for it."
  [{:keys [ctx compact] :as st}]
  (or compact
      (beam-pipelines ctx st (gpu/shader ctx "beams.wgsl, compact kernel" (beams-source true)) ", compact kernel")))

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
                                                {:binding 4 :visibility #{:vertex :fragment} :sampler :filtering}
                                                {:binding 5 :visibility #{:vertex :compute} :buffer :read-only-storage}])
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
            :strip-list-params (gpu/buffer ctx "strips' pass lists' params" 16 #{:uniform :copy-dst})
            :strip-list-draws (gpu/buffer ctx "strips' pass lists' draws" list-draws-octets #{:storage :indirect})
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

(def ^:private ^:const ripple-bound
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
               (let [y0 (/ (double i) 100.0)]
                 (reduce + (for [j (range (- -2 (long (Math/ceil r))) (+ 2 (long (Math/ceil r))))]
                             (bump k (/ (- (+ (double j) 0.5) y0) sigma))))))
        mean (/ (double (reduce + sums)) 100.0)]
    (/ (- (double (apply max sums)) (double (apply min sums))) mean)))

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
          _ (when-not (and (<= 1.9 k) (<= k 2.7))
              ;; The endcap's beta goes past 2 below 1.9 (it stops falling
              ;; monotonically) and under -1 above 2.74 (negative)
              (throw (ex-info ":support-sigmas is 1.9 to 2.7" {:support-sigmas k})))
          steps 4000
          h (/ (* 2.0 k) steps)
          ;; Simpson's rule
          integral (* (/ h 3.0)
                      (double (reduce + (for [i (range (inc steps))]
                                          (let [i (long i)]
                                            (* (double (cond (or (zero? i) (= i steps)) 1.0 (odd? i) 4.0 :else 2.0))
                                               (bump k (+ (- k) (* i h)))))))))
          widths (map #(* 0.05 (double %)) (range 20 80))
          floor-px (first (filter (fn [r] (every? #(<= (ripple k %) ripple-bound)
                                                  (filter #(and (<= (double r) (double %)) (<= (double %) (+ (double r) 2.0))) widths)))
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
   its own lists, so with the pieces and the lists as without.
   :method :gather gathers the wide sweeps a pixel at a time from each
   projector's map of its light by direction (gather.wgsl) instead of
   shading their outlines: twice the frames from the side of a big rig, the
   same from in front (09-performance.md, An angular gather). :gather-bins
   (8, at most 32) and :gather-column-px (2.0) are its maps' resolution.
   :scatter, the default, is the outlines. With the others: the full size
   is drawn as :scatter draws it, in pieces and listed as asked, the
   fanning sweeps with it when in pieces; the wide sweeps the gather
   leaves (fanning, or near the lens) are drawn at half size per pixel, so
   :along-pieces-half doesn't apply; with no half size (:lowres-sweep-px
   0) neither do :along-pieces and the lists, all that isn't gathered
   being drawn per pixel. The compact kernel applies to all that's
   scattered; the gathered sweeps keep the gather's own weighting across
   (the Gaussian at its 0.6 px floor, over columns 1.67 sigmas or wider,
   which would blur the kernel's shape away). A rolling shutter is always
   scattered, with the rest as asked. :strips? true draws runs of a
   projector's sweeps that continue each other as strips, without the
   margins between them (beams.wgsl, vs_strips; joined in each
   projector's task, projector-runs), per pixel whatever :along-pieces,
   each wide or not as a whole and so in one pass, listed (their own
   lists) when the steps are; not with a rolling shutter or :merge?
   false. With the compact kernel there are no strips (their closed form
   across is the Gaussian's): the sweeps are drawn as they are. Gathered,
   the strips are drawn as scattered and the gather has what they leave.
   Each of these a job's own overrides as well (not the gather's maps'
   resolution)."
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

(defn- view-proj
  "The camera's projection times its view, column-major."
  ^doubles [camera]
  (let [v (optics/view camera) p (optics/projection camera)
        m (double-array 16)]
    (dotimes [c 4]
      (dotimes [r 4]
        (aset m (+ (* 4 c) r)
              (double (reduce + (for [k (range 4)] (* (aget ^doubles p (+ (* 4 (long k)) r)) (aget ^doubles v (+ (* 4 c) (long k))))))))))
    m))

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
        vp (view-proj camera)
        f (let [[x y z] (map - look-at position) x (double x) y (double y) z (double z)
                n (Math/sqrt (+ (* x x) (* y y) (* z z)))]
            [(/ x n) (/ y n) (/ z n)])
        right (let [[fx _ fz] f fx (double fx) fz (double fz) n (Math/hypot fx fz)] [(/ (- fz) n) 0.0 (/ fx n)])
        up (let [[rx ry rz] right [fx fy fz] f
                 rx (double rx) ry (double ry) rz (double rz) fx (double fx) fy (double fy) fz (double fz)]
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
          (put-floats! b (concat (subvec m (* 3 (long j)) (* 3 (inc (long j)))) [0])))))
    (when (empty? projectors) (put-floats! b (repeat 20 0)))
    (.flip b)))

(def ^:private ^:const sweep-floats runs/floats-per-run)

;; Strips: runs of sweeps drawn without margins between them

(def ^:private ^:const strip-floats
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

(defn- dot3d ^double [^doubles a ^doubles b]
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
                     (>= (dot3d ma mj) fan-cos) (>= (dot3d mj mb) fan-cos)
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

(defn- strip-join
  "One projector's runs (runs/runs: out, n of them, counts[i] steps in run
   i) that continue each other, as strips: [steps k strips m], steps the k
   runs in no strip, in order, and strips the m in one as beams.wgsl's
   StripStep, the projector number 0 in both (steps-data writes it). out
   is changed: a strip's sweeps meet where they're joined. Sweep i goes
   on into i + 1 when they're one after the other in time and direction,
   moving the same way, inside the shutter, and, seen from the camera,
   turning their planes (through the camera and the beam) the same way,
   neither fanning out (FAN), at about the same light per radian of that
   turn, and with lines on the image where they meet (join-turn). Where
   they meet both take the direction halfway between their ends, so their
   outlines share an edge. A projector's own: runs never cross from one
   to the next, so projector-runs joins them in each one's task."
  [^floats out n ^ints counts projector camera box shutter]
  (let [n (long n)
        sw (long sweep-floats) stf (long strip-floats)
        [cx cy cz] (map double (:position camera))
        ^doubles vp (view-proj camera)
        ;; The camera less the origin, unit, and line-ok?'s
        ws (object-array 1)
        scs (object-array 1)
        _ (let [[ox oy oz] (map double (:origin projector))
                ox (double ox) oy (double oy) oz (double oz)
                wx (- (double cx) ox) wy (- (double cy) oy) wz (- (double cz) oz)
                l (Math/sqrt (+ (* wx wx) (* wy wy) (* wz wz)))
                sc (double-array 25)]
            ;; The unit vector and the distance
            (aset ws 0 (if (> l 1e-9) (double-array [(/ wx l) (/ wy l) (/ wz l) l]) (double-array 4)))
            (aset sc 0 ox) (aset sc 1 oy) (aset sc 2 oz)
            (dotimes [c 3]
              (aset sc (+ 3 c) (double (nth (:min box) c)))
              (aset sc (+ 6 c) (double (nth (:max box) c))))
            ;; The clip w row of the view-projection
            (dotimes [c 4] (aset sc (+ 12 (* 4 c)) (aget vp (+ 3 (* 4 c)))))
            ;; In the haze and in front of the camera, every beam starts
            ;; on the image: no need to look
            (when (and (every? (fn [^long c] (let [v (aget sc c)] (and (< (+ (aget sc (+ 3 c)) 1e-3) v) (< v (- (aget sc (+ 6 c)) 1e-3))))) [0 1 2])
                       (> (+ (* (aget sc 12) ox) (* (aget sc 16) oy) (* (aget sc 20) oz) (aget sc 24)) 0.1))
              (aset sc 9 1.0))
            (aset scs 0 sc))
        ^booleans joined (boolean-array (max 1 n))
        ;; Each joined sweep's planes' turn (sine), for its light's density,
        ;; and its line's distance from the camera, over the projector's.
        ;; st: the last meeting point's distance; the run's least and most
        ;; of it, and of the light per radian of turn; its turn and length;
        ;; emit-strip!'s; the shutter
        ^objects ctx (object-array [out counts ws scs (double-array 3) (double-array 3) (double-array 3) (float-array 3)
                                    (double-array 12) (double-array (max 1 n)) (double-array (max 1 n)) joined
                                    nil (double-array 3) (double-array 3) nil (double-array (max 1 n))
                                    (double-array (* 3 (max 1 n)))])
        ^doubles st (aget ctx 8)
        _ (aset st 11 (double shutter))
        _ (aset st 6 1.0)
        member? (fn [^long i] (or (aget joined i) (and (pos? i) (aget joined (dec i)))))
        ;; The joins, and how many of the sweeps are in strips
        m (do (loop [i 0]
                (when (< i (dec n))
                  (let [t (join-turn ctx i)]
                    (if (pos? t)
                      (do (aset joined i true) (aset st 5 t) (aset st 6 (inc (aget st 6))))
                      (do (aset st 5 0.0) (aset st 6 1.0))))
                  (recur (inc i))))
              (loop [i 0 m 0] (if (< i n) (recur (inc i) (if (member? i) (inc m) m)) m)))
        m (long m)
        steps (float-array (* (max 1 (- n m)) sw))
        strips (float-array (* (max 1 m) stf))
        ^doubles lens (aget ctx 9) ^doubles turns (aget ctx 10) ^doubles dens (aget ctx 16)]
    (aset ctx 12 strips)
    (aset ctx 15 steps)
    ;; Then the strips and the rest
    (loop [i 0 k 0 s 0]
      (when (< i n)
        (if-not (member? i)
          (do (System/arraycopy out (* i sw) steps (* k sw) sw)
              (recur (inc i) (inc k) s))
          (do (when-not (and (pos? i) (aget joined (dec i)))
                ;; A run starts: its last sweep, its light
                (let [b (long (loop [b i] (if (aget joined b) (recur (inc b)) b)))]
                  (aset st 7 (double i))
                  (aset st 8 (double b))
                  (aset st 9 (double (loop [j i t 0.0] (if (<= j b) (recur (inc j) (+ t (/ (sweep-light out j) (aget lens j)))) t))))
                  (loop [j i] (when (<= j b) (aset dens j (density out lens turns j)) (recur (inc j))))
                  (aset st 10 0.0)))
              (emit-strip! ctx i s)
              (recur (inc i) k (inc s))))))
    [steps (- n m) strips m]))

(defn- projector-runs
  "The projectors' runs (runs/runs), in order: made across the cores, as
   frame-at makes the steps, but for those that came with them for this
   frame's key (frame-at's :runs?). Here, in pipelined frames
   (frame-pipelined!, submit-frame!) they overlap the GPU's frame before.
   With strips ({:camera :box}), each projector's runs joined into strips
   in the same task (strip-join), as :runs, :run-count, :strips and
   :strip-count."
  [projectors rolling-s shutter-s height merge? strips]
  (let [k (conj (runs/key-of rolling-s shutter-s height) (boolean merge?))
        cached? (fn [p] (= k (:runs-key p)))
        make (fn [p]
               (let [r (if (cached? p) p (runs/runs p rolling-s shutter-s height merge?))]
                 (if strips
                   ;; A copy: the joins move the sweeps' ends, and frame-at's
                   ;; runs may be drawn again
                   (let [[steps n joined m] (strip-join (aclone ^floats (:runs r)) (:run-count r) (:counts r) p
                                                        (:camera strips) (:box strips) shutter-s)]
                     {:runs steps :run-count n :strips joined :strip-count m})
                   r)))
        todo (if strips (count projectors) (count (remove cached? projectors)))]
    (if (> todo 1)
      (let [pool (ForkJoinPool/commonPool)
            tasks (mapv (fn [p] (if (and (not strips) (cached? p)) p (.submit pool ^Callable (fn [] (make p))))) projectors)]
        (mapv (fn [t] (if (instance? Future t)
                        (try (.get ^Future t) (catch ExecutionException e (throw (or (.getCause e) e))))
                        t))
              tasks))
      (mapv make projectors))))

(defn- pack!
  "The k floats-per of each of rs' (key a, its count count-key) one
   after another into a direct buffer (into, when it's big enough: the
   frame before's, which the queue has copied), each one's projector
   number at float 7: [buffer how-many]."
  [rs a count-key per ^ByteBuffer into]
  (let [per (long per)
        n (long (reduce + (map #(long (get % count-key 0)) rs)))
        octets (* (max 1 n) per 4)
        ^ByteBuffer b (if (and into (>= (.capacity into) octets))
                        (.clear into)
                        (gpu/direct-buffer (+ octets (quot octets 4))))
        fb (.asFloatBuffer b)]
    (loop [[r & more] rs pi 0 at 0]
      (when r
        (let [m (long (get r count-key 0))]
          (when (pos? m)
            (.put fb (int (* at per)) ^floats (get r a) 0 (int (* m per)))
            (dotimes [j m] (.put fb (int (+ (* (+ at j) per) 7)) (float pi))))
          (recur more (inc pi) (+ at m)))))
    (.limit b (int octets))
    [b n]))

(defn- steps-data
  "All the projectors' steps in one buffer, as beams.wgsl's Steps, and how
   many there are: [buffer n]. Each projector's runs (idn-mock.sim.runs),
   one after another, its number in each. :into, a direct buffer to reuse
   when it's big enough (the frame before's: the queue has copied it).
   :merge? false draws every step as it is (for comparing).
   With :strips {:camera :box}, runs of sweeps that continue each other
   come out apart, as strips (strip-join): [buffer n strips-buffer m],
   :strips-into the strips' buffer to reuse. Not with a rolling shutter: a
   row's window would cut a strip short where its sweeps don't know it."
  [projectors {:keys [rolling-s shutter-s height merge? into strips strips-into] :or {merge? true}}]
  (let [strips (when (and strips merge? (<= (double (or rolling-s 0.0)) 0.0)) strips)
        rs (projector-runs projectors rolling-s shutter-s height merge? strips)
        [b n] (pack! rs :runs :run-count sweep-floats into)]
    (if strips
      (let [[sb m] (pack! rs :strips :strip-count strip-floats strips-into)]
        [b n sb m])
      [b n])))

;; The angular gather (gather.wgsl, gather_mip.wgsl): :method :gather

(def ^:dynamic ^:private *gather-bins*
  ;; gather.wgsl's BINS: rows of theta a projector's block, one bit each of
  ;; a mask (the renderer's :gather-bins, 32 at most). The stress rig's N =
  ;; 32 frame at 8 is within 4/255 of 32's and the gather pass 22% faster
  ;; (09-performance.md): the centroid puts a bin's light where it is, and
  ;; the haze along a ray changes slowly enough
  8)

(def ^:private ^:const gather-max-columns 2048)

(def ^:private ^:const gather-max-level
  ;; gather_mip.wgsl's MAX_LEVEL: 256 columns a column at the coarsest
  8)

(def ^:private ^:const map-octets
  ;; gather.wgsl's GMap
  160)

(def ^:private ^:const atlas-width 8192)

(def ^:private ^:const tau (* 2.0 Math/PI))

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
        step (fn [i] (- (/ (* 2.0 (double i)) k) 1.0))
        pts (concat (for [i (range k)] [(step i) -1.0]) (for [i (range k)] [1.0 (step i)])
                    (for [i (range k)] [(- (double (step i))) 1.0]) (for [i (range k)] [-1.0 (- (double (step i)))]))]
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
                    d (double (mod (- (double (:lo b)) lo) tau))]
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
     :max-sin (if (and (<= th-min (/ Math/PI 2)) (<= (/ Math/PI 2) th-max)) 1.0 (max (Math/sin th-min) (Math/sin th-max)))}))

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
  (if (and (<= (double x0) 0.0) (<= 0.0 (double x1)) (<= (double y0) 0.0) (<= 0.0 (double y1)))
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
          (doseq [j (range 3)] (put-floats! b (concat (subvec colour (* 3 (long j)) (* 3 (inc (long j)))) [0])))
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

(defn- gather-pipelines
  "The gather's render pipelines for one kernel, made the first time a
   frame asks for them: beams.wgsl (COMPACT as compact?) and gather.wgsl
   as one module. The scatter passes keep beams.wgsl's own, so they're as
   they were; vs_rest and vs_splat share one, so they sort each sweep
   alike."
  [{:keys [ctx bgl]} {:keys [splat-bgl gather-bgl]} compact?]
  (let [label (if compact? ", compact kernel" "")
        module (gpu/shader ctx (str "gather.wgsl" label)
                           (str (beams-source compact?) "\n"
                                (.replace ^String (shader-source "gather.wgsl") "const BINS: u32 = 8u;"
                                          (str "const BINS: u32 = " *gather-bins* "u;"))))]
    {:rest (gpu/render-pipeline ctx {:label (str "gather: the rest" label) :module module
                                     :layout (gpu/pipeline-layout ctx "gather: the rest" [bgl])
                                     :vertex "vs_rest" :targets [{:format :rgba32float :blend :additive}]})
     :splat (gpu/render-pipeline ctx {:label (str "gather splat" label) :module module
                                      :layout (gpu/pipeline-layout ctx "gather splat" [bgl splat-bgl])
                                      :vertex "vs_splat" :fragment "fs_splat"
                                      :targets [{:format :rgba32float :blend :additive}]})
     :gather (gpu/render-pipeline ctx {:label (str "gather" label) :module module
                                       :layout (gpu/pipeline-layout ctx "gather" [bgl gather-bgl])
                                       :vertex "vs_full" :fragment "fs_gather"
                                       :targets [{:format :rgba32float :blend :additive}]})}))

(defn- gather-setup
  "The gather's buffers, its levels' compute pipelines and the layouts its
   render pipelines take (gather-pipelines), made the first time a frame
   wants them."
  [{:keys [ctx opts] :as st}]
  (let [mip-module (gpu/shader ctx "gather_mip.wgsl" (shader-source "gather_mip.wgsl"))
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
           :clear (gpu/compute-pipeline ctx {:label "gather masks clear" :module mip-module :layout mip-layout :entry "clear"})
           :build (gpu/compute-pipeline ctx {:label "gather levels" :module mip-module :layout mip-layout :entry "build"})
           :splat-bgl splat-bgl
           :splat-group (gpu/bind-group ctx "gather splat" splat-bgl [{:binding 0 :buffer maps} {:binding 1 :buffer params}])}]
    (gather-targets st g (* 4 (long *gather-bins*)) 4096)))

(defn- render*
  "render!'s frame. Scattered (:method :scatter), every instance's outline
   shaded: the full size and the half size, each in pieces or per pixel,
   listed or not. Gathered (:method :gather, gather.wgsl): the full size as
   scattered, the wide sweeps splatted into the projectors' maps, their
   levels and masks made, the wide sweeps the gather leaves (near the lens,
   fanning) drawn at half size per pixel (vs_rest), and the rest gathered
   a pixel at a time into the same target. With no half size, every sweep
   but those is gathered into the full one, the rest drawn there per pixel.
   Bloom, the tone map and the read-back are the same either way."
  [{:keys [ctx ^WGPUBuffer piece-indices ^WGPUBuffer strip-indices hdr-view ldr ldr-view ldr-readback
           list-params ^WGPUBuffer list-draws strip-list-params ^WGPUBuffer strip-list-draws
           tone-pipeline tone-group tone-params frame-buffer low-frame-buffer low-view projector-buffer bloom opts] :as st}
   {:keys [camera haze projectors shutter-s rolling-s time-s frame-number merge?] :as job}]
  (let [opt (fn [k] (if (contains? job k) (get job k) (get opts k)))
        kernel (kernel-params (opt :support-sigmas))
        compact? (pos? (double (first kernel)))
        ;; The strips have the Gaussian's closed form across them, not the
        ;; compact kernel's: with it, their sweeps are drawn as they are
        [data n strip-data m] (steps-data projectors {:rolling-s rolling-s :shutter-s shutter-s :merge? (not= false merge?)
                                                      :height (second (:resolution camera)) :into (:pack-buffer st)
                                                      :strips (when (and (opt :strips?) (not compact?)) {:camera camera :box (:box haze)})
                                                      :strips-into (:strips-pack-buffer st)})
        n (long n)
        m (long (or m 0))
        ;; Grown before the draws below take its bind groups
        st (assoc st :pack-buffer data :strips-pack-buffer (or strip-data (:strips-pack-buffer st)))
        st (if (or (> n (long (:capacity st))) (> m (long (:strip-capacity st))))
             (do (apply gpu/release! (:steps-buffer st) (:strips-buffer st) (:group st) (:low-group st)
                        (:list-group st) (:list-compute-group st) (:strip-list-group st) (:strip-list-compute-group st)
                        (concat (:list-buffers st) (:strip-list-buffers st)))
                 (merge st (make-steps-buffer ctx st (max (long (:capacity st)) (* 2 n)) (max (long (:strip-capacity st)) (* 2 m)))))
             st)
        low (low-size opts)
        wide-px (:lowres-sweep-px opts)
        ;; The gather's maps hold the whole shutter's light: a rolling
        ;; shutter's frame is scattered
        gather? (and (= :gather (opt :method)) (not (pos? (double (or rolling-s 0.0)))))
        clamp-pieces (fn ^long [k] (min (long max-pieces) (long (or k 0))))
        ;; Gathered with no half size, the full size is vs_rest's, per pixel
        pieces (long (if (and gather? (not low)) 0 (clamp-pieces (opt :along-pieces))))
        st (if compact? (assoc st :compact (compact-pipelines st)) st)
        {:keys [pipeline pipeline-pieces pipeline-fans pipeline-listed pipeline-pieces-listed pipeline-fans-listed
                list-pipelines]} (if compact? (:compact st) (:beams st))
        blocks (quot (+ n (dec (long list-group))) (long list-group))
        ;; A dispatch's workgroups: 16M instances
        listable? (and (opt :pass-lists?) (pos? n) (<= blocks 65535))
        ;; The half size's own count needs the lists: without them each
        ;; vertex shader sorts as the other pass's would. Gathered, what's
        ;; left at half size is per pixel
        half-pieces (long (cond gather? 0
                                (and listable? low (some? (opt :along-pieces-half))) (clamp-pieces (opt :along-pieces-half))
                                :else pieces))
        ;; Fanning sweeps stay at full size whenever pieces are drawn
        fans-sharp? (or (pos? pieces) (and low (pos? half-pieces)))
        ;; Per pixel the vertices are cheap, and the lists save nothing
        ;; (09-performance.md); and vs_main_listed's sort, compiled apart
        ;; from vs_main's, puts a sweep a thousandth of a pixel either side
        ;; of :lowres-sweep-px in the other pass now and then
        lists? (and listable? fans-sharp?)
        ;; The strips' own lists, made as the steps' are, when those are
        strip-blocks (quot (+ m (dec (long list-group))) (long list-group))
        strip-lists? (and lists? (pos? m) (<= strip-blocks 65535))
        index! (fn [^WGPURenderPassEncoder pass]
                 (.setIndexBuffer pass piece-indices WGPUIndexFormat/Uint16 0 (int (* 12 (long max-pieces)))))
        ;; The strips per pixel, in either pass: their outlines have no
        ;; margins between sweeps for vs_pieces to cut. Each is wide or not
        ;; as a whole (vs_strips), in one pass. Only with the Gaussian, its
        ;; module's
        strips! (fn [^WGPURenderPassEncoder pass low?]
                  (when (pos? m)
                    (.setIndexBuffer pass strip-indices WGPUIndexFormat/Uint16 0 48)
                    (if strip-lists?
                      (do (.setBindGroup pass 1 (:strip-list-group st))
                          (.setPipeline pass (:pipeline-strips-listed (:beams st)))
                          (.drawIndexedIndirect pass strip-list-draws (int (list-draw (if low? 2 0) true))))
                      (do (.setPipeline pass (:pipeline-strips (:beams st)))
                          (.drawIndexed pass 24 (int m) 0 0 0)))))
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
                        (.draw pass 6 (int n) 0 0))))
                (strips! pass low?))
        ;; The gather's maps, and the targets grown to hold them
        st (if (and gather? (not (:gather st))) (assoc st :gather (gather-setup st)) st)
        gm (when gather?
             (gather-maps camera projectors (or low (:resolution camera)) (:gather-column-px opts 2.0)))
        st (if-let [{:keys [rows masks]} gm]
             (let [g (:gather st)]
               (assoc st :gather (if (or (> (long rows) (long (:rows g))) (> (long masks) (long (:mask-capacity g))))
                                   (gather-targets st g (max (long rows) (long (:rows g))) (max (long masks) (long (:mask-capacity g))))
                                   g)))
             st)
        st (if (and gather? (not (get-in st [:gather :pipelines compact?])))
             (assoc-in st [:gather :pipelines compact?] (gather-pipelines st (:gather st) compact?))
             st)
        g (:gather st)
        gp (get-in g [:pipelines compact?])
        gather-group (if low (:low-group st) (:group st))]
    (gpu/write-buffer! ctx frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                         {:wide-px wide-px :mode (if low -1 0) :pieces pieces :kernel kernel}))
    (when low
      ;; Gathered with the fanning sweeps at full size, mode 2 keeps them
      ;; out of vs_rest's half size (gather.wgsl)
      (gpu/write-buffer! ctx low-frame-buffer 0 (frame-uniform camera haze shutter-s (or rolling-s 0.0) (or time-s 0.0)
                                                               {:size low :wide-px wide-px :mode (if (and gather? fans-sharp?) 2 1)
                                                                :pieces half-pieces :kernel kernel})))
    (when lists?
      (gpu/write-buffer! ctx list-params 0 (doto (gpu/direct-buffer 16)
                                             (.putInt (int n))
                                             (.putInt (int (bit-or (if low 1 0) (if fans-sharp? 2 0))))
                                             (.putInt (int (* 6 pieces)))
                                             (.putInt (int (* 6 half-pieces)))
                                             (.flip))))
    (when strip-lists?
      ;; Strips: wide ones to the half size (4); indexed draws of 24
      (gpu/write-buffer! ctx strip-list-params 0 (doto (gpu/direct-buffer 16)
                                                   (.putInt (int m))
                                                   (.putInt (int (bit-or (if low 1 0) 4)))
                                                   (.putInt 24)
                                                   (.putInt 24)
                                                   (.flip))))
    (gpu/write-buffer! ctx projector-buffer 0 (projectors-uniform projectors))
    (when (pos? n) (gpu/write-buffer! ctx (:steps-buffer st) 0 data))
    (when (pos? m) (gpu/write-buffer! ctx (:strips-buffer st) 0 strip-data))
    (when gm
      (gpu/write-buffer! ctx (:maps g) 0 (:data gm))
      (gpu/write-buffer! ctx (:params g) 0 (doto (gpu/direct-buffer 16) (put-floats! [atlas-width (:rows g) (:count gm) 0]) (.flip)))
      (gpu/write-buffer! ctx (:counts g) 0 (doto (gpu/direct-buffer 16) (.putInt (int (:masks gm))) (.putInt (int (:count gm)))
                                             (.putInt 0) (.putInt 0) (.flip))))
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
                                            (.setDispatchWorkgroups pass (int groups) 1 1))
                                          (when strip-lists?
                                            (.setBindGroup pass 1 (:strip-list-compute-group st))
                                            (doseq [[p groups] (map vector (:list-pipelines (:beams st)) [strip-blocks 1 strip-blocks])]
                                              (.setPipeline pass p)
                                              (.setDispatchWorkgroups pass (int groups) 1 1))))))
                   (gpu/render-pass! encoder {:target hdr-view :clear [0 0 0 0] :label "beams"}
                                     (fn [^WGPURenderPassEncoder pass]
                                       (when (or (pos? n) (pos? m))
                                         (if (and gather? (not low))
                                           (do (.setPipeline pass (:rest gp))
                                               (.setBindGroup pass 0 (:group st))
                                               (.draw pass 6 (int n) 0 0)
                                               (strips! pass false))
                                           (draw! pass (:group st) false)))))
                   (if gather?
                     (let [{:keys [rows masks chunks]} gm]
                       (gpu/render-pass! encoder {:target (:atlas-view g) :clear [0 0 0 0] :label "gather splat"}
                                         (fn [^WGPURenderPassEncoder pass]
                                           (when (and (pos? n) (pos? (long rows)))
                                             (.setPipeline pass (:splat gp))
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
                                           ;; The half size's wide sweeps the gather leaves,
                                           ;; and its strips: they're never gathered
                                           (when (and low (or (pos? n) (pos? m)))
                                             (.setPipeline pass (:rest gp))
                                             (.setBindGroup pass 0 gather-group)
                                             (.draw pass 6 (int n) 0 0)
                                             (strips! pass true))
                                           (.setPipeline pass (:gather gp))
                                           (.setBindGroup pass 0 gather-group)
                                           (.setBindGroup pass 1 (:gather-group g))
                                           (.draw pass 3 1 0 0))))
                     ;; Unlisted, every instance again: the vertex shader
                     ;; keeps the wide sweeps here and drops them from the
                     ;; pass above, a few hundred thousand vertices; in
                     ;; pieces, millions, which the lists save
                     (when low
                       (gpu/render-pass! encoder {:target low-view :clear [0 0 0 0] :label "beams half size"}
                                         (fn [^WGPURenderPassEncoder pass]
                                           (when (or (pos? n) (pos? m))
                                             (draw! pass (:low-group st) true))))))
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

(defn- render!
  "A frame, drawn as job's :method says (else the renderer's): :scatter,
   every instance's outline shaded, or :gather (render*)."
  [st job]
  (binding [*gather-bins* (:gather-bins (:opts st) 8)]
    (render* st job)))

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

(defn- clamped-texel
  "The offset in an lw x lh RGBA image of texel x, y, clamped to its edge."
  ^long [^long lw ^long lh ^long x ^long y]
  (* 4 (+ (Math/max 0 (Math/min (dec lw) x)) (* lw (Math/max 0 (Math/min (dec lh) y))))))

(defn- add-upsampled!
  "Adds the half-size image lo (lw x lh) into img (w x h), bilinear, as
   tonemap.wgsl's upsample does."
  [^floats img w h ^floats lo lw lh]
  (let [w (long w) h (long h) lw (long lw) lh (long lh)]
    (dotimes [y h]
      (let [qy (- (/ (* (+ y 0.5) lh) h) 0.5) iy (long (Math/floor qy)) fy (- qy iy)]
        (dotimes [x w]
          (let [qx (- (/ (* (+ x 0.5) lw) w) 0.5) ix (long (Math/floor qx)) fx (- qx ix)
                o (* 4 (+ x (* y w)))]
            (dotimes [c 3]
              (let [top (+ (* (- 1.0 fx) (aget lo (+ c (clamped-texel lw lh ix iy))))
                           (* fx (aget lo (+ c (clamped-texel lw lh (inc ix) iy)))))
                    bottom (+ (* (- 1.0 fx) (aget lo (+ c (clamped-texel lw lh ix (inc iy)))))
                              (* fx (aget lo (+ c (clamped-texel lw lh (inc ix) (inc iy))))))]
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
   :along-pieces, :support-sigmas, :method and :strips?, the renderer's
   options for this frame."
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
   (f frame times) there, times being System/nanoTime when this thread took
   the job (:started-ns), the GPU had it (:submitted-ns) and the frame was
   back (:image-ns). Returns a Future of f's value, so a caller can keep one
   frame in flight while it gets the next ready."
  ^java.util.concurrent.Future [{:keys [^ExecutorService executor state]} job f]
  (.submit executor
           ^Callable (fn []
                       (let [started (System/nanoTime)
                             st (render! @state job)
                             submitted (System/nanoTime)]
                         (reset! state st)
                         (let [frame (read-ldr st)]
                           (f frame {:started-ns started :submitted-ns submitted :image-ns (System/nanoTime)}))))))
