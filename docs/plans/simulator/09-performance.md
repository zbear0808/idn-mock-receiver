# Step 9: performance

How fast the simulator renders a big rig, where the time goes, and what
would make it faster, each measured where it could be. The numbers are
from `dev/stress.clj` (`clj -M:<platform>:sim:stress`) on the M1, and from
prototypes on a branch that isn't for merging (Reproducing, below).

## Setup

- **The rig** (`stress/rig`): N projectors, N = 8, 32, 64, 128, 256. Two in
  five stand on the stage's front edge (y 1.2 m) aimed out over the
  audience, three in ten hang on a truss (y 8 m) aimed down at it, one in
  five stand on an arc behind the stage, one in ten on towers at the sides
  aimed across. Haze box 32 x 12 x 35 m, the scene's default haze (noise
  0.5, g 0.75), bloom 0.04, grain 0.01.
- **The cameras**: in the audience (`[0 1.7 18]` looking at `[0 4 0]`, 70°),
  and at the side (`[15 3 9]`), where most beams cross the image instead of
  coming at it.
- **The show**: every projector scans 30k points a second at 60 frames a
  second, 500 points a frame, a quarter each of: a fan of 8 dwell beams, a
  circle (a cone), a line swept to and fro (a sheet), and a graphic (a star
  and four squiggles, blanked jumps between them, corners held 3 points).
  Each pattern has 24 frames that move, played in a loop.
- **Fed as production feeds it**: frame events in memory go through
  `film/feed`, `track/window` and `beams/steps` into `render/frame!`, a
  video frame at a time, the scanners keeping their state (no UDP).
- **Measured**: per frame, the CPU time of feeding, the tracks' windows
  and the expansion, the steps; on the branch also packing, upload, GPU
  time per pass (timestamp queries), the map wait and the unpadding, and
  the fragments the beam pass shades (an atomic counter in the fragment
  shader, which agrees with `stress`'s own estimate within 5%). Frames a
  second for the video path (`sim render`'s pipeline: the CPU's half of
  frame k+1 on a thread while the GPU draws k) and the preview's loop
  (serial, BGRA, uncapped). Medians of 3 to 30 frames after 1 to 10 of
  warm-up. The video path's frames are thrown away unless `--ffmpeg`.
- **The machine**: M1, 8 cores (4 fast), 16 GB, Java 25. Blender, Spotlight
  and another agent's tests ran at times (load averages up to 40), so CPU
  numbers vary by up to 2x from run to run; the CPU-only figures below
  are from a quiet run, best of 30. GPU times repeated within 10%.

## Results

### As committed (`211b938`; `74bee05` changes only plans)

Audience camera. Steps and fragments are per video frame (a 1/60 s
shutter: 500 samples a projector); fragments counted on the GPU, those
marked * estimated (the 32-bit counter overflows). CPU: the expansion
(`beams/steps`), serial, on a quiet machine at N = 64 and 256, the rest
scaled by steps at 0.28 µs a step (~); the tracks and feeding add 1 to 10%
to it.

| N | size | steps | fragments | CPU ms | GPU beams ms | GPU all passes ms | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|---|---|---|---|
| 8 | 1920x1080 | 43k | 172M | ~12 | 282 | 285 | 298 | 2.5 | 2.8 |
| 8 | 960x540 | 23k | 45M | ~6 | 70 | 71 | 75 | 8.8 | 9.6 |
| 32 | 1920x1080 | 212k | 1.29G | ~60 | 1735 | 1740 | 1747 | 0.53 | 0.46 |
| 32 | 960x540 | 111k | 292M | ~30 | 428 | 430 | 434 | 1.8 | 1.7 |
| 64 | 1920x1080 | 406k | 2.46G | 116 | 3312 | 3318 | 3330 | 0.29 | 0.27 |
| 64 | 960x540 | 214k | 552M | ~60 | 800 | 802 | 816 | 1.1 | 0.97 |
| 128 | 1920x1080 | 800k | 5.1G* | ~220 | 6651 | 6662 | 6732 | 0.15 | 0.14 |
| 128 | 960x540 | 421k | 1.10G | ~120 | 1606 | 1609 | 1664 | 0.56 | 0.45 |
| 256 | 1920x1080 | 1.6M | 10.3G* | 478 | 12854 | 12860 | 13119 | fails | fails |
| 256 | 960x540 | 863k | 2.4G* | ~240 | 3124 | 3126 | 3374 | 0.29 | 0.24 |

- At N = 256 and 1080p a frame takes 13 s, past `render/read-ldr`'s 10 s
  deadline: `render/frame!` throws "mapAsync: no answer from the GPU in
  10000 ms". (The branch raised the deadline to get the row.)
- The side camera is four times worse: N = 64 at 1080p is 1.1M steps, 9.0G
  fragments, 12 s a frame; 3.2 s at 960x540.
- An empty frame (the projectors dark) costs 13 ms at 1080p and 8 ms at
  960x540: clear, bloom, tone map, the copy, and the map, whose wait (7.6
  ms) is mostly latency, the GPU's work being 1.7 ms. That caps the video
  at 91 fps at 1080p.
- Upload, packing and command encoding were 1 to 10 ms (up to 90 at N = 256);
  unpadding 0.2 to 5 ms; bloom and the tone map 1 to 7 ms at 1080p, under
  3 at 960x540.

### The work in progress (the main checkout's working tree)

While this ran, another change was in progress in the main checkout
(05-renderer.md, "Speed, after the preview"): the noise baked into a 3D
texture, still beams merged, runs of up to a dozen pixels of steps drawn as
one sweep, `beams/steps` unboxed, the projectors on their own cores, one
submit a frame. The same stress test on that tree, uncommitted, as it was:

| N | size | steps | CPU ms (parallel: feed + tracks + steps) | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|---|
| 8 | 1920x1080 | 45k | 10 | 25 | 44 | 40 |
| 8 | 960x540 | 24k | 6 | 9.1 | 146 | 124 |
| 32 | 1920x1080 | 214k | 14 | 168 | 6.1 | 6.0 |
| 32 | 960x540 | 112k | 7 | 34 | 28 | 27 |
| 64 | 1920x1080 | 406k | 11 | 292 | 3.5 | 3.3 |
| 64 | 960x540 | 214k | 9 | 62 | 15 | 14 |
| 128 | 1920x1080 | 802k | 24 | 584 | 1.7 | 1.6 |
| 128 | 960x540 | 422k | 17 | 128 | 7.9 | 7.1 |
| 256 | 1920x1080 | 1.7M | 47 | 1171 | 0.88 | 0.81 |
| 256 | 960x540 | 868k | 32 | 257 | 3.8 | 3.5 |

Side camera, N = 64: 1273 ms a frame at 1080p, 305 ms at 960x540.

With the video written through ffmpeg as `idn-mock.sim.video` does it
(`libx264 -preset slow -crf 16`), N = 8 renders at 44 fps at 1080p but the
video comes out at **13.9 fps**, and 45 instead of 146 at 960x540: the
encoder is the limit (The encoder, below).

## Where the time goes

1. **Fragments in the beam pass, nearly all of it.** Every step draws its
   beam's whole length on the image, 3 sigmas plus a pixel each side. A
   sweep's steps are 0.75 px apart where the beam moves most, so its quads
   overlap a dozen deep there and hundreds deep near the projector, where
   the beam hardly moves. At N = 64 and 1080p that is 2.46G fragments for
   406k steps, 6,000 a step, over a thousand a pixel. The graphic patterns
   are 64% of them, the sheets 19%, the cones 15%, the fans 1%; the six
   side projectors alone are 44%.
2. **What a fragment costs.** Measured by swapping the fragment shader
   (N = 64, 1080p, 2.5G fragments): rasterising and blending into
   `rgba32float` 377 ms (0.15 ns a fragment); the beam's maths without
   noise another 520 (0.2 ns); the hashed noise, 48 lattice points a
   fragment, another 2,280 (0.9 ns), 72% of the pass. With the noise from
   a texture, 938 ms, within 5% of no noise at all.
3. **Few fragments matter alone.** Only 11 to 33% of fragments add more
   than 1e-4 (a third of an 8-bit step): the rest are tails and the faint
   steps of sweeps, which add up, so they can't be culled one by one.
4. **The CPU, before the rewrite**: `beams/steps` at 0.28 µs a step (116
   ms at N = 64), allocating a vector a direction, a lazy seq in
   `screen-move`, a `float-array` a step, boxing in `zone-fn`
   (clj-async-profiler: `projector-fn` 12%, `screen-move` 10%, `zone-fn`
   7%, `float_array`, `Double.valueOf`, `RT.nth` and GC the rest). It
   grows faster than N under memory pressure: 1 to 4 s at N = 256 on a
   busy machine. The tracks (6 ms at N = 64, 22 at 256, serial) and
   feeding (2 to 10 ms) are small.
5. **Fixed per frame**: the map's latency (5 to 7 ms on top of the GPU's
   work), one submit and one poll loop for the frame and another for its
   read-back, bloom and tone map.
