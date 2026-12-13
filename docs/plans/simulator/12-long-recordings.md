# Step 12: long recordings

`replay/events` reads a whole recording into memory: every frame's points
as vectors of five boxed doubles, about 100 octets a point. A show of 8
projectors at 30k points a second is 24 MB of events a second, so a ten
minute show doesn't fit. And `sim render --from 300` decodes the 300
seconds before it, then keeps them.

## A cursor over the recording

`idn-mock.sim.replay`:

```clojure
(replay/cursor path)            ; reads the header; a Closeable
(replay/events-until! c ns)     ; the events of records with arrival < ns, in order
(replay/exhausted? c)
```

- It wraps `record/reader`: one record at a time, per unit `replay/step`
  states, as `replay/events` does now (which becomes the cursor read to
  the end).
- Records are in the order the writer thread got them: one unit's are in
  arrival order, but two units' can be out of order by up to how long the
  queue held them (microseconds, a few milliseconds when the disk
  stalled). `events-until!` reads ahead to the first record at or after
  ns + 50 ms and keeps those past ns for the next call, so no unit's event
  comes after one from a later window.
- The end of the recording: `finish` for every unit, once.

## Feeding the film as it goes

`film/feed` already appends events to the tracks. `sim render` asks the
cursor, before frame k, for events up to frame k's window end plus the
largest projector latency plus the track's lookahead (1 s), and feeds
them; the timelines' queues then hold about a second of frames, not the
show.

The events themselves get smaller: `:points` as the timeline's `double[]`
of five a point (it makes that from the vectors in `feed` today), made in
`replay/step` from `wire/points` directly. A point is then 40 octets.

## `--from`

Decoding has to start at the beginning: a frame needs its channel's
configuration, which may have come once, long before (Stream §2.2 has it
resent every 200 ms on unreliable links, so in practice it's never far
back). So `--from S` reads and decodes from the start, but drops frame
events before S - 2 s (the lookahead and latency, with room): the decoder
state is kept, the points aren't.

Faster seeking, if a long show's `--from` is slow: an index, the file
offset every 10 s, written by the recorder at the end as a trailer
(`"IDNIDX01"`, a count, then [ns offset] pairs, then the trailer's own
offset as the last 8 octets). A reader without it, or a file cut short,
reads from the start. Not in this step unless the numbers say so.

## Memory

- The timeline's pending queue: a frame waits there until the scanner
  reaches it, and at most a lookahead's worth are ahead, about 60 frames a
  projector.
- The track's chunks: trimmed to the window each time (as now).
- `record/reader` streams with a 64 KB buffer.

## Tests (`test/`)

- The cursor gives the same events as `replay/events` for the
  multi-unit recording of `record_test`, whatever the step between calls
  (1 ms, 7 ms, 1 s).
- Records written out of order across units by a few ms (made by hand)
  come out in order per fixture, and no event is lost at the edges.
- A film fed from the cursor renders (beam steps) the same as one fed all
  events up front, frame for frame.
- Memory: a synthetic recording of 10 minutes (written by the test, 8
  units, without sleeping: the records' ns are made up) renders its beam
  steps for 100 frames at the end with `--from 590` in under a second per
  frame and with the heap under 512 MB (`-Xmx512m` in a forked JVM, or
  checking `Runtime/totalMemory` after a GC).

## Done when

The tests pass and a 10-minute recording renders start to end in
`-Xmx1g`.
