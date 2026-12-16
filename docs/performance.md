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
  datagram. It is a queue now.
- **The viewer's watch**, run on the receiving thread on every frame,
  walks the streams' keys instead of merging the two maps.
- **The guide's kind** reads its points in a loop and has a 4 MB socket
  buffer: add-on authors copy it.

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
