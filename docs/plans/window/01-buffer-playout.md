# The buffer plays

`idn-mock.buffer` works out what a DAC's buffer would have done, and the
picture ignores it: each frame shows as it arrives. Here the picture obeys
it. A buffer too small for the machine or the network freezes on a frame,
then jumps; one big enough is smooth, and later by its size.

## What shows when

The buffer already knows when each frame would play. `buffer/frame` gives
it out, `:play-at` (ns), or that the frame was dropped:

| | What is seen |
|---|---|
| It plays | the frame, at its `:play-at` |
| It has run dry | the last frame, repeated (Stream §3.3), until the next has waited the buffer's size again |
| It is full | the dropped frame never |
| The channel closes | dark at once |
| The link times out | dark then, as now |
| Size 0 | each frame as it arrives, as now |

## The two views

- **Scope.** A stream's state keeps the frames that are waiting, with their
  `:play-at`, beside the newest. The canvas takes the latest one due, on
  the FX pulse: no timer, nothing for the receiving thread to wait on.
  `:points` stays the newest arrival, as the add-on contract and the tests
  have it. The queue is bounded by the buffer, which drops past twice its
  size.
- **3D.** Frame events carry the arrival's `:ns`, and the scanner's
  timeline draws from there on. The live feed puts each fixture's events
  through a buffer of the same size and gives them their `:play-at` as
  `:ns`. The timeline already repeats the last frame when none is newer.
- Both work it out from the same arrival times, so they agree.
- **Recordings** keep the arrivals. A render of one has no buffer, as now.
- **Acknowledgements** still don't report it.

An FB3 or FB4 unit has no such buffer: its kind models the device's own
FIFO. The size is an IDN unit's option until a kind says otherwise (step 5).

## To check

- The 3D view draws 50 ms behind (`:latency-ms`), to have the frames a
  scanner needs. With a buffer the frames are known that much sooner, so
  the delay should be the larger of the two, not their sum.
- A frame that starts is finished (Stream §3.3), so 3D changes frame up to
  one frame's draw time after Scope does.

## Tests

- `buffer`: `:play-at` for a steady sender, a late frame within the size,
  one past it, a burst, a close.
- Scope, on made-up times: before `:play-at` the canvas has the last frame,
  after it the new one; a stall past the size holds the frame.
- `live`: the same arrivals give the events the same times.
- The allocation scorecard and `:latency`: with the buffer off, nothing
  changes on the receiving path.

## Done when

A sender with 30 ms of jitter visibly stutters at a 5 ms buffer and is
smooth at 50, in both views, and the count of dry runs matches what is seen.
