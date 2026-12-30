# Step 17: camera tracks

A scene's camera can follow a track made elsewhere, a camera move animated
in Blender (or tracked in Nuke, SynthEyes, 3DEqualizer, Houdini, Maya), so
the render is the show filmed by a moving camera: a fly-through, a crane
over the crowd, or the move of real footage the lasers are composited on
(with `--alpha`, step 15).

## The format: Nuke `.chan` first

One line per frame, whitespace-separated:

```
frame  tx ty tz  rx ry rz  vfov
```

metres (scene units), Euler degrees, and the vertical field of view in
degrees. Why this first:

- Blender exports it (File > Export > Nuke (.chan), the
  `io_anim_nuke_chan` add-on, an extension since 4.2) with a **Y-up**
  option and a choice of rotation order; so do Nuke, Houdini, Maya
  scripts, 3DEqualizer and SynthEyes. Match-moved footage usually comes
  this way.
- It is text: no new dependency (deps.edn has none for JSON or binary
  meshes), readable in a diff, easy to write by hand for tests.
- It carries the field of view per frame, so a zoom comes through.

Later, glTF 2.0 (`.gltf`/`.glb`, a camera node's translation and rotation
channels): standard and Y-up, but it needs a JSON reader and the binary
buffers, and Blender's exporter doesn't animate a camera's field of view
(glTF-Blender-IO #2583; `KHR_animation_pointer` could carry it). Not
FBX or Alembic: binary, and big to read for one camera.

## The scene

```clojure
:camera {:fov-deg 60 :resolution [1920 1080] :fps 30
         :track {:file "flythrough.chan"   ; beside the scene file
                 :fps 24                   ; the track's frame rate
                 :start-frame 1            ; the track's frame at film time 0
                 :offset-s 0.0             ; then shifted, seconds
                 :up :y                    ; :z when exported Z-up (Blender's own axes)
                 :rotation-order :zxy      ; as exported (.chan's default)
                 :scale 1.0 :origin [0 0 0]
                 :fov? true                ; the track's vfov, or the camera's :fov-deg
                 :outside :hold}}          ; before and after it: :hold its ends, or :loop
```

- `:position`/`:look-at` stay valid; with a `:track` they are only what the
  preview's orbit starts from. `problems` gains the `:track` checks: the
  file exists and parses (each bad line with its line number, as the
  scene's problems give a path), frames rise, rotation orders are the six,
  `:fps` 1..240.
- `read-scene` knows the scene's path, `parse` doesn't: the file is
  resolved against the scene's directory and read there, and the parsed
  track is kept under `[:camera :track :keys]`. The preview's watch also
  watches the track file.
- `:up :z` maps Blender's (x, y, z) to the scene's (x, z, -y), and the
  camera's rotation with it.

## Orientation, not look-at

Today a camera is a position and a look-at, with the world's +y up: it
can't roll, and a track's camera does (a banked fly-through, a handheld
match-move). And three places each make the camera's axes from look-at:
`optics/view`, `render/frame-uniform` and `render/camera-axes`. So:

- `optics/basis` gives forward, right and up from either `:look-at` (and an
  optional `:roll-deg`, new, 0 by default) or an `:orientation` quaternion
  `[x y z w]`; all three use it. With roll 0 and no orientation it is
  today's matrices exactly (a test), so every scene renders as before.
- The camera looks along its -z, y up (Blender's and `.chan`'s camera
  convention too): a `.chan` rotation becomes a quaternion once, as the
  track loads.

## `idn-mock.sim.camera-track` (`src/`, pure)

- `parse-chan` text, opts → a vector of keys `{:t-s :position :orientation
  :fov-deg}`, sorted, the axes converted.
- `camera-at` camera, track, time-s → the camera with `:position`,
  `:orientation`, `:fov-deg` for that instant: position linear (or
  Catmull-Rom, `:interpolation :smooth`), orientation slerped the short
  way (q and -q are one rotation: a sign flip between keys mustn't spin
  the camera), fov linear. Keys found by binary search on a double array
  (a 10-minute track at 60 fps is 36 000 keys; a frame asks once or a few
  times).
- Track time is `(time-s + offset-s) + start-frame / fps`, so frame
  `start-frame` is the film's (the recording's) first instant; `--track-offset`
  lines a track up with a recording that started early.

## Where the time is taken

`film/frame-at` takes the camera from the scene once per frame. With a
track, it becomes `(camera-at cam track t)` at the **middle of the
shutter**, and that camera goes to `beams/steps` (step sizes are in
pixels: they follow the camera) and into the job. Nothing caches anything
of the camera's between frames (the runs' key is the shutter and height;
strips are made every frame), but the plan's first test checks it: two
frames, the camera moved, the beam moved on the image.

