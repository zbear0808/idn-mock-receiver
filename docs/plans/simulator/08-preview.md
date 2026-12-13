# Step 8: the live preview

`clj -M:<platform>:sim preview --scene SCENE [--record FILE]` starts the
units the scene names, and opens a window showing the scene rendered
live while a sender streams to them. It's where projectors are placed.

## The window

- **The view**: an `ImageView` over a `WritableImage` backed by a
  `PixelBuffer<ByteBuffer>` (BGRA, premultiplied). A render thread renders
  at the preview's size (default half the camera's, 960x540) and swaps
  the newest frame into an atom; the FX pulse copies it into the pixel
  buffer and calls `updateBuffer` when it's new. Frames never go through
  cljfx state (AGENTS.md).
- **Overlay**: a transparent `Canvas` over the view, drawn with the same
  camera matrix: each projector's marker, name, aim and the edges of its
  scan (its zone's corners as rays), the haze box's edges. Toggled with a
  key.
- **Camera**: orbit (drag), zoom (scroll), pan (shift-drag) around a
  target; "scene camera" snaps back to the scene's; "copy camera" puts the
  current one on the clipboard as EDN for the scene file.
- **Projectors panel**: the projectors, each with its unit and service,
  whether frames are arriving, and its points per second. Selecting one
  highlights it in the overlay.
- **Status**: the units (as the viewer's status line), the scene file's
  problems, render time per frame.

cljfx state: the scene (as read), the selected projector, the orbit
camera, the overlay toggle. Nothing per frame.

## Live timeline

The same `timeline` as replay (step 3), fed live: each unit's receiver
gets an `:on-frame` hook (beside `:on-datagram`), called with the decoded
frame message, which `replay`'s routing code turns into a fixture's frame
event. The render thread renders "now minus a latency" (default 50 ms, so
the frames it draws have arrived).

## The scene file

Watched (`java.nio.file.WatchService`, the file's directory). When it
changes: read and check it; if it's fine, the new scene replaces the old
at the next frame; if not, the old stays and the status shows the
problems. Units already started stay; a projector moved to a new unit
starts it; units no longer named are stopped.

Editing projectors in the window (spinners for position and rotation,
dragging markers), writing the scene back, is the step after this one.

## Tests (`gpu-test/`, JavaFX headless)

- The window opens on a scene of two projectors; a sender streams a still
  point to one; the view's pixels near where the camera matrix puts that
  beam light up within a deadline (`wait-for!`).
- Writing a changed scene file (a projector panned) moves the beam in the
  view; writing a broken one shows its problem in the status and keeps
  the old.
- The overlay's marker for a projector is where the camera matrix says.

## Status

Done: `idn-mock.sim.live` (each unit's datagrams decoded again by
`replay/step` on a thread of its own, links timed out by the clock),
`film/feed`, `film/with-scene`, `film/frame-at`, `idn-mock.sim.preview`
and `sim preview` (with `--record`, and `--snapshot PNG --after S` for
pictures), `gpu-test/idn_mock/sim/preview_test.clj`.

Not as planned: the projectors panel lists them and highlights the one
selected, without their stream state; a scene saved with new or other
units shows them dark until the preview is started again (units are
started once); the live track looks ahead only the latency, so a frame
that comes late starts late rather than in the past.

On the M1: 12 ms a frame at 960x540 with the demo show at first, about
2.5 now (05-renderer.md, Speed). The status line splits it into the
scanners' part and the GPU's; `--max-fps 0` renders as fast as it can, the
scanners of each frame running while the GPU draws the one before.

## Done when

The tests pass, and with laser-show streaming to the units the beams move
in the preview as the show plays, at the preview's frame rate, on the M1.
