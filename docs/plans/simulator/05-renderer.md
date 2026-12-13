# Step 5: the renderer

Beams in haze on the GPU. Each scanned instant of each projector is a
ray; the light the haze scatters from it towards the camera is added into a
float image. Summed over the shutter, that is the picture.

## The light of one beam

A beam carrying power P for a time dt, with scattering coefficient s at a
point, sends `P * dt * s * phase(theta) / (4 pi)` per metre per steradian
from that point, theta between the beam and the direction to the camera
(isotropic phase in this step; step 7 makes it Henyey-Greenstein). A thin
line seen at distance d, at angle alpha between the line and the view ray,
puts into a pixel an amount proportional to `emission per metre / (d *
sin alpha)`: lines get dimmer with distance and brighter seen end on. sin
alpha is clamped (a beam straight into the lens) at the angle of one
pixel. The renderer computes exactly that per fragment, so brightness
needs no tuning but the camera's exposure.

## Beams for one video frame: `idn-mock.sim.beams` (CPU, pure)

For video frame k, the shutter is open over `[t, t + shutter)`,
`shutter = shutter-deg / 360 / fps`. For each projector:

1. `timeline/samples` over the shutter.
2. Each sample through the zone, then to a ray (`optics/ray`).
3. Between consecutive samples, the beam moves; steps are added so that a
   step's end moves less than `:step-px` (default 0.75) pixels on the
   camera's image, or one step per sample when it doesn't move. Position
   and colour are interpolated linearly between samples: samples are a
   waveform sampled at uniform times (Stream §3.1), and the first sample
   of a frame, the start point, is invisible (§6.2).
4. A step is an instance: `dir` (3 floats), `power*dt` in linear RGB (3
   floats), its time (for step 7's rolling shutter): 32 octets.

The projector's origin, beam size and colour matrix are per-projector
uniforms; instances are grouped by projector. A frame of 8 projectors at
30k points/s with 1/60 s shutters is about 4k samples, rarely more than
100k steps.

Moving the step expansion into a compute shader is the optimisation for
later, if CPU time shows in the profile.

## The passes: `idn-mock.sim.render` (gpu/)

1. **Upload** the frame's instances (`queue.writeBuffer`, one storage
   buffer reused, grown when needed) and the uniforms (camera matrices,
   haze, projectors).
2. **Beams.** One instanced draw of 6 vertices per step. The vertex shader
   clips the ray against the haze box (slab test) to a segment, projects
   both ends, and widens the segment on screen into a quad
   `max(beam width in pixels, 1.5)` wide, plus a pixel of margin. The
   fragment shader finds, for its pixel's view ray, the closest point on
   the beam, and adds `gaussian(distance across) * emission / (d * sin
   alpha) * exposure` into the target with additive blending. No depth
   buffer: light only adds.
3. **Tone map.** A full-screen triangle: linear RGB to the display,
   step 5 with a plain `1 - exp(-x)` per channel and the sRGB transfer
   function; step 7 replaces it. Out to `rgba8unorm`, with a little
   triangular dither so haze gradients don't band after encoding.
4. **Read-back.** Copy to a mappable buffer (rows padded to 256 octets),
   map, copy the rows out to a `byte[]`, unmap. Two read-back buffers, so
   frame k+1 renders while frame k is copied out.

The accumulation format is the spike's result (step 2): `rgba32float` if
`float32-blendable`, else what it says.

## The API

```clojure
(def r (render/renderer {:width 1920 :height 1080}))   ; device, pipelines
(render/frame! r scene beams)                            ; => byte[] RGBA, width*height*4
(render/close! r)
```

Errors from WebGPU (validation, shader compilation, device lost) become
`ex-info` with the message, from `render/frame!` or `renderer`.

## Tests

`test/` (no GPU), on `beams`:
- a still point (all samples the same) is one step per sample, its
  `power*dt` summing to power x shutter;
- the steps of a moving line keep the pixel bound, and their energy sums
  the same as a still point's for the same time;
- a frame boundary in the middle of a segment splits it, the two halves
  adding to the whole;
