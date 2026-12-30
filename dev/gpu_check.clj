(ns gpu-check
  "The GPU spike (docs/plans/simulator/02-gpu-spike.md): a WebGPU device with
  no window, additive float blending, an atomic fallback, tone mapping and
  read-back, beside a JavaFX stage. Prints a report, writes
  target/gpu-check.png, exits 1 when a check fails.

    clj -M:<platform>:sim:gpu-check [--no-fx] [--backend metal|vulkan|dx12|gl]"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [idn-mock.gpu :as gpu])
  (:import [com.github.xpenatan.webgpu WGPU WGPUCommandEncoder WGPUComputePassEncoder WGPURenderPassEncoder]
           [java.awt.image BufferedImage]
           [java.nio ByteBuffer]
           [java.util Random]
           [java.util.concurrent ArrayBlockingQueue CountDownLatch TimeUnit]
           [javafx.animation AnimationTimer]
           [javafx.application Platform]
           [javafx.scene Node Scene]
           [javafx.scene.control Label]
           [javafx.scene.image ImageView PixelFormat WritableImage]
           [javafx.scene.layout VBox]
           [javafx.stage Stage]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(def width 1920)
(def height 1080)
(def quad-octets 32)
(def max-quads 1000000)
(def check-quads
  "How many quads the checks draw; the timing draws other counts too."
  100000)

(defn- shader-source [file]
  (slurp (io/resource (str "idn_mock/sim/check/" file))))

(defn- report [& parts] (println (apply str parts)))

(defn- ms ^double [^long nanos] (/ nanos 1e6))

(defmacro ^:private timed
  "[nanoseconds result]"
  [& body]
  `(let [t# (System/nanoTime) r# (do ~@body)] [(- (System/nanoTime) t#) r#]))

;; ---------------------------------------------------------------------------
;; Quads

(def ^:private colour
  ;; 0.001 isn't a power of two, so the float sums round as a beam's would.
  (mapv float [0.001 0.0005 0.00025 0.001]))

(def ^:private quad-size 32)

(defn- fill-check-quads!
  "`n` 32 x 32 quads on whole pixels, one in ten stacked on the centre (a
  dwell point), the rest anywhere. Returns what the target should hold."
  [^ByteBuffer b n]
  (let [rnd (Random. 7255)
        cx (quot width 2) cy (quot height 2)
        x-hot (- cx (quot quad-size 2)) y-hot (- cy (quot quad-size 2))
        [r g bl a] colour]
    (.clear b)
    (loop [i 0 covering 0]
      (if (< i n)
        (let [hot? (zero? (mod i 10))
              x (if hot? x-hot (.nextInt rnd (- width quad-size -1)))
              y (if hot? y-hot (.nextInt rnd (- height quad-size -1)))]
          (doto b
            (.putFloat (float x)) (.putFloat (float y)) (.putFloat (float quad-size)) (.putFloat (float quad-size))
            (.putFloat r) (.putFloat g) (.putFloat bl) (.putFloat a))
          (recur (inc i) (if (and (<= x cx) (< cx (+ x quad-size)) (<= y cy) (< cy (+ y quad-size)))
                           (inc covering) covering)))
        (do (.flip b)
            {:total (mapv #(* (double n) quad-size quad-size (double %)) colour)
             :centre (mapv #(* (double covering) (double %)) colour)
             :covering covering})))))

(defn- fill-lissajous-quads!
  "A laser figure for the eye: `n` 3 x 3 quads along a 3:2 Lissajous curve,
  its phase moving with `frame`, colour turning along it."
  [^ByteBuffer b n frame]
  (.clear b)
  (let [phase (* 0.05 (double frame))
        k (/ (* 2 Math/PI) n)]
    (dotimes [i n]
      (let [t (* i k)
            x (+ (/ width 2.0) (* 0.42 width (Math/sin (+ (* 3 t) phase))))
            y (+ (/ height 2.0) (* 0.42 height (Math/sin (* 2 t))))
            e 0.008]
        (doto b
          (.putFloat (- x 1.5)) (.putFloat (- y 1.5)) (.putFloat 3.0) (.putFloat 3.0)
          (.putFloat (* e (+ 0.5 (* 0.5 (Math/sin t)))))
          (.putFloat (* e (+ 0.5 (* 0.5 (Math/sin (+ t 2.1))))))
          (.putFloat (* e (+ 0.5 (* 0.5 (Math/sin (+ t 4.2))))))
          (.putFloat e)))))
  (.flip b))

;; ---------------------------------------------------------------------------
;; GPU state

(defn- uniform! [ctx label floats-or-ints]
  (let [b (gpu/buffer ctx label 16 #{:uniform :copy-dst})
        data (gpu/direct-buffer 16)]
    (doseq [v floats-or-ints]
      (if (float? v) (.putFloat data (float v)) (.putInt data (int v))))
    (gpu/write-buffer! ctx b 0 (.flip data))
    b))

(defn- setup [ctx]
  (let [quads (gpu/buffer ctx "quads" (* max-quads quad-octets) #{:storage :copy-dst})
        frame (uniform! ctx "frame" [(float width) (float height) (float 0) (float 0)])
        quad-module (gpu/shader ctx "quads.wgsl" (shader-source "quads.wgsl"))
        quad-bgl (gpu/bind-group-layout ctx "quads" [{:binding 0 :visibility #{:vertex} :buffer :read-only-storage}
                                                     {:binding 1 :visibility #{:vertex} :buffer :uniform}])
        quad-layout (gpu/pipeline-layout ctx "quads" [quad-bgl])
        quad-group (gpu/bind-group ctx "quads" quad-bgl [{:binding 0 :buffer quads} {:binding 1 :buffer frame}])
        targets (into {}
                      (for [f [:rgba32float :rgba16float]
                            :when (or (= f :rgba16float) (gpu/has-feature? ctx :float32-blendable))]
                        (let [t (gpu/texture ctx (name f) width height f #{:render-attachment :texture-binding :copy-src})]
                          [f {:texture t
                              :view (gpu/view ctx t)
                              :pipeline (gpu/render-pipeline ctx {:label (str "quads " (name f)) :layout quad-layout
                                                                  :module quad-module
                                                                  :targets [{:format f :blend :additive}]})}])))
        tone-module (gpu/shader ctx "tonemap.wgsl" (shader-source "tonemap.wgsl"))
        tone-bgl (gpu/bind-group-layout ctx "tonemap" [{:binding 0 :visibility #{:fragment} :texture :unfilterable-float}
                                                       {:binding 1 :visibility #{:fragment} :buffer :uniform}])
        tone-layout (gpu/pipeline-layout ctx "tonemap" [tone-bgl])
        exposure (uniform! ctx "exposure" [(float 2.5) (float 0) (float 0) (float 0)])
        tone-groups (into {} (for [[f {:keys [view]}] targets]
                               [f (gpu/bind-group ctx (str "tonemap " (name f)) tone-bgl
                                                  [{:binding 0 :view view} {:binding 1 :buffer exposure}])]))
        ldr (into {} (for [f [:rgba8unorm :bgra8unorm]]
                       (let [t (gpu/texture ctx (name f) width height f #{:render-attachment :copy-src})]
                         [f {:texture t :view (gpu/view ctx t)
                             :pipeline (gpu/render-pipeline ctx {:label (str "tonemap " (name f)) :layout tone-layout
                                                                 :module tone-module
                                                                 :targets [{:format f}]})}])))
        row-8 (gpu/padded-row (* width 4))
        timestamps? (gpu/has-feature? ctx :timestamp-query)]
    {:quads quads :quad-group quad-group :targets targets
     :tone-module tone-module :tone-groups tone-groups :ldr ldr
     :ldr-readback (gpu/buffer ctx "8-bit read-back" (* row-8 height) #{:map-read :copy-dst})
     :ldr-out (gpu/direct-buffer (* row-8 height))
     :hdr-readback (gpu/buffer ctx "float read-back" (* (gpu/padded-row (* width 16)) height) #{:map-read :copy-dst})
     :hdr-out (gpu/direct-buffer (* (gpu/padded-row (* width 16)) height))
     :staging (gpu/direct-buffer (* max-quads quad-octets))
     :queries (when timestamps? (gpu/query-set ctx "passes" 4))
     :query-resolve (when timestamps? (gpu/buffer ctx "query resolve" 32 #{:query-resolve :copy-src}))
     :query-readback (when timestamps? (gpu/buffer ctx "query read-back" 32 #{:map-read :copy-dst}))}))

(defn- upload-quads!
  "The staging buffer's quads to the GPU's."
  [ctx {:keys [quads staging]}]
  (gpu/write-buffer! ctx quads 0 staging))

(defn- finest-target
  "The most precise of the float targets this device can blend into."
  [{:keys [targets]}]
  (if (:rgba32float targets) :rgba32float :rgba16float))

(defn- draw-quads! [encoder {:keys [quad-group queries] :as state} fmt n]
  (let [{:keys [view pipeline]} (get-in state [:targets fmt])]
    (gpu/render-pass! encoder {:target view :clear [0 0 0 0] :timestamps (when queries [queries 0 1])}
                      (fn [^WGPURenderPassEncoder pass]
                        (.setPipeline pass pipeline)
                        (.setBindGroup pass 0 quad-group)
                        (.draw pass 6 (int n) 0 0)))))

(defn- tone-map! [encoder {:keys [tone-groups queries] :as state} fmt out]
  (let [{:keys [view pipeline]} (get-in state [:ldr out])]
    (gpu/render-pass! encoder {:target view :timestamps (when queries [queries 2 3])}
                      (fn [^WGPURenderPassEncoder pass]
                        (.setPipeline pass pipeline)
                        (.setBindGroup pass 0 (tone-groups fmt))
                        (.draw pass 3 1 0 0)))))

(defn- pass-times
  "GPU milliseconds of the quad pass, and of it and the tone-map pass, from the
  timestamps resolved in the last submit."
  [ctx {:keys [query-readback]}]
  (when query-readback
    (let [b (gpu/read-buffer! ctx query-readback 32)
          t (fn [i] (.getLong b (int (* 8 i))))]
      ;; Both passes from the first's start: on a tiler (Apple's GPUs) the
      ;; tone map's own begin and end overlap the quad pass, so its time
      ;; alone isn't meaningful.
      [(ms (- (t 1) (t 0))) (ms (- (t 3) (t 0)))])))

(defn- resolve-times!
  "Resolves the first `n` timestamps (default 4). Only ones written in this
  submit: on Vulkan the copy waits for an unwritten query (over 30 s on
  NVIDIA's driver, 20 s on Mesa's Intel one); Metal doesn't."
  ([encoder state] (resolve-times! encoder state 4))
  ([encoder {:keys [queries query-resolve query-readback]} n]
   (when queries
     (gpu/resolve-queries! encoder queries n query-resolve)
     (gpu/copy-buffer! encoder query-resolve query-readback (* 8 n)))))

(defn- read-hdr! [ctx {:keys [targets hdr-readback hdr-out]} fmt]
  (let [{:keys [texture]} (targets fmt)
        texel (get-in gpu/formats [fmt :bytes])
        row (gpu/submit! ctx #(gpu/copy-texture-to-buffer! % texture hdr-readback width height texel))]
    {:row row :buffer (gpu/read-buffer! ctx hdr-readback (* row height) hdr-out 10000)}))

(defn- read-ldr!
  "The 8-bit target, rows packed: width x height x 4 octets."
  ^bytes [ctx {:keys [ldr ldr-readback ldr-out]} out]
  (let [row (gpu/submit! ctx #(gpu/copy-texture-to-buffer! % (get-in ldr [out :texture]) ldr-readback width height 4))]
    (gpu/unpad (gpu/read-buffer! ctx ldr-readback (* row height) ldr-out 10000) row (* width 4) height)))

(defn- hdr-pixel
  "Pixel [x y] of a float read-back as four doubles."
  [{:keys [^ByteBuffer buffer row]} fmt x y]
  (let [texel (get-in gpu/formats [fmt :bytes])
        at (+ (* (long y) (long row)) (* (long x) (long texel)))]
    (mapv (fn [c]
            (if (= fmt :rgba32float)
              (double (.getFloat buffer (int (+ at (* 4 c)))))
              (double (Float/float16ToFloat (.getShort buffer (int (+ at (* 2 c))))))))
          (range 4))))

(defn- hdr-sums [{:keys [^ByteBuffer buffer row]} fmt]
  (let [sums (double-array 4)
        row (long row)
        f32? (= fmt :rgba32float)]
    (dotimes [y height]
      (let [base (* y row)]
        (dotimes [i (* width 4)]
          (let [c (bit-and i 3)
                v (if f32?
                    (.getFloat buffer (int (+ base (* 4 i))))
                    (Float/float16ToFloat (.getShort buffer (int (+ base (* 2 i))))))]
            (aset sums c (+ (aget sums c) v))))))
    (vec sums)))

;; ---------------------------------------------------------------------------
;; The checks. Each returns true when it passes.

(def ^:private results (atom []))

(defn- result! [check ok? & detail]
  (swap! results conj [check ok?])
  (report (if ok? "  PASS " "  FAIL ") check (when (seq detail) (str ": " (apply str detail)))))

(defn- relative-error [actual expected]
  (if (zero? (double expected)) 0.0 (/ (- (double actual) (double expected)) (double expected))))

(defn- pct [x] (format "%+.4f%%" (* 100 (double x))))

(defn- check-adapter [ctx]
  (report "\n1. Adapter and device, no window or surface")
  (let [{:keys [backend adapter-type vendor vendor-id device device-id description architecture]} (:info ctx)]
    (report "  backend " backend ", " adapter-type ", device \"" device "\" (" device-id
            "), vendor \"" vendor "\" (" vendor-id ")"
            (when (seq architecture) (str ", architecture " architecture))
            (when (seq description) (str ", " description))))
  (doseq [[k v] (:adapter-limits ctx)]
    (report "  adapter " (name k) " " v (when (not= v (get-in ctx [:limits k])) (str " (device has the default " (get-in ctx [:limits k]) ")"))))
  (result! "device on a worker thread, no surface" true (.getName (Thread/currentThread))))

(defn- check-features [ctx]
  (report "\n2. Features")
  (report "  device features: " (str/join " " (:features ctx)))
  (report "  float32-blendable " (if (gpu/has-feature? ctx :float32-blendable) "yes" "NO")
          ", timestamp-query " (if (gpu/has-feature? ctx :timestamp-query) "yes" "NO")
          "; rgba16float blending is core")
  (result! "features read" true))

(defn- check-blending [ctx state]
  (report "\n3. 100k additive 32x32 quads into 1920x1080, one in ten stacked on the centre")
  (let [expected (fill-check-quads! (:staging state) check-quads)]
    (upload-quads! ctx state)
    (doseq [fmt [:rgba32float :rgba16float]]
      (if-not (get-in state [:targets fmt])
        (report "  " (name fmt) ": not blendable here, skipped")
        (do
          (gpu/submit! ctx #(draw-quads! % state fmt check-quads))
          (let [back (read-hdr! ctx state fmt)
                sums (hdr-sums back fmt)
                errors (mapv relative-error sums (:total expected))
                worst (apply max-key #(Math/abs (double %)) errors)
                centre (hdr-pixel back fmt (quot width 2) (quot height 2))
                centre-error (relative-error (first centre) (first (:centre expected)))]
            (report "  " (name fmt) ": sum r g b a " (str/join " " (map #(format "%.3f" %) sums))
                    ", expected " (str/join " " (map #(format "%.3f" %) (:total expected))))
            (report "  " (name fmt) ": worst channel error " (pct worst)
                    "; centre pixel (" (:covering expected) " quads) r " (format "%.5f" (first centre))
                    ", expected " (format "%.5f" (first (:centre expected))) " (" (pct centre-error) ")")
            (if (= fmt :rgba32float)
              (result! "rgba32float sum within 0.1%" (< (Math/abs (double worst)) 0.001) (pct worst))
              (result! "rgba16float blends (error reported, not judged)" true (pct worst)))))))))

(defn- check-atomics
  "Returns (accumulate! n), which adds up the n quads last uploaded, for the
  timing."
  [ctx state]
  (report "\n4. The same quads as fixed point into atomic<u32>, a compute pass")
  (let [scale (double (bit-shift-left 1 24))
        module (gpu/shader ctx "accumulate.wgsl" (shader-source "accumulate.wgsl"))
        bgl (gpu/bind-group-layout ctx "accumulate" [{:binding 0 :visibility #{:compute} :buffer :read-only-storage}
                                                     {:binding 1 :visibility #{:compute} :buffer :uniform}
                                                     {:binding 2 :visibility #{:compute} :buffer :storage}])
        pipeline (gpu/compute-pipeline ctx {:label "accumulate" :layout (gpu/pipeline-layout ctx "accumulate" [bgl])
                                            :module module})
        size (* width height 4 4)
        accum (gpu/buffer ctx "accumulator" size #{:storage :copy-src :copy-dst})
        readback (gpu/buffer ctx "accumulator read-back" size #{:map-read :copy-dst})
        params (gpu/buffer ctx "accumulate params" 32 #{:uniform :copy-dst})
        params-data (gpu/direct-buffer 32)
        group (gpu/bind-group ctx "accumulate" bgl [{:binding 0 :buffer (:quads state)} {:binding 1 :buffer params}
                                                    {:binding 2 :buffer accum}])
        accumulate! (fn [n-quads]
                      (doto params-data
                        (.clear) (.putInt width) (.putInt height) (.putInt n-quads) (.putFloat (float scale))
                        (.putInt (min n-quads 65535)) (.putInt 0) (.putInt 0) (.putInt 0))
                      (gpu/write-buffer! ctx params 0 (.flip params-data))
                      (gpu/submit! ctx (fn [^WGPUCommandEncoder e]
                                         (.clearBuffer e accum 0 size)
                                         (gpu/compute-pass! e {:timestamps (when (:queries state) [(:queries state) 0 1])}
                                                            (fn [^WGPUComputePassEncoder pass]
                                                              (.setPipeline pass pipeline)
                                                              (.setBindGroup pass 0 group)
                                                              (.setDispatchWorkgroups pass (int (min n-quads 65535))
                                                                                      (int (Math/ceil (/ n-quads 65535.0))) 1)))
                                         (resolve-times! e state 2)
                                         (gpu/copy-buffer! e accum readback size))))
        _ (fill-check-quads! (:staging state) check-quads)
        _ (upload-quads! ctx state)
        _ (accumulate! check-quads)
        back (gpu/read-buffer! ctx readback size)
        sums (long-array 4)
        _ (dotimes [i (* width height 4)]
            (let [c (bit-and i 3)]
              (aset sums c (+ (aget sums c) (Integer/toUnsignedLong (.getInt back (int (* 4 i))))))))
        units (mapv #(Math/round (* scale (double %))) colour)
        exact (mapv #(* check-quads quad-size quad-size (long %)) units)
        true-total (mapv #(* check-quads quad-size quad-size (double %)) colour)]
    (report "  fixed point: " (long scale) " units per 1.0, so a pixel holds up to "
            (format "%.1f" (/ 4294967295.0 scale)) " per channel")
    (report "  sums (units) " (str/join " " (vec sums)) ", expected " (str/join " " exact))
    (report "  vs the true sums: " (str/join " " (map #(pct (relative-error (/ (double %1) scale) %2)) (vec sums) true-total))
            " (rounding the per-quad value to whole units)")
    (result! "atomic<u32> sums exact" (= (vec sums) exact))
    accumulate!))

(defn- srgb ^double [^double c]
  (if (<= c 0.0031308) (* 12.92 c) (- (* 1.055 (Math/pow c (/ 1 2.4))) 0.055)))

(defn- check-tone-map [ctx state png]
  (report "\n5. Tone map to rgba8unorm, padded read-back, PNG")
  (let [fmt (finest-target state)]
    (fill-lissajous-quads! (:staging state) check-quads 0)
    (upload-quads! ctx state)
    (gpu/submit! ctx (fn [e] (draw-quads! e state fmt check-quads) (tone-map! e state fmt :rgba8unorm)))
    (let [hdr (read-hdr! ctx state fmt)
          rgba (read-ldr! ctx state :rgba8unorm)
          rnd (Random. 1)
          worst (reduce max 0
                        (for [_ (range 20000)
                              :let [x (.nextInt rnd width) y (.nextInt rnd height)
                                    light (hdr-pixel hdr fmt x y)]
                              c (range 3)]
                          (let [want (Math/round (* 255 (srgb (- 1 (Math/exp (* -2.5 (max 0.0 (double (light c)))))))))
                                got (bit-and 0xff (aget rgba (+ (* 4 (+ x (* y width))) c)))]
                            (Math/abs (- want got)))))
          image (BufferedImage. width height BufferedImage/TYPE_INT_RGB)
          lit (atom 0)]
      (dotimes [i (* width height)]
        (let [r (bit-and 0xff (aget rgba (* 4 i)))
              g (bit-and 0xff (aget rgba (+ 1 (* 4 i))))
              b (bit-and 0xff (aget rgba (+ 2 (* 4 i))))]
          (when (pos? (+ r g b)) (swap! lit inc))
          (.setRGB image (mod i width) (quot i width) (unchecked-int (bit-or (bit-shift-left r 16) (bit-shift-left g 8) b)))))
      (io/make-parents png)
      (ImageIO/write image "png" (io/file png))
      (report "  " (format "%.1f%%" (* 100.0 (/ @lit (* width height)))) " of pixels lit; "
              "GPU vs CPU tone map at 20000 pixels: worst difference " worst "/255")
      (result! (str "tone map matches, PNG at " png) (and (<= worst 1) (pos? @lit)))))
  ;; 1920 x 4 octets is already a multiple of 256: an odd width checks the
  ;; padding is undone right.
  (let [w 333 h 17
        t (gpu/texture ctx "pattern" w h :rgba8unorm #{:render-attachment :copy-src})
        v (gpu/view ctx t)
        pipeline (gpu/render-pipeline ctx {:label "pattern" :layout (gpu/pipeline-layout ctx "pattern" [])
                                           :module (:tone-module state) :fragment "fs_pattern"
                                           :targets [{:format :rgba8unorm}]})
        row (gpu/padded-row (* w 4))
        readback (gpu/buffer ctx "pattern read-back" (* row h) #{:map-read :copy-dst})
        _ (gpu/submit! ctx (fn [e]
                             (gpu/render-pass! e {:target v}
                                               (fn [^WGPURenderPassEncoder pass]
                                                 (.setPipeline pass pipeline) (.draw pass 3 1 0 0)))
                             (gpu/copy-texture-to-buffer! e t readback w h 4)))
        ^bytes packed (gpu/unpad (gpu/read-buffer! ctx readback (* row h)) row (* w 4) h)
        wrong (count (for [y (range h) x (range w)
                           :let [i (* 4 (+ x (* y w)))
                                 want [(bit-and x 255) (bit-and y 255) (bit-and (+ (* 7 x) (* 3 y)) 255) 255]
                                 got (mapv #(bit-and 0xff (aget packed (+ i %))) (range 4))]
                           :when (not= want got)]
                       x))]
    (report "  pattern " w "x" h ": rows of " (* w 4) " octets padded to " row "; " wrong " texels wrong")
    (gpu/release! readback v t pipeline)
    (result! "padded rows undone" (zero? wrong))))

(defn- median [xs] (nth (sort xs) (quot (count xs) 2)))

(defn- time-frame!
  "One frame of the `n` quads in the staging buffer, in ms; :draw is the
  compute pass for :atomic, which has no tone map or read-back."
  [ctx state accumulate! fmt n]
  (let [[t-up] (timed (upload-quads! ctx state))]
    (if (= fmt :atomic)
      (let [[t-wall [draw]] (timed (accumulate! n) (pass-times ctx state))]
        {:upload (ms t-up) :draw draw :wall (ms (+ t-up t-wall))})
      (let [[t-wall [[draw both] t-back]]
            (timed (gpu/submit! ctx (fn [e]
                                      (draw-quads! e state fmt n)
                                      (tone-map! e state fmt :rgba8unorm)
                                      (resolve-times! e state)))
                   (let [times (pass-times ctx state)
                         [t-back] (timed (read-ldr! ctx state :rgba8unorm))]
                     [times t-back]))]
        {:upload (ms t-up) :draw draw :tonemap both :back (ms t-back) :wall (ms (+ t-up t-wall))}))))

(defn- check-timing [ctx state accumulate!]
  (report "\n7. Timing per frame, 1920x1080, 32x32 quads (1024 fragments each), median of 9 after 3, ms")
  (report "  upload: writeBuffer of the quads; draw: GPU time of the quad pass; +tonemap: GPU time of both passes;")
  (report "  read-back: copy, map and unpad the 8-bit frame; wall: the whole frame on the CPU's clock")
  (report (format "  %-12s %8s %8s %8s %9s %10s %8s" "target" "quads" "upload" "draw" "+tonemap" "read-back" "wall"))
  (doseq [n [10000 100000 1000000]
          :let [_ (fill-check-quads! (:staging state) n)]
          fmt [:rgba32float :rgba16float :atomic]
          :when (or (= fmt :atomic) (get-in state [:targets fmt]))]
    (let [frames (doall (drop 3 (repeatedly 12 #(time-frame! ctx state accumulate! fmt n))))
          m (fn [k] (let [xs (keep k frames)] (if (seq xs) (format "%.2f" (median xs)) "-")))]
      (report (format "  %-12s %8d %8s %8s %9s %10s %8s" (name fmt) n (m :upload) (m :draw) (m :tonemap) (m :back) (m :wall)))))
  (report "  (atomic: draw is the compute pass; its wall time includes copying the 33 MB accumulator out)")
  (result! "timed" true))

(defn- thrown
  "What `(f)` throws, or nil, its message reported on one line after `label`."
  [label f]
  (let [e (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
    (report "  " label ": " (some-> e ex-message (str/replace #"\s*\n\s*" " | ")))
    e))

(defn- check-errors [ctx state]
  (report "\n8. Errors as exceptions")
  (let [wgsl (thrown "WGSL" #(gpu/shader ctx "broken.wgsl" "@fragment fn fs_main() -> @location(0) vec4f { return vec4f(1.0, oops); }"))
        no-storage (gpu/buffer ctx "not storage" 64 #{:uniform})
        layout (gpu/bind-group-layout ctx "one storage" [{:binding 0 :visibility #{:compute} :buffer :storage}])
        binding (thrown "bind group" #(gpu/bind-group ctx "wrong usage" layout [{:binding 0 :buffer no-storage}]))
        not-target (gpu/texture ctx "not a target" 64 64 :rgba8unorm #{:copy-src})
        not-target-view (gpu/view ctx not-target)
        pass (thrown "render pass" (fn [] (gpu/submit! ctx (fn [e] (gpu/render-pass! e {:target not-target-view} (fn [_]))))))
        still-works (try (read-ldr! ctx state :rgba8unorm) true (catch Exception _ false))]
    (gpu/release! no-storage not-target-view not-target)
    (result! "WGSL mistake throws, with the line" (boolean (some-> wgsl ex-message (str/includes? "oops"))))
    (result! "validation errors throw (bind group, command encoding)" (and (some? binding) (some? pass)))
    (result! "device still works after them" still-works)))

;; ---------------------------------------------------------------------------
;; JavaFX

(defn- start-fx!
  "A stage with an ImageView, fed from a queue on every pulse: the worker
  puts frames, the FX thread never waits for the GPU."
  []
  (let [started (promise)
        frames (ArrayBlockingQueue. 2)
        shown (atom [(CountDownLatch. 0) 0])
        gaps (atom {:last 0 :max 0 :pulses 0})
        image (WritableImage. width height)]
    (Platform/setImplicitExit false)
    (Platform/startup
     (fn []
       (let [label (Label. "waiting for the GPU")
             view (doto (ImageView. image) (.setFitWidth 960) (.setPreserveRatio true))
             stage (doto (Stage.)
                     (.setTitle "gpu-check")
                     (.setScene (Scene. (VBox. ^"[Ljavafx.scene.Node;" (into-array Node [label view]))))
                     (.show))
             timer (proxy [AnimationTimer] []
                     (handle [now]
                       (swap! gaps (fn [{:keys [last] :as g}]
                                     (-> g (assoc :last now) (update :pulses inc)
                                         (update :max max (if (pos? last) (- now last) 0)))))
                       (when-let [^bytes frame (.poll frames)]
                         (.setPixels (.getPixelWriter image) 0 0 (int width) (int height)
                                     (PixelFormat/getByteBgraInstance) frame 0 (int (* 4 width)))
                         (let [[^CountDownLatch latch n] @shown]
                           (.countDown latch)
                           (.setText label (str "GPU frame " (- n (.getCount latch)) ", drawn on the thread \"gpu\""))))))]
         (.start timer)
         (deliver started stage))))
    (when-not (deref started 30000 nil)
      (throw (ex-info "JavaFX didn't start in 30 s" {})))
    {:stage @started :frames frames :shown shown :gaps gaps}))

(defn- snapshot!
  "The stage's scene as the FX thread draws it, written to `png`. Returns the
  share of the image's pixels that are neither near black nor near white (the
  stage's background)."
  [^Stage stage png]
  (let [result (promise)]
    (Platform/runLater #(deliver result (.snapshot (.getScene stage) nil)))
    (let [^WritableImage snap (deref result 10000 nil)
          _ (when-not snap (throw (ex-info "no snapshot from the FX thread in 10 s" {})))
          w (int (.getWidth snap)) h (int (.getHeight snap))
          reader (.getPixelReader snap)
          out (BufferedImage. w h BufferedImage/TYPE_INT_RGB)
          lit (long (reduce + (for [y (range h) x (range w)]
                                (let [argb (.getArgb reader x y)]
                                  (.setRGB out x y argb)
                                  (if (< 0x101010 (bit-and argb 0xffffff) 0xf0f0f0) 1 0)))))]
      (io/make-parents png)
      (ImageIO/write out "png" (io/file png))
      (/ (double lit) (* w h)))))

(defn- check-fx [ctx state {:keys [stage ^ArrayBlockingQueue frames shown gaps]} n-frames png]
  (report "\n6. Beside JavaFX: " n-frames " frames to an ImageView through a WritableImage")
  (let [fmt (finest-target state)
        latch (CountDownLatch. (int n-frames))
        _ (reset! shown [latch n-frames])
        t0 (System/nanoTime)
        _ (reset! gaps {:last 0 :max 0 :pulses 0})
        offered (doall
                 (for [i (range n-frames)]
                   (do (fill-lissajous-quads! (:staging state) check-quads i)
                       (upload-quads! ctx state)
                       (gpu/submit! ctx (fn [e] (draw-quads! e state fmt check-quads) (tone-map! e state fmt :bgra8unorm)))
                       ;; Waits on the FX side's pace, never the other way round.
                       (.offer frames (read-ldr! ctx state :bgra8unorm) 5 TimeUnit/SECONDS))))
        all-shown? (.await latch 5 TimeUnit/SECONDS)
        elapsed (ms (- (System/nanoTime) t0))
        {longest :max pulses :pulses} @gaps
        shown-count (- n-frames (.getCount latch))
        lit (snapshot! stage png)]
    (report "  " shown-count " frames shown in " (format "%.0f" elapsed) " ms ("
            (format "%.1f" (/ shown-count (/ elapsed 1000))) " fps), " pulses " FX pulses, longest gap "
            (format "%.1f" (ms longest)) " ms")
    (report "  the stage, snapshot by the FX thread after the last frame: " png ", "
            (format "%.1f%%" (* 100 lit)) " of it lit")
    (result! (str n-frames " frames shown, no FX pulse held over 100 ms")
             (and (every? true? offered) all-shown? (< (ms longest) 100.0)))
    (result! "the ImageView shows the GPU's frame" (< 0.002 lit))))

;; ---------------------------------------------------------------------------

(defn- run-checks [{:keys [backend fx png]}]
  (let [ctx (gpu/open :backend backend)
        state (setup ctx)]
    (check-adapter ctx)
    (check-features ctx)
    (check-blending ctx state)
    (let [accumulate! (check-atomics ctx state)]
      (check-tone-map ctx state png)
      (when fx (check-fx ctx state fx 60 (str/replace png #"\.png$" "-fx.png")))
      (check-timing ctx state accumulate!))
    (check-errors ctx state)
    (gpu/close ctx)))

(defn- parse-args [args]
  (loop [[a & more] args opts {:fx? true :png "target/gpu-check.png"}]
    (case a
      nil opts
      "--no-fx" (recur more (assoc opts :fx? false))
      "--backend" (let [b (keyword (first more))]
                    (when-not (#{:metal :vulkan :dx12 :gl} b)
                      (throw (ex-info (str "--backend is metal, vulkan, dx12 or gl, not " (first more)) {:arg b})))
                    (recur (rest more) (assoc opts :backend b)))
      "--png" (recur (rest more) (assoc opts :png (first more)))
      (throw (ex-info (str "unknown option " a) {:arg a})))))

(defn -main [& args]
  (let [{:keys [fx?] :as opts} (parse-args args)
        fx (when fx? (start-fx!))
        outcome (promise)
        ;; Not the main thread: WebGPU without a surface mustn't need it.
        worker (Thread. ^Runnable
                (fn []
                  (deliver outcome
                           (try (run-checks (assoc opts :fx fx)) nil
                                (catch Throwable t t))))
                "gpu")]
    (report "gpu-check: " (-> WGPU .getProtectionDomain .getCodeSource .getLocation
                              str (str/replace #".*/" ""))
            ", Java " (System/getProperty "java.version") ", " (System/getProperty "os.name") " "
            (System/getProperty "os.arch") (if fx? ", JavaFX stage showing" ", no JavaFX"))
    (.start worker)
    (let [failure (deref outcome 600000 (ex-info "gpu-check took over 10 minutes" {}))
          failed (remove second @results)]
      (when failure
        (report "\nFAILED with an exception:")
        (.printStackTrace ^Throwable failure))
      (report "\n" (count (filter second @results)) " passed, " (count failed) " failed"
              (when (seq failed) (str ": " (str/join ", " (map first failed)))))
      (when fx? (Platform/exit))
      (shutdown-agents)
      (System/exit (if (or failure (seq failed)) 1 0)))))
