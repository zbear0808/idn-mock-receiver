# Step 4: the scene

One EDN file describes the room's haze, the camera and the projectors. The
simulator starts a unit for each projector's unit, so the scene is also
the mock's rig.

## Coordinates

Metres, right-handed, y up. The stage is around z = 0, the audience at
+z, looking along -z; the audience's right is +x. A projector with no
rotation aims along +z, at the audience, as a projector on stage does.

x and y are as the projector sees them: "All directions referenced to
front projection" (ILDA IDTF rev 011 §5.2.1; the PDF is in
laser-idn-project's docs), so x = +1 is to the right of someone standing
behind the projector, looking where it points. A projector aimed at the
audience therefore draws mirrored for them, as a real one does; the zone's
`:flip-x?` is the projector's setting that undoes it.

## The file

```clojure
{:haze {:box {:min [-12 0 -6] :max [12 10 20]}   ; where there is haze
        :density 0.05                            ; scattering per metre
        :albedo 0.9                              ; scattering / extinction
        :anisotropy 0.75                         ; Henyey-Greenstein g (step 7)
        :noise {:amount 0.6 :scale-m 2.0 :drift-m-s [0.3 0.05 0.0]}}
 :camera {:position [0 1.7 14] :look-at [0 4 0] :fov-deg 60
          :resolution [1920 1080] :fps 30 :shutter-deg 180 :exposure 1.0}
 :projectors
 [{:name "Stage left"
   :unit {:name "Left" :port 7255 :service 1}   ; which mock unit and service feeds it
   :position [-4 3.5 0]
   :rotation {:pan -10 :tilt 15 :roll 0}       ; degrees
   :scan-deg [60 60]                           ; full optical angle, x and y
   :mapping :galvo                             ; or :flat
   :zone {:scale [1 1] :offset [0 0] :rotate-deg 0 :keystone [0 0]
          :flip-x? false :flip-y? false
          :masks [{:min [-1 -1] :max [1 -0.6]}]} ; blanked rectangles, after the zone
   :power-w {:r 2.0 :g 1.0 :b 1.5}
   :wavelength-nm {:r 638 :g 532 :b 460}
   :beam {:diameter-mm 4 :divergence-mrad 1.0}
   :scanner {:kpps 30 :blank-move-us 100 :response-us 0 :colour-shift-us 0}
   :latency-ms 0}]}
```

Every key but `:projectors`, each projector's `:unit` and `:position` has
a default, so a three-line scene works. Several projectors may share a
unit, on different services (a multi-head DAC).

## `idn-mock.sim.scene`

- `read-scene` reads the file (EDN, `#inst` and `#uuid` only), fills in
  the defaults, and checks it. A problem is `{:path [...] :detail "..."}`,
  like the wire rules; a scene with problems is refused with all of them,
  not the first.
- Checks: numbers where numbers go, in range (fov 1..179, scan 1..120,
  powers >= 0, wavelengths 380..780, density >= 0, anisotropy -0.99..0.99);
  box min < max; projector names unique; `[unit service]` unique; the
  same unit name always with the same port; masks min < max.
- `unit-specs` turns the projectors' units into `units/start!` specs: one
  per unit name, its services the projectors' service ids (named after the
  projectors).
- `fixtures` maps `[unit-name service-id]` to its projector.

## `idn-mock.sim.optics`

Pure, on doubles:

- `zone-transform`: a sample's x, y through the zone, in this order: flip,
  scale, rotate, keystone, offset; then masks blank it; then anything
  outside -1..1 is clipped to the edge (what a DAC does) and counted.
- `scan-angles`: x, y in -1..1 to the two mirror angles, `x * scan-x / 2`
  and `y * scan-y / 2`.
- `direction`: the angles to a unit vector in the projector's frame,
  forward f, up u, right `r = f x u` (at no rotation f = +z, u = +y, so
  r = -x). `:flat`: `normalize(f + tan(ax) r + tan(ay) u)`, a straight
  raster on a wall square to the aim. `:galvo`: the X mirror, which the beam
  meets first, turns it by ax about u, then the Y mirror tilts that by ay
  about r: lines of constant y bow, as real scanners draw them.
- `pose`: pan (about y), tilt (about x), roll (about z) to a rotation
  matrix; a projector's world direction is `pose * direction`.
- `ray`: a projector and a sample to `{:origin :dir}` in the world.
- `camera`: view and projection matrices for WebGPU's clip space (z in
  0..1), from position, look-at, fov and aspect.

## Tests (`test/`, no GPU)

- optics: the centre sample goes along the aim; x = +1 at scan 60 is 30
  degrees to the projector's right (world -x at no rotation), y = +1 30 degrees up; pan +90 turns the aim
  from +z to +x; pose composes as documented; galvo vs flat agree on
  the axes and differ in the corners; the zone's order (a scale then an
  offset differs from the reverse) and masks; clipping counts.
- scene: the defaults fill a minimal scene; every check refuses its bad
  value with its path; `unit-specs` of three projectors on two units.
- camera: a point on the look-at axis projects to the centre, one at the
  fov's edge to the edge.

## Status

Done: `idn-mock.sim.scene`, `idn-mock.sim.optics`, `docs/scenes/example.edn`,
and `--scene` on the mock's own command line (the units a scene names, with
`--record` if wanted); `sim`'s command line takes it in step 6.

## Done when

The tests pass, `docs/scenes/example.edn` (two units, four projectors)
reads without problems, and `sim`'s command line accepts `--scene` and
starts the units it names.
