# Performance: the mock's own latency

What the mock adds between a datagram arriving and its frame in a unit's
`:streams` (what the window draws) and in the live preview, for the
built-in IDN kind and for an add-on's (the guide's §7 toy). The rules
that keep it low are in [ADDONS.md §8](ADDONS.md#8-performance) and
AGENTS.md.

## Measuring

```bash
clj -M:<platform>:latency [--seconds S] [--points N]     # dev/latency.clj
```

One unit at a time on loopback, recording and live feed on, as `sim
preview --record` runs them. Ping: one frame in flight, sent and waited
for, so the times are the mock's path plus a loopback datagram. Blast:
frames as fast as one sender thread can, for the frames a second the unit
takes, and the bytes each of the mock's threads allocates per frame (CPU
time and allocation are the steady numbers; wall-clock tails depend on the
machine).

## Results

Apple M1 (4 performance and 4 efficiency cores), macOS 27.2.1, OpenJDK
25.0.5, 200-point frames, 5 s. The machine was shared (load average 6 to
7 on 8 cores): before and after were run one after the other, and their
p99s mostly measure the scheduler.

| | Before (`1ab9dad`) | After |
|---|---|---|
| IDN: datagram → `:streams`, p50 / p99 | 163 / 905 µs | 95 / 611 µs |
| IDN: datagram → live feed, p50 / p99 | 186 / 1570 µs | 173 / 861 µs |
| IDN: frames a second one unit takes | 4,455 | 7,783 |
| IDN: bytes a frame, receiving thread / live thread | 328 / 324 KB | 114 / 111 KB |
| IDN: decode and points, CPU a frame (`wire/decode-step` + `wire/points`) | 90 µs, 350 KB | 36 µs, 138 KB |
| Add-on kind (§7): datagram → `:streams`, p50 / p99 | 107 / 454 µs | 36 / 132 µs |
| Add-on kind: datagram → live feed, p50 / p99 | 127 / 621 µs | 43 / 170 µs |
| Add-on kind: frames a second | 4,472 | 13,950 |
| Add-on kind: bytes a frame, receiving thread | 452 KB | 48 KB |

A loopback datagram itself takes 20 to 30 µs here, so the add-on kind's
path is now mostly the network stack.

## What changed, and why

- **IDN samples are read with primitives.** A tag array's layout is
  compiled once into arrays (`wire/plan`, cached per tag array, as a sender
  repeats its configuration), and each sample is read into one scratch
  array. `read-value`'s loop was the value of a `let`, which Clojure
  compiles to a function that boxes its result, once per field of every
  sample. `points` is a loop.
- **The live preview has a thread per unit.** One thread decoded every
  unit's records again, so a busy unit, or a slow kind, delayed the others,
  and three busy units saturated it. Units whose kind has no `:replay`, or
  threw, stop queueing.
- **The live preview wakes when a kind says.** A kind's replay may give
  `:due`, when its `:idle` next has something to do (a FIFO running dry);
  the unit's thread waits until then, in halves, since macOS wakes a timed
  wait up to half its length late. Before, a kind's output that changed
  between records reached the preview at its next 100 ms tick.
- **The app keeps 64 datagrams, not all of them.** A receiver without
  `:keep` holds every datagram for the queries tests make; the app and
  `sim preview` held a whole show's (about 2 MB a second for eight
  projectors) for nothing, and `:keep`'s cut copied the vector on every
  datagram. It was a queue, then a vector again, as laser-idn-project's
  `output_watch` subvecs it: a subvec of the last n, copied into a fresh
  vector once n have been cut, so the cost is O(1) amortized and the
  dropped datagrams can still be collected.
- **The viewer's watch**, run on the receiving thread on every frame,
  walks the streams' keys instead of merging the two maps.
- **The guide's kind** reads its points in a loop and has a 4 MB socket
  buffer: add-on authors copy it.

## Decoding straight into points

Later (`c9bc624`): the receiving path (decode-step's `:samples? false`, used
by the receiver and `sim.replay`) builds each LaserPoint from the sample's
octets, with 8-bit colours from a table of boxed fractions, instead of a raw
`[x y r g b]` vector of boxed longs that `points` then converted. The
queries, `check` and the reference tests still get raw `:samples`. And
`u8`'s index was an unhinted parameter: passing it a primitive boxed a Long
for every octet of every sample, which `*warn-on-boxed*` doesn't report.

Same machine, load 2 to 3, alternating with the commit before:

