// Beams in haze. Each instance is a beam step: for a short time the beam
// went one way from its projector, carrying light E (joules, per channel).
// Or a sweep: the beam turning steadily from one way to another, E spread
// evenly over it. The haze along it scatters part of that towards the
// camera; this adds what reaches each pixel into a float target.
//
// For a thin line seen from distance s, at angle alpha between the line and
// the pixel's ray, a pixel collects light in proportion to
//   E * density * transmittance * phase(theta) / (s * sin(alpha))
// (per metre of beam: E * density scattered, phase(theta) of it per
// steradian towards the camera; a metre of beam covers sin(alpha) / s of the
// image's angle). Across the line the light is spread by a Gaussian of the
// beam's width, at least a pixel, normalised so that it adds up to one pixel.
//
// A sweep is that line integrated over the sweep: the pixel's distance from
// the line goes linearly from e0 to e1 (pixels) as the beam turns, so the
// Gaussian integrates to a difference of normal CDFs over e1 - e0. One quad
// over the swept wedge, each pixel shaded once, instead of a quad a step
// with each pixel shaded by every step whose width covers it.
//
// The haze isn't even: its density is drifting 3D value noise (noise.wgsl,
// a tiling texture made once), thinning towards the box's faces. Light is
// per laser line (joules) and becomes linear sRGB through the projector's
// colour matrix (its wavelengths).

struct Frame {
  view_proj: mat4x4f,
  camera: vec4f,      // xyz: position
  right: vec4f,       // xyz: the camera's right; w: tan(fov/2) * aspect
  up: vec4f,          // xyz: its up; w: tan(fov/2)
  forward: vec4f,     // xyz: where it looks; w: the image's pixels a pixel of this pass's, across
  box_min: vec4f,
  box_max: vec4f,
  viewport: vec4f,    // width, height, radians per pixel, exposure (per joule): of this pass's target
  haze: vec4f,        // density (scattering per metre), extinction per metre, g, back-scatter
  noise: vec4f,       // amount, 1 / scale (per metre), seed offset, time (s)
  drift: vec4f,       // xyz: metres a second; w: the falloff at the box's faces (m)
  shutter: vec4f,     // x: open (s); y: the rolling shutter's sweep (s); z: a wide sweep's width
                      // (this pass's pixels); w: 0 draws all, 1 only wide sweeps, -1 all but them
}

struct Step {
  dir: vec3f,         // where it points; a sweep's start
  t: f32,             // seconds from the shutter opening; a sweep's start
  light: vec3f,       // joules
  projector: f32,
  dir1: vec3f,        // a sweep's end (dir for a step)
  duration: f32,      // a sweep's, seconds; 0 for a step
}

struct Projector {
  origin: vec4f,      // xyz; w: the beam's diameter, metres
  beam: vec4f,        // x: divergence, radians (full angle)
  red: vec4f,         // linear sRGB of a joule of each line
  green: vec4f,
  blue: vec4f,
}

@group(0) @binding(0) var<uniform> frame: Frame;
@group(0) @binding(1) var<storage, read> steps: array<Step>;
@group(0) @binding(2) var<storage, read> projectors: array<Projector>;
@group(0) @binding(3) var haze_noise: texture_3d<f32>;
@group(0) @binding(4) var noise_sampler: sampler;

struct Varyings {
  @builtin(position) position: vec4f,
  @location(0) @interpolate(flat) origin: vec3f,
  @location(1) @interpolate(flat) dir0: vec3f,
  @location(2) @interpolate(flat) dir1: vec3f,
  @location(3) @interpolate(flat) light: vec3f,
  @location(4) @interpolate(flat) beam: vec2f,   // diameter (m), divergence
  @location(5) @interpolate(flat) time: vec2f,   // t, duration
}

const PI: f32 = 3.14159265;

// Where the ray enters and leaves the haze box, (0, 0) when it misses it.
fn box_span(o: vec3f, d: vec3f) -> vec2f {
  let inv = 1.0 / select(d, vec3f(1e-9), abs(d) < vec3f(1e-9));
  let a = (frame.box_min.xyz - o) * inv;
  let b = (frame.box_max.xyz - o) * inv;
  let lo = min(a, b);
  let hi = max(a, b);
  let near = max(max(max(lo.x, lo.y), lo.z), 0.0);
  let far = min(min(hi.x, hi.y), hi.z);
  return select(vec2f(0.0), vec2f(near, far), far > near);
}

