# A laser simulator: overview

Position lasers in 3D, set their output zones, and render what an IDN
sender's show looks like in haze, as a video. The mock's receiver already
decodes, checks and reassembles everything a sender streams. The simulator
is everything after that: when each sample is scanned, where its beam goes,
and how haze makes it visible. Nothing else is in the scene: no truss,
stage or floor.

GPU only: WebGPU (wgpu-native) over Java 25's FFM. It runs natively on
Metal (this M1) and on DX12 or Vulkan (AMD integrated GPUs on Windows and
Linux), renders into textures without a window on any thread, and has one
shader language (WGSL). Frames are read back, to a JavaFX image for the
preview and to ffmpeg for the video.

## Steps

| # | Plan | What it gives |
|---|---|---|
| 1 | [Several units](01-multi-unit.md) | One process hosts several mock IDN devices, each on its own port with its own name, unit ID and services; the viewer shows them all |
| 2 | [GPU spike](02-gpu-spike.md) | A WebGPU device with no window on Metal and AMD, additive float blending, read-back, beside JavaFX; picks the binding |
| 3 | [Record and replay](03-record-replay.md) | `--record` writes every stream datagram of every unit; replay decodes it with `wire/decode-step`; a scanner timeline gives each sample its time |
| 4 | [Scene](04-scene.md) | The EDN scene: projectors (unit, service, position, aim, scan angle, zone, power, beam), haze, camera; the projection maths |
| 5 | [Renderer](05-renderer.md) | Beams as instanced quads with additive scattering into a float target, tone mapping, read-back |
| 6 | [Video](06-video.md) | `sim render`: a recording and a scene to an MP4 through ffmpeg, PNGs without it |
| 7 | [Realism](07-realism.md) | Drifting noise haze, forward scattering, extinction, divergence, laser wavelengths, bloom, galvo response, shutter |
| 8 | [Preview](08-preview.md) | A live window: the scene from an orbit camera, fed by the units as a sender streams, the scene file reloaded when saved |
| 9 | [Performance](09-performance.md) | A stress test with many projectors, where the time goes, and the optimisations, measured and ranked |
| 10 | [AMD and fallbacks](10-amd-and-fallbacks.md) | The check and tests on an AMD iGPU (DX12, Vulkan); `--backend`; atomic accumulation where float32 blending is missing |
| 11 | [Colour shift](11-colour-shift.md) | `:colour-shift-us`: colours late or early against the galvos, as senders compensate |
| 12 | [Long recordings](12-long-recordings.md) | A cursor over the recording, the film fed as it goes, `--from` without keeping the past |
| 13 | [Preview units](13-preview-units.md) | The preview starts, stops and changes units as the scene file does |
| 14 | [Placing projectors](14-placing-projectors.md) | Select, drag and aim projectors in the preview; the file written back with its comments |
| 15 | [Transparency](15-transparency.md) | `--alpha`: the frame's alpha channel, ProRes 4444, VP9 alpha and transparent PNGs |
| 16 | [Frames in parallel](16-parallel-frames.md) | A writer thread, and splitting a show by time across processes; why one GPU can't draw two frames at once |
| 17 | [Camera tracks](17-camera-tracks.md) | The camera follows a track from Blender or a match-mover (`.chan`), with roll and zoom; the preview plays it; the rig exported to Blender |

Steps 1-8 are done (each plan ends with its status); 9-17 are what's
left. 13 and 14 are done in the mock's window, not in `sim preview`
([the window's plan](../window/00-overview.md)).

Each plan says what's done when, and how it's tested.

## Layout

```
src/idn_mock/units.clj          several receivers as one (step 1)
src/idn_mock/record.clj         the recording file (step 3)
src/idn_mock/sim/replay.clj     recording -> frames per fixture (3)
src/idn_mock/sim/timeline.clj   frames -> timed samples, Stream §3.3 and §6.2 (3)
src/idn_mock/sim/scene.clj      the scene file, its checks (4)
src/idn_mock/sim/optics.clj     pose, scan angle, zone: sample -> ray (4)
src/idn_mock/sim/beams.clj      timed samples -> beam instances for a frame (5)
src/idn_mock/sim/colour.clj     wavelengths -> linear sRGB (7)
gpu/idn_mock/gpu.clj            the WebGPU wrapper (2)
gpu/idn_mock/sim/render.clj     pipelines, passes, read-back (5, 7)
gpu/idn_mock/sim/video.clj      ffmpeg (6)
gpu/idn_mock/sim/preview.clj    the live window (8)
gpu/idn_mock/sim/main.clj       clj -M:<platform>:sim render|preview ...
resources/idn_mock/sim/*.wgsl   shaders
```

`src/` stays free of the GPU binding: the receiver, the recording and the
pure maths load and test without it (`clj -M:<platform>:test`). Everything
that touches the GPU is under `gpu/`, on the classpath only with `:sim`, and
is tested by `gpu-test/` (`clj -M:<platform>:sim:gpu-test`), on a real GPU:
this M1, and an AMD machine by hand. Nothing requires laser-show.

## Decisions

- **Time.** Every unit in a process stamps datagrams with the same
  `System/nanoTime`, so the simulator lines up projectors on different
  units. The scanner's own clock (frame durations) decides when samples are
  drawn; arrival decides only which frame is the newest (Stream §3.3).
- **Zones.** laser-show's zone groups are the sender's business: the
  simulator sees their result in what arrives. The scene's `:zone` is the
  projector's own output window (scale, offset, rotation, keystone, masks),
  applied to the points before they become angles.
- **What a beam's light is.** Each scanned instant is a ray; its light is
  power x dt, scattered by the haze along it. Summing those rays over the
  shutter gives the right brightness everywhere: a dwell point is a bright
  beam, a fast line a faint sheet. The renderer draws them as instanced
  quads (step 5).
- **Offline first.** A recording replays the same way every time, at any
  speed and quality; the live preview (step 8) is the same renderer fed
  from the units instead.
