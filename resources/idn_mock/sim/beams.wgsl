// Beams in haze. Each instance is a beam step: for a short time the beam
// went one way from its projector, carrying light E (joules, per channel).
// The haze along it scatters part of that towards the camera; this adds
// what reaches each pixel into a float target.
//
// For a thin line seen from distance s, at angle alpha between the line and
// the pixel's ray, a pixel collects light in proportion to
//   E * density * transmittance * phase(theta) / (s * sin(alpha))
// (per metre of beam: E * density scattered, phase(theta) of it per
// steradian towards the camera; a metre of beam covers sin(alpha) / s of the
// image's angle). Across the line the light is spread by a Gaussian of the
// beam's width, at least a pixel, normalised so that it adds up to one pixel.
//
// The haze isn't even: its density is drifting 3D value noise, thinning
// towards the box's faces. Light is per laser line (joules) and becomes
// linear sRGB through the projector's colour matrix (its wavelengths).

struct Frame {
  view_proj: mat4x4f,
  camera: vec4f,      // xyz: position
  right: vec4f,       // xyz: the camera's right; w: tan(fov/2) * aspect
  up: vec4f,          // xyz: its up; w: tan(fov/2)
  forward: vec4f,     // xyz: where it looks
  box_min: vec4f,
  box_max: vec4f,
  viewport: vec4f,    // width, height, radians per pixel, exposure (per joule)
  haze: vec4f,        // density (scattering per metre), extinction per metre, g, back-scatter
  noise: vec4f,       // amount, 1 / scale (per metre), seed offset, time (s)
  drift: vec4f,       // xyz: metres a second; w: the falloff at the box's faces (m)
  shutter: vec4f,     // x: open (s); y: the rolling shutter's sweep (s)
}

