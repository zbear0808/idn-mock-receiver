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