6. **Encoding**, once the renderer is fast: x264 `-preset slow` manages
   13 fps at 1080p on this machine (6 when it's busy).

## The optimisations

Gains are measured unless marked *estimate*. "Branch" is the
perf-experiments prototype; "WIP" the main checkout's change in progress.

### Done or in progress (WIP), confirmed here

| Optimisation | Gain | Notes |
|---|---|---|
| Noise from a 3D texture, trilinear, two samples | beam pass 3.4x (3174 → 938 ms, N = 64 1080p; 782 → 227 at 960x540) | Branch: 64^3 `r8unorm`, made on the CPU; WIP: 128^3 `r16float` made on the GPU. 9% of pixels differ by more than 4/255, it being another noise; 0.03% by more than 16 |
| Unboxed expansion (`optics/aim-fn`, primitives, one `float[]`) | CPU 3x: 116 → 39 ms (N = 64), 478 → 160 (N = 256) | Branch output equal to the float to the committed one on 4.8M steps |
| Projectors across the cores | a further 4 to 4.5x on 8 cores: 39 → 9 ms (N = 64), 160 → 34 (N = 256) | Shares nothing; the slowest projector sets the time |
| Still beams merged (same direction, same rows' window) | 2 to 5% of this rig's steps; a fan's 1974 steps become 23 (WIP's demo) | Beam-heavy shows gain most |
| Short sweeps (WIP, a dozen px of steps a sweep) | N = 64 1080p: 3330 → 292 ms; side camera 12 s → 1.27 s | With the texture and the CPU work above |

### Still to do, measured or estimated

1. **The encoder.** One option in `idn-mock.sim.video`. Measured on 90
   frames of N = 32 renders (grain on), fps of encoding alone:

   | encoder | 1920x1080 | 960x540 | MB per second of video (1080p) |
   |---|---|---|---|
   | libx264 -preset slow -crf 16 (today) | 13 | 43 | 4.5 |
   | libx264 -preset medium -crf 16 | 24 | 81 | 4.5 |
   | libx264 -preset veryfast -crf 16 | 68 | 208 | 4.6 |
   | libx264 -preset slow -tune grain | 11 | 19-36 | 7.0 |
   | h264_videotoolbox -b:v 40M | 115-125 | 163 | 5.1 |
   | hevc_videotoolbox -b:v 30M | 120 | 210 | 3.8 |

   veryfast gives the same size at the same CRF on this content (grain and
   dither dominate). Gain: 13.9 fps for N = 8 at 1080p today; *estimate*
   35 to 40 with veryfast (the render's rate, less what x264 takes of the
   cores the scanners use). Cost: an option and a default. Risk:
   none to the render; videotoolbox is macOS only and takes a bitrate, not
   a CRF.
2. **A moving segment as one sheet** (branch: `idn-mock.sim.sheets`,
   `experiments/sheets.wgsl`). Each lit segment from sample to sample whose
   beam moves 2 px or more is one primitive: the CPU outlines it on the
   image (the convex hull of the quads of its two ends and its middle,
   ends behind the camera moved to the near plane, as the vertex shader
   does) and fans it into triangles; the fragment shader meets the pixel's
   ray with the sheet's plane, finds which of the swept beams passes there,
   and integrates the Gaussian across the sweep in closed form, E x
   along(P) x (Phi((1 - u) V / sigma) - Phi(-u V / sigma)) / V, V being how
   fast the beams pass the pixel. It's the WIP's sweep without the dozen-
   pixel limit and without expanding the steps first: primitives are
   samples, not steps.
   - Measured, with the noise texture and the parallel CPU, beam pass
     (whole frame) ms:

     | N | 1920x1080 | 960x540 | sheets + steps left, 1080p | the same, 960x540 |
     |---|---|---|---|---|
     | 8 | 16 (40) | 6.5 (22) | 2.7k + 1.3k | 2.0k + 3.3k |
     | 32 | 65 (78) | 37 (49) | 10k + 6k | 8k + 12k |
     | 64 | 134 (152) | 67 (84) | 21k + 12k | 16k + 25k |
     | 128 | 273 (289) | 127 (137) | 42k + 24k | 31k + 51k |
     | 256 | 549 (579) | 254 (272) | 84k + 48k | 62k + 102k |
     | 64, side camera | 143 (159) | 58 (64) | 20k + 13k | 18k + 17k |

     At 960x540 fewer segments move 2 px, so more stay steps.

     Against the WIP: 1.9x at N = 64 and 1080p (292 → 152 ms), 8x from the
     side (1273 → 159), but slower at 960x540 and small N (N = 8: 22 ms
     against 9), where the branch's two submits and its slow outline code
     dominate; the WIP's single submit and the pipelining below would take
     that away.
   - Light: a single projector's total light in the float image, the
     sheets' against the steps', agrees within 4% (most within 2%, the
     sheets a little darker) for 10 of the 11 projectors tried that had
     sheets; P22, a line swept at about the camera's height and seen edge
     on, gets 18% more, where the steps under-sample (item 6 below).
   - Costs: an outline on the CPU (33 ms at N = 64, 178 ms at N = 256 in
     the prototype's Clojure, sorting a vector a segment; primitive, an
     *estimate* of 5x less, or on the GPU later), a second pipeline, a
     third binding layout. Risks: edge-on sheets, the plane being the chord
     of the galvos' slightly bowed path (under a pixel), the hard cut at
     the haze box's ends (the steps fade over the Gaussian), the rolling
     shutter (a sheet spans a time; rows would clip it), a zone's clip or
     mask edge inside a segment (those stay steps).
3. **Read-back a frame behind** (branch: `render/frame-pipelined!`): two
   frame textures and read-back buffers; frame k's map is started, and
   frame k-1's finished and copied out, so the GPU draws k while k-1 maps.
   Video path, sheets: N = 8 27 → 36 fps at 1080p, 61 → 81 at 960x540
   (+32%); N = 32 +10 to 17%, N = 64 +5 to 12%. Cost: small. Risk: the
   preview shows a frame later (16 ms); the last frame needs a flush. The
   WIP's one submit takes part of the same gain.
4. **Sheets in strips** (*estimate*): consecutive sheets of one sweep
   share edges, so each draws the Gaussian's margin over its neighbour.
   Without margins the sheets' fragments at N = 64 are 92M instead of 205M
   at 1080p and 23M instead of 74M at 960x540. Drawing a run of sheets as
   one strip, margins only at its ends, *estimate* 1.5x on the sheet pass.
   Risk: a run's energy varies along it (per sheet, read from an array).
5. **Tighter quads**: 2.5 sigmas and half a pixel each side instead of 3
   and a pixel. 12% off the beam pass at 1080p, 9% at 960x540 (committed
   shader); 1.2% of a beam's light lost in the tails; mean difference
   1.35/255. Applies to the steps and the sweeps that remain. Cost: two
   constants.
6. **The step estimate near the camera**: `screen-move` looks at a
   quarter, a half, three quarters and all of a beam; a beam passing close
   to the camera between those moves more, and its steps show as separate
   rays (visible on P22, a line swept at about the camera's height). Sheets
   make it moot; else sample at the beam's closest approach to the camera
   as well. A correctness fix, about free.
7. **`step-px` for the preview**: 1.5 px halves the steps and takes 36%
   off the beam pass (committed shader, N = 64 1080p), 3 px 67%; mean
   difference 0.73/255 and 1.3/255, the rays of item 6 more visible. With
   sweeps or sheets the gain is smaller (*estimate*: a third of that).
8. **The rest of the fixed cost**: writing the mapped buffer straight to
   ffmpeg's pipe instead of unpadding into a `byte[]` (rows at 1920 and
   960 wide need no padding): 1 ms at 1080p. Skipping bloom when it's 0
   (WIP). A real `wgpuDevicePoll` instead of parking 20 µs between
   `processEvents` (02-gpu-spike.md): *estimate* a millisecond of the map's
   latency.
9. **The read-back deadline**: 10 s is too short for an offline frame of
   a big rig at 1080p (13 s at N = 256 as committed). Scale it with the
   steps, or make it a minute for `sim render`.
10. **The outline or the expansion on the GPU** (a compute shader): with
    sheets, the CPU left is per sample (the outline, 33 to 178 ms
    parallel in the prototype); a compute pass from the samples would
    take it off the CPU. Only worth it once the GPU is under the CPU,
    which isn't so in any row above.

### Tried, and not worth it

| Idea | Result |
|---|---|
| `rgba16float` accumulation | 38% slower at 1080p (4394 against 3174 ms), 24% at 960x540, and 30% of pixels differ by more than 4/255 (light lost where beams stack, as the spike found). Stay on `rgba32float` |
| Discard beyond 3 sigmas before the haze (early out) | no change (3201 against 3174 ms; with the texture 956 against 938) |
| Capping a quad at 8 px half width (LOD for beams passing the lens) | no change: few quads are that wide in this rig |
| One octave of hashed noise instead of three | 2.1x, but the texture is 3.4x and keeps the octaves |
| Cheaper maths in the fragment shader (`x * sqrt(x)` for `pow(x, 1.5)`, one `exp`) | within noise (965 against 945 ms) |
| Directions between a segment's ends interpolated (no trigonometry a step) | no CPU gain (39 against 39 ms); the time is elsewhere |
| Noise amount 0 | no change as committed: the shader evaluates the noise anyway. With the texture there's little left to skip |
| Clipping beams to the frustum | nothing to gain in fragments: the counted fragments match the on-screen estimate within 5%, the rasteriser already clips |
| BGRA instead of RGBA | the same (the preview path at the same settings matches the video path) |

## Done since (`b3d243a` and after)

- The WIP landed as `b3d243a`.
- The encoder: `--encoder x264|videotoolbox|hevc-videotoolbox`, x264's
  `--preset` veryfast by default, `--bitrate` for the hardware ones; the
  read-back deadline is the renderer's `:timeout-ms`, a minute for `sim
  render` (items 1, 9).
- Tighter quads, 2.5 sigmas and half a pixel (item 5), and the step
  estimate (item 6): it looks where the beam passes closest to the camera
  too, down to 0.5 m from it, and spaces steps by the beam's own sigma on
  the image where that's wider than `step-px` (capped at 12 px, the
  shader's 32 px quad). The second is what pays: beams near the camera are
  wide, and needed far fewer steps than they had.

Audience camera, `--parallel`, best of 6 after 3, fps (before: `b3d243a`):

| N | 1080p video | 1080p preview | 540p video | 540p preview |
|---|---|---|---|---|
| 8 | 57 (44) | 66 (43) | 108 (137) | 124 (110) |
| 32 | 15 (6.9) | 15 (6.4) | 35 (30) | 31 (25) |
| 64 | 8.3 (3.9) | 8.0 (3.8) | 18.5 (17) | 17 (13.7) |
| 128 | 4.2 (1.9) | 4.0 (1.9) | 9.8 (8.1) | 8.7 (6.4) |
| 256 | 2.0 (0.92) | 1.9 (0.92) | 4.6 (4.0) | 4.2 (3.5) |

Through ffmpeg (x264 veryfast) at 1080p: N = 8 39 fps (13.9), N = 64
6.4 (2.7). Side camera: N = 8 16 fps at 1080p (6.5), 33 at 540p (24);
N = 64 3.0 (1.0) and 6.5 (4.2). Steps at N = 64, 1080p: 257k (405k),
fragments 1.41G (2.45G).

Then the read-back a frame behind (item 3): `render/frame-pipelined!`, used
by `sim render`. Video path, fps: N = 8 75 at 1080p (57), 141 at 540p
(108); N = 32 15.7 (15.3) and 42 (35); N = 64 8.4 (8.3) and 22.7 (18.5).
Through ffmpeg at 1080p: N = 8 55 (39), N = 64 7.4 (6.4).

![32 projectors from the audience](../../images/sim-stress-32.png)

### Where it goes now, and what's left

N = 64, audience camera, `render/frame!` in ms, 1080p / 540p:

| | 1080p | 540p |
|---|---|---|
| An empty frame (clear, tone map, read-back) | 5.5 | 3.5 |
| The beams with a fragment shader that returns at once (raster, blend, vertex) | 43 | 25 |
| The beams as they are | 125 | 52 |

So shading is about two thirds, and no one part of it: without the noise
texture's two samples 114 ms, without the phase function 114, without the
box test 115, one noise sample 115 (each about 8%). What's left to win is
fragments, not maths.

- **Sheets (item 2) are no longer the next big step from the audience.**
  The prototype's whole frame at N = 64 1080p was 152 ms against the WIP's
  292; the frame is now 118-125 ms without them, the step sizing having
  taken most of the overdraw they removed. From the side it may still pay
  (346 ms now, the prototype 159): an *estimate* of 2x there, for a second
  pipeline and the CPU outline.
- **Longer sweeps are slower.** Letting a sweep turn through 0.2 rad
  instead of 16 steps (2x fewer primitives for N = 8) made frames 2-3x
  slower: the vertex shader's box over a sweep's three lines grows much
  faster than the wedge it covers. A sweep wants a tighter outline (the
  sheets' hull) before it can be longer.
- Steps merge into about 11 a primitive at N = 64 (16 at most); what ends a
  run is the path's curve (circles, the galvos' bow) against the sweep's
  great circle, not the light.
- **A tighter outline wouldn't buy much: measured.** With counters in the
  fragment shader (an experiment, not kept): at N = 64 and 1080p the
  audience frame shades 213M fragments (103 a pixel), the side 553M (267);
  98% of them are sweeps'; and 95% of the audience's, 76-89% of the
  side's, are within about 3.7 sigmas of their beam, where its light is.
  A perfect outline would save at most 5% from the audience, a fifth from
  the side. The fragments are real overlap of real light.
- **Retraced paths: at most 1.4x.** Sweeps of one projector on the same
  great circle (to 0.6 px) cover their angles 1.42 times over from the
  audience, 1.40 from the side: passes back and forth. Merging them into
  one sweep with light varying along it would take at most that off the
  sweeps' fragments, for a strip primitive with light per piece; whole
  repeated sweeps (the same ends to 0.3 px) are only 3-4% of them.
- So this way of drawing is near its floor here: what's left is about
  1.5x, for real work. The levers past that are pixels (the preview at a
  lower `--size`) and the GPU itself (the M1's is a small one).
- **The preview's steps** are 1.5 px apart (item 7): N = 64 at 540p 16.9
  to 19.6 fps, N = 8 117 to 137; 3 px would be 23 and 150, with the steps'
  rays starting to show.


## Half-resolution sweeps

The branch `exp/halfres-sweeps`. Sweeps wider than `:lowres-sweep-px`
(a renderer option, 6 by default; nil or 0 is off) where their two end
lines are farthest apart are drawn into a second `rgba32float` target at
half the width and height; still beams, steps and narrower sweeps stay at
full size. The vertex shader sorts them: both passes draw every instance
and each drops the others', a few hundred thousand vertices. The half-size
pass has its own Frame uniform: its width, height and radians per pixel,
so the pixel rays, the 0.6 px sigma floor (in its own pixels) and the
rolling shutter's rows come out right, and its exposure halved: the light
across a beam adds up to one pixel's worth, so a half-size pixel holds
twice it and covers four. The tone map and bloom's downsample add it back,
bilinear (`textureLoad`, as the glow); `read-hdr` adds it the same way on
the CPU, so `:float?` read-backs are what the tone map sees, and
`frame-pipelined!` is unchanged. Off, the frames are byte for byte those
of `main` (the PNGs below).

Light: `render-test/wide-sweeps-at-half-size-test` renders three sweeps
in even and lumpy haze, with and without a rolling shutter, on and off:
the totals agree within 0.2% (the test allows 2%), and a still beam's
image is identical. A whole frame of the stress rig at 1080p has 0.1 to
1.7% more light on (N = 8, 32, 64, both cameras; one channel at N = 64
from the side 0.7% less). Part of it was the 32 px cap on a quad's half
width, which the half-size pass had in its own pixels (1.9% before it
was made the image's pixels in both).

The threshold hardly matters: at N = 64, 1080p, `render/frame!` takes
69, 68, 72, 75 and 77 ms at 3, 4, 6, 10 and 16 px, and the PNGs differ
from `main` by the same to a tenth of a percent at 6, 12 and 24 px. A
sweep's end lines are farther apart than that near the camera, or at the
far end, nearly always: so in this rig it amounts to "every sweep at half
size".

### Frames a second, on (6 px) and off (0)

`--frames 6 --warmup 3 --parallel`, the video with `--pipelined`, best of
two runs each (the preview at N = 8, 32 of five), load averages 2 to 3.4
with another agent's JVM and a browser running. The off numbers are under
the previous section's for small N; the machine was busier.

| N | camera | 1080p video | 1080p preview | 540p video | 540p preview |
|---|---|---|---|---|---|
| 8 | audience | 110 (80) | 51 (47) | 109 (95) | 77 (75) |
| 32 | audience | 33.6 (15.5) | 22.3 (13.6) | 68 (42) | 40 (31) |
| 64 | audience | 18.2 (8.3) | 14.4 (8.0) | 38 (23) | 23 (17) |
| 128 | audience | 9.5 (4.2) | 7.3 (3.9) | 20 (11.6) | 12.2 (8.7) |
| 8 | side | 29 (15.9) | 24.7 (15.0) | 47 (35) | 34 (28) |
| 64 | side | 5.8 (2.9) | 5.2 (2.9) | 10.0 (6.8) | 8.3 (6.1) |

`render/frame!` at N = 64 (phases): 68 ms against 123 at 1080p, 38
against 54 at 540p; from the side 189 against 334 and 112 against 154.
The video at 1080p is 2.2x for N = 32 to 128 from the audience, 2x from
the side, which meets the exit criterion of N = 64 at 10 fps. At 540p and
small N less is the beams' and the gain is smaller; at N = 8, 540p,
there's none to speak of (the fixed cost and the CPU).

### Quality

N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2 --parallel`,
against `main`'s PNGs, 8-bit:

| camera | mean abs difference /255 (R, G, B) | pixels > 4/255 | > 16/255 | max |
|---|---|---|---|---|
| audience | 0.87, 0.86, 0.95 | 7.4% | 1.45% | 215 |
| side | 0.22, 0.25, 0.19 | 1.6% | 0.43% | 203 |

(The noise texture, for scale: 9% and 0.03%.) What changes is edges: the
softer edge of a sheet where its light stops (its first or last sweep, a
turn-back, a cone's limb seen from the side, where the beam moves along
the view), and the bright point at a projector where its sweeps meet,
both now about 1.2 px of blur where they were 0.6. The seams between
adjacent sweeps that show as faint stripes in a sheet at full size blur
away, which looks better if anything. A rolling shutter rounds the rows'
windows to pairs of rows for the wide sweeps.

### Tried with it

- **Only the middles of runs at half size** (a sweep joined at both ends,
  in time and within 30 degrees of the way it turned, to the sweeps before
  and after it; the ends of a run, where its light starts or stops, at
  full size): 4 ms more at N = 64, 1080p, and 7.8% / 1.41% of pixels over
  4 and 16 instead of 8.6% / 1.65% (both before the cap above was fixed).
  Most of the difference isn't at the ends of runs.
- **Splitting each sweep by its width at each pixel** (full size where its
  end lines are within a few pixels of each other, near the projector
  and along a limb; half size past that, crossfaded from 1x to 2x the
  threshold, the quads cut to match): slower (96 to 124 ms at N = 64 against 123
  off, as nearly all fragments are where sweeps are narrow) and, as
  prototyped, losing light. Not kept.

So the default is on: twice the frames for big rigs at 1080p, the cost a
softer edge on sheets and projector points. Off is `:lowres-sweep-px 0`
(stress: `--lowres-sweep-px 0`).

## Haze shading per vertex

On the branch `exp/vertex-shading`, off by default: `render/renderer`'s
`:along-pieces K` (and `stress --along-pieces K`). What changes along a
beam (the noise's density, the phase function, transmittance, the box's
falloff, sigma) is worked out at the ends of K pieces each instance's
outline is cut into along its length, in the vertex shader, and
interpolated; the fragment shader keeps what changes across the beam: its
ray, the signed distance to the beam's plane (a dot with a normal the
vertex shader made), the sweep's CDF difference, the rolling shutter, and
1 / (s sin alpha), which is the camera's distance from the beam's line, the
same all along it (a sweep's ends' two, mixed by where in the sweep the
pixel is). `beams.wgsl`, `vs_pieces` and `fs_pieces`.

- **The knots.** Only over what's on the image (+64 px) of the outline's
  three lines: a beam passing the lens reaches many images past the edge.
  Between, along the middle line, even in the sum of three shares: of the
  stretch's length on the image (for the angles: near the camera the angle
  to the beam turns fast), of its length in metres (for the noise, whose
  far end is squeezed into a few pixels), and of the change in the phase
  function's forward lobe when that's more than 4x (a beam coming at the
  camera is bright in the few pixels where it's seen end on). Bisection, 16
  steps. Extra knots: at the beam's start on the image (the piece over the
  outline's margin before it ramps up from nothing, as much light as
  `fs_main`'s Gaussian cap), and at the falloff's inner edge where it starts
  or ends at a face of the box, so the fade there is as short as
  `fs_main`'s. A sweep's ends' lines are evaluated at the same
  along-coordinate as the knot, and mixed per pixel.
- **Sweeps that fan out** (the planes through the camera and the sweep's
  ends more than 5° apart: it sweeps across the lens, its lines going off
  every which way from its start) are left to `fs_main`, in a second draw
  (`vs_fans`): evaluating them at one along-coordinate put a fifth to a half
  of the light of P22's in the wrong sweep. 1.2% of instances from the audience (271 of 23k at N = 64),
  0.02% from the side. 10° was no faster, 2.5° 6% slower.
- **Indexed**: a 16-bit index buffer makes each piece two triangles of its
  knots' corners, so the vertex shader runs 2 (K + 1) times an instance,
  not 6 K. Vertices are cheap: in the first version 1 to 16 pieces cost 4
  ms at N = 64 1080p, and the lobe's bisection costs 2.5 ms at 16.
- **What costs on the M1 is varyings.** The first version kept the
  fragment's geometry (closest points, the box's slab test, sigma) and only
  moved the haze: 125 to 110 ms, 12%. Two more flat vec3s (the plane
  normals) made it 20 ms slower; a flat vec4 for the box's faces (two
  divisions instead of the slab test) was slower than the slab test (99
  against 92 ms); packing into fewer vec4s changed nothing; reading the step
  and projector from storage in the fragment instead of 16 flat floats was
  slower (96 against 92). The lean fragment has 17 components to
  `fs_main`'s 16, and none of its closest points, slab test, noise or
  phase function.
- **Noise detail** finer than a piece is lost: the default noise has 2 m
  cells and a second layer of 0.74 m (their octaves smaller still), and 16
  pieces over a 30 m beam are 2 m or less. With 1 m noise
  (`drifting-haze-test`) the brightest column over the dimmest goes from
  1.77 to about 1.5. The per-pixel shader aliases the far end's noise
  anyway, a pixel there covering metres of beam.
- **`fs_main` sees behind the lens**: a ray close to parallel with a beam
  passing the camera can be nearest it behind the camera, where `s` is
  clamped to 0.01 m; a backward phase there hides it. Found here, left as
  it is (off is today's shader, bit for bit; nearly: see "Both
  approximations").

N = 64, 1080p, `render/frame!` ms, best of 4 to 12 on the same jobs, the
other agent's work going on (`frame!` includes the CPU's packing and
upload):

| | audience | side |
|---|---|---|
| per pixel (off) | 112-115 | 310 |
| 8 pieces | 77 | 195 |
| 16 pieces | 81 | 207 |
| 16, without the lobe's knots | 79 | - |

fps, `--parallel`, best of two runs, load average 2 to 4 (another agent's
JVM at 460% CPU throughout: the preview's N = 8 is CPU-bound and lower than
the table above):

| N | size | video off | video 16 | video 8 | preview off | preview 16 |
|---|---|---|---|---|---|---|
| 8 | 1920x1080 | 78 | 92 | 99 | 46 | 48 |
| 8 | 960x540 | 110 | 103 | 108 | 72 | 74 |
| 32 | 1920x1080 | 15.5 | 23.3 | 23.9 | 13.5 | 17.1 |
| 32 | 960x540 | 42 | 52 | 58 | 30.6 | 34.8 |
| 64 | 1920x1080 | 8.3 | 12.4 | 13.2 | 8.0 | 10.9 |
| 64 | 960x540 | 22.8 | 27.8 | 31.7 | 17.1 | 19.3 |
| 128 | 1920x1080 | 4.2 | 6.3 | 6.7 | 3.9 | 5.4 |
| 128 | 960x540 | 11.4 | 14.4 | 16.1 | 8.7 | 10.0 |
| 8, side | 1920x1080 | 16.1 | 24.3 | | 15.3 | 20.9 |
| 8, side | 960x540 | 35 | 46 | | 27.9 | 32.6 |
| 64, side | 1920x1080 | 2.86 | 4.52 | | 2.88 | 4.26 |
| 64, side | 960x540 | 6.7 | 8.8 | | 6.0 | 7.5 |

(video: `--pipelined`; preview without.) 1.4 to 1.6x where the GPU is the
limit, nothing where the CPU is (N = 8 at 960x540).

