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
  camera: vec4f,      // xyz: position; w: vs_pieces' pieces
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
                      // (2: wide, as 1, but the gather's vs_rest leaves the fanning ones out)
  kernel: vec4f,      // the compact kernel (COMPACT, bump): x: its support K, sigmas; y: sigma's
                      // floor (this pass's pixels); z: 1 / its integral; w: endcap's beta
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

// The compact kernel (bump) instead of the Gaussian: render.clj compiles a
// second module with this true for :support-sigmas. A constant, not a
// uniform: holding both kernels' code, the shader drew the compact
// kernel's frames 10% slower (its full-size pass 48 ms against 42 at N =
// 200), and each module's code is only its own kernel's
const COMPACT: bool = false;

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

// How many metres of haze the light goes through: along the beam to t from
// where it enters the box (entry, box_span's x), then from the point there
// to the camera, dist away along to_cam. The air outside the box is clear
fn haze_path(t: f32, entry: f32, point: vec3f, to_cam: vec3f, dist: f32) -> f32 {
  return max(t - entry, 0.0) + min(box_span(point, to_cam).y, dist);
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
// (09-performance.md). ok is false when there's none. r and w are where its
// ends are along the beam (m) and their clip w, for vs_pieces.
struct Line {
  ends: vec4f,
  half: vec2f,
  r: vec2f,
  w: vec2f,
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
  l.r = vec2f(r0, r1);
  l.w = vec2f(c0.w, c1.w);
  l.ok = true;
  return l;
}

// Line l's half-widths (xy) and how far the outline goes on past its ends
// (zw), for the beam from o along d with the compact kernel (COMPACT): its
// support exactly, as it's 0 past that, so no pad. Sigma's floor is
// frame.kernel.y pixels times cos theta (fs_main): on the image at least
// that many pixels, the floor being there for the pixels' sake (moire,
// render.clj's ripple-bound), while the light across a column is sigma's
// to keep whatever it is. Past an end, along the line, a unit of fs_main's
// is 1 / (cos theta sqrt(1 - (u.q)^2 / (q.q + F^2))) pixels, q the end on
// the image from its centre, u the line's way, F the focal length in
// pixels; across it, 1 / (cos theta |m_xy|), m the normal of the plane
// through the camera and the beam, m_xy its part on the image. Linear
// between the ends, the half-widths cover the support all along: sigma
// over cos theta is linear on the image (as line_of's), and the floor's
// the same everywhere
fn tightened(l: Line, o: vec3f, d: vec3f, beam: vec2f) -> vec4f {
  let cam = frame.camera.xyz;
  let m = cross(cam - o, d);
  let mf = dot(m, frame.forward.xyz) * inverseSqrt(max(dot(m, m), 1e-18));
  // At most 20: a plane nearly facing the camera is a line far off the image
  let across = inverseSqrt(max(1.0 - mf * mf, 0.0025));
  let axis = l.ends.zw - l.ends.xy;
  let u = axis * inverseSqrt(max(dot(axis, axis), 1e-12));
  let near = end_widths(o + d * l.r.x - cam, l.r.x, l.w.x, l.ends.xy, u, across, beam);
  let far = end_widths(o + d * l.r.y - cam, l.r.y, l.w.y, l.ends.zw, u, across, beam);
  return vec4f(near.x, far.x, near.y, far.y);
}

// tightened's half-width and reach past the end at one end: to is the end
// from the camera, r how far along the beam, w its clip w, q on the image
fn end_widths(to: vec3f, r: f32, w: f32, q: vec2f, u: vec2f, across: f32, beam: vec2f) -> vec2f {
  let pa = frame.viewport.z;
  let dist = max(length(to), 1e-6);
  let sec = dist / max(w, 1e-6);
  // In fs_main's units, then on the image across the line
  let sigma = max(0.5 * (beam.x + beam.y * r) / (dist * pa), frame.kernel.y / sec);
  let c = q - 0.5 * frame.viewport.xy;
  let uc = dot(u, c);
  // Seen end on (u is 0), the worst way: radially
  let along = select(1.0 / sec, sqrt(max(1.0 - uc * uc / (dot(c, c) + 1.0 / (pa * pa)), 0.0)), dot(u, u) > 0.5);
  let cap = 32.0 / frame.forward.w;
  let k = frame.kernel.x;
  return vec2f(min(k * sigma * sec * across, cap), min(k * sigma * sec / max(along, 1e-3), cap));
}

// What an instance covers on the image: the lines at the sweep's ends and
// halfway (the haze box's corners can bend the far edge; a step's three are
// the same), and a trapezoid in (along u, across n) over every line's near
// and far ends, each widened by its half-width, so a beam coming at the
// camera doesn't widen all of its length. near and far: along, across min,
// across max.
struct Outline {
  lines: array<Line, 3>,
  u: vec2f,
  n: vec2f,
  near: vec3f,
  far: vec3f,
  ok: bool,
}

fn outline_of(o: vec3f, s: Step, beam: vec2f) -> Outline {
  var ol: Outline;
  ol.lines = array<Line, 3>(line_of(o, s.dir, beam), line_of(o, normalize(s.dir + s.dir1), beam), line_of(o, s.dir1, beam));
  // The compact kernel's half-widths, and how far past each line's ends
  var t0 = vec4f(0.0);
  var t1 = vec4f(0.0);
  var t2 = vec4f(0.0);
  if (COMPACT) {
    t0 = tightened(ol.lines[0], o, s.dir, beam);
    // A step's three lines are one
    t1 = t0;
    t2 = t0;
    if (s.duration > 0.0) {
      t1 = tightened(ol.lines[1], o, normalize(s.dir + s.dir1), beam);
      t2 = tightened(ol.lines[2], o, s.dir1, beam);
    }
    ol.lines[0].half = t0.xy;
    ol.lines[1].half = t1.xy;
    ol.lines[2].half = t2.xy;
  }
  var axis = vec2f(0.0);
  ol.ok = false;
  for (var i = 0; i < 3; i++) {
    if (ol.lines[i].ok) { axis += ol.lines[i].ends.zw - ol.lines[i].ends.xy; ol.ok = true; }
  }
  if (!ol.ok) { return ol; }
  let len = length(axis);
  ol.u = select(vec2f(1.0, 0.0), axis / len, len > 1e-4);
  ol.n = vec2f(-ol.u.y, ol.u.x);
  ol.near = vec3f(1e9, 1e9, -1e9);
  ol.far = vec3f(-1e9, 1e9, -1e9);
  if (COMPACT) {
    var e = Ends(ol.near, ol.far);
    e = widened(e, ol.lines[0], t0, ol.u, ol.n);
    e = widened(e, ol.lines[1], t1, ol.u, ol.n);
    e = widened(e, ol.lines[2], t2, ol.u, ol.n);
    ol.near = e.near;
    ol.far = e.far;
    return ol;
  }
  for (var i = 0; i < 3; i++) {
    let l = ol.lines[i];
    if (!l.ok) { continue; }
    let a0 = dot(l.ends.xy, ol.u); let n0 = dot(l.ends.xy, ol.n);
    let a1 = dot(l.ends.zw, ol.u); let n1 = dot(l.ends.zw, ol.n);
    ol.near = vec3f(min(ol.near.x, a0 - l.half.x), min(ol.near.y, n0 - l.half.x), max(ol.near.z, n0 + l.half.x));
    ol.far = vec3f(max(ol.far.x, a1 + l.half.y), min(ol.far.y, n1 - l.half.y), max(ol.far.z, n1 + l.half.y));
  }
  return ol;
}

// A trapezoid's near and far ends in (along u, across n): along, across
// min, across max (outline_of)
struct Ends {
  near: vec3f,
  far: vec3f,
}

// e grown over line l with the compact kernel's widths t (tightened): line
// by line, not looping over an array of them, which cost the full-size
// pass 3 ms of its 33 at N = 200
fn widened(e: Ends, l: Line, t: vec4f, u: vec2f, n: vec2f) -> Ends {
  if (!l.ok) { return e; }
  let a0 = dot(l.ends.xy, u); let n0 = dot(l.ends.xy, n);
  let a1 = dot(l.ends.zw, u); let n1 = dot(l.ends.zw, n);
  return Ends(vec3f(min(e.near.x, a0 - t.z), min(e.near.y, n0 - t.x), max(e.near.z, n0 + t.x)),
              vec3f(max(e.far.x, a1 + t.w), min(e.far.y, n1 - t.y), max(e.far.z, n1 + t.y)));
}

fn clip_of(q: vec2f) -> vec4f {
  return vec4f(q.x / frame.viewport.x * 2.0 - 1.0, 1.0 - q.y / frame.viewport.y * 2.0, 0.5, 1.0);
}

fn light_of(p: Projector, s: Step) -> vec3f {
  return p.red.rgb * s.light.r + p.green.rgb * s.light.g + p.blue.rgb * s.light.b;
}

// Wide sweeps go to the half-size target, the rest to the full one
// (render.clj, :lowres-sweep-px), in every vertex shader (vs_main has its
// own copy). Wide: the end
// lines farther apart than that at either end, which in a big rig is nearly
// every sweep, near the camera if nowhere else. Squared, so that the two
// passes, whose pixels differ by exactly 2x, put each sweep in just one of
// them. sharp keeps one at full size whatever its width (vs_fans)
fn in_pass(s: Step, ol: Outline, sharp: bool) -> bool {
  if (frame.shutter.w == 0.0) { return true; }
  var wide = false;
  if (!sharp && s.duration > 0.0 && ol.lines[0].ok && ol.lines[2].ok) {
    let a = ol.lines[0].ends - ol.lines[2].ends;
    wide = max(dot(a.xy, a.xy), dot(a.zw, a.zw)) > frame.shutter.z * frame.shutter.z;
  }
  return wide == (frame.shutter.w > 0.0);
}

// Off the pieces, as it was before outline_of: the same maths through
// outline_of compiles to corners an ulp or so apart, and a few dozen of a
// big rig's pixels change (by up to 54/255 at N = 32), where it should be
// main's frame byte for byte. It sorts wide sweeps as in_pass does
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

  // The compact kernel's half-widths, and how far past each line's ends
  var t0 = vec4f(0.0);
  var t1 = vec4f(0.0);
  var t2 = vec4f(0.0);
  if (COMPACT) {
    t0 = tightened(lines[0], o, s.dir, beam);
    // A step's three lines are one
    t1 = t0;
    t2 = t0;
    if (s.duration > 0.0) {
      t1 = tightened(lines[1], o, normalize(s.dir + s.dir1), beam);
      t2 = tightened(lines[2], o, s.dir1, beam);
    }
  }

  let len = length(axis);
  let u = select(vec2f(1.0, 0.0), axis / len, len > 1e-4);
  let n = vec2f(-u.y, u.x);

  // A trapezoid in (along u, across n) over every line's near and far ends,
  // each widened by its half-width: so a beam coming at the camera doesn't
  // widen all of its length
  var near = vec3f(1e9, 1e9, -1e9);  // along, across min, across max
  var far = vec3f(-1e9, 1e9, -1e9);
  if (COMPACT) {
    var e = Ends(near, far);
    e = widened(e, lines[0], t0, u, n);
    e = widened(e, lines[1], t1, u, n);
    e = widened(e, lines[2], t2, u, n);
    near = e.near;
    far = e.far;
  } else {
    for (var i = 0; i < 3; i++) {
      let l = lines[i];
      if (!l.ok) { continue; }
      let a0 = dot(l.ends.xy, u); let n0 = dot(l.ends.xy, n);
      let a1 = dot(l.ends.zw, u); let n1 = dot(l.ends.zw, n);
      near = vec3f(min(near.x, a0 - l.half.x), min(near.y, n0 - l.half.x), max(near.z, n0 + l.half.x));
      far = vec3f(max(far.x, a1 + l.half.y), min(far.y, n1 - l.half.y), max(far.z, n1 + l.half.y));
    }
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


// The pass lists (render.clj, :pass-lists?): cs_classify, cs_scan and
// cs_scatter sort the instances into three lists, each in the order they
// came, so that each draw runs only its own and adds them up in the same
// order as it would have drawn them from all of them: 0 at full size, 1
// the fanning sweeps kept at full size (FAN, vs_fans), 2 the wide sweeps
// at half size. A listed vertex shader's instance is the instance_index'th
// of its list, already sorted
@group(1) @binding(0) var<storage, read> lists: array<u32>;

fn listed(list: u32, i: u32) -> u32 {
  return lists[list * (arrayLength(&lists) / 3u) + i];
}

// This pass's own list: the half size's, or the full size's
fn own_list() -> u32 {
  return select(0u, 2u, frame.shutter.w > 0.0);
}

// vs_main's own copy, for the same reason it has one (above), but for the
// sorting, which its list has done
@vertex
fn vs_main_listed(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  let s = steps[listed(own_list(), ii)];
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

  // The compact kernel's half-widths, and how far past each line's ends
  var t0 = vec4f(0.0);
  var t1 = vec4f(0.0);
  var t2 = vec4f(0.0);
  if (COMPACT) {
    t0 = tightened(lines[0], o, s.dir, beam);
    // A step's three lines are one
    t1 = t0;
    t2 = t0;
    if (s.duration > 0.0) {
      t1 = tightened(lines[1], o, normalize(s.dir + s.dir1), beam);
      t2 = tightened(lines[2], o, s.dir1, beam);
    }
  }

  let len = length(axis);
  let u = select(vec2f(1.0, 0.0), axis / len, len > 1e-4);
  let n = vec2f(-u.y, u.x);

  // A trapezoid in (along u, across n) over every line's near and far ends,
  // each widened by its half-width: so a beam coming at the camera doesn't
  // widen all of its length
  var near = vec3f(1e9, 1e9, -1e9);  // along, across min, across max
  var far = vec3f(-1e9, 1e9, -1e9);
  if (COMPACT) {
    var e = Ends(near, far);
    e = widened(e, lines[0], t0, u, n);
    e = widened(e, lines[1], t1, u, n);
    e = widened(e, lines[2], t2, u, n);
    near = e.near;
    far = e.far;
  } else {
    for (var i = 0; i < 3; i++) {
      let l = lines[i];
      if (!l.ok) { continue; }
      let a0 = dot(l.ends.xy, u); let n0 = dot(l.ends.xy, n);
      let a1 = dot(l.ends.zw, u); let n1 = dot(l.ends.zw, n);
      near = vec3f(min(near.x, a0 - l.half.x), min(near.y, n0 - l.half.x), max(near.z, n0 + l.half.x));
      far = vec3f(max(far.x, a1 + l.half.y), min(far.y, n1 - l.half.y), max(far.z, n1 + l.half.y));
    }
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

fn main_vertex(vi: u32, ii: u32, sorted: bool) -> Varyings {
  let s = steps[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  let ol = outline_of(o, s, beam);
  if (!ol.ok || !(sorted || in_pass(s, ol, true))) { return off_screen(); }

  // Two triangles over it, from bit masks: no vertex buffer
  let corner = vec2f(f32((0x32u >> vi) & 1u), f32((0x2cu >> vi) & 1u));
  let end = mix(ol.near, ol.far, corner.x);
  let q = ol.u * end.x + ol.n * mix(end.y, end.z, corner.y);

  var v: Varyings;
  v.position = clip_of(q);
  v.origin = o;
  v.dir0 = s.dir;
  v.dir1 = s.dir1;
  v.light = light_of(p, s);
  v.beam = beam;
  v.time = vec2f(s.t, s.duration);
  return v;
}

fn henyey_greenstein(cos_theta: f32, g: f32) -> f32 {
  let g2 = g * g;
  return (1.0 - g2) / (4.0 * PI * pow(max(1.0 + g2 - 2.0 * g * cos_theta, 1e-6), 1.5));
}

// The forward lobe, and a little back-scatter, a droplet's towards where
// the light came from (idn-mock.sim.light/phase, back-lobe-g)
fn phase(cos_theta: f32) -> f32 {
  let b = frame.haze.w;
  return (1.0 - b) * henyey_greenstein(cos_theta, frame.haze.z) + b * henyey_greenstein(cos_theta, -0.55);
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

// The compact kernel (render.clj, :support-sigmas): across the beam, at x
// sigmas, a Gaussian tapered to 0 at K sigmas, exp(-x^2 / 2) (1 - x^2 / K^2)^2.
// Smooth at K, so a thin beam's column sums hardly depend on where between
// pixel centres it passes (a cut Gaussian's do, by its value at the cut);
// narrower than the Gaussian (its sd is 0.63 to 0.73 sigma for K = 2 to
// 2.5), its integral (frame.kernel.z) keeps the light
fn bump(x: f32) -> f32 {
  let k = frame.kernel.x;
  let q = max(1.0 - x * x / (k * k), 0.0);
  return exp(-0.5 * x * x) * q * q;
}

// At x sigmas, the standard normal's upper tail beyond |x| (upper_tail)
// and the part of the bump's integral that isn't the Gaussian's, sharing
// their exp: an exp per end of a sweep's band, as normal_between has
fn bump_parts(x: f32, k2: f32) -> vec2f {
  let z = abs(x) * 0.70710678;
  let t = 1.0 / (1.0 + 0.3275911 * z);
  let poly = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))));
  let e = exp(-0.5 * x * x);
  return vec2f(0.5 * poly * e, e * (2.0 * x * k2 - (x * x * x + 3.0 * x) * k2 * k2));
}

// The bump's integral from a to b (sigmas), a <= b: (1 - 2 / K^2 + 3 / K^4)
// of the Gaussian's, as normal_between, and the rest in closed form
fn bump_between(a: f32, b: f32) -> f32 {
  let k = frame.kernel.x;
  let lo = clamp(a, -k, k);
  let hi = clamp(b, -k, k);
  if (hi <= lo) { return 0.0; }
  let k2 = 1.0 / (k * k);
  let pa = bump_parts(lo, k2);
  let pb = bump_parts(hi, k2);
  var tails: f32;
  if (lo >= 0.0) { tails = pa.x - pb.x; } else if (hi <= 0.0) { tails = pb.x - pa.x; } else { tails = 1.0 - pa.x - pb.x; }
  return 2.5066283 * (1.0 - 2.0 * k2 + 3.0 * k2 * k2) * tails + pb.y - pa.y;
}

// Past a beam's end, x sigmas: 1 at the end, 0 at K, (1 - t^2)^2 (1 + beta
// t^2) at t = x / K, beta such that it adds the Gaussian's sqrt(pi / 2)
// sigmas of beam to each end: a short beam (one seen end on) keeps its light
fn endcap(x: f32) -> f32 {
  let t = min(x / frame.kernel.x, 1.0);
  let q = 1.0 - t * t;
  return q * q * (1.0 + frame.kernel.w * t * t);
}

// Which of a sweep's beams (u, 0 to 1) a pixel takes the light along from,
// e0 + u de pixels off its plane, the shutter's part of it from u_lo to
// u_hi: where it crosses the pixel, the Gaussian across picking out the
// beams within a few sigmas of there. Unless all of that part is within a
// sigma or two (floor, sigma's floor in pixels), as when a sweep is seen
// all but edge on, and the light along differs across it: then every beam
// of it reaches the pixel about as much, the crossing means little (edge
// on, there's none), and the light along is taken at the Gaussian's
// centroid over the sweep, the mean of the normal truncated to [ea, eb]
// (to second order in its width); for light along that changes linearly
// across the sweep, the exact integral. A sweep coming at the camera past
// the lens at 0.25 to 1 m, tilted a degree off edge on, was 2% over its
// steps with the crossing, 0.9% with the centroid. The light along goes as
// one over the camera's distance from the beam's line, its ends' lens0 and
// lens1: within 5% of each other, as for nearly every sweep, it's the
// crossing, as it was: the centroid for every sweep within two sigmas
// cost the M1 20% of a big rig's frame from the side as the truncated
// normal's mean, 6% to second order. From 2 sigmas to 1 the one goes over
// into the other
fn sweep_u(e0: f32, de: f32, u_lo: f32, u_hi: f32, floor: f32, lens0: f32, lens1: f32) -> f32 {
  if (abs(de) <= 1e-6) { return 0.5; }
  let u = clamp(-e0 / de, u_lo, u_hi);
  if (max(lens0, lens1) <= 1.05 * min(lens0, lens1)) { return u; }
  let ea = e0 + u_lo * de;
  let eb = e0 + u_hi * de;
  let range = abs(eb - ea) / floor;
  if (range >= 2.0) { return u; }
  let mean = 0.5 * (ea + eb) * (1.0 - range * range / 12.0);
  return mix(u, clamp((mean - e0) / de, u_lo, u_hi), min(2.0 - range, 1.0));
}

// How far past the beam's ends (pixels) a sweep's pixel is, where its
// beam is the one at u (the pixel ea to eb off its beams' planes) and
// point the beam's nearest to the ray: past as fs_main finds it, from how far along the
// beam the nearest point would be, unless the beam's own distance from the
// ray there, as a still beam has it (d, its steps' light), is three sigmas
// or more beyond what e and past make of it. Then that beam leaves the
// pixel as dark as its steps would: the ray meets its line behind the
// camera (s held at 1 cm), or nearly runs along it, coming at the camera,
// where half a pixel off the beam's plane moves the nearest point tens of
// metres along it, to just before the lens (only then, sin alpha under
// 0.1 or s held, is it looked at). Either put a spike where a
// sweep seen edge on starts: 38% more light than its steps at full size,
// four times at half (09-performance.md, All together). Closer than that
// it's fs_main's own past: a sweep fanning out is a pixel or so off its
// own linear e, and its steps' light is the linear e's
fn edge_past(past: f32, cam: vec3f, ray: vec3f, point: vec3f, s: f32, pa: f32, ea: f32, eb: f32, sigma: f32, sin_alpha: f32) -> f32 {
  // Nearly every pixel: the ray well off along the beam, in front of the
  // camera (s isn't held)
  if (sin_alpha >= 0.1 && s > 0.01) { return past; }
  // The nearest the pixel is to the planes of the sweep's beams
  let e = select(min(abs(ea), abs(eb)), 0.0, ea * eb <= 0.0);
  let d = length(cam + ray * s - point) / (s * pa);
  if (d > sqrt(e * e + past * past) + 3.0 * sigma) { return sqrt(d * d - e * e); }
  return past;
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
    let lens0 = length(m0);
    let lens1 = length(m1);
    e0 = dot(ray, m0) / (max(lens0, 1e-9) * pa);
    e1 = dot(ray, m1) / (max(lens1, 1e-9) * pa);
    let u = sweep_u(e0, e1 - e0, u_lo, u_hi, select(0.6, frame.kernel.y * dot(ray, frame.forward.xyz), COMPACT), lens0, lens1);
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
  if (COMPACT) {
    // The compact kernel: the same, the bump for the Gaussian. A step's
    // distance is across and past its end, as a sweep's, at right angles.
    // Sigma's floor is in pixels (tightened), cos theta the ray's
    let sk = max(0.5 * (in.beam.x + in.beam.y * t) / (s * pa), frame.kernel.y * dot(ray, frame.forward.xyz));
    var past = abs(reach - t) * sin_alpha / (s * pa);
    if (duration > 0.0) { past = edge_past(past, cam, ray, point, s, pa, e0 + u_lo * (e1 - e0), e0 + u_hi * (e1 - e0), sk, sin_alpha); }
    // Past the beam's ends only: nearly all its pixels aren't
    var cap = 1.0;
    if (past > 0.0) { cap = endcap(past / sk); }
    if (duration > 0.0) {
      let de = e1 - e0;
      let ea = e0 + u_lo * de;
      let eb = e0 + u_hi * de;
      if (abs(eb - ea) > 0.02 * sk) {
        across = cap * bump_between(min(ea, eb) / sk, max(ea, eb) / sk) * frame.kernel.z / abs(de);
      } else {
        across = cap * (u_hi - u_lo) * bump(0.5 * (ea + eb) / sk) * frame.kernel.z / sk;
      }
    } else {
      var d = length(cam + ray * s - point) / (s * pa);
      if (past > 0.0) { d = sqrt(max(d * d - past * past, 0.0)); }
      across = cap * bump(d / sk) * frame.kernel.z / sk;
    }
  } else if (duration > 0.0) {
    // Swept from e(u_lo) to e(u_hi); past the beam's ends it falls off as a
    // step's does, from the end
    let de = e1 - e0;
    let ea = e0 + u_lo * de;
    let eb = e0 + u_hi * de;
    let past = edge_past(abs(reach - t) * sin_alpha / (s * pa), cam, ray, point, s, pa, ea, eb, sigma, sin_alpha);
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
  let transmittance = exp(-frame.haze.y * haze_path(t, span.x, point, to_cam, distance(cam, point)));
  let along = scattering * transmittance / (s * sin_alpha);

  return vec4f(in.light * (along * across * frame.viewport.w), 1.0);
}

// The haze per vertex (the renderer's :along-pieces). Everything that
// changes along a beam (the lumpy density, the phase function, the
// transmittance, the box's falloff, sigma) is worked out at the ends of K
// pieces the outline is cut into along its length, and interpolated over
// each; a fragment keeps what changes across the beam: its ray, how far
// off the beam (or the sweep's planes) it is and the normal CDFs of that,
// the rolling shutter, and 1 / (s sin alpha). A sweep's are worked out at
// both its ends' lines and mixed by where in the sweep the pixel is.
// fs_main's maths found the point of the beam nearest each pixel's ray;
// this takes the point on the line where the pixel is along the outline,
// which a pixel within a beam's width of it can't tell apart.
//
// s sin alpha is the distance from the camera to the beam's line: the same
// all along it but for fs_main's clamps. Where the beam starts on the
// image, the piece over the outline's margin before it ramps from nothing
// to the start: as much light as fs_main's Gaussian cap, to a few percent
// of a sigma. Where it starts or ends at the box's faces, a knot at the
// falloff's inner edge keeps the fade as short as fs_main's. What's lost is
// the noise's detail finer than a piece: its cells are 2 m and 0.74 m by
// default, and 16 pieces over a 30 m beam are 2 m or less.

struct PieceVaryings {
  @builtin(position) position: vec4f,
  // The planes through the camera and dir0, dir1, their normals over the
  // radians a pixel: a ray's dot with one is how many pixels off it it is
  @location(0) @interpolate(flat) plane0: vec3f,
  @location(1) @interpolate(flat) plane1: vec3f,
  @location(2) @interpolate(flat) light: vec3f,
  @location(3) @interpolate(flat) time: vec2f,
  // The light along but for 1 / (s sin alpha): scattering x density x
  // phase x transmittance, at dir0's line (x) and dir1's (y) where they are
  // at this point along the outline
  @location(4) @interpolate(linear) along: vec2f,
  // And sigma (px) there
  @location(5) @interpolate(linear) sigma: vec2f,
  // How far the camera is from dir0's line and dir1's (m): s sin alpha.
  // Between a sweep's ends it's linear in u, and its inverse isn't: a
  // sweep towards the lens brightens faster than its ends' mix
  @location(6) @interpolate(flat) lens: vec2f,
}

// A sweep whose image fans out: the planes through the camera and its ends
// more than FAN apart, as when it sweeps across the lens and its lines go
// off every which way from where it starts. Its knots would have to be at
// one along-coordinate on lines that aren't along it; fs_main shades it
// (vs_fans), the rest are pieces. Up to FAN, using the knots of a line at
// FAN to the outline's axis is 1 - cos(FAN) out along it: 0.4%
const FAN: f32 = 0.99619;  // cos 5 degrees

fn fans(s: Step, o: vec3f) -> bool {
  if (s.duration <= 0.0) { return false; }
  let w = frame.camera.xyz - o;
  let m0 = cross(w, s.dir);
  let m1 = cross(w, s.dir1);
  return dot(m0, m1) < FAN * length(m0) * length(m1);
}

@vertex
fn vs_fans(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  let s = steps[ii];
  if (!fans(s, projectors[u32(s.projector)].origin.xyz)) { return off_screen(); }
  // At full size, however wide: these pass the lens, where fs_main's light
  // depends on how big the pixels are (its clamps of s and sin alpha). A
  // sweep across the lens came out 76 times as bright at half size as at
  // full, the same as drawn at half the resolution (render-test, "sweeping
  // across the lens"). A percent of the instances
  return main_vertex(vi, ii, false);
}

@vertex
fn vs_fans_listed(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  return main_vertex(vi, listed(1u, ii), true);
}

// How far past the image (the image's px) a beam's line still counts as on
// it: its half-width is at most 32.5, and a sweep's lines are a dozen pixels
// apart. on_image takes it in this pass's, so that the half-size pass cuts
// a beam where the full-size one would
const MARGIN: f32 = 64.0;

fn off_pieces() -> PieceVaryings {
  var v: PieceVaryings;
  v.position = vec4f(2.0, 2.0, 2.0, 1.0);
  return v;
}

// Where along line l (m) its point on the image at along-coordinate a is:
// the screen's straight line back to the beam, perspective-correct. A line
// seen end on, under a pixel long, is taken at its middle
fn t_at(l: Line, u: vec2f, a: f32) -> f32 {
  let a0 = dot(l.ends.xy, u);
  let a1 = dot(l.ends.zw, u);
  let sigma = select(0.5, clamp((a - a0) / (a1 - a0), 0.0, 1.0), abs(a1 - a0) > 1.0);
  let lambda = sigma * l.w.x / ((1.0 - sigma) * l.w.y + sigma * l.w.x);
  return mix(l.r.x, l.r.y, lambda);
}

// The along-coordinate of the point t (m) along line l
fn along_at(l: Line, u: vec2f, t: f32) -> f32 {
  let lambda = clamp((t - l.r.x) / max(l.r.y - l.r.x, 1e-6), 0.0, 1.0);
  let sigma = lambda * l.w.y / ((1.0 - lambda) * l.w.x + lambda * l.w.y);
  return mix(dot(l.ends.xy, u), dot(l.ends.zw, u), sigma);
}

// The part (0..1 along it) of the line from ends.xy to ends.zw on the image
// grown by MARGIN, lo > hi when none
fn on_image(ends: vec4f) -> vec2f {
  let d = ends.zw - ends.xy;
  var lo = 0.0;
  var hi = 1.0;
  var p = vec4f(-d.x, d.x, -d.y, d.y);
  let m = MARGIN / frame.forward.w;
  var q = vec4f(ends.x + m, frame.viewport.x + m - ends.x, ends.y + m, frame.viewport.y + m - ends.y);
  for (var i = 0; i < 4; i++) {
    if (abs(p[i]) < 1e-9) {
      if (q[i] < 0.0) { return vec2f(1.0, 0.0); }
    } else if (p[i] < 0.0) {
      lo = max(lo, q[i] / p[i]);
    } else {
      hi = min(hi, q[i] / p[i]);
    }
  }
  return vec2f(lo, hi);
}

// A knot of the outline's pieces: its along-coordinate, and whether it's
// the outline's end past a beam's start or end on the image, where the
// light along is nothing
struct Knot {
  a: f32,
  past: bool,
}

// Knot j of the outline's pieces. They cover only what's on the image of
// the lines (the rest is clipped anyway, and a beam passing the camera
// reaches many images past its edge): from the outline's near end when a
// line starts on it, to its far end when one ends on it. Then, along the
// middle line: its start, and the falloff's edge if that's at a face of
// the box; the falloff's edge before its end, if that's at a face; and
// between, knots even in m: the share of that stretch's length on the
// image, plus the share of its length in metres, plus (when the phase
// function's forward lobe changes over it by more than 4x) the share of
// that change. So a piece is at most three times as long as even ones in
// any: on the image for the angles (near the camera, the angle to the beam
// turns fast), in metres for the noise (whose far end is squeezed into a
// few pixels), in the lobe for a beam coming at the camera.
fn knot_of(o: vec3f, s: Step, ol: Outline, j: u32, pieces: u32) -> Knot {
  var lo = 1e9;
  var hi = -1e9;
  for (var i = 0; i < 3; i++) {
    let l = ol.lines[i];
    if (!l.ok) { continue; }
    let part = on_image(l.ends);
    if (part.x > part.y) { continue; }
    let a0 = dot(l.ends.xy, ol.u);
    let a1 = dot(l.ends.zw, ol.u);
    lo = min(lo, select(mix(a0, a1, part.x), -1e9, part.x <= 0.0));
    hi = max(hi, select(mix(a0, a1, part.y), 1e9, part.y >= 1.0));
  }
  let starts = lo < -1e8;
  let ends = hi > 1e8;
  lo = max(lo, ol.near.x);
  hi = min(hi, ol.far.x);
  // Off the image: the rasteriser drops it
  if (lo >= hi) { lo = ol.near.x; hi = ol.far.x; }
  if (j == 0u) { return Knot(lo, starts); }
  if (j >= pieces) { return Knot(hi, ends); }

  var k = 1;
  if (!ol.lines[1].ok) { k = select(2, 0, ol.lines[0].ok); }
  let l = ol.lines[k];
  let a0 = dot(l.ends.xy, ol.u);
  let a1 = dot(l.ends.zw, ol.u);
  // Seen end on, or against the outline's way: evenly on the image
  if (a1 - a0 < 1.0) { return Knot(mix(lo, hi, f32(j) / f32(pieces)), false); }

  // The special knots before and after the even ones, and where those
  // start (ta, knot p) and end (tb, knot q). A start or end at the near
  // plane is behind the image, not at a face
  let fall = max(frame.drift.w, 1e-3);
  let near = 0.0501;
  let part = on_image(l.ends);
  let start_on = part.x <= 0.0;
  let end_on = part.y >= 1.0;
  let fall_in = start_on && l.r.x > 1e-4 && l.w.x > near;
  let fall_out = end_on && l.w.y > near;
  let mid = 0.5 * (l.r.x + l.r.y);
  let t_in = min(l.r.x + fall, mid);
  let t_out = max(l.r.y - fall, mid);
  var p = 0u;
  var ta = t_at(l, ol.u, lo);
  if (start_on) {
    p = 1u;
    ta = l.r.x;
    if (j == 1u) { return Knot(clamp(a0, lo, hi), false); }
    if (fall_in) {
      p = 2u;
      ta = t_in;
      if (j == 2u) { return Knot(clamp(along_at(l, ol.u, t_in), lo, hi), false); }
    }
  }
  var q = pieces;
  var tb = t_at(l, ol.u, hi);
  if (fall_out && pieces > p + 1u) {
    q = pieces - 1u;
    tb = t_out;
    if (j == q) { return Knot(clamp(along_at(l, ol.u, t_out), lo, hi), false); }
  }
  tb = max(tb, ta);

  // Even in m between, found by bisection: lambda in metres, sigma =
  // lambda w1 / ((1 - lambda) w0 + lambda w1) on the image, and the phase
  // function's forward lobe's halvings as a share of theirs over the
  // stretch, or of 2 when it changes less: a beam coming at the camera is
  // brightest in the few pixels where it's seen end on
  var d = normalize(s.dir + s.dir1);
  if (k == 0) { d = s.dir; } else if (k == 2) { d = s.dir1; }
  let w = frame.camera.xyz - o;
  let tc = dot(w, d);
  let dp2 = max(dot(w, w) - tc * tc, 1e-8);
  let g = frame.haze.z;
  let span = max(l.r.y - l.r.x, 1e-6);
  let w0 = mix(l.w.x, l.w.y, (ta - l.r.x) / span);
  let w1 = mix(l.w.x, l.w.y, (tb - l.r.x) / span);
  let lobe0 = lobe_at(ta, tc, dp2, g);
  let lobes = max(abs(lobe_at(tb, tc, dp2, g) - lobe0), 2.0);
  let total = 2.0 + abs(lobe_at(tb, tc, dp2, g) - lobe0) / lobes;
  let goal = total * f32(j - p) / f32(max(q - p, 1u));
  var lo_l = 0.0;
  var hi_l = 1.0;
  for (var i = 0; i < 16; i++) {
    let lambda = 0.5 * (lo_l + hi_l);
    let m = lambda + lambda * w1 / ((1.0 - lambda) * w0 + lambda * w1)
          + abs(lobe_at(mix(ta, tb, lambda), tc, dp2, g) - lobe0) / lobes;
    if (m < goal) { lo_l = lambda; } else { hi_l = lambda; }
  }
  return Knot(clamp(along_at(l, ol.u, mix(ta, tb, 0.5 * (lo_l + hi_l))), lo, hi), false);
}

// The phase function's forward lobe at t along a beam whose nearest point
// to the camera is at tc, dp2 the square of how near, in halvings: it goes
// as (1 + g^2 - 2 g cos theta)^-1.5
fn lobe_at(t: f32, tc: f32, dp2: f32, g: f32) -> f32 {
  let cos_theta = (tc - t) * inverseSqrt((t - tc) * (t - tc) + dp2);
  return 1.5 * log2(max(1.0 + g * g - 2.0 * g * cos_theta, 1e-6));
}

// The light along line l (direction d) at along-coordinate a, and sigma
// (px) there: fs_main's along and sigma, at the point of the line there
// rather than the one nearest a pixel's ray. The along is times s sin
// alpha, the line's distance from the camera, fs_pieces dividing by it
// again: but for fs_main's clamps, as a share
fn along_of(o: vec3f, d: vec3f, l: Line, u: vec2f, a: f32, beam: vec2f) -> vec2f {
  let t = t_at(l, u, a);
  let point = o + d * t;
  let cam = frame.camera.xyz;
  let to_cam = cam - point;
  let s = max(length(to_cam), 0.01);
  // s sin alpha, and as fs_main clamps them
  let lens = length(cross(to_cam, d));
  let clamped = max(lens, 0.01 * s);
  let scattering = frame.haze.x * density_at(point) * phase(dot(d, to_cam / s));
  let transmittance = exp(-frame.haze.y * haze_path(t, box_span(o, d).x, point, to_cam / s, s));
  let sigma = max(0.5 * (beam.x + beam.y * t) / (s * frame.viewport.z), select(0.6, -frame.kernel.y * dot(to_cam, frame.forward.xyz) / s, COMPACT));
  return vec2f(scattering * transmittance * lens / clamped, sigma);
}

fn pieces_vertex(vi: u32, ii: u32, sort: bool) -> PieceVaryings {
  let s = steps[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  if (sort && fans(s, o)) { return off_pieces(); }
  let ol = outline_of(o, s, beam);
  if (!ol.ok || (sort && !in_pass(s, ol, false))) { return off_pieces(); }

  // Corner vi % 2 (across) of knot vi / 2 of the trapezoid's pieces: the
  // renderer's index buffer makes each piece two triangles of its knots'
  // corners, so the GPU can shade a corner once for both pieces
  let pieces = clamp(u32(frame.camera.w), 1u, 64u);
  let knot = knot_of(o, s, ol, vi / 2u, pieces);
  let a = knot.a;
  let end = mix(ol.near, ol.far, clamp((a - ol.near.x) / max(ol.far.x - ol.near.x, 1e-6), 0.0, 1.0));
  let q = ol.u * a + ol.n * mix(end.y, end.z, f32(vi % 2u));

  var h0 = vec2f(0.0);
  var h1 = vec2f(0.0);
  if (ol.lines[0].ok) { h0 = along_of(o, s.dir, ol.lines[0], ol.u, a, beam); }
  if (s.duration > 0.0 && ol.lines[2].ok) { h1 = along_of(o, s.dir1, ol.lines[2], ol.u, a, beam); } else { h1 = h0; }
  // A sweep's end behind the camera can't be seen: its other end's will do
  if (!ol.lines[0].ok) { h0 = h1; }

  let w = frame.camera.xyz - o;
  let m0 = cross(w, s.dir);
  let m1 = cross(w, s.dir1);
  var v: PieceVaryings;
  v.position = clip_of(q);
  v.plane0 = m0 / (max(length(m0), 1e-9) * frame.viewport.z);
  v.plane1 = m1 / (max(length(m1), 1e-9) * frame.viewport.z);
  v.lens = vec2f(length(m0), length(m1));
  v.light = light_of(p, s);
  v.time = vec2f(s.t, s.duration);
  v.along = select(vec2f(h0.x, h1.x), vec2f(0.0), knot.past);
  v.sigma = vec2f(h0.y, h1.y);
  return v;
}

@vertex
fn vs_pieces(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> PieceVaryings {
  return pieces_vertex(vi, ii, true);
}

@vertex
fn vs_pieces_listed(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> PieceVaryings {
  return pieces_vertex(vi, listed(own_list(), ii), false);
}

@fragment
fn fs_pieces(in: PieceVaryings) -> @location(0) vec4f {
  // fs_main's shutter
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

  let ndc = vec2f(in.position.x / frame.viewport.x * 2.0 - 1.0, 1.0 - in.position.y / frame.viewport.y * 2.0);
  let ray = normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
  let e0 = dot(ray, in.plane0);
  var light: f32;
  if (duration > 0.0) {
    // fs_main's sweep: where in it the pixel is, and the Gaussian swept from
    // e(u_lo) to e(u_hi)
    let e1 = dot(ray, in.plane1);
    let de = e1 - e0;
    let u = sweep_u(e0, de, u_lo, u_hi, select(0.6, frame.kernel.y * dot(ray, frame.forward.xyz), COMPACT), in.lens.x, in.lens.y);
    let sigma = mix(in.sigma.x, in.sigma.y, u);
    let ea = e0 + u_lo * de;
    let eb = e0 + u_hi * de;
    var across: f32;
    if (COMPACT) {
      if (abs(eb - ea) > 0.02 * sigma) {
        across = bump_between(min(ea, eb) / sigma, max(ea, eb) / sigma) * frame.kernel.z / abs(de);
      } else {
        across = (u_hi - u_lo) * bump(0.5 * (ea + eb) / sigma) * frame.kernel.z / sigma;
      }
    } else if (abs(eb - ea) > 0.02 * sigma) {
      across = normal_between(min(ea, eb) / sigma, max(ea, eb) / sigma) / abs(de);
    } else {
      let e = 0.5 * (ea + eb);
      across = (u_hi - u_lo) * exp(-0.5 * e * e / (sigma * sigma)) / (2.5066283 * sigma);
    }
    light = mix(in.along.x, in.along.y, u) / max(mix(in.lens.x, in.lens.y, u), 1e-4) * across;
  } else if (COMPACT) {
    let sigma = in.sigma.x;
    light = in.along.x / max(in.lens.x, 1e-4) * bump(e0 / sigma) * frame.kernel.z / sigma;
  } else {
    let sigma = in.sigma.x;
    light = in.along.x / max(in.lens.x, 1e-4) * exp(-0.5 * e0 * e0 / (sigma * sigma)) / (2.5066283 * sigma);
  }
  return vec4f(in.light * (light * frame.viewport.w), 1.0);
}

// The pass lists, made on the GPU before the beams' passes. Sorting each
// instance on the CPU would need the vertex shaders' float maths to the
// bit, or a sweep on the edge of :lowres-sweep-px could be drawn twice or
// not at all; here it's the same line_of, and each instance lands in
// exactly one list. A prefix sum, not atomics, keeps each list in the
// instances' order, and so the blending's.
struct ListParams {
  n: u32,            // instances
  flags: u32,        // 1: wide sweeps to the half size; 2: fanning sweeps kept at full size;
                     // 4: the strips' lists, not the steps' (strip_list_of)
  full_indices: u32, // a full-size piece draw's indices (6 K), 0 per pixel
  half_indices: u32, // the half size's
}

@group(1) @binding(1) var<uniform> list_params: ListParams;
@group(1) @binding(2) var<storage, read_write> list_out: array<u32>;
// An instance's list (bits 30, 31) and how many of its workgroup's before
// it are in each list (10 bits each)
@group(1) @binding(3) var<storage, read_write> list_local: array<u32>;
// A workgroup's count in each list; then where its first goes in each
@group(1) @binding(4) var<storage, read_write> list_blocks: array<vec4u>;
// The beams' passes' indirect draws (render.clj, list-draw): an indexed
// and a plain one for lists 0 and 2, a plain one for list 1
@group(1) @binding(5) var<storage, read_write> list_draws: array<u32>;

const LIST_GROUP: u32 = 256u;
var<workgroup> list_scan: array<vec4u, 256>;

// Which list instance i goes in: in_pass's and fans' tests, at full size
// (the half size's pixels are exactly half of them, and the test squared)
fn list_of(i: u32) -> u32 {
  if ((list_params.flags & 4u) != 0u) { return strip_list_of(i); }
  let s = steps[i];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  if ((list_params.flags & 2u) != 0u && fans(s, o)) { return 1u; }
  if ((list_params.flags & 1u) != 0u && s.duration > 0.0) {
    let beam = vec2f(p.origin.w, p.beam.x);
    var lines = array<Line, 3>(line_of(o, s.dir, beam), line_of(o, normalize(s.dir + s.dir1), beam), line_of(o, s.dir1, beam));
    if (lines[0].ok && lines[2].ok) {
      let a = lines[0].ends - lines[2].ends;
      if (max(dot(a.xy, a.xy), dot(a.zw, a.zw)) > frame.shutter.z * frame.shutter.z) { return 2u; }
    }
  }
  return 0u;
}

// Hillis and Steele's inclusive scan of list_scan across the workgroup
fn scan_workgroup(l: u32) -> vec4u {
  for (var d = 1u; d < LIST_GROUP; d = d << 1u) {
    var v = vec4u(0u);
    if (l >= d) { v = list_scan[l - d]; }
    workgroupBarrier();
    list_scan[l] += v;
    workgroupBarrier();
  }
  return list_scan[l];
}

@compute @workgroup_size(256)
fn cs_classify(@builtin(global_invocation_id) g: vec3u, @builtin(local_invocation_id) l: vec3u,
               @builtin(workgroup_id) wg: vec3u) {
  let i = g.x;
  var c = 3u;
  if (i < list_params.n) { c = list_of(i); }
  // One counter per list, packed: a workgroup's counts fit in 10 bits
  let one = select(0u, 1u << (10u * c), c < 3u);
  list_scan[l.x] = vec4u(one, 0u, 0u, 0u);
  workgroupBarrier();
  let total = scan_workgroup(l.x).x;
  if (i < list_params.n) { list_local[i] = (c << 30u) | (total - one); }
  if (l.x == LIST_GROUP - 1u) {
    list_blocks[wg.x] = vec4u(total & 1023u, (total >> 10u) & 1023u, (total >> 20u) & 1023u, 0u);
  }
}

// One workgroup: each thread a run of the workgroups' counts
@compute @workgroup_size(256)
fn cs_scan(@builtin(local_invocation_id) l: vec3u) {
  let blocks = (list_params.n + LIST_GROUP - 1u) / LIST_GROUP;
  let per = (blocks + LIST_GROUP - 1u) / LIST_GROUP;
  let first = min(l.x * per, blocks);
  let last = min(first + per, blocks);
  var sum = vec4u(0u);
  for (var b = first; b < last; b++) { sum += list_blocks[b]; }
  list_scan[l.x] = sum;
  workgroupBarrier();
  let total = scan_workgroup(l.x);
  var at = total - sum;
  for (var b = first; b < last; b++) {
    let c = list_blocks[b];
    list_blocks[b] = at;
    at += c;
  }
  if (l.x == LIST_GROUP - 1u) {
    // drawIndexedIndirect: indices, instances, first index, base vertex,
    // first instance; drawIndirect: vertices, instances, first vertex,
    // first instance
    var k = array<u32, 3>(list_params.full_indices, 0u, list_params.half_indices);
    for (var c = 0u; c < 3u; c++) {
      let o = c * 12u;
      list_draws[o] = k[c];
      list_draws[o + 1u] = total[c];
      list_draws[o + 2u] = 0u;
      list_draws[o + 3u] = 0u;
      list_draws[o + 4u] = 0u;
      list_draws[o + 8u] = 6u;
      list_draws[o + 9u] = total[c];
      list_draws[o + 10u] = 0u;
      list_draws[o + 11u] = 0u;
    }
  }
}

@compute @workgroup_size(256)
fn cs_scatter(@builtin(global_invocation_id) g: vec3u, @builtin(workgroup_id) wg: vec3u) {
  let i = g.x;
  if (i >= list_params.n) { return; }
  let v = list_local[i];
  let c = v >> 30u;
  let at = list_blocks[wg.x][c] + ((v >> (10u * c)) & 1023u);
  list_out[c * (arrayLength(&list_out) / 3u) + at] = i;
}

// Runs of sweeps as strips (the renderer's :strips?). Consecutive sweeps of
// a projector that continue each other each drew their own margins, two
// and a half sigmas and half a pixel each side, over their neighbours: at
// the far end a sweep is a dozen pixels across and its margins four or
// five, and near the projector, where it's under a pixel, every sweep's
// margin covers the same few pixels. A strip's sweeps share their edges
// instead (render.clj gives them the same direction where they meet), so
// a pixel between them is shaded by one, and that one integrates the
// Gaussian across the whole strip, not just its own part of it.
//
// The strip in closed form: a pixel's signed distance from the plane
// through the camera and a beam (fs_main's e) is a sine of where that
// plane is as it turns about the camera's line to the projector, so given
// the sweep's own e0 and e1 the strip's ends' are sums of the two, the
// sines worked out on the CPU (render.clj, strip-runs). The light across is the sweep's own per
// pixel of e times the Gaussian's share between them: the light of the
// sweeps the pixel is in the tails of is taken to be its own, which the
// CPU sees to (about the same light per radian of turn, the same way).
// Only the ends of a strip, and its near and far ends, have margins.

struct StripStep {
  dir: vec3f,
  t: f32,
  light: vec3f,
  projector: f32,
  dir1: vec3f,
  duration: f32,
  // The strip's start's e is x e0 - y de (x 0: the sweep starts the
  // strip), its end's z e0 + w de (z 0: it ends it)
  join: vec4f,
  // xyz: the strip's first direction; w: the sign of e0 inside the sweep
  first: vec4f,
  // xyz: its last; w: the light per radian of the planes' turn of the
  // strip's first sweep over this one's
  last: vec4f,
  // x, y: the strip's light before the sweep and after it, over the
  // sweep's; z, w: the light per radian of the planes' turn of the sweeps
  // just before and after it, over its own
  parts: vec4f,
  // x: the light per radian of the strip's last sweep, over this one's
  end: vec4f,
}

@group(0) @binding(5) var<storage, read> strips: array<StripStep>;

// Packed four to a location: each location costs the M1 as much as a vec4
struct StripVaryings {
  @builtin(position) position: vec4f,
  @location(0) @interpolate(flat) origin: vec4f,  // w: the beam's diameter
  @location(1) @interpolate(flat) dir0: vec4f,    // w: its divergence
  @location(2) @interpolate(flat) dir1: vec4f,    // w: t
  @location(3) @interpolate(flat) light: vec4f,   // w: duration
  @location(4) @interpolate(flat) join: vec4f,
  @location(5) @interpolate(flat) parts: vec4f,
  // The strip's first sweep's density and its last's, over this one's
  @location(6) @interpolate(flat) ends: vec2f,
}

fn ray_at(q: vec2f) -> vec3f {
  let ndc = vec2f(q.x / frame.viewport.x * 2.0 - 1.0, 1.0 - q.y / frame.viewport.y * 2.0);
  return normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
}

fn image_dir(l: Line) -> vec2f {
  let d = l.ends.zw - l.ends.xy;
  let len = length(d);
  return select(vec2f(1.0, 0.0), d / len, len > 1e-4);
}

// The normal to line l (along u, the beam along d) on the side where a
// pixel's distance from the beam's plane has the sign outside: away from
// the sweep. A pixel off the line's middle says which, even for a sweep
// seen edge on, whose two lines are one
fn outward(l: Line, u: vec2f, w: vec3f, d: vec3f, outside: f32) -> vec2f {
  let n = vec2f(-u.y, u.x);
  let e = dot(ray_at(0.5 * (l.ends.xy + l.ends.zw) + n), cross(w, d));
  return select(-n, n, e * outside > 0.0);
}

fn off_strips() -> StripVaryings {
  var v: StripVaryings;
  v.position = vec4f(2.0, 2.0, 2.0, 1.0);
  return v;
}

// A strip's sweep's outline: its two lines from their starts (less half a
// beam's width there) to their ends (plus half), and the middle line's end
// to bend round a corner of the box. A side the strip goes on past has no
// margin; a side that ends it, the margin outward. The vertices of a side
// come from its line alone, so two sweeps meeting there share the edge
// exactly and the raster covers each pixel once. When the lines start at
// the projector (in the haze, in front of the camera) they all cross
// there: each sweep is the wedge ahead of that point, a fan about it, and
// the strip's first sweep adds what's behind it, out to the strip's last
// line, so the light around the point is drawn once, not by every sweep.
// Else the fan is about the outline's first corner. vs_strips' 9
// vertices: the hub, then the ring 1..8 (render.clj's strip-indices fan
// them).
// A strip is wide or not as a whole, by its ends' lines, as in_pass sorts
// a sweep by its own: all its sweeps in one pass
fn strip_wide(s: StripStep, o: vec3f, beam: vec2f) -> bool {
  let first = line_of(o, s.first.xyz, beam);
  let last = line_of(o, s.last.xyz, beam);
  if (first.ok && last.ok) {
    let d = first.ends - last.ends;
    return max(dot(d.xy, d.xy), dot(d.zw, d.zw)) > frame.shutter.z * frame.shutter.z;
  }
  return false;
}

// cs_classify's list for strip i: the half size's when it's wide
fn strip_list_of(i: u32) -> u32 {
  let s = strips[i];
  let p = projectors[u32(s.projector)];
  if ((list_params.flags & 1u) != 0u && strip_wide(s, p.origin.xyz, vec2f(p.origin.w, p.beam.x))) { return 2u; }
  return 0u;
}

@vertex
fn vs_strips(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> StripVaryings {
  return strip_vertex(vi, ii, false);
}

@vertex
fn vs_strips_listed(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> StripVaryings {
  return strip_vertex(vi, listed(own_list(), ii), true);
}

fn strip_vertex(vi: u32, ii: u32, sorted: bool) -> StripVaryings {
  let s = strips[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  if (!sorted && frame.shutter.w != 0.0 && strip_wide(s, o, beam) != (frame.shutter.w > 0.0)) { return off_strips(); }
  let last = line_of(o, s.last.xyz, beam);
  let l0 = line_of(o, s.dir, beam);
  let l2 = line_of(o, s.dir1, beam);
  if (!l0.ok || !l2.ok) { return off_strips(); }
  let l1 = line_of(o, normalize(s.dir + s.dir1), beam);
  let u0 = image_dir(l0);
  let u2 = image_dir(l2);
  let w = frame.camera.xyz - o;
  let sense = s.first.w;
  var m0 = vec2f(0.0);
  var m2 = vec2f(0.0);
  if (s.join.x == 0.0) { m0 = outward(l0, u0, w, s.dir, -sense); }
  if (s.join.z == 0.0) { m2 = outward(l2, u2, w, s.dir1, sense); }
  let b0 = l0.ends.zw + (m0 + u0) * l0.half.y;
  let b2 = l2.ends.zw + (m2 + u2) * l2.half.y;
  var b1 = 0.5 * (b0 + b2);
  if (l1.ok) { b1 = l1.ends.zw + image_dir(l1) * l1.half.y; }
  let hub = l0.r.x == 0.0 && l2.r.x == 0.0 && all(l0.ends.xy == l2.ends.xy);

  var q: vec2f;
  if (hub) {
    let c = l0.ends.xy;
    // Behind the point, from the first sweep only
    var back = array<vec2f, 3>(c, c, c);
    if (s.join.x == 0.0 && last.ok) {
      let ue = image_dir(last);
      let me = outward(last, ue, w, s.last.xyz, sense);
      back = array<vec2f, 3>(c + me * last.half.x, c + (me - ue) * last.half.x, c + (m0 - u0) * l0.half.x);
    }
    switch vi {
      case 0u: { q = c; }
      case 1u: { q = c + m0 * l0.half.x; }
      case 2u: { q = b0; }
      case 3u: { q = b1; }
      case 4u: { q = b2; }
      case 5u: { q = c + m2 * l2.half.x; }
      case 6u: { q = back[0]; }
      case 7u: { q = back[1]; }
      default: { q = back[2]; }
    }
  } else {
    let a0 = l0.ends.xy + (m0 - u0) * l0.half.x;
    let a2 = l2.ends.xy + (m2 - u2) * l2.half.x;
    switch vi {
      case 2u: { q = b0; }
      case 3u: { q = b1; }
      case 4u: { q = b2; }
      case 5u: { q = a2; }
      default: { q = a0; }
    }
  }

  var v: StripVaryings;
  v.position = clip_of(q);
  v.origin = vec4f(o, beam.x);
  v.dir0 = vec4f(s.dir, beam.y);
  v.dir1 = vec4f(s.dir1, s.t);
  v.light = vec4f(p.red.rgb * s.light.r + p.green.rgb * s.light.g + p.blue.rgb * s.light.b, s.duration);
  v.join = s.join;
  v.parts = s.parts;
  v.ends = vec2f(s.last.w, s.end.x);
  return v;
}

// The Gaussian's mean over e from a to b: light spread evenly over that
// range, at a pixel. fs_main's two cases, the narrow one for a range seen
// end on or near the projector's point, where it's f32's rounding
fn band(a: f32, b: f32, sigma: f32) -> f32 {
  if (abs(b - a) > 0.02 * sigma) {
    return normal_between(min(a, b) / sigma, max(a, b) / sigma) / abs(b - a);
  }
  let e = 0.5 * (a + b);
  return exp(-0.5 * e * e / (sigma * sigma)) / (2.5066283 * sigma);
}

// The standard normal's tail beyond |z| and exp(-z^2 / 2), from one exp
// (upper_tail's)
fn tail_of(z: f32) -> vec2f {
  let ex = exp(-0.5 * z * z);
  let t = 1.0 / (1.0 + 0.23164190 * abs(z));
  return vec2f(0.5 * t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * ex, ex);
}

// P(lo < Z sigma < hi) from the tails beyond lo and hi: normal_between's
// three cases
fn between(lo: f32, hi: f32, tlo: f32, thi: f32) -> f32 {
  if (lo >= 0.0) { return tlo - thi; }
  if (hi <= 0.0) { return thi - tlo; }
  return 1.0 - tlo - thi;
}

// Light l spread from a (the sweep's edge) to b (the strip's end), as
// dense as near at a (the next sweep's) and far at b (the strip's end's),
// a parabola between that holds l: so the tail of the next sweep is as it
// was, whatever the strip does farther on. The sweeps of a cone slow down
// towards its limbs, and a line (or one density) through the middle put
// too much of their light where they're fastest; near the projector, where
// a strip is a few pixels across, that's all of it. One path for all but
// the thinnest: the pixels next to each other are in different sweeps of
// a strip seen nearly edge on, and branches would run both ways
fn part(a: f32, b: f32, ta: vec2f, l: f32, near: f32, far: f32, sigma: f32) -> f32 {
  // Most of a strip's pixels are well inside a sweep, past the Gaussian's
  // reach of the rest: as fs_main, as cheap
  if (min(abs(a), abs(b)) > 4.0 * sigma && a * b > 0.0) { return 0.0; }
  let w = b - a;
  if (abs(w) <= 0.02 * sigma) { return l * band(a, b, sigma); }
  let tb = tail_of(b / sigma);
  let lo = min(a, b);
  let hi = max(a, b);
  let tl = select(tb, ta, a < b);
  let th = select(ta, tb, a < b);
  let p = between(lo, hi, tl.x, th.x);
  let s2 = sigma * sigma;
  let glo = tl.y * 0.39894228 / sigma;
  let ghi = th.y * 0.39894228 / sigma;
  // The Gaussian's moments over the range, about a
  let m1 = s2 * (glo - ghi) - a * p;
  let m2 = s2 * p + s2 * (lo * glo - hi * ghi) - 2.0 * a * (m1 + a * p) + a * a * p;
  // The density at x = (e - a) / w: near + c1 x + c2 x^2, its mean l / |w|
  let mean = l / abs(w);
  let c2 = 3.0 * (near + far) - 6.0 * mean;
  let c1 = far - near - c2;
  return max(near * p + c1 / w * m1 + c2 / (w * w) * m2, 0.0);
}

// fs_main's sweep, and the strip's light on either side of it
@fragment
fn fs_strips(in: StripVaryings) -> @location(0) vec4f {
  let row_open = in.position.y / frame.viewport.y * frame.shutter.y;
  let t0 = in.dir1.w;
  let duration = in.light.w;
  let u_lo = clamp((row_open - t0) / duration, 0.0, 1.0);
  let u_hi = clamp((row_open + frame.shutter.x - t0) / duration, 0.0, 1.0);
  if (u_hi <= u_lo) { discard; }

  let ndc = vec2f(in.position.x / frame.viewport.x * 2.0 - 1.0, 1.0 - in.position.y / frame.viewport.y * 2.0);
  let ray = normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
  let cam = frame.camera.xyz;
  let w = cam - in.origin.xyz;
  let pa = frame.viewport.z;

  // The e's from the ray's offset from the projector's point, and de from
  // the planes' difference: near the point a sweep is a hundredth of a
  // pixel across, and e1 - e0 of the rays themselves is f32's rounding.
  // fs_main doesn't mind (its range across is de's), the strip's does
  let wn = normalize(w);
  let off = ray - wn * dot(ray, wn);
  let n0 = normalize(cross(w, in.dir0.xyz));
  let n1 = normalize(cross(w, in.dir1.xyz));
  let e0 = dot(off, n0) / pa;
  let de = dot(off, n1 - n0) / pa;
  let e1 = e0 + de;
  let u = select(0.5, clamp(-e0 / de, u_lo, u_hi), abs(de) > 1e-6);
  let dir = normalize(mix(in.dir0.xyz, in.dir1.xyz, u));
  let span = box_span(in.origin.xyz, dir);
  if (span.y <= 0.0) { discard; }

  let b = dot(ray, dir);
  let sin2 = max(1.0 - b * b, 1e-8);
  let reach = (dot(dir, w) - b * dot(ray, w)) / sin2;
  let t = clamp(reach, span.x, span.y);
  let point = in.origin.xyz + dir * t;
  let s = max(dot(point - cam, ray), 0.01);
  let sin_alpha = max(sqrt(sin2), 0.01);

  let sigma = max(0.5 * (in.origin.w + in.dir0.w * t) / (s * pa), 0.6);
  let past = abs(reach - t) * sin_alpha / (s * pa);
  let cap = exp(-0.5 * past * past / (sigma * sigma));
  // The sweep's own light over its range of e, the strip's before it over
  // the rest of the way to the strip's start and after it to its end. A
  // strip's sweeps are all inside the shutter (render.clj), their range
  // e0 to e1, whose tails the three share
  let t0s = tail_of(e0 / sigma);
  let t1s = tail_of(e1 / sigma);
  var across: f32;
  if (abs(de) > 0.02 * sigma) {
    across = (u_hi - u_lo) * select(between(e1, e0, t1s.x, t0s.x), between(e0, e1, t0s.x, t1s.x), de > 0.0) / abs(de);
  } else {
    let e = 0.5 * (e0 + e1);
    across = (u_hi - u_lo) * exp(-0.5 * e * e / (sigma * sigma)) / (2.5066283 * sigma);
  }
  // The sweeps next to it as dense as its own over de, times theirs over
  // its per radian of the planes' turn
  let own = 1.0 / max(abs(de), 1e-9);
  if (in.join.x != 0.0) { across += part(e0, in.join.x * e0 - in.join.y * de, t0s, in.parts.x, in.parts.z * own, in.ends.x * own, sigma); }
  if (in.join.z != 0.0) { across += part(e1, in.join.z * e0 + in.join.w * de, t1s, in.parts.y, in.parts.w * own, in.ends.y * own, sigma); }
  across *= cap;

  let to_cam = normalize(cam - point);
  let scattering = frame.haze.x * density_at(point) * phase(dot(dir, to_cam));
  let transmittance = exp(-frame.haze.y * haze_path(t, span.x, point, to_cam, distance(cam, point)));
  let along = scattering * transmittance / (s * sin_alpha);

  return vec4f(in.light.rgb * (along * across * frame.viewport.w), 1.0);
}
