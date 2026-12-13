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

### The binding: jWebGPU 0.3.4

`:sim` uses jWebGPU (`webgpu-desktop-ffm` 0.3.4, which bundles wgpu-native
29.0.1.1). It does all eight points below on the M1, so we don't need our
own FFM layer yet. `gpu/idn_mock/gpu.clj` (`idn-mock.gpu`) wraps it as
plain functions taking maps and keywords, and it is the only code that
imports jWebGPU. If the binding turns out to be wrong later, that file is
the one to rewrite, as wgpu-native over `java.lang.foreign` (candidate 2).

jWebGPU is young, and the spike hit these problems. The wrapper works
around each one, so the renderer should build on `idn-mock.gpu`, not on
jWebGPU directly:

- **No blocking wait.** `WGPUInstance.waitAny` aborts the JVM, because
  wgpuInstanceWaitAny is `unimplemented!()` in wgpu-native and the panic
  can't unwind. jWebGPU doesn't bind `wgpuDevicePoll`. So `gpu/read-buffer!`
  calls `processEvents` with a 20 µs park between calls, up to a deadline.
  This costs a little CPU while waiting, and a real poll would be better.
- **No error scopes or device-lost callback** in 0.3.4. wgpu-native calls
  the uncaptured-error callback synchronously, inside the call that failed.
  So every wrapper function runs `gpu/check!` after its native call and
  throws an ex-info with naga's or wgpu's message (point 8).
- **Dangling pointers.** `WGPURenderPassDescriptor.setColorAttachments(one)`
  and `WGPUFragmentState.setTargets(1..4 args)` point the descriptor at a C++
  stack array that no longer exists when the descriptor is used. The first
  render pass failed with "No color attachments". `setColorAttachments`'s
  3- and 4-argument forms also pass the second attachment where the third
  should go. Use the `WGPUVector…` forms only.
- **Shared singletons, so one GPU thread.** `obtain()` returns a static
  descriptor per class, and flag combinations go through each flag enum's
  single mutable `CUSTOM` constant. All jWebGPU calls in a process must come
  from one thread. The check uses a thread named `gpu`.
- **Enums need the library loaded.** The enum classes ask the native
  library for their values when they initialise. If that happens first, the
  class is broken for the rest of the JVM's life. `idn-mock.gpu` loads the
  library when the namespace loads, before it touches any enum.
- **32-bit sizes.** Offsets and sizes are `int`, so 2 GB at most. u32
  limits come back signed; the wrapper reads them unsigned. The u64
  `maxBufferSize` is truncated to 32 bits.
- **Backend choice.** In 0.3.4 `WGPUInstanceDescriptor` has no
  `setBackendType`. `WGPURequestAdapterOptions.setBackendType` does work:
  `--backend vulkan` on the Mac fails with "vulkan support not compiled in".
- Render pipelines have no `getBindGroupLayout`, so layouts are explicit.
  That's fine: the renderer would want them explicit anyway.

Natives: `:sim` carries all four wgpu natives (mac_arm64, mac_x64,
windows_x64, linux_x64; about 20 MB of jars). The library files have
different names (`libjWebGPUarm64.dylib`, `libjWebGPU64.dylib`,
`jWebGPU64.dll`, `libjWebGPU64.so`), and jParser's loader picks the one for
the running OS and arch. jParser's own runtime artifact already pulls every
platform's runtime. So there is one `:sim`, used with the usual JavaFX
alias, and no `:sim-<platform>` aliases. Dawn (`…-ffm-dawn_*`) isn't
included.

### What to accumulate into

**`rgba32float` with additive blending** (`float32-blendable`). On the M1
the sum of 100k quads is within 0.0004% of the exact value, and a dwell
point where 10,042 quads overlap is within 0.004%.

**Not `rgba16float`.** Each quad adds 0.001, which is less than half of
f16's ulp at 2.0 (0.00195). So a pixel stops changing at 2.0: the dwell
point reads 2.0 when it should read 10.04 (-80%), and the total is -9%.
That is the beam-on-a-bright-spot case, so 16-bit is fine for a preview at
most.

**Fallback: fixed point in `atomic<u32>`**, for a GPU without
`float32-blendable`. With 2^24 units per 1.0, each pixel channel holds up
to 256.0, and the sums are exact to the unit. Rounding each quad's value to
whole units changes the totals by up to 0.007%. It is much slower: on the
M1, 100k 32x32 quads take about 150 ms (4 atomics x 102M fragments). Moving
the 10% stacked quads elsewhere hardly changes that (152 ms per 100k, 1.46
s per 1M), so the cost is the atomics themselves, not contention.