fn to_screen(c: vec4f) -> vec2f {
  let ndc = c.xy / c.w;
  return vec2f((ndc.x + 1.0) * 0.5 * frame.viewport.x, (1.0 - ndc.y) * 0.5 * frame.viewport.y);
}

fn off_screen() -> Varyings {
  var v: Varyings;
  v.position = vec4f(2.0, 2.0, 2.0, 1.0);
  return v;
}

// A beam's line on the image, where it's in the haze and in front of the
// camera: its ends' screen points (xy, zw) and half-widths, two and a half
// sigmas of the beam there and half a pixel, at most 32 pixels (a beam wider
// than that is passing the lens, and faint). Past 2.5 sigmas is 1.2% of a
// beam's light; three and a pixel cost 12% more fragments at 1080p
// (09-performance.md). ok is false when there's none.
struct Line {
  ends: vec4f,
  half: vec2f,
  ok: bool,
}

fn line_of(o: vec3f, d: vec3f, beam: vec2f) -> Line {
  var l: Line;
  l.ok = false;
  let span = box_span(o, d);
  if (span.y <= 0.0) { return l; }
  var c0 = frame.view_proj * vec4f(o + d * span.x, 1.0);
  var c1 = frame.view_proj * vec4f(o + d * span.y, 1.0);
  // Clip what's behind the camera: an end there moves along the beam to
  // just in front of it
  let near = 0.05;
  if (c0.w < near && c1.w < near) { return l; }
  var r0 = span.x;
  var r1 = span.y;
  if (c0.w < near) { let f = (near - c0.w) / (c1.w - c0.w); c0 = mix(c0, c1, f); r0 = mix(r0, r1, f); }
  if (c1.w < near) { let f = (near - c1.w) / (c0.w - c1.w); c1 = mix(c1, c0, f); r1 = mix(r1, r0, f); }
  let pa = frame.viewport.z;
  l.ends = vec4f(to_screen(c0), to_screen(c1));
  // sigma is half the beam's width, at least 0.6 px (fs_main)
  // The cap is in the image's pixels, so both passes cut the same beams
  let cap = 32.0 / frame.forward.w;
  l.half = vec2f(clamp(1.25 * (beam.x + beam.y * r0) / (c0.w * pa), 1.5, cap) + 0.5,
                 clamp(1.25 * (beam.x + beam.y * r1) / (c1.w * pa), 1.5, cap) + 0.5);
  l.ok = true;
  return l;
}

