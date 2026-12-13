# Step 3: record and replay

Record what every unit receives, and replay it into timed samples: for
each projector, which point the scanner draws at which instant.

## The recording file

`idn-mock.record`. Binary, big-endian, so a show of minutes stays small
(8 projectors at 30k points/s of 7-octet samples is about 2 MB/s).

```
"IDNREC01"                        8 octets, magic and version
u32 n, n octets of UTF-8 EDN      the header: {:units [{:name :host :port :services}]
                                               :started-ns <System/nanoTime at start>
                                               :started-at <ISO instant>}
records, until the end:
  u8  unit index                  into :units
  u64 ns                          System/nanoTime at arrival (the shared clock)
  u8  n, n octets                 the sender's address, as text
  u16 sender port
  u32 n, n octets                 the datagram
```

- What's recorded is exactly what the receiver puts in `:received`: the
  stream datagrams, not the Hello requests it answered.
- `receiver/start!` gets an `:on-datagram` option: `(fn [d])`, called on
  the receiver thread with `{:address :port :ns :bytes}` before decoding.
  The recorder's function only puts it on a queue; a writer thread drains
  the queue into a `BufferedOutputStream`, so a slow disk never delays the
  receiver (and its acknowledgements).
- `record/open!` takes the units and a path, and returns a recorder whose
  `:on-datagram` for unit i tags records with i. `record/close!` drains and
  flushes. A file cut short (the process killed) reads up to its last
  whole record.
- `record/read-file` returns the header and a lazy seq of records;
  `record/datagrams` the records of one unit as receiver datagrams.
- Command line: `--record FILE` on the mock, with any number of units.

## Replay: `idn-mock.sim.replay`

Each unit's datagrams through `wire/decode-step` in order, as the receiver
does, keeping each channel's routed service as `receiver/stream-update`
does (`:routed-service`, closes, link timeouts). Out come frame events per
fixture, a fixture being `[unit-name service-id]`:

```clojure
{:ns arrival :points [[x y r g b] ...] :duration-us d :once? bool :channel c}
```

and the times a fixture goes dark (its channel closed or timed out,
Hello §6.2.2, §7.2).

Several channels on one service (Stream §3.3 allows it, timing is
implementation dependent): v1 treats their frames as one sequence in
arrival order. A fixture goes dark only when no channel draws on it any
more; a channel routed to another service leaves its old one.

`replay/events` reads the whole recording into memory. For long shows the
renderer (step 6) wants a cursor that reads records as the render reaches
them: added there, with the same `step`.

## The scanner timeline: `idn-mock.sim.timeline`

A projector's scanner, per Stream §3.3 (Discrete Graphic Mode) and §6.2:

- Frames are drawn one after another. A frame that started is finished.
  When it finishes, the scanner takes the newest frame that has arrived by
  then; older ones waiting are dropped (overrun).
- No newer frame: repeat the last one, unless its Once bit is set; then go
  home (0, 0), dark, and wait for the next (§6.2, Once).
- Sample timing: the first sample is the start point, invisible, and isn't
  counted (§6.2, Duration): sample i of n (i >= 1) is drawn at
  `t0 + i * duration / (n - 1)`.
- Between the end of one frame and the start of the next (or of the same
  one repeated), when the points differ, the consumer inserts a hidden
  movement (§6.2). v1: a blanked move taking a fixed time, from the
  scene's `:scanner :blank-move-us` (default 100 us).
- An empty frame voids the frame buffer (§6.2): dark until the next.
- A dark fixture (closed, timed out) draws nothing.
- Latency: arrival plus the scene's `:latency-ms` (default 0) is when a
  frame becomes available, so a video can be shifted against its audio.

The API is pure and works on primitive arrays:

```clojure
(timeline/build frame-events opts)          ; one fixture's timeline
(timeline/samples tl t0-ns t1-ns)            ; {:t long[] :x :y :r :g :b double[]}
```

`samples` returns every sample drawn in `[t0, t1)` plus the last one
before `t0` (so the renderer can interpolate across the boundary). It's
the same function for replay and, in step 8, live: there the frame events
come from the units as they arrive.

## Tests (`test/`, no GPU)

- record: write and read back datagrams from three units; a truncated file
  reads its whole records; the writer thread keeps up with 8 units at 30k
  points/s on loopback (every datagram in the file).
- `--record` end to end: senders stream to two units, the file's records
  decode to the same frames as the receivers' `:streams` saw.
- timeline, each rule from §3.3 and §6.2 with literal frames: sample times
  for n samples and a duration; repeat; Once then home; overrun drops;
  the frame in progress finishes; empty frame; hidden move inserted only
  when end and start differ; dark after close.
- replay: the fixture's service follows its channel's routing.

## Status

Done: `idn-mock.record`, `--record`, `idn-mock.sim.replay`,
`idn-mock.sim.timeline`, with `record-test` and `sim.timeline-test`.
Segments take the colour of the sample they end at (Stream §6.2: the
samples after the start point are the segments' vertices and draw
attributes); the timeline gives the samples, the renderer the segments.

## Done when

A recording made with `--record` from laser-show's driver on two units
replays into timelines whose sample times match the frames' durations, and
the tests above pass.
