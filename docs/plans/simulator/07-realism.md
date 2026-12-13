# Step 7: realism

What makes the render look like lasers in a hazed room, in the order that
pays most for the work. Each is a scene setting with a default, and can be
turned off, so a test can isolate the others.

## 1. Haze that drifts

- A 3D noise texture, 128^3, `r16float`, tiling: fractal (4 octaves)
  gradient noise made on the CPU once, deterministically from a seed
  (`:haze :noise :seed`), uploaded at start.
- The beam fragment samples it, trilinear and repeating, at the world
  point it lights, twice: at `p / scale + drift * t` and at a second
  scale 2.7x smaller moving 1.6x faster, mixed 70/30. Density there is
  `density * (1 - amount + amount * noise)`.
- Haze is thinner near the box's top and sides over `:haze :falloff-m`
  (default 1 m), so beams fade out rather than stop.

## 2. Forward scattering

Haze droplets scatter mostly forward: beams look brightest from where
they point. Henyey-Greenstein, `g = :anisotropy` (default 0.75), in place
of the isotropic phase, normalised over the sphere. A two-lobe mix
(`:back-scatter 0.1` of `g = -0.3`) keeps beams seen from behind visible.

## 3. Extinction

Light is lost along the beam before the scattering point and on the way to
the camera: `exp(-(density / albedo) * (distance along the beam +
distance to the camera))`, with the mean density (the noise is not
integrated along the path).

## 4. Beam size

The beam's width at distance r from the projector is `diameter +
r * divergence`. The quad's width and the Gaussian follow it; the light
per metre doesn't change, so a far, wide beam spreads the same light over
more pixels.

## 5. Laser colours

- The wavelengths to CIE 1931 XYZ, with the analytic fit of the colour
  matching functions by Wyman, Sloan and Shirley (2013), then to linear
  sRGB. Monochromatic light is outside sRGB: the conversion gives negative
  components.
- Per projector, a 3x3 matrix takes its R, G, B powers (from the sample,
  times `:power-w`) to linear sRGB times luminous weight, on the CPU.
- The tone-map pass maps out-of-gamut colours in: it adds white until no
  component is negative, then maps the brightness with a filmic curve
  (ACES fitted). Very bright beams go towards white, as they do on camera.

## 6. Bloom

The float image, halved five times and blurred back up (dual Kawase),
added at `:camera :bloom` (default 0.04). Bright beams glow; that is the
eye's and the lens's, not the haze's.

## 7. The scanner

- Galvo response: each axis through a critically damped second-order
  filter with `:scanner :response-us` (0 = ideal), stepped at 1 us in the
  beam expansion (step 5). Corners round, fast moves overshoot less than
  they should: what a 30k scanner does to too few points.
- Colour shift: the colour signal delayed by `:scanner :colour-shift-us`
  against the position, as projectors and senders have to compensate.
- Both run with their state carried from the frame before: the expansion
  starts each video frame from a warm-up of 2 ms before its shutter opens.

## 8. The camera

- `:shutter-deg`: a real camera's 180 degrees at 30 fps sees 1/60 s, half
  a 30 Hz scan: shapes flicker and break, as they do on video.
- `:mode :eye`: a 40 ms window, what someone in the room sees.
- `:rolling-shutter-ms` (default 0): each row of the image sees its own
  window, `row / height * rolling` later. The fragment discards steps
  whose time is outside its row's window.
- `:grain` (default 0.01): a little noise, per frame, before the dither.

## Tests

`test/`: the Henyey-Greenstein phase integrates to 1 over the sphere
(numerically, for several g); the colour fit at 532 nm matches the CIE
table within its stated error; the wavelength matrix of a white sample
(equal R, G, B at typical powers) is roughly neutral; the galvo filter's
step response settles in about 5 time constants, without overshoot; the
colour shift moves a colour change by its delay.

`gpu-test/`: with noise amount 0 the image doesn't change from frame to
frame; with amount > 0 it does, and the same seed gives the same image;
a beam towards the camera is brighter than the same beam away from it
when g > 0; the tone map of a negative-component colour has no negative
or NaN pixels; a rolling shutter splits a still beam that blinks into
bands.

## Done when

The tests pass, and side by side with a phone video of a real beam show in
haze, a render of a similar scene is convincing by eye (the README gets a
frame).