@vertex
fn vs_main(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  let s = steps[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  // The lines at the sweep's ends and halfway (the haze box's corners can
  // bend the far edge); a step's three are the same
  var lines = array<Line, 3>(line_of(o, s.dir, beam), line_of(o, normalize(s.dir + s.dir1), beam), line_of(o, s.dir1, beam));
  var axis = vec2f(0.0);
  var any = false;
  for (var i = 0; i < 3; i++) {
    if (lines[i].ok) { axis += lines[i].ends.zw - lines[i].ends.xy; any = true; }
  }
  if (!any) { return off_screen(); }

  // Wide sweeps go to the half-size target, the rest to the full one
  // (render.clj, :lowres-sweep-px). Wide: the end lines farther apart than
  // that at either end, which in a big rig is nearly every sweep, near the
  // camera if nowhere else. Squared, so that the two passes, whose pixels
  // differ by exactly 2x, put each sweep in just one of them
  if (frame.shutter.w != 0.0) {
    var wide = false;
    if (s.duration > 0.0 && lines[0].ok && lines[2].ok) {
      let a = lines[0].ends - lines[2].ends;
      wide = max(dot(a.xy, a.xy), dot(a.zw, a.zw)) > frame.shutter.z * frame.shutter.z;
    }
    if (wide != (frame.shutter.w > 0.0)) { return off_screen(); }
  }

  let len = length(axis);
  let u = select(vec2f(1.0, 0.0), axis / len, len > 1e-4);
  let n = vec2f(-u.y, u.x);

  // A trapezoid in (along u, across n) over every line's near and far ends,
  // each widened by its half-width: so a beam coming at the camera doesn't
  // widen all of its length
  var near = vec3f(1e9, 1e9, -1e9);  // along, across min, across max
  var far = vec3f(-1e9, 1e9, -1e9);
  for (var i = 0; i < 3; i++) {
    let l = lines[i];
    if (!l.ok) { continue; }
    let a0 = dot(l.ends.xy, u); let n0 = dot(l.ends.xy, n);
    let a1 = dot(l.ends.zw, u); let n1 = dot(l.ends.zw, n);
    near = vec3f(min(near.x, a0 - l.half.x), min(near.y, n0 - l.half.x), max(near.z, n0 + l.half.x));
    far = vec3f(max(far.x, a1 + l.half.y), min(far.y, n1 - l.half.y), max(far.z, n1 + l.half.y));
  }

  // Two triangles over it, from bit masks: no vertex buffer
  let corner = vec2f(f32((0x32u >> vi) & 1u), f32((0x2cu >> vi) & 1u));
  let end = mix(near, far, corner.x);
  let q = u * end.x + n * mix(end.y, end.z, corner.y);

  var v: Varyings;
  v.position = vec4f(q.x / frame.viewport.x * 2.0 - 1.0, 1.0 - q.y / frame.viewport.y * 2.0, 0.5, 1.0);
  v.origin = o;
  v.dir0 = s.dir;
  v.dir1 = s.dir1;
  v.light = p.red.rgb * s.light.r + p.green.rgb * s.light.g + p.blue.rgb * s.light.b;
  v.beam = beam;
  v.time = vec2f(s.t, s.duration);
  return v;
}

fn henyey_greenstein(cos_theta: f32, g: f32) -> f32 {
  let g2 = g * g;
  return (1.0 - g2) / (4.0 * PI * pow(max(1.0 + g2 - 2.0 * g * cos_theta, 1e-6), 1.5));
}

// The forward lobe, and a little back-scatter so beams seen from behind
// still show (idn-mock.sim.light/phase)
fn phase(cos_theta: f32) -> f32 {
  let b = frame.haze.w;
  return (1.0 - b) * henyey_greenstein(cos_theta, frame.haze.z) + b * henyey_greenstein(cos_theta, -0.3);
}

// The noise texture's fractal value noise at p (in its first octave's
// cells), trilinear, tiling every 16 cells (noise.wgsl's PERIOD)
fn fbm(p: vec3f) -> f32 {
  return textureSampleLevel(haze_noise, noise_sampler, p / 16.0, 0.0).r;
}

// The haze's density at a point, relative to the scene's: two layers of
// drifting noise (the second smaller and faster), 1 on average, and thinning
// over the falloff towards the box's faces
fn density_at(p: vec3f) -> f32 {
  let k = frame.noise.y;
  let t = frame.noise.w;
  let seed = vec3f(frame.noise.z);
  let n = 0.7 * fbm((p - frame.drift.xyz * t) * k + seed)
        + 0.3 * fbm((p - frame.drift.xyz * (1.6 * t)) * (2.7 * k) + seed * 1.7);
  let lumpy = max(1.0 + frame.noise.x * (2.0 * n - 1.0), 0.0);
  let edge = min(p - frame.box_min.xyz, frame.box_max.xyz - p);
  let inside = smoothstep(0.0, max(frame.drift.w, 1e-3), min(min(edge.x, edge.y), edge.z));
  return lumpy * inside;
}

// The standard normal's upper tail beyond z >= 0, 0.5 * erfc(z / sqrt 2)
// (Abramowitz and Stegun 7.1.26, to 1.5e-7): accurate out in the tail, so
// a difference of two far out on the same side doesn't cancel to nothing
fn upper_tail(z: f32) -> f32 {
  let x = z * 0.70710678;
  let t = 1.0 / (1.0 + 0.3275911 * x);
  let poly = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))));
  return 0.5 * poly * exp(-x * x);
}

// P(a < Z < b) for a standard normal Z, a <= b
fn normal_between(a: f32, b: f32) -> f32 {
  if (a >= 0.0) { return upper_tail(a) - upper_tail(b); }
  if (b <= 0.0) { return upper_tail(-b) - upper_tail(-a); }
  return 1.0 - upper_tail(-a) - upper_tail(b);
}