struct Step {
  dir: vec3f,
  t: f32,             // seconds from the shutter opening
  light: vec3f,       // joules
  projector: f32,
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

struct Varyings {
  @builtin(position) position: vec4f,
  @location(0) @interpolate(flat) origin: vec3f,
  @location(1) @interpolate(flat) dir: vec3f,
  @location(2) @interpolate(flat) light: vec3f,
  @location(3) @interpolate(flat) span: vec4f,   // where it enters and leaves the haze (m), diameter (m), divergence
  @location(4) @interpolate(flat) t: f32,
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

@vertex
fn vs_main(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  let s = steps[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let span = box_span(o, s.dir);
  let reach = span.y;
  if (reach <= 0.0) { return off_screen(); }

  var c0 = frame.view_proj * vec4f(o + s.dir * span.x, 1.0);
  var c1 = frame.view_proj * vec4f(o + s.dir * reach, 1.0);
  // Clip what's behind the camera: an end there moves along the beam to
  // just in front of it
  let near = 0.05;
  if (c0.w < near && c1.w < near) { return off_screen(); }
  if (c0.w < near) { c0 = mix(c0, c1, (near - c0.w) / (c1.w - c0.w)); }
  if (c1.w < near) { c1 = mix(c1, c0, (near - c1.w) / (c0.w - c1.w)); }

  let s0 = to_screen(c0);
  let s1 = to_screen(c1);
  let along = s1 - s0;
  let len = length(along);
  let u = select(vec2f(1.0, 0.0), along / len, len > 1e-4);
  let n = vec2f(-u.y, u.x);
  // Three sigmas of the widest end, at least a pixel's, at most 32 pixels:
  // a beam wider than that is passing the lens, and faint
  let pa = frame.viewport.z;
  let w0 = (p.origin.w + p.beam.x * span.x) / (c0.w * pa);
  let w1 = (p.origin.w + p.beam.x * reach) / (c1.w * pa);
  // Each end three sigmas wide, at least a pixel's, at most 32 pixels: a
  // beam wider than that is passing the lens, and faint. A trapezoid, so a
  // beam coming at the camera doesn't widen all of its length
  let h0 = clamp(1.5 * w0, 1.5, 32.0) + 1.0;
  let h1 = clamp(1.5 * w1, 1.5, 32.0) + 1.0;

  // Two triangles over the segment, from bit masks: no vertex buffer
  let corner = vec2f(f32((0x32u >> vi) & 1u), f32((0x2cu >> vi) & 1u));
  let hw = mix(h0, h1, corner.x);
  let q = mix(s0 - u * h0, s1 + u * h1, corner.x) + n * hw * (corner.y * 2.0 - 1.0);

  var v: Varyings;
  v.position = vec4f(q.x / frame.viewport.x * 2.0 - 1.0, 1.0 - q.y / frame.viewport.y * 2.0, 0.5, 1.0);
  v.origin = o;
  v.dir = s.dir;
  v.light = p.red.rgb * s.light.r + p.green.rgb * s.light.g + p.blue.rgb * s.light.b;
  v.t = s.t;
  v.span = vec4f(span.x, reach, p.origin.w, p.beam.x);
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

fn hash3(p: vec3i) -> f32 {
  var h = u32(p.x) * 73856093u ^ u32(p.y) * 19349663u ^ u32(p.z) * 83492791u;
  h = (h ^ (h >> 13u)) * 1274126177u;
  h = h ^ (h >> 16u);
  return f32(h & 0xffffu) / 65535.0;
}

// Value noise in 0..1, smooth between lattice points
fn value_noise(p: vec3f) -> f32 {
  let i = vec3i(floor(p));
  let f = fract(p);
  let u = f * f * (3.0 - 2.0 * f);
  let a = mix(mix(hash3(i), hash3(i + vec3i(1, 0, 0)), u.x),
              mix(hash3(i + vec3i(0, 1, 0)), hash3(i + vec3i(1, 1, 0)), u.x), u.y);
  let b = mix(mix(hash3(i + vec3i(0, 0, 1)), hash3(i + vec3i(1, 0, 1)), u.x),
              mix(hash3(i + vec3i(0, 1, 1)), hash3(i + vec3i(1, 1, 1)), u.x), u.y);
  return mix(a, b, u.z);
}

fn fbm(p: vec3f) -> f32 {
  return 0.5 * value_noise(p) + 0.3 * value_noise(p * 2.03 + 17.0) + 0.2 * value_noise(p * 4.01 + 31.0);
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

@fragment
fn fs_main(in: Varyings) -> @location(0) vec4f {
  // A rolling shutter: each row's window opens a little later than the one
  // above
  let row_open = in.position.y / frame.viewport.y * frame.shutter.y;
  if (in.t < row_open || in.t >= row_open + frame.shutter.x) { discard; }

  // The pixel's ray
  let ndc = vec2f(in.position.x / frame.viewport.x * 2.0 - 1.0, 1.0 - in.position.y / frame.viewport.y * 2.0);
  let ray = normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
  let cam = frame.camera.xyz;

  // The closest points of the ray and the beam
  let w = cam - in.origin;
  let b = dot(ray, in.dir);
  let sin2 = max(1.0 - b * b, 1e-8);
  let t = clamp((dot(in.dir, w) - b * dot(ray, w)) / sin2, in.span.x, in.span.y);
  let point = in.origin + in.dir * t;
  let s = max(dot(point - cam, ray), 0.01);
  let miss = length(cam + ray * s - point);

  // Across the line: a Gaussian of the beam's width there, in pixels
  let pa = frame.viewport.z;
  let sigma = max(0.5 * (in.span.z + in.span.w * t) / (s * pa), 0.6);
  let d = miss / (s * pa);
  let across = exp(-0.5 * d * d / (sigma * sigma)) / (2.5066283 * sigma);

  // Along it: scattering, towards the camera, through the haze
  let to_cam = normalize(cam - point);
  let scattering = frame.haze.x * density_at(point) * phase(dot(in.dir, to_cam));
  // Lost on the way, at the mean density (the noise isn't integrated)
  let transmittance = exp(-frame.haze.y * (t + distance(cam, point)));
  let sin_alpha = max(sqrt(sin2), 0.01);
  let along = scattering * transmittance / (s * sin_alpha);

  return vec4f(in.light * (along * across * frame.viewport.w), 1.0);
}
