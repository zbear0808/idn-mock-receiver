# Step 10: AMD, and GPUs without float32 blending

The renderer has only run on this M1 (Metal). The aim is an AMD integrated
GPU on Windows (DX12, Vulkan) and Linux (Vulkan, Mesa RADV), and any GPU
the renderer meets after that. It refuses a GPU without
`float32-blendable` today; that becomes a fallback instead.

## 1. The spike's check on AMD

By hand, on the AMD machine, as `02-gpu-spike.md` ("Running it on the AMD
machine") says:

```
clj -M:win:sim:gpu-check                    # the adapter wgpu picks
clj -M:win:sim:gpu-check --backend dx12
clj -M:win:sim:gpu-check --backend vulkan
clj -M:linux:sim:gpu-check --backend vulkan [--no-fx]
```

Each report goes into `02-gpu-spike.md` under its own heading, with the
backend line, whether `float32-blendable` is there, and the 100k row of
the timing table. Then `clj -M:<platform>:sim:gpu-test`, whose results go
in the same place.

Things that could differ from Metal, to look for in those runs:
- `float32-blendable`: core in no backend; DX12 and Vulkan on RDNA have it,
  older GCN parts may not (and Mesa's lavapipe doesn't).
- Tilers vs immediate-mode GPUs: Apple's tiles made the pass timestamps
  overlap; AMD's should time the tone map on its own.
- wgpu-native's DX12 backend compiles WGSL through FXC or DXC: a shader
  construct naga accepts and FXC rejects is possible (the bloom loops,
  `select` on vectors). The check's and the tests' shaders are the ones
  to find out with.
- Read-back on a discrete-memory path (an iGPU shares memory, but the
  driver may still copy): the 3-6 ms of the M1 may be more.
- Line endings and paths on Windows in the tests (`File/createTempFile`,
  `/` in `--out`): `video_test` writes PNGs to a directory given with a
  trailing `/`.

Not AMD, but Vulkan off Apple: on a Linux laptop (Pop!_OS 24.04) the check
passes 11/11 on an NVIDIA GTX 1060 (driver 580) and an Intel HD 630 (Mesa
26.1), both with `float32-blendable`, and `test` and `gpu-test` pass on
the NVIDIA (09-performance.md, "On Linux"). `-J-Didn-mock.gpu.power=low`
picks the integrated GPU where there are two.

## 2. `--backend` for the simulator

`gpu/open` takes `:backend`; nothing above it does. `sim render`,
`sim preview` and `render/renderer` take `--backend metal|vulkan|dx12|gl`
and pass it down, and the status line and `render`'s first line say which
adapter and backend are in use (`(:info r)`), so a report says what it ran
on.

## 3. The fallback: atomics

The spike measured `atomic<u32>` fixed-point accumulation exact, but about
15 times slower than blending on the M1 (150 ms for 100k 32x32 quads).
Beams are thin, so fragments, not quads, set the cost; the fallback is for
working, not for speed.

- `render/renderer` picks the accumulation: `:rgba32float` with
  `float32-blendable`, else `:atomic`; `--accumulate rgba32float|atomic|
  rgba16float` overrides it (rgba16float: quick, and wrong where beams
  stack, the spike's -9%).
- `:atomic`: the beams' fragment shader can't write a storage buffer in
  WebGPU with blending's semantics, so the beam pass becomes a compute
  pass, or the fragment shader writes `atomicAdd` into a storage buffer
  (allowed: fragment shaders can use read-write storage, with `@builtin
  (position)` giving the pixel). The second keeps one shader: the render
  pass gets no colour target that matters (a 1x1 dummy, or the real one
  with the write mask off), and each fragment adds its RGB, scaled to
  fixed point, to three `atomic<u32>` a pixel.
- Fixed point: the spike used 2^24 units per 1.0, so a pixel holds 256.0.
  Light after exposure is rarely above 50 (bloom clamps there), so 2^24 is
  right; negative light (laser lines outside sRGB) needs an offset or
  `atomic<i32>`: use `i32`, 2^23 units per 1.0.
- A resolve pass turns the buffer into the rgba32float texture the bloom
  and tone map read (render to `rgba32float` without blending is core), so
  the rest of the pipeline doesn't change; the buffer is cleared with
  `clearBuffer` each frame.

## Tests

- `gpu-test`, with `--accumulate` as a dynamic var: every render test runs
  for each accumulation the GPU can do, and the atomic image matches the
  blended one within 0.1% per pixel where both run (the M1 has both).
- A unit test of the fixed-point scale: the largest light the tone map
  sees fits, and the smallest step's light isn't rounded to zero at 1080p.

## Done when

The AMD machine's reports are in, `gpu-test` passes on it (with either
accumulation), and on the M1 `--accumulate atomic` renders the example
scene to within 0.1% of the blended render.