@fragment
fn fs_main(in: Varyings) -> @location(0) vec4f {
  // A rolling shutter: each row's window opens a little later than the one
  // above. A step is in it or not; a sweep, the part of it that is
  let row_open = in.position.y / frame.viewport.y * frame.shutter.y;
  let t0 = in.time.x;
  let duration = in.time.y;
  var u_lo = 0.0;
  var u_hi = 1.0;
  if (duration > 0.0) {
    u_lo = clamp((row_open - t0) / duration, 0.0, 1.0);
    u_hi = clamp((row_open + frame.shutter.x - t0) / duration, 0.0, 1.0);
    if (u_hi <= u_lo) { discard; }
  } else if (t0 < row_open || t0 >= row_open + frame.shutter.x) { discard; }

  // The pixel's ray
  let ndc = vec2f(in.position.x / frame.viewport.x * 2.0 - 1.0, 1.0 - in.position.y / frame.viewport.y * 2.0);
  let ray = normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
  let cam = frame.camera.xyz;
  let w = cam - in.origin;
  let pa = frame.viewport.z;

  // The way the beam went when it crossed this pixel: for a sweep, where
  // the pixel's signed distance (in pixels, from the plane through the
  // camera and the beam) passes zero, between the sweep's ends
  var dir = in.dir0;
  var e0 = 0.0;
  var e1 = 0.0;
  if (duration > 0.0) {
    let m0 = cross(w, in.dir0);
    let m1 = cross(w, in.dir1);
    e0 = dot(ray, m0) / (max(length(m0), 1e-9) * pa);
    e1 = dot(ray, m1) / (max(length(m1), 1e-9) * pa);
    let de = e1 - e0;
    let u = select(0.5, clamp(-e0 / de, u_lo, u_hi), abs(de) > 1e-6);
    dir = normalize(mix(in.dir0, in.dir1, u));
  }
  let span = box_span(in.origin, dir);
  if (span.y <= 0.0) { discard; }

  // The closest points of the ray and the beam
  let b = dot(ray, dir);
  let sin2 = max(1.0 - b * b, 1e-8);
  let reach = (dot(dir, w) - b * dot(ray, w)) / sin2;
  let t = clamp(reach, span.x, span.y);
  let point = in.origin + dir * t;
  let s = max(dot(point - cam, ray), 0.01);
  let sin_alpha = max(sqrt(sin2), 0.01);

  // Across the line: a Gaussian of the beam's width there, in pixels
  let sigma = max(0.5 * (in.beam.x + in.beam.y * t) / (s * pa), 0.6);
  var across: f32;
  if (duration > 0.0) {
    // Swept from e(u_lo) to e(u_hi); past the beam's ends it falls off as a
    // step's does, from the end
    let de = e1 - e0;
    let ea = e0 + u_lo * de;
    let eb = e0 + u_hi * de;
    let past = abs(reach - t) * sin_alpha / (s * pa);
    let cap = exp(-0.5 * past * past / (sigma * sigma));
    if (abs(eb - ea) > 0.02 * sigma) {
      across = cap * normal_between(min(ea, eb) / sigma, max(ea, eb) / sigma) / abs(de);
    } else {
      let e = 0.5 * (ea + eb);
      across = cap * (u_hi - u_lo) * exp(-0.5 * e * e / (sigma * sigma)) / (2.5066283 * sigma);
    }
  } else {
    let d = length(cam + ray * s - point) / (s * pa);
    across = exp(-0.5 * d * d / (sigma * sigma)) / (2.5066283 * sigma);
  }

  // Along it: scattering, towards the camera, through the haze
  let to_cam = normalize(cam - point);
  let scattering = frame.haze.x * density_at(point) * phase(dot(dir, to_cam));
  // Lost on the way, at the mean density (the noise isn't integrated)
  let transmittance = exp(-frame.haze.y * (t + distance(cam, point)));
  let along = scattering * transmittance / (s * sin_alpha);

  return vec4f(in.light * (along * across * frame.viewport.w), 1.0);
}