**Motion blur.** One camera per frame means the beams don't smear as the
camera moves. Moving, that's small (1 m/s over a 1/60 s shutter is 17 mm);
turning, it isn't: a 90°/s pan at 60° vertical field and 1080 rows moves
the image 1.5°, about 27 pixels, inside the shutter. A second step,
behind `--camera-blur N`: the shutter cut into N sub-windows, each with
its camera at its middle, the samples of each drawn into the same float
target (the light already adds; each a 1/N of the shutter). N passes,
so N times the GPU's time; off by default. A rolling shutter goes with
it: each row's camera is the camera when that row is exposed, which is the
same sub-window split, by rows.

## The command line and the preview

- `sim render --camera-track FILE [--track-offset S]` overrides the scene's
  (or adds one); `--camera-track none` renders the still camera.
- The preview plays the track on its own clock, from when it starts: C
  cycles scene camera → track → orbit; R restarts the track; the status
  line shows the track's time and frame. The overlay draws the track's path
  as a line and the camera's frustum where it is now, when viewed from the
  orbit, so a move can be checked against the projectors from outside.
- P copies the current camera, now with `:orientation` when it has one.

## The other way: the projectors into Blender

To animate a camera around the rig you need the rig in Blender.
`sim export-rig --scene S --out rig.py` writes a Blender Python script
that adds an empty per projector (named after it, at its position, aimed
as its pan and tilt aim) and the haze box as a wire cube, in Blender's
Z-up; run it in Blender's Text Editor, animate the camera, export a
`.chan`. A script rather than a file format, so it needs nothing in
Blender but Python. Separate commit, after the import works.

## Tests

`test/` (pure):
- `parse-chan`: hand-written lines; blank lines and `#` comments skipped;
  a 7-column file (no fov) uses the camera's; a bad line's problem names
  its line number.
- Rotations: `.chan` (0 90 0) in `:zxy` looks along -x; (90 0 0) looks
  up; each of the six orders against a rotation composed by hand;
  `:up :z` turns a Blender camera at (0 -10 2) looking along +y into one
  at (0 2 10) looking along -z.
- `camera-at`: at a key, exactly it; halfway, the middle position and the
  half rotation; two keys whose quaternions differ in sign turn the short
  way; before and after, held or looped; fov interpolated.
- `optics/basis` and `view`: with a look-at and roll 0, the matrices
  today's to the last bit; a roll of 90° turns a point right of centre to
  above it.
- `film/frame-at` with a track: frame k's camera is the track at the
  middle of its shutter, with `:offset-s` and `:start-frame`.
- A Blender-exported `.chan` of a known move (a 2 s orbit made in Blender
  by hand) in `test-resources/camera-tracks/`, with its `.blend`'s
  settings in a README: an outside oracle (AGENTS.md), never regenerated
  to pass. Its frame 1 and frame 48 are where Blender says they are.

`gpu-test/`: a still beam and a track moving the camera 1 m sideways over
two frames: the beam's image moves by the pixels the projection says;
`--camera-blur 4` on a fast pan spreads a dwell point's light over the
pixels the pan crosses, with the same total.

## Not in it

Lens shift, sensor fit and distortion (a match-move's undistorted plate is
assumed; `:fov?` and the camera's aspect have to match the footage's);
depth of field; animating anything but the camera.

## Done when

`sim render --scene docs/scenes/example.edn --camera-track
docs/scenes/flythrough.chan` renders the example's recording flown
through from a track exported from Blender, the preview plays it, the
tests pass, and a scene without a track renders byte for byte as before.