Quality: N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2`, against
`main`'s PNGs; mean absolute difference per channel (R G B, /255), pixels
differing by more than 4/255 and 16/255 in any channel:

| | audience | side |
|---|---|---|
| off | 0 (identical) | 0 (identical) |
| 8 pieces | 0.55 0.55 0.73; 4.4%; 0.064% | 0.13 0.10 0.13; 0.49%; 0.005% |
| 16 pieces | 0.24 0.26 0.31; 0.93%; 0.010% | 0.07 0.05 0.07; 0.15%; 0.003% |
| 32 pieces (without the lobe knots) | 0.12 0.13 0.15; 0.11%; 0.007% | 0.03 0.03 0.04; 0.02%; 0.003% |

At 16 the frames can't be told apart by eye; the worst 128 px square
(audience) is faint rings in the noise around a cone seen end on. Each
of the 32 projectors alone: total light within 1.8% (28 within 1%), the
summed absolute difference of the float images 0.7 to 6.5% of it. `render-test`'s
`the-haze-in-pieces-is-the-haze-per-pixel-test`: 16 pieces against per
pixel, total within 5% (worst 3.3%, a beam coming at the camera past it at
0.6 m), light along the beam in 8-column bins within 10% summed and 3% in
any bin; and the physics tests hold with 16 pieces (but the 1 m noise's
contrast, above).

Risks: a sweep that crosses a corner of the box from the line between its
ends' exits to its middle's gets that piece's fade from the knots, not the
falloff; a beam seen end on (under a pixel long on the image) gets one
value; K under 4 leaves the start and falloff knots no room. 16 is the
setting to use; 8 for a preview that wants the last 5%.

## Both approximations

The branch `exp/combined`: `exp/halfres-sweeps` and `exp/vertex-shading`
merged, each switched on its own (`:lowres-sweep-px`, `:along-pieces`;
stress `--lowres-sweep-px P --along-pieces K`; and now `sim render` and
`sim preview` take both too).

How they fit:

- **Each pass draws as the pieces would.** With pieces on, the full-size
  pass and the half-size one each draw their instances in pieces
  (`vs_pieces`) and then the fanning sweeps per pixel (`vs_fans`), with the
  pass's own Frame and bind group (the same steps and projectors). One bind
  group layout and the same three pipelines serve both, the targets being
  the same format. Every vertex shader sorts by width (`in_pass`; `vs_main`
  keeps its own copy, below), so each instance is drawn in one pass.
- **Fanning sweeps stay at full size** with both on. They pass the lens,
  where `fs_main`'s light depends on how big a pixel is (the clamps of s
  and sin alpha): a sweep across the lens at 0.3 m came out 76 times as
  bright at half size as at full, the same as drawing it at 160x90 (so not
  the half size's bookkeeping). They're about 1% of instances; the half
  size's `vs_fans` draws none. Half size
  alone keeps sorting them by width, as on its branch.
- **The Frame**: the half size had taken `forward.w` (image pixels per pass
  pixel) and `shutter.z`/`w` (the width past which a sweep is wide, in the
  pass's pixels, and which pass this is); the pieces had `shutter.z` too.
  The pieces moved to `camera.w`.
- **Pixels in the pieces' maths.** The pass's pixels where they're the
  raster's: sigma's 0.6 px floor, the planes' pixels across, the rolling
  shutter's rows, the clip, and the "under a pixel long" tests. The image's
  where they're about the beam: the 32 px cap on half a quad (already the
  half size's), and the 64 px margin of `on_image` (`MARGIN /
  forward.w`), so both passes cut a beam at the same knots. The near-lens
  clamps (0.01 s, clip w 0.0501) aren't in pixels.
- **`vs_main` as it was.** The vertex branch built `vs_main` on
  `outline_of`; the same maths compiles to corners an ulp apart, and its
  frames weren't `main`'s byte for byte, though its section above says so: at
  N = 32, 1080p, from the audience 15 pixels differ by more than 4/255 (5
  by more than 16, the most 54); from the side some by 1. `vs_main` is
  back to the half-size branch's, so off is `main`'s frame byte for byte,
  and half size alone is `exp/halfres-sweeps`'s. Pieces alone is
  `exp/vertex-shading`'s (from the audience some pixels by 1/255, from the
  side byte for byte).

Light: `render-test/the-haze-in-pieces-is-the-haze-per-pixel-test` now
compares 16 pieces, at full size and with the half size, with the
per-pixel shader at full size, in twelve cases (the vertex branch's ten, a
sweep in even haze, a sweep with a rolling shutter). Total light, the light
along the beam in 8-column bins summed and in the worst bin, as percent of
the per-pixel total:

| | half size, per pixel | 16 pieces | both |
|---|---|---|---|
| a still beam, even haze | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 |
| lumpy haze | 0, 0, 0 | -0.2, 5.3, 0.5 | -0.2, 5.3, 0.5 |
| forward scattering | 0, 0, 0 | 1.0, 4.2, 0.5 | 1.0, 4.2, 0.5 |
| a sweep, even haze | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 |
| a sweep, lumpy haze | 0, 0.1, 0 | 0.6, 3.6, 0.3 | 0.6, 3.6, 0.3 |
| a sweep of steps, forward scattering | 0, 0.2, 0 | -0.1, 2.2, 0.3 | -0.3, 2.2, 0.3 |
| the same, a rolling shutter | -0.1, 0.2, 0 | -0.7, 2.6, 0.3 | -0.8, 2.6, 0.3 |
| past the lens (0.6 m) | 0, 0, 0 | -3.3, 6.0, 2.4 | -3.3, 6.0, 2.4 |
| sweeping past the lens | **24, 24, 15** | -1.2, 3.6, 1.3 | -1.0, 3.7, 1.3 |
| before the lens | 0, 0, 0 | 0.4, 0.4, 0 | 0.4, 0.4, 0 |
| from behind the camera | 0, 0, 0 | -0.2, 0.8, 0.3 | -0.2, 0.8, 0.3 |
| sweeping across the lens | **76 times the light** | 0, 0, 0 (per pixel) | 0, 0, 0 (per pixel, full size) |

(Still beams are never at half size: that column's zeros.) The test allows 5%, 10% and 3%. The two near the lens are why the pieces
test has to be against the full size: a sweep passing the lens is the half
size's worst case per pixel, and in pieces it isn't, its along being
worked out on the beam's line, not at a pixel's ray. `the-physics-holds-in-pieces-test`
reruns the physics tests with 16 pieces and the half size on (the
fixture's renderer).

### Frames a second

`--frames 6 --warmup 3 --parallel`, video `--pipelined`, preview without;
best of two to four runs, load averages 1.6 to 3 (another agent's work,
lighter than for the sections above). Off / half size / 16 pieces / both:

| N | camera | size | video | preview |
|---|---|---|---|---|
| 8 | audience | 1080p | 81 / 109 / 95 / 107 | 46.5 / 52.3 / 50.1 / 51.4 |
| 8 | audience | 540p | 109 / 103 / 108 / 101 | 72.5 / 77.2 / 75.1 / 70.1 |
| 32 | audience | 1080p | 15.5 / 33.6 / 22.5 / 31.3 | 13.5 / 21.9 / 17.2 / 20.5 |
| 32 | audience | 540p | 41 / 71 / 50 / 55 | 30.7 / 40.1 / 34.2 / 35.7 |
| 64 | audience | 1080p | 8.3 / 18.1 / 12.3 / 17.6 | 8.0 / 14.1 / 10.8 / 13.9 |
| 64 | audience | 540p | 22.5 / 38.2 / 27.0 / 30.2 | 16.8 / 23.0 / 19.2 / 19.9 |
| 128 | audience | 1080p | 4.2 / 9.4 / 6.3 / 9.2 | 4.0 / 7.3 / 5.4 / 7.1 |
| 128 | audience | 540p | 11.6 / 20.2 / 14.0 / 15.8 | 8.8 / 12.2 / 9.9 / 10.6 |
| 8 | side | 1080p | 15.9 / 30.8 / 24.1 / 33.3 | 15.1 / 24.7 / 21.2 / 26.2 |
| 8 | side | 540p | 35 / 47 / 44 / 41 | 28.7 / 32.3 / 32.2 / 31.4 |
| 64 | side | 1080p | 2.9 / 5.9 / 4.5 / 6.4 | 2.9 / 5.2 / 4.3 / 5.7 |
| 64 | side | 540p | 6.9 / 9.8 / 8.6 / 8.9 | 6.0 / 8.3 / 7.3 / 7.5 |

(Side runs done straight after the audience ones came out up to a quarter
lower for every configuration; the side rows are from runs on their own.)

Both against the half size alone: 0.93 to 1.0 at 1080p from the audience,
1.08 to 1.10 from the side, 0.78 to 0.9 at 540p. The pieces don't add up
with the half size: what they save is fragments' shading, and at half
size a quarter of the fragments are left, while what they cost is per
vertex, the same at any size. `render/frame!`, N = 64, ms (`--modes
phases`, best of two in one batch; batches minutes apart differ by 2 or 3
ms):

| | 960x540 | 1920x1080 |
|---|---|---|
| off | 56 | 122 |
| half size | 39.6 | 68.3 |
| 16 pieces | 47 | 88.6 |
| both, 16 pieces | 45.5 | 68.5 |
| both, 8 | 38.5 | 60.7 |
| both, 4 | 36.7 | 59.7 |
| both, 1 | 31.6 | 51.9 |

From 1 to 16 pieces costs 14 to 17 ms at either size, and it isn't the
vertex shader's maths: the knots' bisection at 6 steps instead of 16, or
the haze along left out (constants), change nothing (44.5 and 44.1 ms at
540p). It's the vertices themselves, 2 (K + 1) an instance in each pass,
the pass's own and the other's (which `vs_pieces` drops only after
working out the outline): 16 pieces in the full size and 8 in the half is
41.2 / 62.1 ms, 8 in both 38.5 / 60.7. Tried, and not kept: the full size
per pixel (`vs_main` for its steps, narrow and fanning sweeps) and pieces
only at half size: 43.2 / 68.1 ms at 16, 38.9 / 63.2 at 8, 34 / 57 at 1:
no better at 16, worse below, as the full size's steps lose the lean
fragment. What would help is not running the other pass's instances at
all (a compute pass sorting them into two lists for indirect draws, in
the order they came so the sums don't change): done since, Pass lists
below.

### Quality

N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2 --parallel`,
against `main`'s PNGs: mean absolute difference per channel (R G B, /255),
pixels differing by more than 4/255 and 16/255 in any channel, the most:

| | audience | side |
|---|---|---|
| off | identical | identical |
| half size | 0.87 0.86 0.95; 7.40%; 1.45%; 215 | 0.22 0.25 0.19; 1.58%; 0.43%; 203 |
| 16 pieces | 0.24 0.26 0.31; 0.93%; 0.010%; 105 | 0.07 0.05 0.07; 0.15%; 0.003%; 74 |
| both, 16 | 0.79 0.84 0.89; 6.36%; 1.00%; 215 | 0.26 0.27 0.23; 1.69%; 0.44%; 201 |
| both, 8 | 1.07 1.10 1.29; 10.4%; 1.10%; 215 | 0.31 0.30 0.28; 2.02%; 0.43%; 201 |
| both, 4 | 2.63 2.73 3.58; 33.7%; 4.99%; 215 | 0.63 0.47 0.51; 4.86%; 0.77%; 201 |

Both at 16 is the half size's softer sheet edges and projector points
(the worst 128 px square is the same one, two projectors' points, with the
same differences), with the pieces' 1% on top, and a third fewer pixels
off by more than 16/255 from the audience: the fanning sweeps near the
camera, sharp again at full size, and the sweeps passing it. From the
side, where no sweep passes the lens, it's the two errors added. At 8
pieces the noise along the sheets shows (10% of pixels over 4/255); at 4
it's rings.

So the defaults: the renderer's are the branches' (half size on at 6 px,
pieces off); `sim render` adds 16 pieces (`--along-pieces 16`): at 1080p
0.93 to 1.1 times the half size alone's frames a second, and closer to
the per-pixel frame near the lens. `sim preview` (half the camera's size,
960x540 for the example scene) leaves the pieces off: at 540p they cost
3 to 14% of its frames a second.
Both take `--lowres-sweep-px P` and `--along-pieces K`; 0 turns either
off.

## On Linux: a laptop's GTX 1060 and HD 630

Pop!_OS 24.04, an i7-7700HQ (4 cores, 8 threads), Vulkan through
wgpu-native: the NVIDIA GeForce GTX 1060 Mobile (driver 580) and the Intel HD
Graphics 630 (Mesa 26.1), picked with `-J-Didn-mock.gpu.power=low`. Both
have `float32-blendable`; `gpu-check` passes 11/11 on both, and `test`
(107) and `gpu-test` (31) pass on the NVIDIA. At `e7babcf`, best of two
rounds, load 2-5; fps, off / half size / both (16 pieces):

| GPU | N | camera | 1080p video | 540p video | 1080p preview | 540p preview |
|---|---|---|---|---|---|---|
| GTX 1060 | 8 | audience | 52 / 50 / 40 | 86 / 78 / 68 | 31 / 27 / 29 | 60 / 55 / 64 |
| GTX 1060 | 32 | audience | 24.5 / 26.6 / 29.3 | 35 / 36 / 37 | 12.0 / 15.1 / 15.3 | 25 / 30 / 30 |
| GTX 1060 | 64 | audience | 14.2 / 20.8 / 20.6 | 26 / 23 / 25 | 8.0 / 12.1 / 12.0 | 13.5 / 12.9 / 16.9 |
| GTX 1060 | 128 | audience | 7.0 / 10.2 / 11.3 | 12.6 / 13.0 / 13.5 | 3.9 / 5.9 / 5.8 | 7.1 / 8.6 / 8.9 |
| GTX 1060 | 8 | side | 26 / 37 / 37 | 58 / 48 / 61 | | |
| GTX 1060 | 64 | side | 5.0 / 8.9 / 10.1 | 11.9 / 14.3 / 14.7 | | |
| HD 630 | 8 | audience | 17.6 / 29.9 / 38.0 | 50 / 72 / 67 | 13.1 / 18.7 / 22.0 | 31 / 42 / 42 |
| HD 630 | 32 | audience | 3.2 / 7.0 / 9.8 | 9.1 / 17.6 / 22.2 | 3.1 / 5.7 / 7.0 | 7.7 / 12.1 / 14.2 |
| HD 630 | 64 | audience | 1.7 / 3.9 / 5.6 | 4.9 / 9.6 / 13.2 | 1.7 / 3.5 / 4.5 | 4.1 / 6.3 / 8.1 |
| HD 630 | 8 | side | 3.4 / 6.8 / 13.2 | 8.2 / 13.8 / 24.8 | | |
| HD 630 | 64 | side | 0.6 / 1.2 / 2.5 | 1.5 / 2.5 / 4.7 | | |

Through ffmpeg (x264 veryfast, both on) on the GTX 1060 at 1080p: N = 8
25 fps, N = 64 14: the laptop's four cores encode and run the scanners.

- **The GTX 1060 is quicker than the M1 with nothing on** (N = 64 at 1080p:
  14.2 fps against 8.3), and gains less: 1.4-1.6x at 1080p for big rigs,
  little at 540p, and at N = 8 it loses (52 to 40), because there the
  frame is the laptop's CPU (scanners, steps, the extra passes' setup),
  not its GPU.
- **The HD 630 is where the approximations matter**: 2-4x everywhere, and
  unlike on the M1 the pieces add a lot on top of half size (N = 64 at
  540p: 9.6 to 13.2; from the side 2.5 to 4.7). It's shading-bound even at
  half size, so cheaper fragments pay. Off, its N = 64 side frame at 1080p
  is 1.6 s.
- So "both" is the right default for `sim render` here too; for the
  preview, the GTX 1060 would rather have half size alone at N = 8, the HD
  630 both.

## Pass lists, and the runs across the cores

The branch `exp/pass-lists`. Two things on the CPU's side of a frame and
the instances' lists, both at N = 200 (805k steps, 87k instances from the
audience, 218k from the side) where they showed.

- **The runs across the cores.** `render/steps-data` merged each
  projector's steps into runs (still beams, sweeps) on the renderer's
  thread, before the submit: 41-43 ms on the M1, 89-94 on the Linux
  laptop from the audience, 75-84 and 153-167 from the side. The merge is
  now `idn-mock.sim.runs`, per projector, sharing nothing: which steps join
  a run doesn't depend on the light the run has gathered, so the runs are
  found first and then written, the light still adding up in doubles step
  by step, and the buffer is `main`'s byte for byte (checked on every frame
  of the rig, N = 32 to 200, both cameras, with a rolling shutter and with
  `:merge? false`). `render!` makes them across the common pool and copies
  them into one direct buffer it keeps, writing each one's projector
  number: 9.5-12 ms on the M1 and 22-23 on Linux from the audience, 15-20
  and 38 from the side, 4x. `film/frame-at` can make them instead in the
  task that made each projector's steps (the film's `:runs?`; stress
  `--runs-in-frame`), leaving the renderer 1-3 ms of copying, but that's
  the producer's time: on Linux its `frame-at` went from 65 to 90 ms, past
  the GPU's frame, and the video fell to 6.2-7.1 fps at 1080p against
  6.9-8.3 with the runs in the renderer (540p: 8.7-9.8 against 11.2-11.3),
  where a pipelined stream does them while the GPU draws the frame before.
  On the M1 it's the same either way. So the renderer makes them.
