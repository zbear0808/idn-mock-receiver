(ns idn-mock.gpu
  "WebGPU without a window, through jWebGPU (wgpu-native over FFM).

  A context is a map: the instance, adapter, device and queue, and an atom
  the device's uncaptured errors land in. wgpu-native reports a validation or
  WGSL error synchronously, from inside the call that caused it, so every
  function here checks the atom after its call and throws an ex-info: the
  error belongs to the call that just ran, and no error scopes are needed
  (jWebGPU 0.3.4 has none).

  One thread: jWebGPU's `obtain()` descriptors and its flag enums' CUSTOM
  value are process-wide singletons, so every call into it, for every
  context, must come from the same thread. Nothing here needs AppKit's main
  thread or a surface."
  (:require [clojure.string :as str])
  (:import [com.github.xpenatan.jParser.api NativeEnum NativeObject]
           [com.github.xpenatan.jParser.loader JParserLibraryLoaderListener]
           [com.github.xpenatan.webgpu JWebGPUBackend JWebGPULoader WGPU
            WGPUAdapter WGPUAdapterInfo WGPUBackendType WGPUBindGroup
            WGPUBindGroupDescriptor WGPUBindGroupEntry WGPUBindGroupLayout
            WGPUBindGroupLayoutDescriptor WGPUBindGroupLayoutEntry WGPUBlendFactor
            WGPUBlendOperation WGPUBlendState WGPUBuffer WGPUBufferBindingType
            WGPUBufferDescriptor WGPUBufferMapCallback WGPUBufferUsage
            WGPUCallbackMode WGPUChainedStruct WGPUColorTargetState WGPUColorWriteMask
            WGPUCommandBuffer WGPUCommandBufferDescriptor WGPUCommandEncoder
            WGPUCommandEncoderDescriptor WGPUComputePassDescriptor
            WGPUComputePassEncoder WGPUComputePipeline WGPUComputePipelineDescriptor
            WGPUCullMode WGPUDevice WGPUDeviceDescriptor WGPUExtent3D WGPUFeatureName
            WGPUFragmentState WGPUFrontFace WGPUIndexFormat WGPUInstance
            WGPULimits WGPULoadOp WGPUMapAsyncStatus WGPUMapMode
            WGPUPassTimestampWrites WGPUPipelineLayout WGPUPipelineLayoutDescriptor
            WGPUPowerPreference WGPUPrimitiveTopology WGPUQuerySet
            WGPUQuerySetDescriptor WGPUQueryType WGPUQueue WGPURenderPassColorAttachment
            WGPUAddressMode WGPUFilterMode WGPUMipmapFilterMode WGPUSampler
            WGPUSamplerBindingType WGPUSamplerDescriptor
            WGPURenderPassDepthStencilAttachment WGPURenderPassDescriptor
            WGPURenderPassEncoder WGPURenderPipeline WGPURenderPipelineDescriptor
            WGPURequestAdapterCallback WGPURequestAdapterOptions
            WGPURequestAdapterStatus WGPURequestDeviceCallback WGPURequestDeviceStatus
            WGPUSType WGPUShaderModule WGPUShaderModuleDescriptor WGPUShaderSourceWGSL
            WGPUShaderStage WGPUStorageTextureAccess WGPUStoreOp WGPUSupportedFeatures WGPUTexelCopyBufferInfo
            WGPUTexelCopyTextureInfo WGPUTexture WGPUTextureAspect
            WGPUTextureDescriptor WGPUTextureDimension WGPUTextureFormat
            WGPUTextureSampleType WGPUTextureUsage WGPUTextureView
            WGPUTextureViewDescriptor WGPUTextureViewDimension WGPUUncapturedErrorCallback
            WGPUVectorBindGroupEntry WGPUVectorBindGroupLayout
            WGPUVectorBindGroupLayoutEntry WGPUVectorColorTargetState
            WGPUVectorConstantEntry WGPUVectorFeatureName WGPUVectorRenderPassColorAttachment
            WGPUVectorVertexBufferLayout]
           [java.nio ByteBuffer ByteOrder]
           [java.util.concurrent.locks LockSupport]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

;; ---------------------------------------------------------------------------
;; Loading and errors

(defonce ^:private natives
  ;; The loader extracts the library for this OS and arch from the classpath
  ;; and calls back before init returns; a delay makes it once per process.
  (delay
    (let [result (promise)]
      (JWebGPULoader/init JWebGPUBackend/WGPU
                          (reify JParserLibraryLoaderListener
                            (onLoad [_ ok? t] (deliver result [ok? t]))))
      (let [[ok? t] (deref result 30000 [false nil])]
        (when-not ok?
          (throw (ex-info "jWebGPU's native library didn't load" {} t)))
        true))))

(defn check!
  "Throws the uncaptured errors since the last check, if any. `what` names
  the call that caused them."
  [ctx what]
  (let [[errors] (swap-vals! (:errors ctx) empty)]
    (when (seq errors)
      (let [{:keys [type message]} (first errors)]
        (throw (ex-info (str what ": " (name type) " error: " (str/trim message))
                        {:gpu/errors errors :gpu/call what}))))))

(defn- pump!
  "Runs the instance's callbacks until `done?`. wgpu-native has no blocking
  wait: wgpuInstanceWaitAny aborts the process (unimplemented), and jWebGPU
  doesn't bind wgpuDevicePoll, so this polls with a short park."
  [ctx done? timeout-ms what]
  (let [^WGPUInstance instance (:instance ctx)
        deadline (+ (System/nanoTime) (* (long timeout-ms) 1000000))]
    (loop []
      (.processEvents instance)
      (cond
        (done?) true
        (> (System/nanoTime) deadline)
        (throw (ex-info (str what ": no answer from the GPU in " timeout-ms " ms")
                        {:gpu/call what}))
        :else (do (LockSupport/parkNanos 20000) (recur))))))

(defn- dispose! [& objects]
  (doseq [^NativeObject o objects :when o] (.dispose o)))

;; ---------------------------------------------------------------------------
;; Enums

;; jWebGPU's enum classes ask the library for their values as they
;; initialise, so it's loaded before the tables below touch them.
@natives

(defn- flags
  "Several flags as one value. jWebGPU's flag enums take a combination only
  through their shared CUSTOM constant, so the result is good until the next
  call to `flags` for the same enum: pass it straight to the setter."
  ^NativeEnum [^NativeEnum none table ks]
  (let [bits (reduce (fn [bits k]
                       (let [^NativeEnum e (or (table k) (throw (ex-info (str "unknown flag " k) {:flag k})))]
                         (bit-or (long bits) (.getValue e))))
                     0 ks)]
    (.setValue (.getCustom none) (int bits))))

(def ^:private buffer-usages
  {:map-read WGPUBufferUsage/MapRead :map-write WGPUBufferUsage/MapWrite
   :copy-src WGPUBufferUsage/CopySrc :copy-dst WGPUBufferUsage/CopyDst
   :index WGPUBufferUsage/Index :vertex WGPUBufferUsage/Vertex
   :uniform WGPUBufferUsage/Uniform :storage WGPUBufferUsage/Storage
   :indirect WGPUBufferUsage/Indirect :query-resolve WGPUBufferUsage/QueryResolve})

(def ^:private texture-usages
  {:copy-src WGPUTextureUsage/CopySrc :copy-dst WGPUTextureUsage/CopyDst
   :texture-binding WGPUTextureUsage/TextureBinding
   :storage-binding WGPUTextureUsage/StorageBinding
   :render-attachment WGPUTextureUsage/RenderAttachment})

(def ^:private stages
  {:vertex WGPUShaderStage/Vertex :fragment WGPUShaderStage/Fragment
   :compute WGPUShaderStage/Compute})

(def formats
  "Texture formats by WebGPU name, and their octets per texel."
  {:rgba32float {:format WGPUTextureFormat/RGBA32Float :bytes 16}
   :rgba16float {:format WGPUTextureFormat/RGBA16Float :bytes 8}
   :rgba8unorm {:format WGPUTextureFormat/RGBA8Unorm :bytes 4}
   :bgra8unorm {:format WGPUTextureFormat/BGRA8Unorm :bytes 4}
   :r32uint {:format WGPUTextureFormat/R32Uint :bytes 4}
   :r16float {:format WGPUTextureFormat/R16Float :bytes 2}})

(defn- format-of ^WGPUTextureFormat [k]
  (or (:format (formats k)) (throw (ex-info (str "unknown texture format " k) {:format k}))))

(def ^:private backends
  {:metal WGPUBackendType/Metal :vulkan WGPUBackendType/Vulkan
   :dx12 WGPUBackendType/D3D12 :gl WGPUBackendType/OpenGL})

(def ^:private feature-names
  {:float32-blendable WGPUFeatureName/Float32Blendable
   :timestamp-query WGPUFeatureName/TimestampQuery
   :shader-f16 WGPUFeatureName/ShaderF16})

(defn- kebab
  "WebGPU's spelling of a jWebGPU enum constant: Float32Blendable ->
  float32-blendable."
  [s]
  (-> (str s) (str/replace #"([a-z0-9])([A-Z])" "$1-$2") str/lower-case))

(defn- u32
  "jWebGPU returns u32 limits (and the u64 max buffer size, truncated) as a
  signed int."
  [n]
  (Integer/toUnsignedLong (int n)))

;; ---------------------------------------------------------------------------
;; Instance, adapter, device

(def ^:private power-preferences
  {:high-performance WGPUPowerPreference/HighPerformance
   :low-power WGPUPowerPreference/LowPower})

(defn- power-preference
  "Which GPU to ask for when there are two (a laptop's integrated and
   discrete ones): `power` (:high-performance or :low-power) when given,
   otherwise the discrete one unless the idn-mock.gpu.power property is low
   (clojure -J-Didn-mock.gpu.power=low ...)."
  ^WGPUPowerPreference [power]
  (let [p (or power (when (= "low" (System/getProperty "idn-mock.gpu.power")) :low-power) :high-performance)]
    (or (power-preferences p)
        (throw (ex-info (str "unknown GPU power preference " p) {:power p})))))

(defn- try-request-adapter
  "Returns {:adapter a} on success or {:status s :message m} otherwise."
  [^WGPUInstance instance backend power]
  (let [answer (promise)
        options (doto (WGPURequestAdapterOptions.)
                  (.setPowerPreference (power-preference power)))
        callback (proxy [WGPURequestAdapterCallback] []
                   (onCallback [status adapter message] (deliver answer [status adapter message])))]
    (when backend (.setBackendType options ^WGPUBackendType (backends backend)))
    (.requestAdapter instance options WGPUCallbackMode/AllowProcessEvents callback)
    (pump! {:instance instance} #(realized? answer) 10000 "requestAdapter")
    (dispose! options)
    (let [[status adapter message] @answer]
      (if (= WGPURequestAdapterStatus/Success status)
        {:adapter adapter}
        {:status status :message message}))))

(defn- request-adapter ^WGPUAdapter [^WGPUInstance instance backend power]
  (let [{:keys [adapter status message]} (try-request-adapter instance backend power)]
    (when-not adapter
      (throw (ex-info (str "No GPU adapter: " status " " message) {:gpu/status (str status)})))
    adapter))

(defn- adapter-info [^WGPUAdapter adapter]
  (let [info (WGPUAdapterInfo.)]
    (.getInfo adapter info)
    (let [s (fn [^com.github.xpenatan.jparser.runtime.helper.NativeString n] (.c_str n))
          result {:backend (kebab (.getBackendType info))
                  :adapter-type (kebab (.getAdapterType info))
                  :vendor (s (.getVendor info))
                  :vendor-id (format "0x%04x" (.getVendorID info))
                  :architecture (s (.getArchitecture info))
                  :device (s (.getDevice info))
                  :device-id (format "0x%04x" (.getDeviceID info))
                  :description (s (.getDescription info))}]
      (dispose! info)
      result)))

(defn- limits-of [^WGPULimits l]
  {:max-texture-dimension-2d (u32 (.getMaxTextureDimension2D l))
   :max-buffer-size (u32 (.getMaxBufferSize l))
   :max-storage-buffer-binding-size (u32 (.getMaxStorageBufferBindingSize l))
   :max-compute-workgroup-storage-size (u32 (.getMaxComputeWorkgroupStorageSize l))
   :max-compute-invocations-per-workgroup (u32 (.getMaxComputeInvocationsPerWorkgroup l))
   :max-compute-workgroups-per-dimension (u32 (.getMaxComputeWorkgroupsPerDimension l))
   :max-color-attachment-bytes-per-sample (u32 (.getMaxColorAttachmentBytesPerSample l))})

(defn- device-features [^WGPUDevice device]
  (let [supported (WGPUSupportedFeatures.)]
    (.getFeatures device supported)
    (let [names (into (sorted-set)
                      (for [i (range (.getFeatureCount supported))
                            :let [f (.getFeatureAt supported i)]]
                        (if (= WGPUFeatureName/CUSTOM f)
                          (format "native-0x%08x" (.getValue f))
                          (kebab f))))]
      (dispose! supported)
      names)))

(def ^:private adapter-type-labels
  {"discrete-gpu" "discrete"
   "integrated-gpu" "integrated"
   "cpu" "CPU"})

(defn adapter-label
  "A human-readable name for adapter info."
  [{:keys [device description vendor adapter-type backend]}]
  (let [base (or (first (remove str/blank? [device description vendor])) "GPU")
        kind (get adapter-type-labels adapter-type)
        tags (remove str/blank? [kind backend])]
    (if (seq tags)
      (str base " (" (str/join ", " tags) ")")
      base)))

(defn- adapter-key
  "Identity of a physical GPU across backends so a single GPU reachable
   through two backends isn't listed twice."
  [{:keys [device vendor-id device-id adapter-type]}]
  (if (and vendor-id device-id (not= "0x0000" vendor-id) (not= "0x0000" device-id))
    [vendor-id device-id]
    [(str/trim (or device "")) adapter-type]))

(defn- unique-labels [entries]
  (let [counts (frequencies (map :label entries))]
    (first
     (reduce (fn [[out seen] {:keys [label info] :as e}]
               (if (> (long (get counts label 1)) 1)
                 (let [n (inc (long (get seen label 0)))
                       suffix (or (first (remove str/blank? [(:backend info)])) (str n))]
                   [(conj out (assoc e :label (str label " [" suffix (when (> n 1) (str " " n)) "]")))
                    (assoc seen label n)])
                 [(conj out e) seen]))
             [[] {}]
             entries))))

(defn adapters
  "The distinct GPUs supporting float32-blendable that requestAdapter can
   reach through power preference (and backend, when another backend exposes
   a GPU the default doesn't): [{:choice :label :power :backend :info}].
   Reuses `instance` when given (must run on the single jWebGPU thread)."
  ([] (let [instance (WGPU/setupInstance)]
        (when-not (.isValid instance)
          (throw (ex-info "No WebGPU instance" {})))
        (try (adapters instance)
             (finally (.release instance)))))
  ([^WGPUInstance instance]
   (let [f32b ^WGPUFeatureName (feature-names :float32-blendable)]
     (loop [probes (for [backend [nil :metal :vulkan :dx12]
                         power [:high-performance :low-power]]
                     [backend power])
            seen #{}
            out []]
       (if-let [[backend power] (first probes)]
         (let [{:keys [^WGPUAdapter adapter]} (try-request-adapter instance backend power)]
           (if-not adapter
             (recur (rest probes) seen out)
             (let [ok? (.hasFeature adapter f32b)
                   info (adapter-info adapter)]
               (.release adapter)
               (let [k (adapter-key info)]
                 (if (and ok? (not (contains? seen k)))
                   (recur (rest probes)
                          (conj seen k)
                          (conj out {:choice (if backend {:power power :backend backend} power)
                                     :label (adapter-label info)
                                     :power power
                                     :backend backend
                                     :info info}))
                   (recur (rest probes) seen out))))))
         (unique-labels out))))))

(defn open
  "A device with no surface. `:backend` (:metal, :vulkan, :dx12, :gl) picks
  the adapter's (jWebGPU 0.3.4 can't limit the instance itself). `:power`
  (:high-performance, :low-power) picks between integrated and discrete GPUs
  when omitted it falls back to the idn-mock.gpu.power property. `:features`
  are requested when the adapter has them: :features in the result says what
  was granted."
  [& {:keys [backend power features] :or {features #{:float32-blendable :timestamp-query}}}]
  (let [instance (WGPU/setupInstance)
        _ (when-not (.isValid instance)
            (throw (ex-info (str "No WebGPU instance for backend " (or backend :default)) {:backend backend})))
        adapter (request-adapter instance backend power)
        adapter-limits (let [l (WGPULimits.)] (.getLimits adapter l) (let [m (limits-of l)] (dispose! l) m))
        wanted (filter #(.hasFeature adapter ^WGPUFeatureName (feature-names %)) features)
        errors (atom [])
        on-error (proxy [WGPUUncapturedErrorCallback] []
                   (onCallback [type message]
                     (swap! errors conj {:type (keyword (kebab type)) :message (str message)})))
        answer (promise)
        on-device (proxy [WGPURequestDeviceCallback] []
                    (onCallback [status device message] (deliver answer [status device message])))
        feature-vector (WGPUVectorFeatureName.)
        _ (doseq [f wanted] (.push_back feature-vector ^WGPUFeatureName (feature-names f)))
        descriptor (doto (WGPUDeviceDescriptor.)
                     (.setLabel "idn-mock")
                     (.setRequiredFeatures feature-vector))]
    (.requestDevice adapter descriptor WGPUCallbackMode/AllowProcessEvents on-device on-error)
    (pump! {:instance instance} #(realized? answer) 10000 "requestDevice")
    (dispose! descriptor feature-vector)
    (let [[status ^WGPUDevice device message] @answer]
      (when-not (= WGPURequestDeviceStatus/Success status)
        (throw (ex-info (str "No GPU device: " status " " message) {:gpu/status (str status)})))
      {:instance instance
       :adapter adapter
       :device device
       :queue (.getQueue device)
       :errors errors
       ;; Held so the upcall stays reachable for the device's life.
       :error-callback on-error
       :info (adapter-info adapter)
       :adapter-limits adapter-limits
       :limits (let [l (WGPULimits.)] (.getLimits device l) (let [m (limits-of l)] (dispose! l) m))
       :features (device-features device)})))

(defn close [{:keys [^WGPUDevice device ^WGPUAdapter adapter ^WGPUInstance instance]}]
  (.destroy device)
  (.release device)
  (.release adapter)
  (.release instance))

(defn has-feature? [ctx feature]
  (contains? (:features ctx) (name feature)))

;; ---------------------------------------------------------------------------
;; Resources

(defn shader
  "A shader module from WGSL. A WGSL mistake throws, with naga's message
  (line, column and a caret under the token)."
  ^WGPUShaderModule [{:keys [^WGPUDevice device] :as ctx} label ^String code]
  (let [source (doto (WGPUShaderSourceWGSL.) (.setCode code))
        _ (doto (.getChain source) (.setNext WGPUChainedStruct/NULL) (.setSType WGPUSType/ShaderSourceWGSL))
        descriptor (doto (WGPUShaderModuleDescriptor.)
                     (.setLabel label)
                     (.setNextInChain (.getChain source)))
        module (WGPUShaderModule.)]
    (.createShaderModule device descriptor module)
    (dispose! descriptor source)
    (check! ctx (str "shader " label))
    module))

(defn buffer
  "`usage` is a set: :map-read :copy-src :copy-dst :storage :uniform
  :query-resolve ..."
  ^WGPUBuffer [{:keys [^WGPUDevice device] :as ctx} label size usage]
  (let [descriptor (doto (WGPUBufferDescriptor.)
                     (.setLabel label)
                     (.setSize (long size))
                     (.setUsage ^WGPUBufferUsage (flags WGPUBufferUsage/None buffer-usages usage))
                     (.setMappedAtCreation false))
        b (WGPUBuffer.)]
    (.createBuffer device descriptor b)
    (dispose! descriptor)
    (check! ctx (str "buffer " label))
    b))

(defn texture
  "A 2D texture, or 3D with `:depth`. `format` is a key of `formats`; `usage`
  a set: :render-attachment :texture-binding :storage-binding :copy-src
  :copy-dst."
  ^WGPUTexture [{:keys [^WGPUDevice device] :as ctx} label width height format usage & {:keys [depth]}]
  (let [descriptor (doto (WGPUTextureDescriptor.)
                     (.setLabel label)
                     (.setDimension (if depth WGPUTextureDimension/_3D WGPUTextureDimension/_2D))
                     (.setFormat (format-of format))
                     (.setMipLevelCount 1)
                     (.setSampleCount 1)
                     (.setUsage ^WGPUTextureUsage (flags WGPUTextureUsage/None texture-usages usage)))
        _ (doto (.getSize descriptor) (.setWidth (int width)) (.setHeight (int height)) (.setDepthOrArrayLayers (int (or depth 1))))
        t (WGPUTexture.)]
    (.createTexture device descriptor t)
    (dispose! descriptor)
    (check! ctx (str "texture " label))
    t))

(defn view
  "A view of all of t; `:dimension :3d` for a 3D texture (jWebGPU can't ask
  a texture its dimension)."
  ^WGPUTextureView [ctx ^WGPUTexture t & {:keys [dimension]}]
  (let [descriptor (doto (WGPUTextureViewDescriptor.)
                     (.setFormat (.getFormat t))
                     (.setDimension (if (= :3d dimension) WGPUTextureViewDimension/_3D WGPUTextureViewDimension/_2D))
                     (.setBaseMipLevel 0) (.setMipLevelCount 1)
                     (.setBaseArrayLayer 0) (.setArrayLayerCount 1)
                     (.setAspect WGPUTextureAspect/All))
        v (WGPUTextureView.)]
    (.createView t descriptor v)
    (dispose! descriptor)
    (check! ctx "texture view")
    v))

(defn sampler
  "A sampler that filters linearly and repeats: what a tiling texture wants."
  ^WGPUSampler [{:keys [^WGPUDevice device] :as ctx} label]
  (let [descriptor (doto (WGPUSamplerDescriptor.)
                     (.setLabel label)
                     (.setAddressModeU WGPUAddressMode/Repeat)
                     (.setAddressModeV WGPUAddressMode/Repeat)
                     (.setAddressModeW WGPUAddressMode/Repeat)
                     (.setMagFilter WGPUFilterMode/Linear)
                     (.setMinFilter WGPUFilterMode/Linear)
                     (.setMipmapFilter WGPUMipmapFilterMode/Nearest)
                     (.setLodMinClamp 0.0)
                     (.setLodMaxClamp 32.0)
                     (.setMaxAnisotropy 1))
        smp (WGPUSampler.)]
    (.createSampler device descriptor smp)
    (dispose! descriptor)
    (check! ctx (str "sampler " label))
    smp))

(defn query-set
  "`n` timestamp queries."
  ^WGPUQuerySet [{:keys [^WGPUDevice device] :as ctx} label n]
  (let [descriptor (doto (WGPUQuerySetDescriptor.)
                     (.setLabel label)
                     (.setType WGPUQueryType/Timestamp)
                     (.setCount (int n)))
        q (WGPUQuerySet.)]
    (.createQuerySet device descriptor q)
    (dispose! descriptor)
    (check! ctx (str "query set " label))
    q))

(defn release! [& objects]
  (doseq [o objects :when o]
    (condp instance? o
      WGPUBuffer (do (.destroy ^WGPUBuffer o) (.release ^WGPUBuffer o))
      WGPUTexture (do (.destroy ^WGPUTexture o) (.release ^WGPUTexture o))
      WGPUTextureView (.release ^WGPUTextureView o)
      WGPUSampler (.release ^WGPUSampler o)
      WGPUQuerySet (do (.destroy ^WGPUQuerySet o) (.release ^WGPUQuerySet o))
      WGPUShaderModule (.release ^WGPUShaderModule o)
      WGPUBindGroup (.release ^WGPUBindGroup o)
      WGPUBindGroupLayout (.release ^WGPUBindGroupLayout o)
      WGPUPipelineLayout (.release ^WGPUPipelineLayout o)
      WGPURenderPipeline (.release ^WGPURenderPipeline o)
      WGPUComputePipeline (.release ^WGPUComputePipeline o))
    (dispose! o)))

;; ---------------------------------------------------------------------------
;; Bindings and pipelines

(def ^:private buffer-binding-types
  {:uniform WGPUBufferBindingType/Uniform
   :storage WGPUBufferBindingType/Storage
   :read-only-storage WGPUBufferBindingType/ReadOnlyStorage})

(def ^:private sample-types
  {:float WGPUTextureSampleType/Float
   :unfilterable-float WGPUTextureSampleType/UnfilterableFloat
   :uint WGPUTextureSampleType/Uint})

(defn bind-group-layout
  "`entries`: [{:binding 0 :visibility #{:vertex} :buffer :read-only-storage}
  {:binding 1 :visibility #{:fragment} :texture :unfilterable-float}
  {:binding 2 :visibility #{:fragment} :texture :float :dimension :3d}
  {:binding 3 :visibility #{:fragment} :sampler :filtering}
  {:binding 4 :visibility #{:compute} :storage-texture :rgba32float}] (write-only)."
  ^WGPUBindGroupLayout [{:keys [^WGPUDevice device] :as ctx} label entries]
  (let [es (for [{:keys [binding visibility buffer texture sampler dimension storage-texture]} entries]
             (let [e (WGPUBindGroupLayoutEntry.)]
               (.setBinding e (int binding))
               (.setVisibility e ^WGPUShaderStage (flags WGPUShaderStage/None stages visibility))
               (when buffer
                 (doto (.getBuffer e)
                   (.setType ^WGPUBufferBindingType (buffer-binding-types buffer))))
               (when texture
                 (doto (.getTexture e)
                   (.setSampleType ^WGPUTextureSampleType (sample-types texture))
                   (.setViewDimension (if (= :3d dimension) WGPUTextureViewDimension/_3D WGPUTextureViewDimension/_2D))
                   (.setMultisampled 0)))
               (when storage-texture
                 (doto (.getStorageTexture e)
                   (.setAccess WGPUStorageTextureAccess/WriteOnly)
                   (.setFormat (format-of storage-texture))
                   (.setViewDimension WGPUTextureViewDimension/_2D)))
               (when sampler
                 (doto (.getSampler e)
                   (.setType (case sampler
                               :filtering WGPUSamplerBindingType/Filtering
                               :non-filtering WGPUSamplerBindingType/NonFiltering))))
               e))
        es (doall es)
        vector (WGPUVectorBindGroupLayoutEntry.)
        _ (doseq [^WGPUBindGroupLayoutEntry e es] (.push_back vector e))
        descriptor (doto (WGPUBindGroupLayoutDescriptor.) (.setLabel label) (.setEntries vector))
        layout (WGPUBindGroupLayout.)]
    (.createBindGroupLayout device descriptor layout)
    (apply dispose! descriptor vector es)
    (check! ctx (str "bind group layout " label))
    layout))

(defn bind-group
  "`entries`: [{:binding 0 :buffer b} {:binding 1 :view v} {:binding 2
  :sampler s}]; a buffer is bound whole."
  ^WGPUBindGroup [{:keys [^WGPUDevice device] :as ctx} label ^WGPUBindGroupLayout layout entries]
  (let [es (doall
            (for [{:keys [binding ^WGPUBuffer buffer ^WGPUTextureView view ^WGPUSampler sampler]} entries]
              (let [e (WGPUBindGroupEntry.)]
                (.setBinding e (int binding))
                (when buffer
                  (.setBuffer e buffer)
                  (.setOffset e 0)
                  (.setSize e (long (u32 (.getSize buffer)))))
                (when view (.setTextureView e view))
                (when sampler (.setSampler e sampler))
                e)))
        vector (WGPUVectorBindGroupEntry.)
        _ (doseq [^WGPUBindGroupEntry e es] (.push_back vector e))
        descriptor (doto (WGPUBindGroupDescriptor.) (.setLabel label) (.setLayout layout) (.setEntries vector))
        group (WGPUBindGroup.)]
    (.createBindGroup device descriptor group)
    (apply dispose! descriptor vector es)
    (check! ctx (str "bind group " label))
    group))

(defn pipeline-layout ^WGPUPipelineLayout [{:keys [^WGPUDevice device] :as ctx} label layouts]
  (let [vector (WGPUVectorBindGroupLayout.)
        _ (doseq [^WGPUBindGroupLayout l layouts] (.push_back vector l))
        descriptor (doto (WGPUPipelineLayoutDescriptor.) (.setLabel label) (.setBindGroupLayouts vector))
        layout (WGPUPipelineLayout.)]
    (.createPipelineLayout device descriptor layout)
    (dispose! descriptor vector)
    (check! ctx (str "pipeline layout " label))
    layout))

(defn- additive ^WGPUBlendState []
  ;; dst + src on every channel: light adds up.
  (let [b (WGPUBlendState.)]
    (doseq [^com.github.xpenatan.webgpu.WGPUBlendComponent c [(.getColor b) (.getAlpha b)]]
      (.setOperation c WGPUBlendOperation/Add)
      (.setSrcFactor c WGPUBlendFactor/One)
      (.setDstFactor c WGPUBlendFactor/One))
    b))

(defn render-pipeline
  "A triangle-list pipeline with no vertex buffers (geometry comes from
  storage buffers and the vertex and instance indices). `targets`:
  [{:format :rgba32float :blend :additive}]; no :blend replaces."
  ^WGPURenderPipeline
  [{:keys [^WGPUDevice device] :as ctx}
   {:keys [label ^WGPUPipelineLayout layout ^WGPUShaderModule module vertex fragment targets]
    :or {vertex "vs_main" fragment "fs_main"}}]
  (let [descriptor (doto (WGPURenderPipelineDescriptor.) (.setLabel label) (.setLayout layout))
        _ (doto (.getVertex descriptor)
            (.setModule module) (.setEntryPoint vertex)
            (.setConstants WGPUVectorConstantEntry/NULL)
            (.setBuffers WGPUVectorVertexBufferLayout/NULL))
        _ (doto (.getPrimitive descriptor)
            (.setTopology WGPUPrimitiveTopology/TriangleList)
            (.setStripIndexFormat WGPUIndexFormat/Undefined)
            (.setFrontFace WGPUFrontFace/CCW)
            (.setCullMode WGPUCullMode/None))
        _ (doto (.getMultisample descriptor) (.setCount 1) (.setMask (int -1)) (.setAlphaToCoverageEnabled false))
        blends (atom [])
        states (doall
                (for [{:keys [format blend]} targets]
                  (let [s (doto (WGPUColorTargetState.)
                            (.setFormat (format-of format))
                            (.setWriteMask WGPUColorWriteMask/All))]
                    (when (= :additive blend)
                      (let [b (additive)] (swap! blends conj b) (.setBlend s b)))
                    s)))
        vector (WGPUVectorColorTargetState.)
        _ (doseq [^WGPUColorTargetState s states] (.push_back vector s))
        fragment-state (doto (WGPUFragmentState.)
                         (.setModule module) (.setEntryPoint fragment)
                         (.setConstants WGPUVectorConstantEntry/NULL)
                         (.setTargets vector))
        _ (.setFragment descriptor fragment-state)
        pipeline (WGPURenderPipeline.)]
    (.createRenderPipeline device descriptor pipeline)
    (apply dispose! descriptor fragment-state vector (concat states @blends))
    (check! ctx (str "render pipeline " label))
    pipeline))

(defn compute-pipeline
  ^WGPUComputePipeline
  [{:keys [^WGPUDevice device] :as ctx}
   {:keys [label ^WGPUPipelineLayout layout ^WGPUShaderModule module entry] :or {entry "main"}}]
  (let [descriptor (doto (WGPUComputePipelineDescriptor.) (.setLabel label) (.setLayout layout))
        _ (doto (.getCompute descriptor)
            (.setModule module) (.setEntryPoint entry) (.setConstants WGPUVectorConstantEntry/NULL))
        pipeline (WGPUComputePipeline.)]
    (.createComputePipeline device descriptor pipeline)
    (dispose! descriptor)
    (check! ctx (str "compute pipeline " label))
    pipeline))

;; ---------------------------------------------------------------------------
;; Commands

(defn write-buffer!
  "Copies `data` (a direct buffer, from its position to its limit) into `b`
  at `offset`. The copy is queued: it lands before the next submit's work."
  [{:keys [^WGPUQueue queue] :as ctx} ^WGPUBuffer b offset ^ByteBuffer data]
  (.writeBuffer queue b (int offset) (.slice data) (.remaining data))
  (check! ctx "writeBuffer"))

(defn submit!
  "Records commands with `(f encoder)`, then submits them. Validation errors
  in the commands throw here."
  [{:keys [^WGPUDevice device ^WGPUQueue queue] :as ctx} f]
  (let [encoder (WGPUCommandEncoder.)
        _ (.createCommandEncoder device WGPUCommandEncoderDescriptor/NULL encoder)
        result (f encoder)
        commands (WGPUCommandBuffer.)]
    (.finish encoder WGPUCommandBufferDescriptor/NULL commands)
    (.release encoder)
    (check! ctx "command encoding")
    (.submit queue commands)
    (.release commands)
    (dispose! encoder commands)
    (check! ctx "submit")
    result))

(defn- timestamp-writes ^WGPUPassTimestampWrites [[^WGPUQuerySet q begin end]]
  (doto (WGPUPassTimestampWrites/obtain)
    (.setQuerySet q)
    (.setBeginningOfPassWriteIndex (int begin))
    (.setEndOfPassWriteIndex (int end))))

(defn render-pass!
  "A pass drawing into `target` (a view), cleared to `clear` [r g b a] unless
  `:load? true`. `:timestamps [query-set begin end]` times it on the GPU."
  [^WGPUCommandEncoder encoder {:keys [^WGPUTextureView target clear load? timestamps]} f]
  (let [attachment (doto (WGPURenderPassColorAttachment.)
                     (.setView target)
                     (.setResolveTarget WGPUTextureView/NULL)
                     (.setLoadOp (if load? WGPULoadOp/Load WGPULoadOp/Clear))
                     (.setStoreOp WGPUStoreOp/Store)
                     (.setDepthSlice (int -1)))
        [r g b a] (or clear [0 0 0 0])
        _ (.setColor (.getClearValue attachment) (float r) (float g) (float b) (float a))
        ;; Not setColorAttachments(one): in 0.3.4 it keeps a pointer to a
        ;; C++ stack array that's gone by beginRenderPass.
        attachments (doto (WGPUVectorRenderPassColorAttachment.) (.push_back attachment))
        descriptor (doto (WGPURenderPassDescriptor.)
                     (.setColorAttachments attachments)
                     (.setDepthStencilAttachment WGPURenderPassDepthStencilAttachment/NULL)
                     (.setTimestampWrites (if timestamps (timestamp-writes timestamps) WGPUPassTimestampWrites/NULL)))
        pass (WGPURenderPassEncoder.)]
    (.beginRenderPass encoder descriptor pass)
    (f pass)
    (.end pass)
    (.release pass)
    (dispose! pass descriptor attachments attachment)))

(defn compute-pass! [^WGPUCommandEncoder encoder {:keys [timestamps]} f]
  (let [descriptor (doto (WGPUComputePassDescriptor.)
                     (.setTimestampWrites (if timestamps (timestamp-writes timestamps) WGPUPassTimestampWrites/NULL)))
        pass (WGPUComputePassEncoder.)]
    (.beginComputePass encoder descriptor pass)
    (f pass)
    (.end pass)
    (.release pass)
    (dispose! pass descriptor)))

(defn padded-row
  "Octets per row in a texture-to-buffer copy: WebGPU wants a multiple of 256."
  ^long [^long octets]
  (* 256 (quot (+ octets 255) 256)))

(defn copy-texture-to-buffer!
  "Copies a `width` x `height` texture of `texel` octets into `b`, rows
  padded (see `padded-row`). Returns the padded row length."
  [^WGPUCommandEncoder encoder ^WGPUTexture t ^WGPUBuffer b width height texel]
  (let [row (padded-row (* (long width) (long texel)))
        source (doto (WGPUTexelCopyTextureInfo.)
                 (.setTexture t) (.setMipLevel 0) (.setAspect WGPUTextureAspect/All))
        _ (.set (.getOrigin source) 0 0 0)
        destination (doto (WGPUTexelCopyBufferInfo.) (.setBuffer b))
        _ (doto (.getLayout destination) (.setOffset 0) (.setBytesPerRow (int row)) (.setRowsPerImage (int height)))
        size (doto (WGPUExtent3D.) (.setWidth (int width)) (.setHeight (int height)) (.setDepthOrArrayLayers 1))]
    (.copyTextureToBuffer encoder source destination size)
    (dispose! source destination size)
    row))

(defn copy-buffer-to-texture!
  "Copies `b`, rows of `row` octets (a multiple of 256), `height` rows a
  layer, into all of a `width` x `height` x `depth` texture."
  [^WGPUCommandEncoder encoder ^WGPUBuffer b ^WGPUTexture t width height depth row]
  (let [source (doto (WGPUTexelCopyBufferInfo.) (.setBuffer b))
        _ (doto (.getLayout source) (.setOffset 0) (.setBytesPerRow (int row)) (.setRowsPerImage (int height)))
        destination (doto (WGPUTexelCopyTextureInfo.)
                      (.setTexture t) (.setMipLevel 0) (.setAspect WGPUTextureAspect/All))
        _ (.set (.getOrigin destination) 0 0 0)
        size (doto (WGPUExtent3D.) (.setWidth (int width)) (.setHeight (int height)) (.setDepthOrArrayLayers (int depth)))]
    (.copyBufferToTexture encoder source destination size)
    (dispose! source destination size)))

(defn resolve-queries!
  "Resolves `n` timestamps from `q` into `b` (usage :query-resolve), 8 octets each."
  [^WGPUCommandEncoder encoder ^WGPUQuerySet q n ^WGPUBuffer b]
  (.resolveQuerySet encoder q 0 (int n) b 0))

(defn copy-buffer! [^WGPUCommandEncoder encoder ^WGPUBuffer from ^WGPUBuffer to size]
  (.copyBufferToBuffer encoder from 0 to 0 (int size)))

(defn direct-buffer
  "A little-endian direct buffer, the kind jWebGPU reads and writes."
  ^ByteBuffer [size]
  (.order (ByteBuffer/allocateDirect (int size)) ByteOrder/LITTLE_ENDIAN))

(defn map-start!
  "Asks for `size` octets of `b` (usage :map-read) to be mapped once the GPU
  is done with them, and returns at once, with what map-finish! waits on.
  Between the two the GPU can get on with the next frame."
  [ctx ^WGPUBuffer b size]
  (let [status (promise)
        callback (proxy [WGPUBufferMapCallback] []
                   (onCallback [s message] (deliver status [s message])))]
    (.mapAsync b WGPUMapMode/Read 0 (int size) WGPUCallbackMode/AllowProcessEvents callback)
    (check! ctx "mapAsync")
    {:buffer b :size size :status status :callback callback}))

(defn map-finish!
  "Waits at most `timeout-ms` for a map-start!, copies the octets into `out`
  (a direct buffer) and unmaps."
  ^ByteBuffer [ctx {:keys [^WGPUBuffer buffer size status callback]} ^ByteBuffer out timeout-ms]
  (try
    (pump! ctx #(realized? status) timeout-ms "mapAsync")
    (catch Exception e
      ;; A map left pending fails the next submit that uses the buffer, and
      ;; wgpu-native aborts the process for it: give it up
      (.unmap buffer)
      (throw e)))
  (let [[s message] @status]
    (when-not (= WGPUMapAsyncStatus/Success s)
      (throw (ex-info (str "mapAsync: " s " " message) {:gpu/status (str s)}))))
  (.getConstMappedRange buffer 0 (int size) (.clear out))
  (.unmap buffer)
  (dispose! callback)
  (check! ctx "read-back")
  (.limit out (int size)))

(defn read-buffer!
  "map-start! and map-finish! in one: `size` octets of `b`, in `out` (a
  direct buffer, made if nil). Waits at most `timeout-ms`."
  (^ByteBuffer [ctx b size] (read-buffer! ctx b size nil 10000))
  (^ByteBuffer [ctx b size out timeout-ms]
   (let [out (or out (direct-buffer size))]
     (map-finish! ctx (map-start! ctx b size) out timeout-ms))))

(defn unpad
  "The rows of a padded read-back, packed: `height` rows of `octets`."
  ^bytes [^ByteBuffer padded ^long row ^long octets ^long height]
  (let [out (byte-array (* octets height))]
    (if (= row octets)
      (.get padded 0 out 0 (* octets height))
      (dotimes [y height]
        (.get padded (* y row) out (* y octets) octets)))
    out))
