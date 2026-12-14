# Step 16: frames in parallel

`sim render` spends a frame's time in three places: the scanners and the
steps on the CPU, the beam pass on the GPU, and the encoder in ffmpeg. This
plan is about which of those can run at once, and the short answer to
"render frames in parallel": **on one machine, very little, because the GPU
is one queue** — the wins are in the two stages that aren't the GPU, and in
splitting the show across processes or machines.

## What a frame costs (09-performance.md, the M1)

| N | 1080p CPU | 1080p GPU | frames/s, renderer | frames/s, video, x264 slow |
|---|---|---|---|---|
| 8 | 10 ms | 25 ms | 44 | 13.9 |
| 32 | 14 ms | 168 ms | 6.1 | — |
| 64 | 11 ms | 292 ms | 3.5 | — |

An empty frame (every projector dark) still costs 13 ms at 1080p, of which
7.6 ms is waiting for the read-back's `mapAsync`. The encoder alone manages
68 fps at 1080p (`veryfast`), 13 at `slow`; videotoolbox 115. So at N = 8
the renderer is the limit and at N = 8 on `slow` the encoder is. The two
overlap today only as far as ffmpeg's pipe buffers; past that the write
blocks and the render stops, because the write is in the render loop.

So at every N above, the GPU's beam pass is the frame, and it is already
the whole GPU. Two frames drawn "at once" on one device are two frames of
fragments on the same cores: the same total time, more memory.

## Why a time range is independent

Frames are not independent as *code*: `film/frame` carries each scanner's
state forward (which point it is drawing, where its galvos are). But that
state is a deterministic function of the event stream and the time —
`timeline/advance` is a pure loop over the events, and `track`'s galvo
filter sees the same samples in the same order however the calls are cut.
A film advanced straight to 10 s is therefore the film that played 0 to
10 s, to the bit. `--from` already relies on this: its first frame plays
the scanners from the start of the recording, discarding the samples, to
arrive at `from`.

That is what makes a time range a unit of work, and it is worth a test
before anything is built on it (below).

## The four ways to overlap work, best to worst

### 1. A writer thread (do this)

Today `render-video!` calls `(:write! w) frame` in the render loop: the
GPU sits idle while the frame is unpadded, encoded or handed to ffmpeg's
pipe. For PNGs that is `ImageIO`, a deflate over 8 MB, tens of
milliseconds a frame, entirely serial. For ffmpeg it is a pipe that
blocks when the encoder is slower than the renderer — and it usually is.

- A bounded queue (3 frames) between the render thread and a writer
  thread, the same shape as the producer future that already computes
  frame k+1 while the GPU draws k.
- The last frame and `:close!` go through the queue, so ffmpeg's exit code
  is still seen.
- Cost: 3 frames of RGBA in memory (25 MB at 1080p), a thread, and the
  order must be kept (the queue does that).
- Expected: PNG output approaches `max(render, encode)` instead of
  `render + encode` — the biggest single win here, and it makes the PNG
  path usable at 1080p. For ffmpeg it removes the stall when the encoder
  is the limit; it doesn't make the encoder faster (item 1 of
  09-performance.md is that lever).

### 2. Split the show across processes (do this, as a documented way)

`--from`/`--to` are already exact, so four terminals render four quarters
of a show at once and `ffmpeg -f concat` joins them:

```bash
for i in 0 1 2 3; do
  clj -M:<platform>:sim render --scene s.edn --recording r.idnrec \
      --from $((i*30)) --to $(((i+1)*30)) --out part$i.mp4 &
done; wait
printf "file 'part%d.mp4'\n" 0 1 2 3 > parts.txt
ffmpeg -f concat -safe 0 -i parts.txt -c copy show.mp4
```

- On one GPU: no gain (the same fragments, the same cores), and N
  processes fight over the cores the scanners use.
- On two GPUs, or two machines with the recording copied over: linear.
- Costs: each process reads the whole recording (`replay/events` has no
  cursor yet, 12-long-recordings.md) and re-plays the scanners from 0 to
  its `--from`, so a late chunk pays a one-off replay of everything
  before it.
- What's missing is only the write-up, a check that `--from`/`--to` tile
  without a gap or a repeat, and the seam test below. A `--split N` that
  starts the N processes itself is a convenience, not a requirement; it
  would have to know the JVM command line, which the uberjar makes
  possible.

### 3. Two frames in flight on the GPU (measure first)

`render/frame-pipelined!` already queues frame k's copy and `mapAsync`
immediately after its beam pass and then finishes frame k-1's map, so the
read-back's latency is one frame behind. What's left serial is the GPU
idling between the copy of k and the beam pass of k+1 while the CPU unpads
(1 to 5 ms) and writes. Deeper pipelining — two hdr/ldr/read-back sets,
frame k+1 submitted before frame k is finished — can only close that gap,
because WebGPU executes one queue in order: it cannot run two beam passes
at once.

- Where it could show: frames whose GPU work is under ~10 ms, where the
  fixed cost (13 ms, 7.6 of it the map) dominates — small scenes, small
  sizes, short renders that never fill the pipeline.
- Cost: a second set of textures (hdr 33 MB at 1080p, low 8, glow 4, ldr
  8, read-back 16), and `renderer` gaining a `:frames-in-flight` with the
  state per slot.
- Expect under 10% at 1080p once item 1 is in. Measure with
  `dev/stress.clj` before building it.

### 4. N renderers in one process (don't, yet)

Each `renderer` opens its own instance, adapter and device, its own
textures (~70 MB at 1080p), and compiles its own pipelines (hundreds of
milliseconds). On one GPU it buys nothing — the work is the same and the
queue was never the limit — and it makes the frame's cost less
predictable. It is only worth it with two GPUs (an eGPU, a Mac with two),
which is a different plan.

## Measuring

`dev/stress.clj` already has `--parallel` for the CPU half and a video
mode. Add `--writer N` (the writer thread's queue depth, 0 for today's
inline write) and report PNG and video fps in the same run. The numbers to
watch:

- 1080p PNG output, N = 8: should go from `render + encode` to about
  `max(render, encode)`; the encode side is the one to time first.
- 1080p x264 `veryfast`, N = 8: 44 fps is the render's own rate, so the
  writer can't help; `slow` at 13.9 is the encoder's and shouldn't get
  worse.
- 640x360, N = 8: the fixed cost is most of the frame; this is where
  item 3 would show.

## Tests

- **The writer changes nothing.** The same 10 frames rendered with the
  writer at depth 1 and at depth 3 are byte-identical PNGs, in the same
  order (`frame-000001.png` is frame 1), and the ffmpeg exit code is still
  seen when the encoder fails mid-stream (a bad `--crf`).
- **A time range is exact.** Render 2 s in one go, and as 0–1 s and 1–2 s
  in two calls: every frame of the second pair is byte-identical to the
  whole render's, including the first frame after the seam. This is the
  test that makes item 2 legitimate; if it fails, the cause is the
  galvos' carried state and the split is off the table.
- **No gaps, no repeats.** `--from`/`--to` tile a 2 s show into four
  0.5 s chunks: 60 frames at 30 fps, no duplicates, and the concatenated
  file is the same frame count as the whole render.
- **Bounded memory.** The writer's queue never holds more than its depth
  (a counter, not a heap measurement).

## Status

Not started.

## Done when

- 1080p PNG output renders at least twice as fast as today on the M1
  (the writer thread, measured with `dev/stress.clj`).
- `sim render --from/--to` in four processes produces the same frames as
  one process, and the README says so with the concat command.
- Deeper pipelining is either in with a measured gain over 10%, or written
  up here as measured and not worth it.
