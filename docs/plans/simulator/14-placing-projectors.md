# Step 14: placing projectors in the preview

Projectors are placed by editing the scene file; the preview reloads it.
This step lets them be moved and aimed in the window, and writes the
changes back to the file, its comments and layout kept.

## In the window

- **Select:** click a projector's marker (within 8 pixels, the nearest),
  or its name in the list. The selected one is drawn white (as now), with
  a handle: three short axis lines (x red, y green, z blue) from its
  position.
- **Move:** drag the marker: it moves in the plane through it square to
  the camera's view, so it follows the mouse. Drag an axis line: along
  that axis only. Alt-drag: on the floor plane (x, z), at its height.
  Positions snap to 5 cm with Ctrl held.
- **Aim:** drag with the right button: pan and tilt follow the mouse
  (pan by x, tilt by y, 0.25 degrees a pixel); with Shift, roll. Snaps to
  1 degree with Ctrl.
- **Numbers:** a panel under the list for the selected projector:
  position x y z, pan tilt roll, scan x y, with spinners; typing a value
  sets it.
- **Undo/redo:** Cmd/Ctrl-Z and Shift-Cmd/Ctrl-Z, every drag one step.
- While dragging, the scene in the film changes each frame (`with-scene`),
  so the beams move with the mouse; nothing is written yet.

The orbit camera's drags move to the middle button and the trackpad's
two-finger drag (scroll events with no zoom), since the left button now
selects and moves. `C`, `O`, `P` stay.

## Writing the file

- When a drag ends (or a spinner changes, or undo), the scene file gets
  the changed projector's `:position` and `:rotation` (and `:scan-deg`).
- With rewrite-clj, so the file stays as it was written: its comments,
  its order, its spacing; only those values change, in place. A key that
  wasn't in the file (a projector without `:rotation`, which was a
  default) is added to that projector's map.
- Writing goes to a temporary file in the same directory and then moves
  over the scene file, so an editor or the watcher never reads half of it.
- The watcher sees the write: the preview knows the content it wrote (a
  hash), and a change with that content isn't read back as an edit, so
  numbers don't jump from rounding.
- Numbers are written rounded: 3 decimals for metres, 2 for degrees.
- If the file changed on disk since it was read (someone edited it), the
  write is refused and the status says so; the file is read again.

rewrite-clj is a dependency of `:sim` only (the editing is in `gpu/`;
`idn-mock.sim.scene` keeps reading plain EDN).

## The pieces

- `idn-mock.sim.edit` (`gpu/` or `src/`: it needs no GPU, only
  rewrite-clj; `src/` if rewrite-clj goes in the base deps): `(edit/set-in
  text [:projectors i :position] [x y z])` -> new text, preserving the
  rest. Pure, tested.
- `idn-mock.sim.gizmo` (`src/`, pure): picking (nearest marker, an axis
  line within 6 pixels), and the drag maths: mouse moves to world moves
  for each mode, from the camera.
- `idn-mock.sim.preview`: the selection, the drags, the panel, undo, the
  write. cljfx state gets the selection and the panel's values; the drag
  in progress is an atom (as the orbit is).

## Tests

`test/`:
- `edit/set-in` on scene text with comments: only the value changes,
  comments and other lines byte for byte the same; adding `:rotation` to a
  projector without one; numbers written rounded.
- `gizmo`: a drag of n pixels in screen-plane mode moves the projector by
  the world distance that n pixels is at its depth; along an axis, only
  that coordinate changes; the floor plane keeps y; picking finds the
  nearest marker and none beyond 8 pixels.

`gpu-test/` (preview, headless): select a projector by a synthesised
click on its marker; drag it 50 pixels right; its beam moves in the view
and the file's `:position` changed (and nothing else in it); undo puts the
file back as it was.

## Done when

The tests pass, and in the preview the four projectors of
`docs/scenes/example.edn` can be dragged and aimed with the file updating
as they go and its comments kept.
