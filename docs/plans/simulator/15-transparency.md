# Step 15: transparent video

`sim render --alpha` writes frames with an alpha channel, so a show can be
composited over footage instead of playing on black: ProRes 4444 in `.mov`
for an editor, VP9 in `.webm` for the web, PNGs without ffmpeg.

## What alpha means here

The renderer adds light. The float image holds what the haze scatters
towards the camera and nothing else (the scene has no floor, no set, no
ambient), so a pixel's "coverage" is a choice, not a measurement. The rule:

- `a = max(r, g, b)` of the tone-mapped pixel, after the grain and the
  dither, clamped to 0..1.
- **premultiplied**: `(r, g, b, a)` — exactly what the frame is over black.
- **straight**: `(r/a, g/a, b/a, a)` — what an editor that assumes
  unassociated alpha (Premiere, Resolve, After Effects) and PNG want;
  zero where `a` is zero.

`a` being the largest channel is what makes straight alpha safe at 8 bits:
one channel is always 255, and the division only brightens the others, so
the dark haze keeps its precision. And both forms composite back to
today's frame exactly: premultiplied over black is `(r, g, b)`; straight
over black is `(r/a)·a = r`. That is the test, and it is bit-exact, not
approximate.

The alternative, `a = 1 - exp(-L)` for L the light's luminance (the share
of light a thin slab would block), is the physical coverage: a beam's core
saturates and its haze doesn't. It also composites correctly over black,
but it doesn't keep the invariant above, so it's noted and not built.

**Light adds.** Compositing a transparent laser frame with an editor's
normal "over" replaces the background where the beam is — right for a beam
seen against a subject, wrong for a beam lighting one. For the additive
look, composite with Add or Screen (premultiplied), or use the frame as a
light pass. The usage text and the README say so.

## Options

```
--alpha MODE         off (default), premultiplied, or straight
--grain N            overrides the camera's grain (0 for compositing: the
                     grain belongs to the comp, not the laser)
--encoder E          as before, plus prores4444, vp9-alpha, qtrle, png-alpha
```

With `--alpha` and no `--encoder`, the extension picks one: `.mov` is
prores4444, `.webm` is vp9-alpha, a directory is PNGs (straight), and
`.mp4` is an error that suggests `.mov` or `.webm` (H.264 has no alpha).
An explicit `--encoder` wins over the extension.

**Off is the default, and a render without `--alpha` doesn't change**: the
same encoder, the same `-pix_fmt yuv420p`, the same RGB pixels, the same
file. Transparency is asked for, never inferred from the extension or the
container — `--out show.mov` is still x264, and `--out frames/` is still
opaque RGB PNGs.

## `idn-mock.sim.render` and `tonemap.wgsl`

- `fs_main` returns `vec4f(rgb, a)` with `a` as above, from the rgb it has
  already clamped, so the grain and the dither are in it and the invariant
  holds. A `Params.alpha` float (0 off, 1 premultiplied, 2 straight) joins
  the four in the params buffer: 16 octets become 32 (uniform buffers align
  to 16 anyway).
- `renderer` takes `:alpha` (:premultiplied, :straight, nil), and a job
  overrides it, as the other drawing options do. nil writes 1, as today.
- The preview keeps nil. Its `WritableImage` is already
  `ByteBgraPreInstance`, so a window would show it, but there is nothing
  behind the window to composite over.
- `read-ldr` and the read-back buffers don't change: 4 octets a pixel
  either way, and `:rgba8unorm` has had the channel all along.

## `idn-mock.sim.video`

- `encoders` entries gain `:alpha?` and their own output `-pix_fmt`:
  - `:prores4444` — `-c:v prores_ks -profile:v 4 -pix_fmt yuva444p10le`
    (4:4:4, 10 bits, every editor reads it; `.mov`).
  - `:vp9-alpha` — `-c:v libvpx-vp9 -pix_fmt yuva420p -auto-alt-ref 0
    -b:v 0 -crf N` (`.webm`; 4:2:0, so thin beams lose chroma).
  - `:qtrle` — `-c:v qtrle -pix_fmt argb` (lossless, large).
  - `:png-alpha` — `-c:v png -pix_fmt rgba` (lossless, large).
- The input stays `-f rawvideo -pix_fmt rgba`: four channels were always
  there, three of them used.
- An alpha encoder with `:alpha` off, or `--alpha` with an encoder that
  can't (`:x264`, `:videotoolbox`), is an error naming the ones that can.
- The PNG path writes `TYPE_INT_ARGB` instead of `TYPE_INT_RGB` **only with
  `:alpha`**; without it the files are exactly what they are today. With
  it, the printed ffmpeg command carries the alpha arguments.
- Which encoders this ffmpeg has is read once from `ffmpeg -hide_banner
  -encoders` (the same place `ffmpeg-available?` looks), so a build
  without `prores_ks` says so instead of failing in the middle of a render.
- HD output gets `-colorspace bt709 -color_primaries bt709 -color_trc
  bt709` so the editor's RGB→YUV matches ours.

## `idn-mock.sim.main`

`--alpha` and `--grain` in `parse-args` and the usage text, and `--alpha`
in `render-video!`'s job/encoder selection.

## Tests

`gpu-test/idn_mock/sim/alpha_test.clj` (a real GPU; skipped with a message
when an encoder isn't in this ffmpeg):

- **The invariant.** One recording, two scenes: premultiplied alpha and
  opaque. The RGB octets are identical, and `a` is `max(r, g, b)` at every
  pixel (a handful sampled in the beam, the haze and the corner).
- **Straight.** `round(straight · a)` equals premultiplied within one step
  at every pixel, and one channel is 255 wherever `a` is.
- **The corner is empty.** A pixel away from every beam is
  `(0, 0, 0, 0)`.
- **PNG.** The file reads back as `TYPE_INT_ARGB`; the corner pixel is
  `0x00000000`, a beam pixel isn't.
- **ProRes 4444.** `ffprobe -show_streams` says `pix_fmt=yuva444p10le`, the
  frame count matches, and decoding to `rgba` gives a nonzero alpha in the
  beam.
- **VP9.** `ffprobe` reports the alpha mode for `.webm`, when libvpx has it.
- **The guards.** `--alpha` with `:x264` throws and names `:prores4444`;
  `--out x.mp4 --alpha` with no `--encoder` throws and suggests `.mov`.
- **Off changes nothing.** With no `:alpha`, `ffmpeg-args` is the
  argument list it is today (`yuv420p`, no alpha encoder), and the PNGs
  have no alpha channel (`getColorModel().hasAlpha` is false).
- `video/ffmpeg-args` for each encoder, with no GPU needed, in `gpu-test/`
  beside the existing video tests.

## Status

Not started.

## Done when

A minute of a recording of two units renders to a ProRes 4444 `.mov` that
Resolve opens with the show over a test image and the haze's faint light
still there, `ffprobe` says `yuva444p10le`, a render without `--alpha` is
the same as before, and the tests pass.
