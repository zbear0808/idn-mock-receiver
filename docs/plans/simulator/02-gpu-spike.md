# Step 2: GPU spike

Prove, before the renderer is built on it, that a JVM process running
JavaFX can drive the GPU through WebGPU on this M1 (Metal) and on an AMD
integrated GPU (DX12 or Vulkan on Windows, Vulkan on Linux), and choose the
binding.

## Candidates

1. **jWebGPU** (`com.github.xpenatan.jWebGPU`, Maven Central, 0.3.x):
   `webgpu-desktop-ffm` plus a natives jar per platform
   (`webgpu-desktop-ffm-wgpu_mac_arm64`, `_mac_x64`, `_windows_x64`,
   `_linux_x64`). Object wrappers over wgpu-native or Dawn. Young, one
   maintainer.
2. **Our own FFM over wgpu-native**: the release's `libwgpu_native`
   (`wgpu-macos-aarch64-release.zip` etc.) and `webgpu.h`, called from
   Clojure through `java.lang.foreign` with struct layouts written for the
   ~35 functions and ~25 structs headless rendering needs. No third-party
   Java, but every layout is ours to get right.

Try 1 first: if it does everything below, it's less code. Fall back to 2
for whatever it can't, or entirely.

## What the spike must show

`dev/gpu_check.clj`, run as `clj -M:<platform>:sim:gpu-check`, prints a
report and writes `target/gpu-check.png`:

1. **Adapter and device with no window or surface.** Print the adapter's
   backend (Metal, Vulkan, DX12), vendor, device name, and the limits
   that matter: max texture size, max buffer size, max storage buffer
   binding size.
2. **Features.** Is `float32-blendable` there? (Additive blending into
   `rgba32float`.) `rgba16float` blending is core. Is `timestamp-query`
   there (for timing passes)?
3. **Additive quads into a float target.** 100k instanced quads from a
   storage buffer, each adding a small value, into a 1920x1080 target:
   `rgba32float` when blendable, else `rgba16float`. Read the target back
   and check the sum: within 0.1% of the expected total for 32-bit, and
   report the error for 16-bit (adding tiny values to large ones).
4. **Fallback accumulation.** The same with a compute shader adding fixed
   point into an `atomic<u32>` buffer, so the renderer has a way if a GPU
   has neither precision.
5. **Tone map and read-back.** A full-screen pass to `rgba8unorm`, copied
   to a buffer (rows padded to 256 octets), mapped, and written as a PNG.
6. **Beside JavaFX.** All of the above on a worker thread while a JavaFX
   stage shows (`-Dglass.platform` normal, not headless), with the result
   put in an `ImageView` through a `WritableImage`, 60 times, without
   blocking the FX thread. On macOS this is the main-thread question:
   WebGPU without a surface must not need AppKit's main thread.
7. **Timing.** Per frame: upload, draw, read-back, in milliseconds, for 10k,
   100k and 1M quads at 1080p.
8. **Errors.** A WGSL mistake and a validation error come back as Clojure
   exceptions with the message, not a crash (`uncaptured error` callback,
   error scopes).

## Packaging

- `:sim` alias: the binding, and the natives for the platform. Decide
  whether `:sim` carries every platform's natives (simple; tens of MB) or
  `:sim-mac-arm` etc. mirror the JavaFX aliases. Prefer one `:sim` if the
  loader picks the right library itself.
- `--enable-native-access=ALL-UNNAMED` is already in `:run` and `:test`;
  `:sim` sets it too.
- The packaged app (`build.clj`) leaves the simulator out for now.

## AMD

The same `gpu-check` run by hand on the AMD machine; its report is pasted
into this file under Results. If that machine is Windows, run it with
DX12 and with Vulkan (`WGPU_BACKEND`, or the instance's backend option).

## Done when

`gpu-check` passes on the M1 and the AMD machine, the binding is chosen,
and the results below say what to use for accumulation (32-bit blending,
16-bit, or atomics) and what a 100k-quad 1080p frame costs.

## Results

(Filled in by the spike.)