| 200-sample frame | Before | After |
|---|---|---|
| Decode and points, CPU | 35.7 µs | 21.3 µs |
| Decode and points, allocated | 138 KB | 50 KB |
| Receiving thread, allocated a frame | 114 KB | 57 KB |
| Datagram → `:streams`, p50 / p99.9 | 85 µs / 3.8–8 ms | 68 µs / 0.6–2.5 ms |
| Frames a second one unit takes | 9.5–11k | 12–13k |

What allocation is left on the receiving path is the points themselves:
per point its vector, the vector's array and two boxed doubles (x, y).

### Tried, not kept: boxed x and y from tables

Every 16-bit X or Y as a `Double` built once (a 65,536-entry table, about
1.5 MB), so a point allocates only its vector and array. Over 200,000
200-sample frames, with the newest 8 frames' points kept live as `:streams`
keeps them:

| | Without | With |
|---|---|---|
| Decode and points, CPU | 21.2–22.1 µs | 21.1–21.5 µs |
| Allocated a frame | 50 KB | 41 KB |
| Young collections / time in them | 29–30 / 24–28 ms | 22 / 20–23 ms |

No faster (a table lookup costs about what boxing does, and can miss the
cache), 19% less allocation, a quarter fewer 1 ms collections: about 0.02 µs
a frame. Not worth 1.5 MB of heap and the code. The add-on's FB4 decoder
measured the same (no faster, 26% less allocation).

## Boxing that warns nothing

