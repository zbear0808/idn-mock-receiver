# Step 11: colour shift

A projector's colour and its galvos don't keep time: the galvos lag the
signal (their response, step 7's `light/galvo`), and the laser diodes'
drivers have their own delay. So the colour arrives before or after the
beam gets where it's meant to be, and lines start and end in the wrong
place: lit tails at corners, gaps at the starts of lines. Senders shift
colours against positions to make up for it ("colour shift", "blanking
offset" in laser-show and others); the simulator should show what a
sender's setting does on a given projector.

The scene has `:scanner :colour-shift-us` already (checked, -1e5..1e5) and
nothing uses it.

## What it means

`colour-shift-us` = d: the colour the projector shows at time t is the one
the samples gave for t - d. d > 0: colours late (the laser's driver is
slow); d < 0: early. The galvos' own lag comes from `:response-us`; the
two together are what a sender compensates.

## Where it goes: `idn-mock.sim.track`

The track turns the timeline's samples into what the projector does. It
already runs the galvo filter on each chunk once, in order, with its state
carried. Colour shift goes beside it, on the same chunks:

- A sample's colour at its time t becomes the timeline's colour at t - d.
  The timeline's colour at a time is the colour of the segment it falls in,
  the end sample's (Stream §6.2), so the lookup is: the first sample at or
  after t - d, its colour.
- d > 0 needs colours from before the chunk: the track keeps the samples
  of the last d (plus one) ns it has seen, raw, as the shift's history.
- d < 0 needs colours from after the chunk: the track's lookahead advances
  the timeline until it has samples |d| ns past the window's end, as it
  already does for the sample after t1.
- Positions are untouched; only r g b move. A segment whose end sample's
  colour changed now has the shifted colour; segments are still drawn from
  one sample to the next, so the shift's resolution is a sample (33 us at
  30k): finer than any setting a sender offers in practice is.

To see shifts finer than a sample, beams/steps would split segments where
the shifted colour changes; not in this step.

## Tests (`test/`, no GPU)

- d = 0 changes nothing (the arrays are the timeline's).
- A frame of a dark move then a lit line: with d = +2 samples' time, the
  first two lit samples are dark and the two after the line's end are lit
  (the tail); with d = -2, the reverse.
- Across windows: the same samples, windowed at 0.7 ms or at once, shift
  the same (the history and lookahead carry).
- With `:response-us` too: a corner drawn with the shift a sender would set
  (the galvo's lag) puts the colour change within a sample of where the
  filtered position turns.

## Done when

The tests pass, `docs/scenes/example.edn` has a projector with a shift,
and a render of a square shows the tails a wrong shift makes.