Order for the renderer: rgba32float blending, then atomics, then
rgba16float with a warning.

### What a frame costs (M1, Metal)

For 100k 32x32 quads at 1920x1080 (102M fragments):

| Stage | Time |
|---|---|
| Upload (3.2 MB) | 0.7 to 0.9 ms |
| Quad pass on the GPU | 7 to 10 ms |
| Tone map | under 0.5 ms |
| Read-back of the 8-bit frame (copy, map, unpad) | 3 to 6 ms |
| Whole frame, run serially with a sync after each step | 17 to 19 ms |

At 1M quads (1G fragments) the quad pass takes about 70 ms. Cost follows
fragments more than quads. Step 5's beams will be long thin quads, so
budget by covered pixels.

JavaFX beside it: the 60 frames reached the `ImageView` at about 50 fps
while the worker rendered them. The longest gap between FX pulses was
31 to 39 ms, and the FX thread never waited for the GPU. WebGPU with no
surface ran on the `gpu` thread, not the main thread, beside a normal
(non-headless) JavaFX stage. `target/gpu-check-fx.png` is the FX thread's
own snapshot of the stage after the last frame.

On a tiler like Apple's, the tone-map pass's begin and end timestamps
overlap the quad pass, so the tone map can't be timed on its own. The
report gives the quad pass, and both passes together, both measured from
the quad pass's start.

### The report (M1, `clj -M:mac-arm:sim:gpu-check`)

```
gpu-check: webgpu-desktop-ffm-0.3.4.jar, Java 25.0.5.0.3, Mac OS X aarch64, JavaFX stage showing

1. Adapter and device, no window or surface
  backend metal, integrated-gpu, device "Apple M1" (0x0000), vendor "" (0x0000)
  adapter max-texture-dimension-2d 16384 (device has the default 8192)
  adapter max-buffer-size 944898048 (device has the default 268435456)
  adapter max-storage-buffer-binding-size 4294967292 (device has the default 134217728)
  adapter max-compute-workgroup-storage-size 32768 (device has the default 16384)
  adapter max-compute-invocations-per-workgroup 1024 (device has the default 256)
  adapter max-compute-workgroups-per-dimension 65535
  adapter max-color-attachment-bytes-per-sample 128 (device has the default 32)
  PASS device on a worker thread, no surface: gpu

2. Features
  device features: float32-blendable timestamp-query
  float32-blendable yes, timestamp-query yes; rgba16float blending is core
  PASS features read

3. 100k additive 32x32 quads into 1920x1080, one in ten stacked on the centre
  rgba32float: sum r g b a 102400.393 51200.197 25600.098 102400.393, expected 102400.005 51200.002 25600.001 102400.005
  rgba32float: worst channel error +0.0004%; centre pixel (10042 quads) r 10.04243, expected 10.04200 (+0.0043%)
  PASS rgba32float sum within 0.1%: +0.0004%
  rgba16float: sum r g b a 93237.164 46618.582 23309.291 93237.164, expected 102400.005 51200.002 25600.001 102400.005
  rgba16float: worst channel error -8.9481%; centre pixel (10042 quads) r 2.00000, expected 10.04200 (-80.0836%)
  PASS rgba16float blends (error reported, not judged): -8.9481%

4. The same quads as fixed point into atomic<u32>, a compute pass
  fixed point: 16777216 units per 1.0, so a pixel holds up to 256.0 per channel
  sums (units) 1717964800000 859033600000 429465600000 1717964800000, expected 1717964800000 859033600000 429465600000 1717964800000
  vs the true sums: -0.0013% +0.0047% -0.0073% -0.0013% (rounding the per-quad value to whole units)
  PASS atomic<u32> sums exact

5. Tone map to rgba8unorm, padded read-back, PNG
  1.9% of pixels lit; GPU vs CPU tone map at 20000 pixels: worst difference 0/255
  PASS tone map matches, PNG at target/gpu-check.png
  pattern 333x17: rows of 1332 octets padded to 1536; 0 texels wrong
  PASS padded rows undone

6. Beside JavaFX: 60 frames to an ImageView through a WritableImage
  60 frames shown in 1219 ms (49.2 fps), 73 FX pulses, longest gap 38.7 ms
  the stage, snapshot by the FX thread after the last frame: target/gpu-check-fx.png, 2.3% of it lit
  PASS 60 frames shown, no FX pulse held over 100 ms
  PASS the ImageView shows the GPU's frame

7. Timing per frame, 1920x1080, 32x32 quads (1024 fragments each), median of 9 after 3, ms
  upload: writeBuffer of the quads; draw: GPU time of the quad pass; +tonemap: GPU time of both passes;
  read-back: copy, map and unpad the 8-bit frame; wall: the whole frame on the CPU's clock
  target          quads   upload     draw  +tonemap  read-back     wall
  rgba32float     10000     0.32     2.00      2.27       9.33    19.12
  rgba16float     10000     0.32     1.74      1.92       4.80    16.02
  atomic          10000     0.17     8.36         -          -    21.59
  rgba32float    100000     0.94     7.05      7.29       3.91    17.79
  rgba16float    100000     0.73     8.07      8.30       3.36    17.23
  atomic         100000     0.69   123.56         -          -   139.97
  rgba32float   1000000     5.31    73.05     73.53       2.93    93.16
  rgba16float   1000000     4.15    66.65     66.77       2.75    80.61
  atomic        1000000     4.60  1084.15         -          -  1095.29
  (atomic: draw is the compute pass; its wall time includes copying the 33 MB accumulator out)
  PASS timed

8. Errors as exceptions
  WGSL: shader broken.wgsl: validation error: Validation Error | Caused by: | In wgpuDeviceCreateShaderModule, label = 'broken.wgsl' | Shader 'broken.wgsl' parsing error: no definition in scope for identifier: `oops` | ┌─ wgsl:1:66 | │ | 1 │ @fragment fn fs_main() -> @location(0) vec4f { return vec4f(1.0, oops); } | │                                                                  ^^^^ unknown identifier
  bind group: bind group wrong usage: validation error: Validation Error | Caused by: | In wgpuDeviceCreateBindGroup, label = 'wrong usage' | Usage flags BufferUsages(UNIFORM) of Buffer with 'not storage' label do not contain required usage flags BufferUsages(STORAGE)
  render pass: command encoding: validation error: Validation Error | Caused by: | In wgpuCommandEncoderFinish | In a pass parameter | The color attachment at index 0's texture view is not renderable: | The texture this view references doesn't include the RENDER_ATTACHMENT usage. Provided usages: TextureUsages(COPY_SRC)
  PASS WGSL mistake throws, with the line
  PASS validation errors throw (bind group, command encoding)
  PASS device still works after them

13 passed, 0 failed
```

