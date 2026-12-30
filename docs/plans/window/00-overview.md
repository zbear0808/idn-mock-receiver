# One window: overview

Everything the mock does, reached from one window that stays small: a list
of DACs, a view of what they draw, and the selected DAC's settings. Until
now most of it is launch options, and the simulator is a second program.

```
 DACs             +  |        [ 3D | Scope ]        * Record | Left
 * Left      60 fps  |                                       | Type    IDN
 * Right     60 fps  |                                       | Port    7255
 o FB4       waiting |            the view                   | Outputs 1
 ! FB3    port taken |                                       | Buffer  20 ms
                     |                                       | > Projector
                     |                                       | > Details
```

## Steps

| # | Step | What it gives |
|---|---|---|
| 1 | The running rig | `idn-mock.rig`: units added, duplicated, changed and removed one at a time, an error kept on its own unit, taps for a recording or the 3D view |
| 2 | The window | The DAC list, the settings panel, a scope that fits the window, the rig kept between runs |
| 3 | [The buffer plays](01-buffer-playout.md) | A buffer that is too small freezes and jumps in both views, as the DAC would |
| 4 | 3D in the window | The simulator's view, the default; in the packaged app too |
| 5 | A kind's options | Add-on kinds describe theirs, so FB4 and FB3 units get fields for them |
| 6 | Record, placing, video | A Record button; [placing projectors](../simulator/14-placing-projectors.md); rendering a recording from the window |

All six are done; what was done otherwise is under Status.

## Decisions

- **One view at a time**, 3D or Scope, 3D by default. Without a GPU, or
  without the GPU code on the classpath, the window opens on Scope and the
  switch says why.
- **As many frames as it can, up to 60 a second.** The preview's
  `--max-fps 60` as it is: no quality controls in the window.
- **ZGC for the whole app**, the 3D view included.
- **3D and Record may start in the middle of a connection.** What a kind's
  replay needs from the start of one is missed until the sender connects
  again; the window doesn't guard against it.
- **While recording, the units are fixed**: no adding, removing or
  restarting, as the file's header lists them once. The buffer can change.
- **The rig is a scene file.** A scene already holds each unit's kind, port
  and options (`:buffer-ms` among them) and its projectors, so the rig is
  kept as one, `~/IdnMock/rig.edn`. Launch options override it for that run
  and leave the file alone.
- **Projectors come by themselves.** A unit added in the window gets one
  for each output, in a row along the front, so 3D needs no scene file. The
  first run has eight IDN units.

## The window (step 2)

- **List:** a row a unit: a dot (waiting, receiving, problems, failed), its
  name, its frame rate or why it isn't running. `+` lists the kinds loaded
  and adds one. Cmd/Ctrl-D duplicates, Delete removes.
- **Settings:** closed until a unit is selected. The buffer applies as it
  changes. The name, port and outputs apply on Enter, and restart that unit
  only. Details has what the captions and status lines say now.
- **Scope:** a canvas a stream, sized to fit; its name, frame rate and a
  problem count outside the drawing. Double-click shows one alone.
- `idn-mock.rig`'s functions may take a second (a unit joins its threads),
  so the window calls them on a thread of its own, one at a time.
- `:entries` changes only with the units, so it may go in cljfx state;
  frames still don't (AGENTS.md).

## 3D in the window (step 4)

- `src/` stays free of the GPU binding: the window finds
  `idn-mock.sim.preview` with `requiring-resolve`, and does without it.
- `sim.live` keys units by the rig's `:id`, so one can come and go
  ([13](../simulator/13-preview-units.md)). It is a tap, there only while
  3D shows: nobody takes its events otherwise, and they would pile up.
- The view's size follows the window: the renderer is made again when a
  resize settles.
- `build.clj` adds `gpu/` and that platform's jWebGPU natives.
- Controls: haze, exposure, the scene's camera, the overlay.

## Tests

As now: loopback, free ports, the window on JavaFX's headless platform.
Step 2 adds clicks (add, select, change, remove) and checks the rig; the 3D
view's are in `gpu-test/`.

## Status

Done, with these differences:

- **`idn-mock.session`** is the window's model (the rig, the scene, the
  recording, the kept file), tested without a window; `idn-mock.viewer` is
  only the window.
- **The kept file** has the rig's specs under `:units` beside the scene's
  projectors, as a scene alone can't hold a unit's service names, or no units.
- **Placing** has no axis handles, no snapping, and no numbers in the list:
  the settings' fields do for exact values, and Alt keeps a drag on the
  floor. The left button still orbits, off the markers.
- **A scene file given with `--scene`** isn't written back: "Save the setup
  as…" writes a new file. Keeping its comments needs rewrite-clj
  ([14](../simulator/14-placing-projectors.md), Writing the file).
- **A resize** stretches the last frame for 0.2 s, until the renderer is
  made again.
- **The frame rate**, on an M1 with three DACs at 970 x 674: about 60 a
  second for beams and short lines; 31 to 33 when each draws a full lit
  circle and is seen from in front, so that every cone covers much of the
  picture (some 30 ms a frame, the GPU's).