- a dark projector, or blanked samples, give no steps.

`gpu-test/` (`clj -M:<platform>:sim:gpu-test`), each rendering a small
target (320x180) and reading the float image back as well as the 8-bit
one:
- one still beam across the view lands on the pixels the camera matrix
  says, and nowhere else;
- twice the power is twice the light (in the float image);
- a beam and a fan with the same power x time put the same total light
  in the image within a few percent when both are fully in view;
- light stops at the haze box;
- a beam farther away is dimmer as 1/d.

## Status

Done: `beams.wgsl`, `tonemap.wgsl`, `idn-mock.sim.render` (its own GPU
thread, rgba32float, read-back), `idn-mock.sim.beams` and
`idn-mock.sim.track` on the CPU; `gpu-test/idn_mock/sim/render_test.clj`
passes on the M1 (`clj -M:mac-arm:sim:gpu-test`). The plan's "beam and fan
add up to the same light" became the sound version: a sweep's light is
that of still beams spread over its angles. Henyey-Greenstein is in
already (g from the scene); the rest of step 7 isn't.

Measured on the M1 at 1920x1080, four projectors each drawing a 4000-point
circle in a 1/60 s shutter (about 30k steps), docs/scenes/example.edn:

| | ms |
|---|---|
| Expanding samples to steps (CPU) | 130-190 |
| A frame, no beams (clear, tone map, read-back) | 11 |
| A frame with the steps | 80-93 |

Short of the 20 ms aimed at. Where it goes, for later: every step draws
its beam's whole length on the image, so fragments are steps x beam length
x width (a fan of 1000-pixel beams is ~150M fragments, through a heavier
shader than the spike's quads); and the expansion allocates per step. A
video at 30 fps renders a minute in a few minutes, which will do for step
6; the preview (step 8) wants half resolution, or the expansion in a
compute shader and fans drawn as sheets.

### Speed, after the preview

The preview took 12 ms a frame at 960x540 with the demo show, twenty-odd
beams. Where it went, and what changed:

- **Noise.** Hashing the haze's 48 lattice points a pixel was two thirds
  of the beam pass. They're baked into a tiling 128^3 `r16float` texture
  at start (`noise.wgsl`, on the GPU) and sampled twice with the
  hardware's trilinear filter.
- **Stacked quads.** A still beam is a step a sample, so the fan drew a
  hundred quads on every line. Steps going the same way in the same rows'
  shutter windows are merged before upload (`render/steps-data`): the
  fan's 1974 steps are 23.
- **Overlapping quads.** A moving beam's steps are 0.75 px apart and each
  quad at least 5 px wide, so every pixel was shaded by seven-odd steps,
  hundreds near the projector. Runs of steps turning steadily are drawn
  as one sweep, the Gaussian across the beam integrated over it in closed
  form (`beams.wgsl`): the demo's circles went from 4133 quads and 6.8M
  fragments to 300 and 0.67M. `:merge? false` draws the steps as they
  are; `render-test` checks the two agree.
- **The CPU.** `beams/steps` boxed every direction and allocated a vector
  a step (4.7 ms a frame). Unboxed (`optics/beam-fn`, the same doubles as
  `projector-fn`) it's under 1 ms, and `film/frame-at` runs the projectors
  on cores of their own.
- One submit a frame, the read-back's copy in it; no bloom passes when
  `:bloom` is 0.

On the M1 at 960x540, best of 20 (the GPU was shared with a Blender
render throughout, so these are noisy):

| ms | before | after |
|---|---|---|
| `render/frame!`, the circles | 12.9 | 2.0 |
| `render/frame!`, the fan | 8.0 | 1.6 |
| A live frame, scanners and render, median | 11.4 | 2.5 |

What's left is mostly fixed: clearing, bloom and tone-mapping an
`rgba32float` image, the copy back and the wait for it, about 1 ms.

## Done when

The tests pass on the M1, a still frame of `docs/scenes/example.edn` with
a test pattern looks right by eye (PNG in the PR), and a 1080p frame with
100k steps renders in under 20 ms on the M1.