The same run with `--no-fx` (no stage; the timings vary by a few ms from
run to run):

```
  target          quads   upload     draw  +tonemap  read-back     wall
  rgba32float     10000     0.26     2.13      2.34       4.47    10.19
  rgba16float     10000     0.27     2.29      2.67       4.00     8.54
  atomic          10000     0.24     8.78         -          -    19.06
  rgba32float    100000     0.76     9.51     10.07       5.53    18.91
  rgba16float    100000     0.64     4.14      4.31       3.09    10.81
  atomic         100000     0.92   148.26         -          -   155.20
  rgba32float   1000000     4.08    71.00     80.69       2.36    96.12
  rgba16float   1000000     4.31    63.36     67.39       2.23    81.31
  atomic        1000000     4.06  1203.31         -          -  1213.20
```

### Running it on the AMD machine

The commands, with `:sim` and `:gpu-check` and the platform's JavaFX alias:

```bash
# Windows x64 (PowerShell): first the adapter wgpu picks, then each backend
clj -M:win:sim:gpu-check
clj -M:win:sim:gpu-check --backend dx12
clj -M:win:sim:gpu-check --backend vulkan

# Linux x64: needs a Vulkan driver (Mesa RADV; `vulkaninfo --summary` lists it)
clj -M:linux:sim:gpu-check --backend vulkan
clj -M:linux:sim:gpu-check --backend vulkan --no-fx   # over ssh, or no display

# Intel Mac
clj -M:mac:sim:gpu-check
```

- You don't need to swap anything: `:sim` already has `windows_x64` and
  `linux_x64`, and the loader picks the right one.
- `--no-fx` skips the stage (check 6). Everything else still runs on the
  worker thread.
- The process exits 1 if any check fails or throws.
- Paste each report under a heading here, and note:
  - whether `float32-blendable` is there; if it isn't, the renderer uses
    atomics on that GPU;
  - the backend line;
  - the 100k row of the timing table.
- If the run aborts inside wgpu-native (a Rust panic, not an ex-info),
  that's the cue to look again at candidate 2 for that platform.

AMD results: not yet run.