Later, after laser-idn-project's round (its `plans/perf-research/`): every
file in `src/` and `gpu/` sets `*unchecked-math* :warn-on-boxed` as well as
`*warn-on-reflection*`, and `clj -M:<platform>:sim:reflection` fails on a
warning. That found about 160 boxed operations, almost all in the
simulator's geometry and none on the receiving path. The receiving path's
were ones no warning reports, which an allocation profile of the decoder
(the `:perf` alias's clj-async-profiler) showed and clj-java-decompiler
explained:

- `bit-test` has no inline form, so `read-value` boxed every field of every
  sample to test its sign bit: `wire/bit?` does it with `bit-and`.
- `(< -1 slot 2)` in `read-sample!` is the variadic arity: an `ArraySeq`, an
  `Object[]` and a boxed slot per field. Half the decoder's garbage.

The check now refuses both forms anywhere in `src/` and `gpu/`.

The allocation scorecard (`idn-mock.scorecard-test`) counts the bytes each
hot path allocates a call, in a JVM with escape analysis off, where every
run counts the same; the latency run's per-thread bytes are with it on.

| 200-sample frame, every one with its configuration | Before | After |
|---|---|---|
| Scorecard `idn-decode` (escape analysis off) | 115,946 B | 50,346 B |
| Scorecard `idn-receive`, `idn-ack`, `idn-replay` | 117–119 KB | 52–53 KB |
| Decode, CPU a frame (escape analysis on; two runs each, alternating) | 21.2–21.4 µs | 19.6–19.9 µs |
| Decode, allocated a frame (escape analysis on) | 50.1 KB | 50.1 KB |

With escape analysis on, the JIT had already removed those boxes once
`read-value` was inlined: the gain at run time is CPU, 7%, not garbage. The
scorecard's counts don't depend on what the JIT inlines, which is why it
counts with escape analysis off.


### A message's fixed cost

Then the maps every channel message builds, whatever its samples:
`process-message` merged a `select-keys` of the message's headers, and
`into` four problem lists through a `concat` when, for a sender that keeps
the rules, all four are empty; `frame` merged a `dissoc` of the decoded
frame; `route`, on every message with a configuration, built a set of the
layout's field names, which `layout-of` now works out once per tag array.
What they put in a message is the same, key for key.

| 200-sample frame, every one with its configuration | Before | After |
|---|---|---|
| Scorecard `idn-decode` | 50,346 B | 45,474 B |
| Scorecard `idn-receive`, `idn-ack`, `idn-replay` | 52–53 KB | 47–48 KB |
| Decode, CPU a frame (escape analysis on) | 19.6–19.9 µs | 18.6–18.7 µs |
| Decode, allocated a frame (escape analysis on) | 50.1 KB | 45.4–45.5 KB |

laser-show sends its configuration every 200 ms, not with every frame, so
`route`'s share is smaller for it than here.

## JVM flags

laser-show ships `-XX:+UseZGC -XX:+UseCompactObjectHeaders
-XX:CompileThresholdScaling=0.1` (its `docs/PROFILING.md`). The mock ran
on the defaults. `clj -M:mac-arm:latency`, 5 s, the same tree, twice each
in turn (load 1.7 to 7):

| | G1 (default) | G1, compact headers, earlier JIT | ZGC, compact headers, earlier JIT |
|---|---|---|---|
| IDN: datagram → `:streams`, p50 / p99 / p99.9 | 82–85 / 148–173 / 320–373 µs | 80–81 / 108–111 / 141–154 µs | 62–85 / 104–115 / 175–222 µs |
| IDN: frames a second | 15.9–17.3k | 16.7–17.2k | 8.1–9.2k |
| IDN: receiving thread, bytes a frame | 53.0 KB | 47.3 KB | 64.7 KB |
| Add-on kind: frames a second | 12.6–13.2k | 19.4k | 4.8–5.0k |
| Add-on kind: receiving thread, bytes a frame | 48.0 KB | 38.1 KB | 46.5 KB |

Compact object headers (JDK 25) make a point's vector, its array and its
boxed doubles 8 bytes smaller each, a fifth of the add-on kind's garbage.
ZGC cost the mock half its throughput, more on the add-on kind: its load
barriers on a path that only allocates and reads small objects, and its
concurrent threads beside the sender's. Its p99.9 is no better than G1's
here, and the mock usually shares a machine with the sender. So the mock
shipped G1 with the other two flags (deps.edn `:run`, `:sim`, `:latency`,
build.yml's installers), until the next section; the scorecard counts
with compact headers.

| Scorecard | Before | After |
|---|---|---|
| `idn-decode` | 45,474 B | 40,065 B |
| `idn-receive`, `idn-ack`, `idn-replay` | 47–48 KB | 41–43 KB |
| `toy-receive`, `toy-replay` | 42.9, 42.2 KB | 33.1, 32.4 KB |

## ZGC after all

The runs above were too short to catch what a G1 pause does to a show: a
frame that comes during one is late by what is left of it. `clj
-M:linux:buffer-bench --seconds 900` on an i7-7700HQ (Linux, JDK 25, 500
points, sender and receiver in one JVM, each frame rate for 15 minutes, no
frame lost), one run each, with the other two flags on both:

| | G1 | ZGC |
|---|---|---|
| Latest frame at 30 / 60 / 120 fps | 20.2 / 9.1 / 9.1 ms | 3.7 / 5.5 / 6.0 ms |
| 99.9% of frames within | 1.0 / 1.1 / 1.1 ms | 1.0 / 0.8 / 0.9 ms |
| Longest pause | 22.9 ms | 1.8 ms |
| Times a 5 ms buffer ran dry in 45 minutes | 3 | 1 |

The 15 worst G1 spikes looked up in its log were each within 0.06 s of a
pause, and about as long. On the M1, 5 minutes each at 60 and 120 fps, it
was mixed: the latest frame 32.3 and 21.7 ms with G1, 17.3 and 23.1 with
ZGC, whose longest pause there was 0.08 ms. What is left is the sender's
sleep waking late, which no collector changes.

It costs throughput and memory. `:latency --buffer 20` on the M1, twice
each: 16.0 and 17.4k frames a second with G1, 9.4 and 10.0k with ZGC; the
slowest of 5,000 frames 12 to 13 ms with G1, 0.6 to 1.3 with ZGC. On the i7: 10.7 and 10.4k frames a second
with G1, 6.3 and 5.3k with ZGC; the slowest frame 26 to 28 ms with G1, 3.6
and 14.9 with ZGC, but the p99 0.2 to 0.3 ms with G1 and 1.1 to 1.2 with ZGC,
when frames come back to back. Two units
receiving the demo show for a minute held 305 MB with G1 and 991 with ZGC.
A channel at 120 fps is 1 to 2% of what a unit takes with ZGC, so pauses
matter more than the most it can take. `:run`, `:latency`, `:buffer-bench`
and the installers use ZGC, and so does `:sim` (The simulator's collector,
below). `java -jar` takes the JVM's defaults; add the flags to it.

## End to end

`dev/e2e/run.sh` runs laser-show and `sim preview` on one machine and says
where a frame's time went, from the show clock's tick to the GPU having it.
Both programs write Flight Recorder events (`idn-mock.trace`; laser-show's
`docs/PROFILING.md`), and the JVMs' own garbage collection is in the same
files, so each late moment is named with what was going on, and with how
often that would be so by chance.

```bash
dev/e2e/run.sh before --latency-ms 30 --seconds 3600   # run, record, report
dev/e2e/run.sh after  --latency-ms 30 --seconds 3600 --sim-opts "-J-XX:-UseZGC -J-XX:+UseG1GC"
dev/e2e/run.sh compare before after
```

A run's recordings, `run.edn` (commits, machine, load) and `summary.edn` are
in `target/e2e/TAG/`. The report joins a packet to its arrival by its ports
and sequence number, and drops nothing silently: lost frames, and those
replaced before they were scanned, are counted. A frame is late when the
scan it could have been in had begun. The report (`e2e.report`)
against the probes it replaced, over the same 60 s with 4 lasers on an M1:
14,242 frames drawn in both (of 14,252 and 14,260 counted as sent), the total's p50 68.68 ms in both, p99 84.83 in both.

Not in it: the network (both run on one machine), the wait of up to 16.7 ms
from a press to the next tick, and the screen after the window has the image.

Linux, i7-7700HQ (4C/8T), GTX 1060, JDK 27.0.1.1, the machine's Docker
services running, the default show's first cue (260 points), 4 lasers. An
hour at `--latency-ms 15`, laser-show `65e64993`, the mock `sim` on ZGC:

| Tick to GPU, ms | Mean | p50 | p99 | Most |
|---|---|---|---|---|
| laser-show: tick → arrival | 1.2 | | | |
| Queue and decode | 0.4 | 0.3 | 1.7 | 17.3 |
| Wait for the render loop | 8.2 | 8.2 | 16.6 | 71.1 |
| Held in the scanner (`--latency-ms`) | 19.6 | 16.8 | 33.7 | 74.9 |
| Beam geometry, upload, submit | 7.6 | | | |
| Total | 36.9 | 36.9 | 53.0 | 119.7 |

At `--latency-ms 50` the total's p50 is 72 to 73 ms.

### The simulator's collector

`sim` ran on G1, and G1's pauses were what used up the preview's buffer.
Four arms, 15 min each at `--latency-ms 50`, run twice in the order 1 2 3 4
4 3 2 1:

| | G1 (as it was) | G1, 8 MB regions | G1, three frame arrays reused | ZGC |
|---|---|---|---|---|
| Most of the buffer used, ms | 22.6, 20.2 | 13.9, 15.0 | 24.2, 14.8 | 11.8, 12.0 |
| Frames that used over 8 ms | 118, 112 | 89, 67 | 44, 60 | 14, 5 |
| Moments over 8 ms, and with a pause | 44 (40), 46 (40) | 41 (33), 32 (20) | 24 (13), 31 (24) | 11 (0), 5 (0) |
| … a pause by chance | 1.4, 1.6 | 2.7, 1.9 | 2.1, 2.5 | |
| Pauses, p50 / most, ms | 3.8 / 21.0 | 2.9 / 10.5 | 2.7 / 12.9 | 0.02 / 0.09 |
| Total, p50 / p99, ms | 73 / 89 | 73 / 89 | 73 / 89 | 73 / 88 |

So `sim` is on ZGC (deps.edn). The reused arrays went: more code for less.
ZGC costs `sim render` nothing at 8 projectors (39 to 43 fps against 34 to
45, `stress --modes video --parallel --strips`, 1080p, three runs each) and
about 11% at 64 (16.2 against 14.4 fps). For a long render of a big rig, add
`-J-XX:-UseZGC -J-XX:+UseG1GC`. The mock itself (`:run`), whose window
has the same 3D view, is on ZGC too (above).

### How small the buffer can be

The hour at 15 ms, 863,771 frames: none came too late for its scan. One
used more than 15 ms (17.7), two more than 12, 32 more than 8. All but one
of the 26 moments over 8 ms had a late decode, none a pause. So 15 ms works
on that machine, and 20 leaves a little over the most seen. A heavier show,
a busier machine or a real network may need more: the preview's status line
says how much was left in the last minute.

What no buffer covers, in that hour: 230 packets late by a frame or more,
the longest gap 99 ms, 18 of the 50 such moments with the show clock's tick
itself late and none with a pause in laser-show; and 1,923 images missed of
some 214,000, for reasons the report can't name yet.

An earlier version of this section said 30 ms, and blamed G1's humongous
allocations. Those measurements kept their samples in 256 MB of live arrays
in the simulator's own heap, which is what kept G1 marking. Its pauses used
up the buffer without them too, as the table has it.

## Left alone

- Points are vectors of boxed doubles, `[[x y r g b] …]`: about 200 bytes
  a point, the contract's shape, which the viewer and the simulator read.
  A primitive layout would change the add-on contract and every reader of
  it, for a cost the young generation collects cheaply.
- A channel message's fixed cost (about 12 µs and 28 KB: its maps of
  sender and channel state) is per message, not per sample.
- A live queue is unbounded: a stateful stream can't drop records without
  breaking its decode, so a unit that can't keep up falls behind in the
  preview, never in `:streams`.