- **Pass lists** (`render/renderer`'s `:pass-lists?`, on by default; stress
  `--pass-lists on|off`, `sim render` and `sim preview` too). With pieces on,
  each of the beams' draws (in the full size `vs_pieces` and `vs_fans`, in
  the half size `vs_pieces`) ran every instance and dropped the others'
  after working out its outline, 2 (K + 1) vertices an instance each. A
  compute pass first (`cs_classify`, `cs_scan`, `cs_scatter` in
  `beams.wgsl`, 0.2 ms from the audience, 0.4 from the side) sorts the
  instances into three lists with `in_pass`'s and `fans`' tests at full
  size: full size, fanning sweeps (kept at full size), half size. A prefix
  sum (a workgroup's counts packed 10 bits a list, then one workgroup over
  the workgroups'), not atomics, so each list keeps the instances' order,
  and with it the blending's sums; the counts go straight into the
  indirect draws' arguments. The listed vertex shaders read
  `steps[list[instance]]` and don't sort. Sorting on the CPU would need the
  shader's float maths to the bit.
- **Only with pieces.** Per pixel the lists save nothing (side, N = 200:
  GPU 426 and 422 ms off, 424 and 429 on), and `vs_main_listed`, compiled
  apart from `vs_main`, puts a sweep within a thousandth of a pixel of
  `:lowres-sweep-px` in the other pass now and then (that close: 1 of 74k
  sweeps from the audience, 7 of 202k from the side; N = 32 from the side
  came out off `main` by 1/255 at most). In pieces the compute pass agrees with
  `vs_pieces` to the bit: frames with the lists on are `main`'s byte for
  byte (N = 32 and 200, both cameras, 8 and 16 pieces), and so are they
  with them off.
- **Per pass piece counts** (`:along-pieces-half K`, with the lists; stress
  and `sim` `--along-pieces-half K`): the full size's count is
  `:along-pieces`, 0 draws it per pixel.

N = 200, 1920x1080, `render/frame!` and the GPU (timestamps, first pass's
start to last's end) in ms, best of two in one batch, interleaved with
`main` (`prof200.clj`, adapted: it times the compute pass too):

| machine | camera | | `main` frame! / GPU | branch frame! / GPU |
|---|---|---|---|---|
| M1 | audience | half size | 236 / 186 | 194 / 180 |
| M1 | audience | 16 pieces, lists off | 217 / 169 | 186 / 170 |
| M1 | audience | 16 pieces | 217 / 169 | 167 / 148 |
| M1 | audience | 16, 8 at half size | | 153 / 134 |
| M1 | audience | 8 pieces | | 149 / 131 |
| M1 | audience | per pixel, 16 at half size | | 158 / 150 (earlier batch, 16 pieces 145 / 138 there) |
| M1 | side | half size | 679 / 599 | 590 / 569 |
| M1 | side | 16 pieces, lists off | 545 / 467 | 485 / 463 |
| M1 | side | 16 pieces | 545 / 467 | 440 / 417 |
| M1 | side | 16, 8 at half size | | 391 / 369 |
| M1 | side | per pixel, 16 at half size | | 373 / 352 (earlier batch, 16 pieces 327 / 319 there) |
| GTX 1060 | audience | half size | 192 / 86 | 122 / 87 |
| GTX 1060 | audience | 16 pieces | 193 / 87 | 124 / 87 |
| GTX 1060 | side | half size | 404 / 231 | 288 / 233 |
| GTX 1060 | side | 16 pieces | 369 / 202 | 255 / 201 |
| HD 630 | audience | half size | 844 | 774 |
| HD 630 | audience | 16 pieces | 576 | 497 |

(The M1's GPU times moved by 10-15% between batches, a busy machine; within
a batch they repeat to 3%. Mesa's timestamps on the HD 630 are wrong, so no
GPU column there.)

- **The lists pay on the M1 only**: 20 ms of 169 from the audience, 47 of
  467 from the side, all of it the full size's pass (82 → 61 ms from the
  audience; the half size's had little to drop, nearly every instance
  being its own). The GTX 1060 runs the dropped vertices for free, and on
  the HD 630 they're a few ms of its half second.
- **The half size's count sets the time**: with the lists the full size's
  pass is small (5k of the 87k instances, and the fanning sweeps, about 15
  ms of it per pixel), so 16 and 8 pieces there cost the same, and 16 / 8
  is 8 / 8's time (134 against 131 ms). It is nearly 8 / 8's quality too
  (below): what the half size draws is most of the light.
- **The full size per pixel, pieces at half size only** is still slower
  (150 against 138 ms from the audience, 352 against 319 from the side),
  as the doc found before the lists: the full size's own instances lose
  the lean fragment, and the fanning sweeps stay per pixel either way.

### Frames a second

`--frames 6 --warmup 3 --parallel`, video `--pipelined`, preview without,
best of two runs, `main` / branch, the half size alone (the renderer's
and the preview's default) and with 16 pieces (`sim render`'s); load
averages 2-7 on the M1, 3-6 on Linux. `frame!` in ms
from `--modes phases`:

| machine | N | camera | size | frame! half | frame! 16 | video half | video 16 | preview half | preview 16 |
|---|---|---|---|---|---|---|---|---|---|
| M1 | 8 | audience | 1080p | 15.0 / 13.7 | 14.0 / 15.3 | 124 / 124 | 120 / 137 | 70 / 70 | 70 / 68 |
| M1 | 8 | audience | 540p | 7.3 / 7.3 | 9.4 / 7.6 | 199 / 220 | 188 / 210 | 104 / 108 | 95 / 99 |
| M1 | 64 | audience | 1080p | 70 / 62 | 69 / 55 | 16.8 / 16.7 | 16.4 / 18.9 | 13.3 / 15.6 | 13.6 / 16.8 |
| M1 | 64 | audience | 540p | 38.5 / 28.8 | 43.0 / 29.4 | 37.0 / 35.4 | 29.0 / 36.2 | 22.0 / 27.5 | 19.5 / 27.3 |
| M1 | 200 | audience | 1080p | 225 / 197 | 218 / 161 | 5.0 / 5.0 | 5.3 / 6.1 | 4.2 / 4.8 | 4.3 / 5.6 |
| M1 | 200 | audience | 540p | 122 / 91 | 142 / 90 | 11.2 / 11.9 | 8.8 / 11.0 | 7.0 / 9.0 | 6.2 / 9.3 |
| M1 | 64 | side | 1080p | 239 / 218 | 197 / 160 | 4.2 / 4.3 | 5.2 / 6.0 | 4.2 / 4.5 | 4.9 / 6.0 |
| M1 | 64 | side | 540p | 127 / 117 | 128 / 93 | 8.1 / 7.8 | 8.5 / 10.1 | 6.9 / 7.8 | 7.2 / 9.3 |
| M1 | 200 | side | 1080p | 694 / 590 | 536 / 428 | 1.6 / 1.5 | 1.9 / 2.2 | 1.5 / 1.6 | 1.8 / 2.2 |
| M1 | 200 | side | 540p | 454 / 383 | 362 / 266 | 2.6 / 2.6 | 2.9 / 3.7 | 2.4 / 2.5 | 2.5 / 3.5 |
| GTX 1060 | 8 | audience | 1080p | 24.1 / 22.3 | 23.1 / 22.4 | 78 / 77 | 68 / 78 | 48 / 53 | 48 / 49 |
| GTX 1060 | 8 | audience | 540p | 7.1 / 6.7 | 8.5 / 9.2 | 113 / 127 | 105 / 138 | 80 / 77 | 78 / 76 |
| GTX 1060 | 64 | audience | 1080p | 70 / 47 | 67 / 50 | 22.4 / 26.3 | 20.5 / 24.1 | 11.9 / 14.6 | 11.4 / 15.5 |
| GTX 1060 | 64 | audience | 540p | 42.5 / 21.4 | 42.7 / 22.9 | 27.4 / 32.1 | 25.6 / 35.6 | 15.6 / 25.7 | 15.9 / 25.9 |
| GTX 1060 | 200 | audience | 1080p | 194 / 129 | 192 / 126 | 7.1 / 8.4 | 7.0 / 9.3 | 3.5 / 4.6 | 3.6 / 4.9 |
| GTX 1060 | 200 | audience | 540p | 131 / 66 | 124 / 62 | 9.1 / 9.7 | 9.0 / 10.2 | 5.3 / 8.0 | 5.5 / 8.2 |
| GTX 1060 | 64 | side | 1080p | 155 / 119 | 146 / 107 | 9.9 / 10.2 | 10.8 / 11.5 | 5.0 / 5.9 | 5.2 / 6.0 |
| GTX 1060 | 64 | side | 540p | 96 / 62 | 92 / 63 | 15.1 / 17.9 | 14.9 / 17.9 | 7.6 / 9.3 | 8.2 / 10.6 |
| GTX 1060 | 200 | side | 1080p | 410 / 299 | 381 / 266 | 3.6 / 3.7 | 3.9 / 4.3 | 2.0 / 2.4 | 2.1 / 2.4 |
| GTX 1060 | 200 | side | 540p | 265 / 161 | 268 / 150 | 5.1 / 6.6 | 5.3 / 7.1 | 2.7 / 3.4 | 2.8 / 3.6 |
| HD 630 | 64 | audience | 1080p | 273 / 256 | 201 / 170 | 3.9 / 4.0 | 5.6 / 5.7 | 3.4 / 3.7 | 4.5 / 5.0 |
| HD 630 | 64 | audience | 540p | 134 / 109 | 108 / 83 | 9.7 / 10.0 | 12.8 / 14.1 | 6.0 / 6.8 | 7.8 / 8.4 |
| HD 630 | 200 | audience | 1080p | 844 / 760 | 572 / 515 | 1.2 / 1.2 | 1.8 / 1.9 | 1.1 / 1.2 | 1.5 / 1.8 |
| HD 630 | 200 | audience | 540p | 396 / 338 | 303 / 223 | 3.0 / 3.0 | 4.0 / 4.5 | 2.2 / 2.5 | 2.7 / 3.5 |

- **`frame!`**: at N = 64 and 200 1.1-1.6x on the M1 (more with pieces,
  where the lists add to the packing), 1.4-2x on the GTX 1060, whose frame
  was half packing; 1.1-1.35x on the HD 630. At N = 8 nothing: the packing was
  a millisecond or two.
- **The video** gains less than `frame!`: pipelined, `main`'s packing
  already overlapped the GPU's frame before. With pieces on the M1 1.15 to
  1.3x for big rigs (the lists); the half size
  alone about the same as `main` on the M1, where the GPU is the limit;
  on the GTX 1060 1.1-1.4x with pieces.
- **The preview** (`submit-frame!`: frame-at overlaps the GPU, packing
  doesn't) 1.1-1.65x for N = 64 and 200, most on Linux at 540p (16 to 26
  fps at N = 64), none at N = 8.
- On Linux at N = 200 the CPU and the GPU are now about even in the
  video: `feed` (26 ms, serial) and `frame-at` (62-65, the scanners and
  steps), with the packing's 22, on the same four cores, against 87 ms of
  GPU.

### Quality

N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2 --parallel`,
against `main`'s PNGs with everything off (`--lowres-sweep-px 0
--along-pieces 0`), as in Both approximations; the lists on (the default):

| | audience | side |
|---|---|---|
| both, 16 (`main`'s, byte for byte the branch's) | 0.79 0.84 0.89; 6.36%; 1.00%; 215 | 0.26 0.27 0.23; 1.69%; 0.44%; 201 |
| both, 8 (the same) | 1.07 1.10 1.29; 10.4%; 1.10%; 215 | 0.31 0.30 0.28; 2.02%; 0.43%; 201 |
| 16, 8 at half size | 0.98 1.04 1.19; 9.24%; 1.06%; 215 | 0.28 0.30 0.25; 1.77%; 0.43%; 201 |
| 16, 4 at half size | 2.05 2.31 2.88; 26.2%; 3.10%; 215 | 0.43 0.44 0.33; 2.83%; 0.45%; 201 |
| per pixel, 16 at half size | 0.73 0.81 0.83; 6.04%; 0.99%; 215 | 0.24 0.27 0.21; 1.62%; 0.43%; 201 |

Light: `render-test`'s pieces test runs its twelve cases with 16 pieces at
full size and 8 at half too (within its 5%, 10%, 3%), and
`the-pass-lists-draw-what-the-passes-would-test` checks the float image to
the bit with the lists on and off: steps, sweeps, a rolling shutter, a
sweep across the lens, three projectors, both sizes, per pixel and in
pieces, and 70k instances (the buffers grow, the scan spans 274
workgroups). `runs-test` checks the merge on the CPU.

So the defaults: the lists on (`:pass-lists? true`), as they're free and
the frames the same; 16 pieces in both passes for `sim render` still, 16 /
8 being 8 / 8 by the clock and nearly by the image; the runs in the
renderer. Off is `:pass-lists? false` (`--pass-lists off`), `main`'s
frames byte for byte either way.

Risks and what's left: a dispatch has 65535 workgroups, so past 16.7M
instances the lists are skipped (the vertex shaders sort as before); the
lists take 12 octets an instance of capacity more. What's left in the
pieces' vertex work is the outline, worked out again at each of an
instance's 2 (K + 1) vertices: the compute pass could keep it per
instance. On Linux the CPU is the limit now: the scanners and steps in
`frame-at`, and `feed`, serial.

## A compact kernel

On the branch `exp/tight-outlines`, off by default: `render/renderer`'s
`:support-sigmas K` (a job's own overrides it; `stress`, `sim render` and
`sim preview` take `--support-sigmas K`, 0 the Gaussian). At N = 200 the
fragments farther than 2 sigmas from their beam (or a sweep's band) were
19-42% of them and carried 1-3% of the light: the Gaussian has no edge, so
the outline (2.5 sigmas and half a pixel) shades its tails, and cuts them
where it ends.

- **The kernel** (`beams.wgsl`, `bump`): across the beam, at x sigmas,
  exp(-x^2 / 2) (1 - x^2 / K^2)^2, nothing past K, over its integral (on
  the CPU, `render/kernel-params`), so the light across a beam is the
  Gaussian's. A sweep's band is its integral in closed form, (1 - 2 / K^2 +
  3 / K^4) of the Gaussian's normal CDFs and an exp times a polynomial,
  the two sharing the exp: as many exps as `normal_between`. Past a beam's
  ends (a sweep's cap, a step's end) it falls as (1 - t^2)^2 (1 + beta
  t^2), t = x / K, beta such that each end adds the Gaussian's sqrt(pi / 2)
  sigmas of beam, so a beam seen end on keeps its light; a step's distance
  is split into across and past its end (d^2 = across^2 + past^2 exactly),
  as a sweep's is. It's narrower than the Gaussian: its sd is 0.63 sigma
  at K = 2, 0.73 at 2.5, its peak 1.49x and 1.33x.
- **Not a cut Gaussian.** Drawn at pixel centres, a thin beam's column
  sums wobble with where it passes between them, a moire along slowly
  slanted lines. Peak to peak over the mean, for a line at every offset
  (a 1D model; R the support in pixels):

  | kernel | sigma 0.6 px | 0.8 | 1.0 | 2.0 |
  |---|---|---|---|---|
  | the Gaussian, cut by its outline (today) | 0.34% | 0.68% | 0.74% | 0.61% |
  | a Gaussian cut at 2 sigmas, renormalised | 9.9% | 7.1% | 8.4% | |
  | the same at 2.5 sigmas | 5.8% | 3.8% | 2.8% | |

  The bump at K = 2 is 8% at R = 1.2 px, 0.56% at 1.4, 0.92% at 1.5 and
  0.67% or less from 1.6 px on; polynomials ((1 - t^2)^n, n = 2 to 6,
  and the end cap's own) 1 to 10% at most supports under 2.2 px. So
  **sigma's floor** is set in pixels for the kernel: the narrowest
  support from which the wobble
  stays under 0.75% (`render/ripple-bound`, the Gaussian's own worst in
  the model, under an 8-bit step at half brightness) for 2 px more. At
  K = 2 that's 1.55 px, a sigma of 0.775 px and an sd of 0.49 (the
  Gaussian's floor is 0.6, cut at 2.0 px).
- **The outline is the support** (`tightened`), no pad: K sigmas across,
  on the image. fs_main measures sigma and the distance off a beam as
  angles over the radians a pixel at the image's centre, so off the centre
  they're wider on the image: across a line by 1 / (cos theta |m_xy|), m
  the normal of the plane through the camera and the beam; along it, past
  an end, by 1 / (cos theta sqrt(1 - (u.q)^2 / (q.q + F^2))). With those,
  95% of the half-size pass's fragments add light (85% at full size). The
  floor is in pixels (fs_main's, times the ray's cos theta): the first
  try kept it in fs_main's units, as the Gaussian's is, and made the
  outline cover it exactly: no fewer fragments (45M + 226M against 46M +
  219M), the Gaussian's outline having cut off-centre beams all along
  (radially, in the image's corners, at about 1.4 sigmas).
- **What it cost to get there**: both kernels in one shader, switched by
  a uniform, drew the compact frames slower than the Gaussian's (the
  full-size pass 48 ms against 33); a second module with a constant
  (`COMPACT`, compiled the first time a frame asks for it) 42. The floor
  worked out per fragment from the plane's normal, and the end cap at
  every fragment: 15 ms of the half-size pass. vs_main looping over an
  array of the lines' reaches past their ends: 3 ms of the full-size
  pass's 33. Off, the frames are `main`'s byte for byte (N = 32, 1080p,
  both cameras, with and without 16 pieces).

Fragments at N = 200, counted (full size + half size), the Gaussian / K =
2: audience 1080p 46M + 219M / 38M + 192M (-13%), side 124M + 559M / 97M
+ 447M (-20%), audience 540p 27M + 73M / 22M + 63M (-15%). K = 2.25: 229M,
2.5: 248M from the audience; K = 2 with its floor at the Gaussian's sd
(0.6 px): 257M.

GPU time per pass at N = 200, 1080p (timestamps, best of two, interleaved
with the Gaussian; ms, full size / half size):

| | Gaussian | K = 2 |
|---|---|---|
| M1, audience | 28.9 / 162 | 29.7 / 145 |
| M1, audience, 16 pieces | 77.6 / 136 | 67.6 / 120 |
| M1, side | 82.7 / 392 | 82.7 / 333 |
| GTX 1060, audience | 13.1 / 65.3 | 11.5 / 58.7 |
| GTX 1060, side (one run) | 36.2 / 187 | 31.8 / 158 |

The half-size pass gains 10-16%, as its fragments do. The M1's full-size
pass, its quads still beams 3 to 4 px wide, doesn't: 17% fewer fragments
and no faster, and with a fragment shader that returns at once 3 ms
slower (8.3 against 11.4); not the outline's maths (leaving it out
changed nothing).

`render/frame!` ms from `--modes phases --parallel`, video fps from
`--modes video --parallel --pipelined`, preview fps from `--modes preview
--parallel`; `--frames 6 --warmup 3`, best of two, the Gaussian (`main`) /
K = 2, interleaved, each run under the GPU lock:

| GPU | N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|---|
| M1 | 8 | audience | 1080p | 15.6 / 13.2 | 155 / 167 | 95 / 100 |
| M1 | 8 | audience | 540p | 8.0 / 7.3 | 307 / 328 | 141 / 144 |
| M1 | 64 | audience | 1080p | 65.6 / 60.5 | 18.1 / 19.6 | 14.4 / 15.3 |
| M1 | 64 | audience | 540p | 36.2 / 34.5 | 39.4 / 43.4 | 23.8 / 22.7 |
| M1 | 200 | audience | 1080p | 206 / 191 | 5.9 / 6.4 | 4.4 / 4.8 |
| M1 | 200 | audience | 540p | 119 / 116 | 12.0 / 12.8 | 7.2 / 7.5 |
| M1 | 8 | side | 1080p | 35.6 / 33.0 | 29.9 / 34.5 | 25.6 / 30.4 |
| M1 | 8 | side | 540p | 22.9 / 24.9 | 45.2 / 51.9 | 35.7 / 36.3 |
| M1 | 64 | side | 1080p | 178 / 170 | 5.8 / 6.6 | 5.2 / 6.0 |
| M1 | 64 | side | 540p | 113 / 105 | 10.1 / 11.2 | 8.1 / 8.8 |
| M1 | 200 | side | 1080p | 542 / 443 | 2.1 / 2.4 | 1.9 / 2.1 |
| M1 | 200 | side | 540p | 327 / 292 | 3.8 / 4.2 | 3.0 / 3.3 |
| GTX 1060 | 8 | audience | 1080p | 21.8 / 19.2 | 105 / 107 | 64 / 67 |
| GTX 1060 | 8 | audience | 540p | 7.1 / 7.1 | 150 / 156 | 108 / 104 |
| GTX 1060 | 64 | audience | 1080p | 72.0 / 67.7 | 20.8 / 21.4 | 12.5 / 12.7 |
| GTX 1060 | 64 | audience | 540p | 41.7 / 42.4 | 25.4 / 25.8 | 17.2 / 17.3 |
| GTX 1060 | 200 | audience | 1080p | 197 / 185 | 7.2 / 7.0 | 3.5 / 3.9 |
| GTX 1060 | 200 | audience | 540p | 126 / 122 | 8.6 / 8.6 | 5.4 / 5.7 |
| GTX 1060 | 8 | side | 1080p | 32.1 / 35.0 | 49 / 58 | 28.5 / 29.8 |
| GTX 1060 | 8 | side | 540p | 18.2 / 17.2 | 80 / 73 | 41 / 44 |
| GTX 1060 | 64 | side | 1080p | 155 / 142 | 10.1 / 11.2 | 4.5 / 5.6 |
| GTX 1060 | 64 | side | 540p | 96.8 / 94.3 | 14.2 / 15.2 | 8.1 / 8.6 |
| GTX 1060 | 200 | side | 1080p | 415 / 381 | 3.5 / 3.8 | 2.0 / 2.1 |
| GTX 1060 | 200 | side | 540p | 273 / 253 | 5.0 / 5.1 | 2.7 / 2.8 |
| HD 630 | 8 | audience | 1080p | 42.5 / 37.7 | 34.9 / 36.1 | 25.4 / 24.4 |
| HD 630 | 8 | audience | 540p | 16.7 / 14.8 | 94 / 98 | 55.6 / 55.4 |
| HD 630 | 64 | audience | 1080p | 264 / 252 | 3.9 / 4.1 | 3.5 / 3.6 |
| HD 630 | 64 | audience | 540p | 127 / 132 | 9.7 / 10.3 | 7.0 / 5.6 |
| HD 630 | 200 | audience | 1080p | 831 / 777 | 1.2 / 1.3 | 1.1 / 1.2 |
| HD 630 | 200 | audience | 540p | 396 / 378 | 3.0 / 3.1 | 2.2 / 2.3 |
| HD 630 | 8 | side | 1080p | 150 / 138 | 6.8 / 7.5 | 6.4 / 6.4 |
| HD 630 | 8 | side | 540p | 83.5 / 72.7 | 13.7 / 15.1 | 10.6 / 11.7 |
| HD 630 | 64 | side | 1080p | 760 / 693 | 1.2 / 1.4 | 1.2 / 1.4 |
| HD 630 | 64 | side | 540p | 404 / 371 | 2.5 / 2.8 | 2.2 / 2.4 |
| HD 630 | 200 | side | 1080p | 2054 / 1877 | fails / 0.51 | fails / 0.48 |
| HD 630 | 200 | side | 540p | 1097 / 979 | fails / 1.04 | fails / 0.88 |

(On the HD 630, `main`'s video at N = 200 from the side stops in both
runs with "Error in wgpuQueueSubmit: Validation Error" and a Rust panic,
after its phases; the compact kernel's ran. Not looked into.) N = 8 runs
are 6 frames of a few ms each, and swing by 10-20%.

With 16 pieces, as `sim render` draws (`--along-pieces 16`), 1080p,
`frame!` ms / video fps, the Gaussian / K = 2:

| GPU | N | camera | `frame!` ms | video fps |
|---|---|---|---|---|
| M1 | 64 | audience | 68.3 / 61.5 | 17.5 / 19.6 |
| M1 | 200 | audience | 201 / 186 | 5.8 / 6.6 |
| M1 | 64 | side | 168 / 145 | 6.5 / 7.6 |
| M1 | 200 | side | 443 / 393 | 2.4 / 2.8 |
| GTX 1060 | 64 | audience | 67.9 / 67.2 | 21.1 / 19.9 |
| GTX 1060 | 200 | audience | 189 / 179 | 7.2 / 8.0 |
| GTX 1060 | 64 | side | 144 / 136 | 10.9 / 12.3 |
| GTX 1060 | 200 | side | 374 / 344 | 4.0 / 4.5 |
| HD 630 | 64 | audience | 199 / 196 | 5.6 / 5.7 |
| HD 630 | 200 | audience | 565 / 571 | 1.9 / 1.8 |
| HD 630 | 64 | side | 403 / 402 | 2.6 / 2.7 |
| HD 630 | 200 | side | 1068 / 1027 | 0.9 / 1.0 |

So at N = 64 and 200, 4-18% off `frame!` on the M1 (most from the side,
where the sweeps' half-size pass is most of the frame), 3-8% on the GTX
1060 (one 540p row 2% slower), whose frame is as much the CPU's (packing,
`frame-at`), 4-11% on the HD 630 (one 540p row 4% slower); video 7-14% more frames on the M1
(12-17% with 16 pieces), -3 to +11% on the GTX 1060, 2-17% on the HD
630. The preview at 540p, its usual size, gains 0-10% or loses (the HD
630 at N = 64, 7.0 to 5.6); at N = 8 the frame is the CPU's.

### Quality

N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2 --parallel`,
against `main`'s PNGs: mean absolute difference per channel (R G B, /255),
pixels differing by more than 4/255 and 16/255 in any channel, the most:

| | audience | side |
|---|---|---|
| K = 2 | 1.65 1.25 1.88; 15.1%; 3.69%; 205 | 0.38 0.15 0.41; 3.36%; 0.53%; 200 |
| K = 2.25 | 1.66 1.24 1.86; 15.1%; 3.45%; 215 | 0.42 0.18 0.46; 3.68%; 0.62%; 201 |
| K = 2.5 | 1.32 0.99 1.47; 12.7%; 2.19%; 200 | 0.33 0.14 0.36; 2.81%; 0.39%; 195 |
| K = 2, its floor's sd 0.6 px | 1.21 0.93 1.41; 11.4%; 2.32%; 161 | 0.22 0.06 0.22; 1.75%; 0.25%; 156 |
| K = 2, 16 pieces, against `main`'s 16 | 1.70 1.28 1.93; 15.4%; 3.83%; 219 | 0.39 0.15 0.41; 3.37%; 0.53%; 187 |
| the Gaussian uncut (4 sigmas, outline to match) | 0.49 0.42 0.59; 3.25%; 1.12%; 194 | 0.05 0.01 0.04; 0.44%; 0.04%; 155 |

The last row is what `main` loses: its outline cuts 1.4% of the 8-bit
light from the audience. The rest is the kernel's shape, every beam a
little crisper (its edges, and brighter in its middle: 1.16x at sigma's
floor, up to 1.5x for wide beams), by eye the same picture: no seams, no
beading along the lines, sheets the same.
It's the largest difference of the approximations here by that count
(the half size: 7.4% and 1.45%), most of it under 16/255.

Light, in the float image (`render-test`): `the-compact-kernel-keeps-the-
light-test` puts it against the Gaussian in the twelve cases of the
pieces' test, at full size and with the half size, per pixel and in 16
pieces: totals within -1.25 to +0.91% (a still beam +0.70%, the
Gaussian's tails past its outline), the light along it in 8-column bins
1.25% at most summed, 0.45% in the worst bin (but the two sweeps passing
the lens per pixel at half size, the half size's own worst case, 24% and
76 times the light, where neither is right). `a-thin-beam-has-no-moire-
test` draws a still beam rising a row every 32 columns, at sigma's floor
and at 0.9, 1.2 and 2 px: its column sums wobble by 0.62, 0.64, 0.30 and
0.02% (the Gaussian's, measured the same way, 0.95, 0.45, 0.26 and 0.15%),
the same on all three GPUs, the totals 0.2-0.6% over the Gaussian's.
`the-physics-holds-with-the-compact-kernel-test` reruns the physics tests,
the half size's and the pieces' with it.

So the default stays the Gaussian: K = 2 is 5-18% faster where frames are
slowest (big rigs at 1080p, the side camera), nothing at the preview's
size, for a look that's a little crisper everywhere and the most pixels
changed of any of these. `--support-sigmas 2` for a big rig's `sim
render` where frames matter more than matching `main`; 2.25 shades as
many fragments with a kernel a little closer to the Gaussian (sd 0.68
sigma), and isn't better by the PNGs.

## An angular gather

The branch `exp/gather`: `render/renderer`'s `:method :gather` (a job's
own `:method` overrides it; `stress --method gather`, and `sim render` and
`sim preview` take `--method gather`). `:scatter`, the default, is
`main`'s frame byte for byte: the gather's shaders are a module of their
own (`beams.wgsl` and `gather.wgsl` as one source), and the scatter
passes are untouched (stress `--png` at N = 32 from both cameras:
identical).

**The idea.** Every beam of a projector at O lies on the image on a line
through O's own image point (the epipole), and a pixel's ray gets light
only from the beams in one plane: the one through the camera C, O and the
ray. Around the axis from O to C (D long) a beam's direction has an
azimuth φ (which plane) and a polar angle θ (where in it); a ray at θ_r
meets the beams of its plane with θ < θ_r, at s = D sin θ / sin(θ_r − θ)
along it, and s sin α, `fs_main`'s distance term, is D sin θ, the camera's
distance from the beam's line. So a pixel's light from one projector is
(1 / D) Σ over θ of f(θ) Σ over φ of E g / sin θ: f is `fs_main`'s
scattering × density × phase × transmittance where the ray meets those
beams, g its Gaussian across (the ray is sin θ_r (φ_r − φ) / pa pixels off
a beam's plane). The prior art is shadowed single scattering:
Engelhardt and Dachsbacher's epipolar sampling (I3D 2010) and Chen, Baran,
Durand and Lehtinen's 1D min-max mipmaps (I3D 2011), which walk a ray
through an epipolar slice of a shadow map with a hierarchy over the
slice's row. Here a projector's map of its light by direction plays the
shadow map, a column of φ the slice, and a mask of lit bins the min-max
hierarchy.

- **The maps** (`vs_splat`, `fs_splat`, into an `rgba32float` atlas, a
  block a projector). φ across, a power of two of columns (at most 2048)
  over what both the image and the projector's steps span (the box of the
  steps' directions; all round when the projector's point or its opposite
  is in view), a column at most 2 of the pass's pixels wide where the
  image is farthest from the epipole (`:gather-column-px`); θ down, 8 bins
  (`:gather-bins`) over the steps' range. A sweep is a segment from its
  start's (φ, θ) to its end's; each cell it touches gets its light by the
  share of it the cell clips (Liang-Barsky, half-open: a projector whose
  beams all lie in one plane through the camera puts them on a column's
  edge, and closed cells counted them twice): rgb the joules of each laser
  line over sin θ, alpha that times the row, for a centroid.
- **The levels** (`gather_mip.wgsl`, one compute pass): columns summed in
  pairs up to 256 a column (a workgroup takes 256 columns of one bin, in
  workgroup memory), and at every level a mask a column of which bins have
  light (`atomicOr`).
- **The gather** (`fs_gather`, a full-screen pass at the half size). For
  each projector: the ray's θ_r and φ_r (passed over when θ_r is under the
  map's least θ); the bins the ray crosses inside the haze box; the level
  whose columns are 1.67 sigma (the 0.6 px floor) or wider here (near the
  epipole a column spans little of the image); four columns' masks; then
  for each lit bin the four columns weighted by the Gaussian integrated
  over each (its light spread evenly in it), and f once, at the bin's
  centroid: the noise and its drift, the box's falloff (`density_at`), the
  phase function at θ_r − θ, transmittance over t + s. The projector's
  colour matrix last.
- **Left to scatter.** The full size is `main`'s own pass (still beams,
  steps, narrow sweeps). Wide sweeps that fan across the lens (`vs_fans`'
  5°) or pass so near it that the beam is wider than 3 px where it passes
  closest (the gather takes sigma at its floor) are drawn at half size as
  `main` draws them (`vs_rest`). A rolling shutter scatters the whole
  frame: the maps hold the whole shutter's light (slicing them by rows'
  windows is what it would take). Bloom, the tone map and the half size's
  bookkeeping are `main`'s. `:along-pieces` doesn't apply: the rest is per
  pixel.

### Light

`render-test/gathered-sweeps-are-scattered-ones-test` against the
per-pixel shader at full size (total within 5%, along in 8-column bins
within 10% summed and 5% in any bin), and
`the-physics-holds-gathered-test`, the physics tests gathered. Totals, %
of the per-pixel frame:

| | half size (`main`) | gather |
|---|---|---|
| a sweep, even haze | -0.02 | -0.01 |
| a sweep, lumpy haze | -0.01 | -0.01 |
| a sweep, forward scattering | -0.02 | +0.58 |
| a wide sweep, forward scattering | -0.42 | +0.46 |
| a sweep edge on | 0.00 | +0.47 |
| sweeping past the lens (0.6 m) | +24 | -4.3 |
| edge on past the lens, % of its steps | +416 | -0.4 |

The last is a scatter bug found on the way: a sweep edge on (all its
beams in one plane through the camera) has the same e at every pixel of
its line, and `fs_main` puts a spike where its beams start, seen end on:
at full size 38% more light than its own steps (`:merge? false`), at half
size 4x. The gather has no such case: its light is the steps'. (Fixed
since, in every scatter path: All together, An edge-on sweep.)

Each projector of the N = 32 rig alone (frame 2), total light: against
`main`'s frame, -1.2 to +3.3% from the audience, -1.2 to +0.1% from the
side; against the full-size per-pixel frame (`--lowres-sweep-px 0`),
-0.9 to +3.2% and -0.9 to +0.8% (`main`'s half size: -1.2 to +3.3%, -0.1
to +1.3%). The +2 to +3% against the per-pixel frame are sweeps near the
lens, at half size in both; the gather's own worst is a cone from a side
tower, +2.1% (`main` -1.2%).

Bins of θ: the gather pass at N = 200, 1080p, audience / side (ms), and
the N = 32 frame against 32 bins':

| bins | gather pass | the frame against 32 bins' |
|---|---|---|
| 32 | 88 / 62 | |
| 16 | 77 / 52 | the same to 1/255 |
| 8 | 69 / 44 | mean 0.02/255, at most 4/255 |
| 4 | 66 / 41 | mean 0.03, at most 8 |
| 2 | 63 / - | mean 0.06, 0.1% of pixels over 4/255 |

The centroid puts a bin's light where it is, and along a ray the haze
changes slowly next to that, so 8 it is.

### Where the time goes

N = 200, 1080p (the gather at 960x540), M1. 200 projectors tested a
pixel; 85 with θ_r past their map's least; 31.6 reaching it (a lit column
among the four): 16.4M projector-pixel pairs (the estimate was 36M), 3.8
lit bins each, 62M bins against the half pass's 219M fragments. From the
side 19.5 reach a pixel, 10.1M pairs, 2.65 bins each, 27M bins against
559M fragments. GPU, ms (Apple's pass timestamps overlap; ends one after
another, best of a few in a busy session):

| | full size | half size (or splat + levels + gather) | bloom, tone map | all |
|---|---|---|---|---|
| audience, scatter | 24 | 109-135 | 5-7 | 140-166 |
| audience, gather | 27 | 1 + 3-5 + 70-90 | 5 | 105-125 |
| side, scatter | 72-83 | 324-420 | 4 | 400-510 |
| side, gather | 88-105 | 1.5 + 1-7 + 42-83 | 4 | 140-200 |

Of the gather pass from the audience: the wide sweeps left to scatter,
12; the loop to the θ test, 10; the level and the masks, 15 (two integer
modulos a column were another 15 before they became masks; reading the
map's fields as needed rather than the whole struct another 10); the
weights, 6; the bins, 25-45, of which f 8-19 and the rest texel loads,
four `rgba32float` columns a bin. The CPU's maps (a pass over every step
for the box of its directions, and 128 rays round the image's edge a
projector) are 5.5 ms at N = 200, across the cores.

### Frames a second

`--frames 6 --warmup 3 --parallel`, `frame!` from `--modes phases`, fps
from `--modes video --pipelined` and `--modes preview`, `main` (`db415e8`,
the main checkout) and the gather interleaved, one run a lock, best of
two. M1, `main` / gather:

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 14.7 / 19.6 | 101 / 63 | 89 / 88 |
| 8 | audience | 540p | 7.0 / 7.4 | 107 / 106 | 147 / 134 |
| 64 | audience | 1080p | 70.6 / 57.6 | 17.4 / 21.8 | 13.4 / 16.0 |
| 64 | audience | 540p | 37.6 / 31.8 | 36 / 48 | 24.5 / 26.5 |
| 200 | audience | 1080p | 223 / 163 | 5.0 / 7.7 | 4.2 / 5.5 |
| 200 | audience | 540p | 124 / 96 | 11.1 / 14.8 | 7.5 / 8.8 |
| 8 | side | 1080p | 39.2 / 20.4 | 27 / 69 | 26 / 53 |
| 8 | side | 540p | 25.4 / 16.4 | 45 / 90 | 39 / 60 |
| 64 | side | 1080p | 239 / 87 | 4.3 / 15.3 | 4.1 / 10.1 |
| 64 | side | 540p | 134 / 83 | 8.3 / 16.9 | 7.0 / 10.8 |
| 200 | side | 1080p | 620 / 260 | 1.5 / 5.2 | 1.5 / 3.5 |
| 200 | side | 540p | 413 / 253 | 2.9 / 5.2 | 2.4 / 3.8 |

N = 8 from the audience at 1080p is the JIT: with 40 frames of warm-up
`frame!` is 11.5 / 13.5 ms and the video 124 / 149 fps. GTX 1060 (Linux,
Vulkan):

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 17.6 / 31.2 | 53 / 30 | 64 / 54 |
| 8 | audience | 540p | 6.7 / 8.6 | 79 / 89 | 114 / 105 |
| 64 | audience | 1080p | 69.5 / 66.7 | 17.1 / 16.5 | 12.3 / 12.9 |
| 64 | audience | 540p | 41.6 / 41.0 | 24.9 / 23.7 | 17.4 / 17.4 |
| 200 | audience | 1080p | 187 / 181 | 7.2 / 7.4 | 3.8 / 4.2 |
| 200 | audience | 540p | 122 / 116 | 8.5 / 8.1 | 5.6 / 5.9 |
| 8 | side | 1080p | 34.0 / 25.0 | 39 / 40 | 29 / 37 |
| 8 | side | 540p | 26.5 / 16.2 | 53 / 58 | 42 / 46 |
| 64 | side | 1080p | 162 / 95 | 9.3 / 10.9 | 5.0 / 7.9 |
| 64 | side | 540p | 97 / 86 | 15.2 / 14.4 | 7.8 / 8.7 |
| 200 | side | 1080p | 419 / 266 | 3.5 / 4.5 | 2.0 / 2.7 |
| 200 | side | 540p | 269 / 220 | 5.2 / 5.2 | 2.7 / 3.2 |

HD 630 (Mesa):

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 45.5 / 56.2 | 31 / 24 | 26 / 28 |
| 8 | audience | 540p | 16.7 / 18.0 | 68 / 78 | 51 / 56 |
| 64 | audience | 1080p | 279 / 198 | 3.7 / 5.8 | 3.4 / 4.7 |
| 64 | audience | 540p | 125 / 95 | 9.6 / 15.5 | 6.1 / 9.0 |
| 200 | audience | 1080p | 822 / 584 | 1.2 / 1.9 | 1.1 / 1.6 |
| 200 | audience | 540p | 383 / 280 | 3.0 / 4.8 | 2.2 / 3.0 |
| 8 | side | 1080p | 161 / 53 | 6.8 / 22.6 | - / 15.7 |
| 8 | side | 540p | 85 / 48 | 13.8 / 30.6 | - / 17.4 |
| 64 | side | 1080p | 759 / 287 | 1.2 / 4.2 | - / 3.0 |
| 64 | side | 540p | 403 / 231 | 2.5 / 5.3 | - / 3.7 |
| 200 | side | 1080p | 2072 / 776 | lost / 1.5 | - / 1.1 |
| 200 | side | 540p | 1081 / 620 | - / 1.9 | - / 1.4 |

("lost": `main`'s video at N = 200 from the side lost the device, in both
runs, its frames being 2 s on the GPU (Mesa ends a batch that hangs); the
process aborted, so the previews after it weren't run. The gather's frame
there is 0.8 s.)

- **The M1**: 1.2-1.4x `frame!` from the audience for N = 64 and 200, 2.4
  to 2.8x from the side at 1080p (1.6x at 540p, where the full size's
  pass and the CPU are more of it); video 1.25-1.5x from the audience,
  1.8-3.6x from the side. The side camera is now within 1.6x of the
  audience (it was 2.8x).
- **The GTX 1060**: from the audience nothing either way, though its GPU
  gains: `prof200` at N = 200 has the half pass's 70 ms become the
  gather's 43 (the map wait 92 to 65 ms), but packing is 89 ms before the
  GPU starts either way; from the side 1.1-1.7x `frame!`, less in fps.
- **The HD 630**, shading-bound: 1.3-1.4x from the audience for N = 64 and
  200, 2.6-3x from the side at 1080p and 1.7-1.8x at 540p, and a frame
  Mesa doesn't kill.
- N = 8 from the audience is a wash or a little slower: two more passes,
  the maps and the whole half size gathered for a few beams.

### Quality

N = 32, 1920x1080, `--modes phases --frames 1 --warmup 2 --parallel`,
against `main`'s PNGs (and, for scale, `main`'s and the gather's against
`main` at `--lowres-sweep-px 0`, the per-pixel frame):

| | audience | side |
|---|---|---|
| gather against `main` | 0.24 0.32 0.26; 2.18%; 0.22%; 214 | 0.12 0.13 0.10; 0.83%; 0.09%; 201 |
| `main` against per pixel | 0.87 0.86 0.95; 7.40%; 1.45%; 215 | 0.22 0.25 0.19; 1.58%; 0.43%; 203 |
| gather against per pixel | 1.03 1.08 1.14; 8.95%; 1.91%; 215 | 0.30 0.34 0.25; 2.18%; 0.60%; 200 |

(mean absolute difference per channel /255; pixels over 4/255 and 16/255;
the most.) The worst 128 px square from the audience is a sheet's edge
where its sweep turns back, softer in the gather. What the gather adds to
the half size's softness: a column's light is spread evenly over it, so
an edge along φ (a beam, seen as a line through the epipole) moves by up
to half a column, and where the level changes (a doubling of the distance
from the epipole) so does that, a faint staircase along such edges near
a projector's point. The light is right; its place across is good to a
column (1.67 to 3.3 sigma).

### Left, and the risks

- **Default: `:scatter`.** The gather is the better frame rate on the M1
  for N >= 64 from either camera and from the side at any N, and on the
  HD 630; from the audience on the GTX 1060 it's equal, at N = 8 a little
  slower; the frames differ from `main`'s by a third (audience) to a half
  (side) of what the half size did. A prototype, so an option: `--method gather` for big rigs
  and side views.
- **The rolling shutter** scatters. Maps by rows' windows (the steps'
  `row-cell`) would gather it, a block per window.
- **The beam's width** is its floor's: a beam wider than 3 px where it
  passes the lens is left to scatter. A bin's sigma at its centroid, and
  the level from it, would take that over, at a level a bin.
- **Pixels × projectors**: 200 tested a pixel for 31 that reach it; a
  list of projectors a tile (a compute pass over the maps' bounds) would
  take most of the 25 ms that the θ test and the masks cost.
- **Texel loads**: four `rgba32float` columns a bin; `rgba16float` levels
  (scaled: joules over sin θ are under f16's normal range) would halve
  them; blending two levels, which would take away the staircase, would
  double them.
- **The full size** is `main`'s pass, a third of the frame from the side
  at N = 200 (88-105 ms); its narrow sweeps could be gathered too, at full
  size, 4x the pixels.
- **Memory**: the atlas and its levels are 8192 wide, 8 rows a shelf: 2 x
  20 MB at N = 200; the masks 1.2 MB.
- **Edge cases tested**: a sweep edge on (its beams on a column's edge), a
  projector in view (the epipole: its pixel's ray passes through the
  projector, where (point - O) / t is nothing over nothing, so the phase
  angle comes from θ_r - θ), a projector whose beams surround the axis to
  the camera (φ all round, the seam drawn twice), a sweep passing the
  lens, from behind the camera.

## Strips

The branch `exp/sheets`: `render/renderer`'s `:strips?` (a job's own
`:strips?` overrides it; stress `--strips`; `sim render` and `sim preview`
`--strips on|off`, on by default there, off in the renderer, whose frames
with it off are `main`'s byte for byte). Items 2 and 4 above, built on
today's sweeps instead of the prototype's sheets.

Each projector's own instances stacked 9.4 deep on the half-size pixels
they touched from the audience at N = 200, 56 from the side: every sweep
(at most 16 steps, a dozen pixels across at its far end, nothing near the
projector) drew 2.5 sigmas and half a pixel of margin each side over its
neighbours, so near the projector's point every sweep of the frame covered
the same few pixels, and a sheet seen nearly edge on was all margins.

- **A strip is a run of sweeps that go on into each other**, found on the
  CPU (`render/strip-runs`, after `steps-data` has made the sweeps): one
  projector's, one after the other in time and direction, moving the same
  way, inside the shutter, and, seen from the camera, turning their planes
  (through the camera and the beam) the same way, neither fanning out
  (`FAN`), at about the same light per radian of that turn (each pair
  within 35%, the run within 1.5x), the same colour, the line's distance
  from the camera within 5% a pair and 1.3x a run, not within a metre of
  the lens, not all but edge on (the planes turning a twentieth of the
  beam's turn or more), and with lines on the image where they meet. At
  most 256 sweeps and a radian of the planes' turn. Where two meet both
  take the direction halfway between their ends, the same floats. From the
  audience at N = 200, 74k of 82k sweeps are in 4,440 strips (17 a strip);
  from the side 191k of 213k in 4,674 (41).
- **Outline**: each sweep keeps its own instance (`vs_strips`, 9 vertices
  fanned into 8 triangles), its two lines from start to end, the middle
  line's end for a corner of the box, but a side where the strip goes on
  has no margin, and its vertices come from that line alone, so the two
  sweeps meeting there share the edge exactly and the raster covers each
  pixel once. Where the lines start at the projector's point (in the haze,
  in front of the camera) they all cross there: each sweep is the wedge
  ahead of it, and only the strip's first sweep draws what's behind the
  point, out to its last line. Without that, every sweep's mirror image
  behind the point drew its light once more (a graphic's projector 14% too
  bright).
- **Shading** (`fs_strips`): a pixel's signed distance e from a plane
  through the camera and a beam is a sine of where the plane is as it
  turns about the camera's line to the projector, so from the sweep's own
  e0 and e1 the strip's ends' e are sums of the two with coefficients the
  CPU works out; the pixel gets its sweep's light as `fs_main` gives it,
  plus the strip's light before it spread from e0 to the start and after
  it from e1 to the end, each a parabola in e through the next sweep's
  density, the end sweep's, and holding that part's light (in closed form:
  the Gaussian's mass and first two moments over the range). The rest of
  the strip is taken to be as bright along as the sweep (its haze, phase
  function, transmittance), weighed by the lines' distance from the camera.
  - The sweep's own density for the whole strip put the light of a cone's
    slow sweeps near its limbs all along the tails of the fast ones: cones
    up to 18% too bright. One density each side: cones 4 to 14% too dark,
    near the projector, where a strip is a pixel or two across and most of
    a pixel's light is the tails' (70% in a slice of one cone). A line
    from the next sweep's density: up to 4.6% over, where a cone's sweeps
    are fastest. The parabola, with the run's densities within 1.5x: all
    the rig's projectors within 1% of their sweeps but one cone (2.2%).
  - Near the projector's point a sweep is a hundredth of a pixel across
    and e1 - e0 of two rays is f32's rounding (fs_main doesn't mind, its
    range across is de's own): e0 and de come from the ray's offset from
    the projector's direction and the planes' difference. Before, a cone
    came out 1.9 times as bright, nearly all of it within 4 px of its
    point.
- **What stays as it was**: no strips with a rolling shutter (a row's
  window would cut a strip short where its sweeps don't know it; the
  renderer draws the sweeps, `strips-and-the-rolling-shutter-test`), nor
  with `:merge? false`; sweeps fanning out past the lens, sweeps whose
  lines leave the image, clipped or blanked ones (their joins fail the
  tests). The half size sorts a strip as a whole by its first and last
  lines, as `in_pass` sorts a sweep by its own. With `:along-pieces`,
  strips are shaded per pixel and the rest in pieces.
- **The CPU**: the join tests and the strips' data are 0.3 µs a sweep
  serial on the M1 (25 ms at N = 200 from the audience), across the cores
  in chunks of whole projectors (its own pool: in `sim render` the next
  frame's `frame-at` keeps the common one busy): `steps-data` from 41 to
  about 50 ms at N = 200 on the M1, 89 to 108 on the i7-7700HQ. It warms up
  slowly: `join-turn` is big, and on a busy machine it ran 3 to 9 ms a
  frame at N = 8 for its first 25 frames, 1.8 after.

### Fragments

Counted (fs_main and fs_strips returning 1), N = 200, 1920x1080; each
projector alone, how deep its own instances stack on the pixels they touch:

| | audience | side |
|---|---|---|
| fragments, full / half pass, `main` | 46M / 219M | 124M / 559M |
| with strips | 14M / 89M (64M of them strips') | 30M / 91M (48M) |
| each projector's own depth, full / half, `main` | 3.6 / 9.4 | 7.8 / 56.3 |
| with strips | 1.4 / 3.8 | 2.5 / 9.1 |

2.6 times fewer from the audience, 5.6 from the side. At N = 64, 1080p:
77M to 33M, and 261M to 28M.

`render/frame!`, N = 200, 1080p (7 runs, median): from the audience 193 to
142 ms, with fragment shaders that return at once 88 and 80; from the side
502 to 223, and 178 and 141. So a strip's fragment costs more than a
sweep's (1.3x from the audience): the parts' Gaussian on either side, and
10 more flat components. Sharing the tails' exps between the sweep's band
and the parts took the side at N = 64 from 85 to 75 ms; packing the
varyings four to a location changed nothing. With `--along-pieces 16`
(`sim render`): 197 to 151 ms, 444 to 224.

### Frames a second and `render/frame!`

`--parallel`, `--frames 6 --warmup 20` (phases; `--frames 10 --warmup 20`
for the fps, video `--pipelined`), `main` and strips in turn, best of two,
the M1 at `c75845c`, the GTX 1060 at `c75845c` (fps one run), the HD 630
at `3a418d0` (phases) and `596d45f` (fps, one run). `main` / strips:

| GPU | N | camera | 1080p `frame!` ms | 540p `frame!` ms | 1080p video | 540p video | 1080p preview | 540p preview |
|---|---|---|---|---|---|---|---|---|
| M1 | 8 | audience | 12.4 / 13.3 | 9.4 / 9.9 | 127 / 95 | 173 / 136 | 54 / 55 | 69 / 66 |
| M1 | 64 | audience | 80 / 51 | 42 / 30 | 13.7 / 27.0 | 30 / 47 | 11.9 / 17.4 | 20.9 / 27.0 |
| M1 | 200 | audience | 260 / 156 | 141 / 94 | 4.3 / 9.3 | 9.3 / 16.3 | 3.8 / 5.8 | 6.6 / 8.7 |
| M1 | 8 | side | 40 / 21 | 25 / 16 | 28 / 80 | 46 / 96 | 22 / 41 | 32 / 46 |
| M1 | 64 | side | 204 / 91 | 122 / 68 | 5.3 / 16.8 | 9.3 / 23.9 | 4.7 / 10.4 | 7.4 / 15.0 |
| M1 | 200 | side | 540 / 231 | 327 / 169 | 1.9 / 6.6 | 3.5 / 8.6 | 1.8 / 4.0 | 2.7 / 5.3 |
| GTX 1060 | 8 | audience | 13.1 / 19.4 | 6.9 / 13.2 | 71 / 34 | 57 / 46 | 42 / 31 | 58 / 39 |
| GTX 1060 | 64 | audience | 71 / 59 | 42 / 43 | 20.5 / 18.2 | 25.4 / 22.4 | 11.0 / 12.0 | 15.5 / 15.5 |
| GTX 1060 | 200 | audience | 227 / 180 | 138 / 133 | 6.6 / 6.1 | 6.7 / 6.5 | 3.4 / 3.9 | 4.5 / 4.8 |
| GTX 1060 | 8 | side | 32 / 27 | 18 / 20 | 46 / 18 | 69 / 24 | 21.8 / 22.6 | 29 / 28 |
| GTX 1060 | 64 | side | 154 / 105 | 102 / 86 | 9.3 / 9.4 | 13.7 / 11.2 | 4.4 / 6.9 | 7.3 / 8.4 |
| GTX 1060 | 200 | side | 449 / 304 | 279 / 263 | 3.2 / 3.4 | 4.9 / 4.0 | 1.9 / 2.4 | 2.7 / 3.1 |
| HD 630 | 8 | audience | 40 / 41 | 18 / 22 | 31 / 32 | 69 / 40 | 19.3 / 19.1 | 38 / 30 |
| HD 630 | 64 | audience | 334 / 197 | 147 / 100 | 3.0 / 5.7 | 7.5 / 15.0 | 2.9 / 4.2 | 5.7 / 8.5 |
| HD 630 | 200 | audience | 1062 / 582 | 464 / 266 | 0.92 / 1.87 | 2.2 / 5.2 | 0.97 / 1.51 | 1.9 / 2.9 |
| HD 630 | 8 | side | 146 / 63 | 85 / 33 | 6.6 / 26.0 | 12.9 / 20.1 | 5.1 / 10.9 | 8.0 / 20.2 |
| HD 630 | 64 | side | 808 / 265 | 429 / 148 | 1.2 / 4.5 | 2.2 / 9.2 | 1.1 / 3.0 | 2.0 / 4.2 |
| HD 630 | 200 | side | 2258 / 755 | 1199 / 433 | - / - | 0.83 / 3.31 | 0.39 / 1.13 | 0.76 / 1.83 |

(The two `main` rounds here came out 20 to 30% slower than the same runs an
hour before, `main`'s N = 200 1080p 200 ms then; the strips' did too, and
the ratios held.)

- **The M1 and the HD 630**: 1.3 to 2.3 times the frames for big rigs (N =
  64, 200) from the audience, 1.8 to 4 from the side, and from the side
  even at N = 8 (1.4 to 4). The small rig from the audience costs a
  millisecond in `frame!` and a quarter of the pipelined video's 127 fps
  on the M1 (the CPU's share).
- **The GTX 1060** has a fast GPU behind a slow CPU: `frame!` 1.2 to 1.5
  times quicker for big rigs at 1080p, but `sim render`'s pipeline, where
  the CPU is already the limit (`steps-data` 89 ms at N = 200), goes 0.8
  to 1.06 times as fast for big rigs and half as fast at N = 8 (13k sweeps
  from the side; 0.73x after 150 frames, the JIT warm). The preview is 1.0
  to 1.6 times as fast from N = 64, 0.66 to 0.95 at N = 8.

### Quality and light

N = 32, 1920x1080 against `main`'s PNGs: from the audience mean
0.04 0.06 0.05 /255, 0.05% of pixels over 4/255, 0.002% over 16, the most
53; from the side 0.01 0.02 0.02, 0.08%, 0.005%, 42 (the half size's own
were 7.4% and 1.6% over 4/255). Off, both are `main`'s byte for byte.

Each projector's light alone, N = 32, 1080p, strips over `main`'s sweeps:
from the side all within 1.3%, from the audience 31 of 32 within 1.0% and
one cone 2.2% over. Against a reference with quads twice as wide (its
steps), `main`'s projectors come out 0.86 to 1.12 of it (the fans' still
beams lose most), the strips within a percent of `main`'s, and closer for
that cone (0.986 against 0.965). The strips keep the
tails between their sweeps that the sweeps' 2.5-sigma quads cut off: with
quads twice as wide, strips, sweeps and steps agree to 0.01% on the beam
crossing half a metre before the lens that is 2.2% brighter than its steps
with today's quads. `render-test`: `a-strip-is-its-sweeps-test` (a sweep in
even and lumpy haze, a sheet to and fro, a cone, both from in the haze
where the strips meet at the projector's point, nearly edge on, edge on,
half a metre before the lens, sweeping past the lens; at full size and
with the half size: within 2% of the sweeps, 2.5% of the steps, column by
column within 2%), `strips-and-the-rolling-shutter-test`,
`strips-with-the-haze-in-pieces-test` (within 2.5% of pieces alone), and
`the-physics-holds-in-strips-test` (the physics tests with strips on).

### Tried with it

- **Joining sheets seen edge on** (the planes turning less than a quarter
  of the beam's turn): a quarter left 64k sweeps unjoined from the side and
  twice the fragments (150M against 77M with none); with no limit a sheet
  coming at the camera was 61% too bright until the lines' distance was
  weighed in, and one sheet from the side 2.2% over even then. A twentieth.
- **Shorter strips** (half or a quarter of a radian of turn): no change in
  the light; what decides it is the density.
- **Packing the varyings**, a branch-free `part`: as above.

So the defaults: off in the renderer (frames as `main`'s), on in `sim
render` and `sim preview`, `--strips off` to go without: 1.3 to 4 times
the frames for big rigs on the M1 and the HD 630, the preview quicker on
the GTX 1060 from N = 64. Risks: the rolling shutter gets nothing yet (a
strip would need its rows' windows as the sweeps have them); the CPU's
share, which on a 4-core laptop with a fast GPU makes `sim render` slower
for small rigs; a strip takes its sweeps' light to be as bright along as
the one a pixel is in (haze, phase function), so a sheet nearly edge on
can be a percent or two off; a strip's sweeps are all at one size, so one
that's narrow at both ends goes to half size with the rest.

## All together

The branch `exp/all-perf`: `exp/pass-lists`, with `exp/tight-outlines`,
`exp/gather` and `exp/sheets` merged into it in that order (merge commits
`7084945`, `7c7f99c`, `aa0262d`). Every option off draws `main`'s frames
byte for byte, each option alone its own branch's, and they combine as
below (`render/renderer`'s docstring has the rules).

- **Pass lists and the compact kernel.** The compact kernel's module
  (`COMPACT` true) now makes all of `beams.wgsl`'s pipelines, the listed
  ones and the lists' compute passes too, so its lists sort as its own
  vertex shaders do; `vs_main_listed` widens its outline as `vs_main`
  does (`exp/tight-outlines` had changed `vs_main` alone). `cs_classify`'s
  tests use only the lines' ends, which the kernel doesn't change: with
  16 pieces the compact kernel listed is the compact kernel unlisted to
  the bit (`the-pass-lists-draw-what-the-passes-would-test` runs with both
  kernels; the N = 32 PNGs too).
- **The gather with the rest.** `render!` is one function for both
  methods. Gathered, the full size is drawn as scattered: in pieces and
  listed as asked, the fanning sweeps with it when in pieces, either
  kernel. At half size what the gather leaves (fanning, near the lens) is
  per pixel (`vs_rest`), so `:along-pieces-half` doesn't apply; when the
  fanning sweeps are at full size, the half size's Frame has mode 2 and
  `vs_rest` leaves them out. With no half size all that isn't gathered is
  per pixel, so neither pieces nor lists apply there. The compact kernel
  applies to all that's scattered (the gather's module is built per
  kernel); the gathered sweeps keep the gather's weighting across, the
  Gaussian at its 0.6 px floor over columns 1.67 sigmas or wider, which
  would blur the kernel's shape away anyway. A rolling shutter scatters,
  with the rest as asked. The gather's bindings in group 1 share numbers
  with the lists' in one module; naga takes it, as each entry point uses
  one set.
- **Strips with the rest.** `strip-runs` is now `strip-join`, one
  projector's, run in `projector-runs`' task right after that projector's
  runs (`runs/runs` gives each run's step count, `:counts`): the joins go
  across the cores with the runs, not as a pass after them, and the
  strips' own pool is gone. The output is `exp/sheets`' to the bit (its
  chunks were whole projectors already): N = 32 PNGs identical, both
  cameras, with and without 16 pieces, and with `--runs-in-frame`. Strips
  get their own pass lists when the steps' are made (`cs_classify` with
  flag 4 reads `strips` and `vs_strips`' test, a strip whole in one list;
  `vs_strips_listed`), the same frames as unlisted. With the compact kernel
  there are no strips (their closed form across is the Gaussian's; the
  sweeps are drawn as they are, `strips-and-the-compact-kernel-test`).
  Gathered, strips come first: they're drawn as scattered in their pass,
  and the gather has the steps they leave.

What applies with what:

| | pass lists | compact kernel | gather | strips |
|---|---|---|---|---|
| 16 pieces | yes (their point) | yes | full size only | strips per pixel, the rest in pieces |
| pass lists | | its own | full size only | their own lists |
| compact kernel | | | the scattered part | no strips |
| gather | | | | strips first, gather the rest |

### Correctness

Byte for byte (`pngdiff.clj`, N = 32, 1920x1080, both cameras, max 0):
everything off and `--along-pieces 16`, lists on and off, against `main`;
`--support-sigmas 2` with and without 16 pieces (and with `--strips`)
against `exp/tight-outlines`; `--method gather` against `exp/gather`;
`--strips`, with 16 pieces (lists on and off) and with `--runs-in-frame`,
against `exp/sheets`; the combinations listed against unlisted (gather,
K = 2, 16 pieces; strips, gather, 16 pieces).

The combinations against `main` (mean absolute difference per channel
/255; pixels over 4/255 and 16/255; the most; light B / A):

| | audience | side |
|---|---|---|
| 16 pieces (`main`'s `sim render`) | 0.47 0.42 0.57; 3.21%; 0.48%; 134; 0.996 | 0.07 0.06 0.07; 0.18%; 0.005%; 59; 1.002 |
| strips | 0.04 0.06 0.05; 0.05%; 0.002%; 53; 1.001 | 0.01 0.02 0.02; 0.08%; 0.005%; 42; 1.001 |
| strips, 16 pieces, against `main`'s 16 | 0.12 0.18 0.18; 0.45%; 0.005%; 73; 1.000 | 0.04 0.05 0.05; 0.15%; 0.009%; 43; 1.001 |
| K = 2, 16 pieces | 1.91 1.46 2.21; 17.5%; 4.35%; 197; 1.001 | 0.40 0.17 0.43; 3.49%; 0.54%; 200; 0.993 |
| gather | 0.24 0.32 0.26; 2.18%; 0.22%; 214; 1.002 | 0.12 0.13 0.10; 0.83%; 0.09%; 201; 1.000 |
| gather, 16 pieces | 0.56 0.53 0.61; 4.80%; 0.70%; 214; 0.996 | 0.14 0.14 0.12; 0.91%; 0.09%; 201; 1.001 |
| gather, K = 2 | 1.73 1.34 1.98; 16.0%; 3.83%; 214; 1.005 | 0.43 0.20 0.45; 3.74%; 0.59%; 202; 0.992 |
| gather, K = 2, 16 pieces | 1.92 1.46 2.18; 17.7%; 4.49%; 214; 1.000 | 0.43 0.20 0.45; 3.80%; 0.60%; 202; 0.993 |
| strips, gather | 0.15 0.21 0.17; 1.17%; 0.06%; 115; 1.002 | 0.05 0.05 0.04; 0.30%; 0.02%; 91; 1.001 |
| strips, gather, 16 pieces | 0.47 0.43 0.53; 3.82%; 0.54%; 135; 0.996 | 0.08 0.06 0.07; 0.39%; 0.03%; 91; 1.003 |

The differences add up about as each option's own do, and the light stays
within 0.8% of `main`'s. Against the per-pixel frame (`--lowres-sweep-px
0`), where `main` is 7.40% / 1.45% over 4 / 16 from the audience: strips
with 16 pieces 5.98% / 0.99%, the gather with K = 2 and 16 pieces 19.8% /
5.24%.

`render-test`: `the-pass-lists-draw-what-the-passes-would-test` with both
kernels and with strips; `the-gather-with-the-others-test` (the gather
with 16 pieces, K = 2, both, strips, strips and 16 pieces: against the
per-pixel shader with the same kernel within the gather's own 5 / 10 / 5%,
lists on and off to the bit, a sweep fanning across the lens drawn once,
at full size, as scattered in pieces; no half size: pieces don't apply; a
rolling shutter scattered with the rest as asked);
`strips-and-the-compact-kernel-test`; and every branch's own.

### Frames a second

`--frames 6 --warmup 3 --parallel` (video `--pipelined`), one stress run
(N, camera, both sizes, all three modes) a lock, the six in turn, two
rounds, best of two. Columns, left to right: `main`; `main` with 16 pieces
(its `sim render`); this branch with the renderer's defaults (lists on, no
pieces, no strips); strips and 16 pieces (`sim render` here); strips
(`sim preview` here); 16 pieces, K = 2 and the gather. The preview's
columns leave out `main`'s 16 pieces.

M1:

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 15.1 / 13.8 / 17.7 / 18.8 / 17.5 / 18.5 | 140 / 136 / 139 / 113 / 124 / 149 | 64.2 / 69.3 / 70.5 / 73.1 / 77.2 |
| 8 | audience | 540p | 7.51 / 8.79 / 7.04 / 9.01 / 8.08 / 6.56 | 203 / 204 / 214 / 188 / 202 / 233 | 105 / 117 / 121 / 123 / 114 |
| 64 | audience | 1080p | 69.0 / 67.3 / 61.0 / 49.5 / 50.8 / 48.9 | 18.1 / 17.5 / 18.1 / 27.5 / 29.8 / 24.4 | 14.3 / 16.2 / 20.6 / 22.1 / 19.8 |
| 64 | audience | 540p | 36.1 / 43.5 / 28.1 / 20.7 / 19.2 / 21.4 | 39.7 / 30.1 / 39.1 / 60.6 / 57.9 / 62.2 | 22.9 / 28.4 / 34.7 / 37.7 / 35.6 |
| 200 | audience | 1080p | 201 / 204 / 166 / 117 / 118 / 131 | 5.89 / 5.84 / 5.94 / 9.62 / 10.5 / 8.41 | 4.56 / 5.49 / 7.66 / 7.88 / 6.87 |
| 200 | audience | 540p | 119 / 138 / 85.3 / 68.2 / 62.7 / 63.9 | 12.2 / 9.67 / 12.8 / 20.3 / 21.8 / 19.7 | 7.31 / 9.53 / 13.1 / 13.0 / 12.2 |
| 8 | side | 1080p | 34.9 / 32.2 / 33.0 / 34.4 / 33.0 / 17.0 | 29.6 / 33.1 / 30.0 / 92.0 / 87.1 / 116 | 27.8 / 28.8 / 48.4 / 49.9 / 62.0 |
| 8 | side | 540p | 24.7 / 27.1 / 22.7 / 22.5 / 23.3 / 14.6 | 44.2 / 39.7 / 48.3 / 128 / 112 / 142 | 36.8 / 40.3 / 59.6 / 57.8 / 63.8 |
| 64 | side | 1080p | 179 / 164 / 160 / 64.8 / 68.5 / 57.8 | 5.79 / 6.42 / 5.77 / 21.5 / 19.4 / 22.8 | 5.36 / 5.89 / 15.2 / 14.6 / 15.9 |
| 64 | side | 540p | 104 / 120 / 97.0 / 37.1 / 39.6 / 43.2 | 10.2 / 8.95 / 10.0 / 35.2 / 34.5 / 28.0 | 8.37 / 9.98 / 22.3 / 20.6 / 18.6 |
| 200 | side | 1080p | 492 / 447 / 435 / 158 / 167 / 152 | 2.13 / 2.38 / 2.11 / 7.95 / 7.16 / 8.23 | 1.94 / 2.16 / 5.53 / 5.33 / 5.90 |
| 200 | side | 540p | 293 / 328 / 260 / 105 / 115 / 124 | 3.86 / 3.42 / 3.84 / 12.6 / 11.9 / 10.4 | 3.01 / 3.52 / 7.79 / 7.27 / 6.81 |

GTX 1060 (i7-7700HQ):

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 17.9 / 23.7 / 21.3 / 30.7 / 34.0 / 41.4 | 74.3 / 77.2 / 77.1 / 51.9 / 61.4 / 76.6 | 48.3 / 52.2 / 48.6 / 45.5 / 49.0 |
| 8 | audience | 540p | 6.80 / 7.91 / 8.41 / 14.3 / 14.6 / 7.71 | 110 / 114 / 116 / 111 / 91.0 / 119 | 78.8 / 77.9 / 92.1 / 74.6 / 80.8 |
| 64 | audience | 1080p | 72.5 / 69.3 / 49.2 / 116 / 127 / 53.9 | 20.5 / 21.6 / 24.1 / 21.1 / 19.5 / 25.8 | 12.0 / 15.4 / 16.9 / 17.2 / 15.6 |
| 64 | audience | 540p | 42.7 / 42.0 / 21.5 / 22.4 / 22.1 / 25.2 | 27.6 / 27.2 / 32.5 / 28.9 / 28.4 / 43.0 | 16.8 / 24.9 / 22.4 / 24.0 / 22.4 |
| 200 | audience | 1080p | 188 / 193 / 123 / 122 / 109 / 119 | 7.43 / 7.06 / 9.18 / 8.70 / 9.11 / 9.39 | 3.69 / 4.63 / 5.06 / 6.15 / 5.39 |
| 200 | audience | 540p | 126 / 127 / 63.3 / 74.6 / 68.6 / 66.4 | 8.19 / 8.83 / 10.5 / 10.2 / 10.0 / 10.9 | 5.43 / 8.08 / 8.48 / 8.67 / 7.96 |
| 8 | side | 1080p | 38.4 / 33.0 / 30.7 / 75.0 / 67.4 / 25.2 | 47.8 / 48.3 / 50.1 / 39.8 / 40.7 / 55.8 | 25.0 / 27.8 / 27.7 / 31.2 / 37.9 |
| 8 | side | 540p | 20.1 / 19.3 / 15.1 / 53.7 / 37.1 / 12.1 | 67.4 / 65.0 / 71.9 / 55.1 / 64.6 / 89.5 | 39.0 / 47.3 / 42.7 / 44.4 / 56.7 |
| 64 | side | 1080p | 159 / 148 / 119 / 90.9 / 80.4 / 65.4 | 9.99 / 10.7 / 10.5 / 13.1 / 13.8 / 22.6 | 4.74 / 6.26 / 9.88 / 10.5 / 11.3 |
| 64 | side | 540p | 98.8 / 96.4 / 67.4 / 49.4 / 45.1 / 40.9 | 13.5 / 15.1 / 17.8 / 16.3 / 17.2 / 30.3 | 7.87 / 8.95 / 12.2 / 13.3 / 14.3 |
| 200 | side | 1080p | 424 / 386 / 300 / 173 / 177 / 147 | 3.51 / 3.82 / 3.70 / 5.74 / 6.40 / 7.27 | 1.99 / 2.35 / 3.73 / 3.77 / 4.09 |
| 200 | side | 540p | 268 / 263 / 168 / 122 / 111 / 110 | 5.05 / 4.88 / 6.65 / 5.64 / 6.45 / 7.12 | 2.81 / 3.55 / 5.07 / 5.48 / 4.92 |

HD 630:

| N | camera | size | `frame!` ms | video fps | preview fps |
|---|---|---|---|---|---|
| 8 | audience | 1080p | 44.2 / 34.1 / 44.3 / 55.6 / 51.9 / 54.8 | 33.1 / 42.2 / 34.1 / 34.6 / 35.5 / 35.6 | 22.9 / 25.1 / 24.5 / 24.4 / 23.7 |
| 8 | audience | 540p | 15.5 / 15.0 / 16.4 / 22.7 / 24.5 / 18.2 | 89.1 / 99.6 / 97.2 / 82.0 / 81.8 / 89.2 | 46.4 / 54.9 / 49.0 / 49.7 / 48.4 |
| 64 | audience | 1080p | 273 / 214 / 251 / 243 / 205 / 209 | 3.89 / 5.57 / 3.93 / 5.32 / 5.93 / 5.40 | 3.43 / 3.72 / 4.56 / 4.52 / 4.18 |
| 64 | audience | 540p | 130 / 108 / 108 / 78.4 / 84.2 / 73.3 | 9.81 / 13.0 / 9.37 / 16.4 / 17.5 / 17.0 | 6.54 / 7.26 / 8.35 / 9.39 / 11.7 |
| 200 | audience | 1080p | 842 / 576 / 767 / 541 / 494 / 541 | 1.22 / 1.80 / 1.23 / 1.80 / 2.07 / 1.79 | 1.12 / 1.21 / 1.65 / 1.82 / 1.66 |
| 200 | audience | 540p | 391 / 308 / 328 / 214 / 203 / 202 | 2.96 / 4.17 / 3.08 / 5.56 / 5.80 / 5.39 | 2.21 / 2.42 / 3.24 / 3.28 / 3.14 |
| 8 | side | 1080p | 154 / 87.3 / 152 / 96.7 / 106 / 45.1 | 6.47 / 13.2 / 6.45 / 26.9 / 24.2 / 30.4 | 6.07 / 6.40 / 18.2 / 16.2 / 19.2 |
| 8 | side | 540p | 81.2 / 48.4 / 75.2 / 58.6 / 64.1 / 27.4 | 13.7 / 22.8 / 13.6 / 47.1 / 51.0 / 51.5 | 10.3 / 11.4 / 30.6 / 29.2 / 29.9 |
| 64 | side | 1080p | 782 / 419 / 741 / 220 / 352 / 189 | 1.25 / 2.60 / 1.25 / 5.54 / 4.84 / 6.38 | 1.24 / 1.30 / 3.51 / 3.52 / 3.85 |
| 64 | side | 540p | 409 / 243 / 370 / 123 / 130 / 132 | 2.54 / 4.65 / 2.56 / 12.7 / 11.5 / 10.3 | 2.21 / 2.44 / 5.82 / 6.01 / 6.22 |
| 200 | side | 1080p | 2075 / 1083 / 1961 / 556 / 628 / 472 | - / 0.95 / 0.46 / 2.02 / 1.72 / 2.20 | - / 0.49 / 1.45 / 1.31 / 1.79 |
| 200 | side | 540p | 1081 / 655 / 976 / 257 / 314 / 307 | - / 1.71 / 0.94 / 4.52 / 4.04 / 3.68 | - / 0.94 / 2.38 / 2.21 / 2.45 |

(The HD 630's `main` at N = 200 from the side loses the device in the
video, as before; the process ends, so no preview either. The M1 and the
laptop were shared with other work: cells move 10 to 20% between rounds,
N = 8 most.)

- **The M1**: strips with 16 pieces, `sim render`'s, 1.6 to 2.1x the
  video of `main`'s (16 pieces) from the audience at N = 64 and 200, 3.3
  to 3.9x from the side; the preview with strips 1.55 to 1.8x `main`'s
  from the audience, 2.4 to 2.75x from the side. The gather with K = 2 is as fast or a little faster from
  the side at 1080p (8.2 against 8.0 fps at N = 200), slower from the
  audience (8.4 against 9.6), for a much more changed image.
- **The GTX 1060**, a fast GPU behind a slow CPU: the gather with K = 2 and
  16 pieces is its best nearly everywhere (video 1.2 to 2.1x `main`'s 16
  pieces for N = 64 and 200; strips 0.98 to 1.5x), as it adds no CPU work;
  strips cost the CPU their joins. Strips are no longer slower than `main`
  for big rigs: `exp/sheets` alone had N = 200 from the audience at 6.1 fps
  against `main`'s 6.6, and half the frames at N = 8; now 8.7 against 7.1,
  and at N = 8 40 to 111 fps against `main`'s 48 to 110 (the rest is the
  JIT, below).
- **The HD 630**, shading-bound: strips with 16 pieces 1.0 to 1.35x the
  video of `main`'s 16 pieces from the audience for N = 64 and 200, 2.1 to
  2.7x from the side (1.4 to 5x `main`'s without); the gather with K = 2
  about the same, better from the side at 1080p, worse at 540p.
- **N = 8 with strips**: `frame!` here is the first frames of a fresh JVM,
  and the joins' code runs interpreted for the first 20 to 30 frames: on
  the i7 30 to 75 ms against 15 to 31 without strips. With `--warmup 30`,
  N = 8 from the side is 25.5 ms with strips against 28.7 without, the
  video 52.6 against 50.2 fps. A warm-up thread joining a synthetic cone
  at the renderer's start changed nothing measurable (HotSpot's compile
  queue, not the call count, sets when), nor did giving `projector-runs` a
  pool of its own (5 to 15% on the video at N = 8 in one batch, nothing in
  the next): both left out.

### Recommended defaults

- **`sim render`**: strips on and 16 pieces (as `exp/sheets` set it), the
  lists on, the Gaussian, scatter. The image is `main`'s 16 pieces' to
  0.45% of pixels over 4/255, and the video 1.6 to 3.9x `main`'s (16
  pieces) on the M1, 1.0 to 2.7x on the HD 630, 0.98 to 1.5x on the GTX
  1060 for big rigs. `--method gather --support-sigmas 2` is quicker on a
  fast GPU with a slow CPU (the GTX 1060: a further 1.07 to 1.85x) and
  from the side at 1080p, for a crisper, more changed image (17% of pixels
  over 4/255).
- **`sim preview`**: strips on, no pieces, the lists on (they don't apply
  without pieces), scatter: at 540p, the preview's size for a 1080p
  camera, the best or within 10% of it on all three GPUs, but for the HD
  630 at N = 64 from the audience and N = 200 from the side, where the
  gather with K = 2 is 1.25x and 1.11x.
- **The renderer's own defaults** stay off for strips, the compact kernel
  and the gather (`main`'s frames), the lists on.

### An edge-on sweep

A sweep whose beams all lie in one plane through the camera (a sheet seen
from within it) has the same e at every pixel of its line, and every
beam of it reaches each of them. `fs_main` took the light along from one
of its beams (where e crosses zero, or the middle when it doesn't move)
at that beam's nearest point to the ray, and the cap past its ends from
how far along it the nearest point was. For a ray all but along a beam
coming at the camera that point is just before the lens, or behind it
(where `s` is held at 1 cm): with e and past both near zero, the sweep
took the pixel to be on the beam there, a spike where the beams start,
38% more light than its steps at full size, 4x at half. The steps (each
drawn as a still beam) are the reference, and a still beam measures its
own distance from the ray at that point, which is metres off. So
(`beams.wgsl`):

- **`edge_past`**: where the still beam's own distance there is three
  sigmas or more beyond what the sweep's e and past make of it, that beam
  leaves the pixel as dark as its steps would (past is the rest of that
  distance). Closer than that it's `fs_main`'s own past: a sweep fanning
  out is a pixel or so off its linear e, and its steps agree with the
  linear e (a margin of one pixel lost 10% of a sweep across the lens).
- **`sweep_u`**: where the whole of the sweep (its shutter's part) is
  within a sigma or two of the pixel, every beam of it reaches it about
  as much, and the crossing means little: the light along is taken at
  the Gaussian's centroid over the sweep, the mean of the truncated
  normal (to second order in its width), which for light along changing
  linearly across the sweep is the integral itself. From 2 sigmas to 1
  the crossing goes over into the centroid; past 2 it's the crossing, as
  it was, and so it is for a sweep whose ends' lines are within 5% of the
  same distance from the camera (the light along goes as its inverse),
  nearly every sweep. A sweep coming at the camera past the lens at 0.25
  to 1 m, a degree off edge on (its beams' distances from the camera going
  4x across it), was 2% over its steps with the crossing, 0.9% with the
  centroid. The exact mean for every sweep within two sigmas cost the M1
  20% of a big rig's frame from the side.
- Only where the ray is within 0.1 of along the beam (sin alpha) or `s`
  is held is the still beam's distance looked at; elsewhere `edge_past`
  is two comparisons.

Both are in `fs_main` (full and half size, `vs_fans`, the listed draws,
the gather's `vs_rest`, both kernels, the compact one with its own sigma
floor and end cap) and `fs_pieces` (`sweep_u`; the pieces' along comes
from the lines' visible parts, so there's no spike to cap). Strips don't
join such sweeps (`strip-join`'s twentieth of a turn), so they're drawn
as sweeps, now right too.

`render-test/an-edge-on-sweep-is-its-steps-test`: sweeps edge on and 1
and 3 degrees off, crossing the view from 30 m and 7 m and coming at the
camera from 35 m (past the lens at 0.25 to 1 m) and 8 m, in even and lumpy
haze; at full size and half, per pixel and in 16 pieces, with the
Gaussian and the compact kernel (K = 2), and in strips with and without
pieces: all within 2% of their steps, all the light and in every 8-column
bin. Before, 60 of its 528 checks failed (+38% and +4x edge on, +9 to
+15% a degree or three off at full size). The worst left: +1.1% of the
light (half size, per pixel, coming at the camera from 35 m, 3 degrees
off), 1.1% of it in one bin (a degree off). The
per-pixel shader in `the-haze-in-pieces-is-the-haze-per-pixel-test` is
now within 0.1% of the steps for its sweep past the lens (it was 1.7% over
them), which leaves 8 pieces at half size 6% over it, as they always were
over the steps: that row takes 7%.

Frames (N = 32, 1080p, against `e3bc998`): mean absolute difference
/255, pixels changed at all, over 4/255 and over 16/255, the most:

| | audience | side |
|---|---|---|
| defaults | 0.01; 46.4k; 141; 25; 85 | 0.00; 1.7k; 0; 0; 1 |
| 16 pieces | 0.01; 46.7k; 87; 5; 33 | 0.00; 1.6k; 0; 0; 1 |
| strips | 0.01; 46.3k; 140; 25; 85 | 0.00; 1.7k; 0; 0; 2 |
| strips, 16 pieces | 0.01; 46.6k; 91; 5; 33 | 0.00; 1.6k; 0; 0; 2 |
| K = 2, 16 pieces | 0.01; 46.3k; 93; 6; 40 | 0.00; 1.6k; 0; 0; 1 |
| gather | 0.01; 33.4k; 142; 25; 84 | 0.00; 1.3k; 0; 0; 2 |
| per pixel at full size | 0.00; 17.2k; 43; 1; 27 | 0.00; 0.6k; 0; 0; 1 |

(Of 2.07M pixels.) The light is the same to 1e-4 in every one. Ordinary
sweeps aren't byte for byte: the pixels that change are near a
projector's point, where a sweep's whole width is under two sigmas, and
nearly all by a step of 8 bits; the few over 16/255 are at two
projectors' points from the audience. Against the frame's own steps (per
pixel, full size) the float image moves a little closer.

What it costs: `render/frame!`, 1080p, `--frames 6 --warmup 3 --parallel`,
`e3bc998` and this interleaved, one stress run a lock, best of two, ms
(before / after):

| N | camera | M1, defaults | M1, strips and 16 pieces | GTX 1060, defaults | GTX 1060, strips and 16 pieces |
|---|---|---|---|---|---|
| 64 | audience | 60.5 / 65.1 | 57.4 / 58.1 | 51.5 / 50.8 | 91.8 / 133 |
| 200 | audience | 167 / 180 | 123 / 122 | 121 / 120 | 110 / 114 |
| 64 | side | 165 / 169 | 67.7 / 67.9 | 113 / 112 | 83.3 / 77.5 |
| 200 | side | 453 / 486 | 159 / 156 | 287 / 287 | 157 / 161 |

Per pixel on the M1 (the renderer's defaults, and what `sim preview`'s
strips leave) 2 to 7.6% slower: fs_main is the M1's bound, and its sweeps
have a few more instructions. In pieces, and with strips (`sim render`'s),
and on the GTX 1060, within the runs' own spread (the GTX 1060's N = 64
with strips is the joins' JIT, 92 to 151 ms from round to round).

### Risks and what's left

- **An edge-on sweep's spike**: fixed (An edge-on sweep, above). What's
  left of a sweep against its steps is the half size's own error past the
  lens (+3.8% for the lumpy, forward-scattering sweep edge on past it at
  0.25 to 1 m, where `main` had +26%) and 8 pieces' (+6% for that sweep,
  as before: the noise and the forward lobe finer than a piece).
- **A rolling shutter** isn't drawn as strips or gathered: with one the
  renderer draws the sweeps as they are (scattered, at the sizes and in
  the pieces asked), whatever `:strips?` and `:method` say. Strips would
  need their rows' windows as the sweeps have them, the gather maps sliced
  by them.
- **Modules compiled apart**: gathered, the full size's sort (`vs_main`,
  or `cs_classify` with pieces) is the beams module's and `vs_rest` /
  `vs_splat`'s the gather's, so a sweep within an ulp of `:lowres-sweep-px`
  could be drawn twice or not at all, as in `exp/gather` alone; listed and
  unlisted came out identical in every test and PNG here.
- **The compact kernel has no strips** (a tapered kernel's closed form
  across a strip, with the parabola's moments, is what it would take).
- **The joins' JIT warm-up**: a few hundred ms over the first 30 frames of
  a small rig on a 4-core laptop.
- What each branch left stays left: the gather's per-tile projector
  lists, the pieces' outline worked out at every vertex.

## Recommended order

1. The encoder's preset (veryfast, or videotoolbox on macOS, slow as an
   option) and the read-back deadline (items 1, 9): small, and today the
   encoder holds every 1080p video to 13 fps.
2. Land the WIP (texture, unboxed and parallel CPU, merged still beams,
   short sweeps, one submit). It's the 10x.
3. The step estimate near the camera (item 6) and tighter quads (item 5):
   a correctness fix and two constants.
4. Read-back a frame behind (item 3).
5. Sheets from sample to sample (item 2), then in strips (item 4), with a
   test that a sheet's light equals its steps' within 2% (as the WIP's
   `:merge? false` comparison does), edge-on and near-camera cases among
   them. This is the next 2x to 8x, most for the side camera and big rigs.
6. The outline or expansion on the GPU (item 10), when the CPU shows.

## Exit criteria

Measured with `clj -M:mac-arm:sim:stress` on the M1, audience camera,
unless said:

- **Preview, 960x540**: N = 8 at 60 fps or more, N = 32 at 30, N = 64 at
  20, N = 128 at 10. (WIP: 124, 27, 14, 7.)
- **Video renderer, 1920x1080, frames thrown away**: N = 8 at 30 fps, N =
  64 at 10, N = 256 at 3; the side camera within 2x of the audience. (WIP:
  44, 3.5, 0.9; side 4x worse.)
- **Video end to end** with the default encoder: N = 8 at 1080p at 30 fps.
  (Today 13.9.)
- **No frame fails**: N = 256 at 1080p from either camera renders.
- **Light**: a sheet's (or sweep's) total light within 2% of its steps',
  and `clj -M:mac-arm:sim:gpu-test` passes.

## Reproducing

```bash
clj -M:mac-arm:sim:stress                                  # every N and size, all three modes (25 minutes or so as committed)
clj -M:mac-arm:sim:stress --n 64 --size 1920x1080 --modes phases --sheets
clj -M:mac-arm:sim:stress --n 8 --size 1920x1080 --modes video --ffmpeg
clj -M:mac-arm:sim:stress --n 8,64 --camera side --png target/stress
```

`--along-pieces K` works the haze out per vertex (Haze shading per vertex),
`--along-pieces-half K` gives the half size its own count and `--pass-lists
on|off` turns the pass lists on or off (Pass lists), `--runs-in-frame`
makes the runs with the steps,
`--sheets` adds the fragment estimate for one primitive a segment,
`--empty` the fixed cost, `--no-gpu` the CPU alone; `--parallel` expands the
projectors across cores (the WIP does it in `film/frame-at`).

The prototypes are on the local branch `perf-experiments` in the worktree
`/tmp/idn-perf` (not pushed, not for merging): `render/last-timings` (pass
timestamps, upload, map wait), the fragment counter (`--count`), the shader
variants (`--shader experiments/...`), `--noise-texture`, `--hdr
rgba16float`, `--sheet-render`, `--pipelined`, `--reference-cpu`. There,
`clj -M:mac-arm:sim:stress:prof ... --profile cpu` writes clj-async-profiler's
collapsed stacks. The raw outputs are in `/tmp/idn-perf/target/results`.
