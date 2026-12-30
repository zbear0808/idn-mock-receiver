// The angular gather (the renderer's :method :gather), appended to
// beams.wgsl: its Frame, Step, Projector, bindings and haze functions.
//
// Every beam of a projector at O lies, on the image, on a line through O's
// own image point (the epipole), and a pixel's ray r gets light only from
// the beams in one plane: the one through the camera C, O and r. Around the
// axis a = (C - O) / D, a beam's direction d has an azimuth phi (which
// plane) and a polar angle theta (where in it); the ray has phi_r and
// theta_r, and meets the beams of its plane with theta < theta_r, at
//   s = D sin(theta) / sin(theta_r - theta)   along the ray,
//   t = D sin(theta_r) / sin(theta_r - theta) along the beam,
// and s sin(alpha) (fs_main's) is D sin(theta), the camera's distance from
// the beam's line. So with a projector's light binned in (phi, theta), E
// a bin, a pixel collects
//   (1 / D) sum over theta bins of f(theta) sum over phi bins of E g / sin(theta)
// f being fs_main's scattering x density x phase x transmittance at the
// point where the ray meets the bin's beams, and g its Gaussian across in
// pixels: the ray is sin(theta_r) (phi_r - phi) / pa pixels off a plane.
//
// So: (1) vs_splat / fs_splat draw each projector's wide sweeps into its
// block of an atlas (rgba32float): phi across, BINS of theta down, a sweep
// a segment whose light each cell gets by the length of it the cell
// clips; rgb the joules of each laser line over sin(theta), alpha those
// times the row they're at (a centroid: where in its bin the light is);
// (2) gather_mip.wgsl sums the cells into coarser columns of phi (levels,
// up to 256 columns a bin) and a mask a column of which bins have light
// (32 bits: BINS is 32 at most); (3) fs_gather, a full-screen pass at the
// half size, loops over the projectors, picks the level whose columns are
// 1.67 sigma or wider at its pixel (near the epipole a column of phi spans
// few pixels), reads four columns' masks, and for each bin with light on
// the ray's stretch in the haze, weights the four columns by the Gaussian
// (integrated over each, as the light is spread evenly in it) and
// evaluates f once, at the bin's centroid. The cost is pixels x projectors
// reaching them x bins they cross, not the steps' outlines.
//
// What's left to the scatter passes: still beams, steps and narrow sweeps
// at full size (vs_main, as ever), and in the half-size pass (vs_rest) the
// wide sweeps that fan across the lens or pass so near it that their own
// width is more than LENS_PX of the image's pixels there (the gather takes
// sigma at its 0.6 px floor). A rolling shutter isn't gathered at all
// (render.clj falls back to scatter).

struct GMap {
  origin: vec4f,      // xyz: the projector; w: D, its distance from the camera
  axis: vec4f,        // xyz: a, from it to the camera; w: the first bin's theta
  e1: vec4f,          // xyz: phi's zero; w: the first column's phi
  e2: vec4f,          // xyz: a x e1; w: radians of phi a column at level 0
  theta: vec4f,       // x: radians of theta a bin; y: its inverse; z: columns a radian; w: 1 when phi goes all round
  red: vec4f,         // the colour matrix, as Projector's
  green: vec4f,
  blue: vec4f,
  grid: vec4u,        // x, y: the block's corner in the atlas; z: columns at level 0 (0: no map); w: levels
  masks: vec4u,       // x: its first mask
}

struct GParams {
  size: vec4f,        // the atlas's width, height; the projectors; 0
}

@group(1) @binding(0) var<storage, read> maps: array<GMap>;
@group(1) @binding(1) var<uniform> gparams: GParams;
@group(1) @binding(2) var<storage, read> masks: array<u32>;
@group(1) @binding(3) var level0: texture_2d<f32>;
@group(1) @binding(4) var levels: texture_2d<f32>;

// render.clj puts its :gather-bins here
const BINS: u32 = 8u;
const TAU: f32 = 6.2831853;
// A sweep whose beam is wider than this many of the image's pixels where it
// passes closest to the camera stays with the scatter passes, which have
// the beam's own width; the gather has its floor
const LENS_PX: f32 = 3.0;

// Is the camera so close to a line of the sweep that the beam is wide there?
// In the image's pixels (this pass's radians a pixel over forward.w: exactly
// the full size's), so both passes would say the same
fn near_lens(s: Step, o: vec3f, beam: vec2f) -> bool {
  let w = frame.camera.xyz - o;
  let pa = frame.viewport.z / frame.forward.w;
  for (var i = 0; i < 3; i++) {
    var d = s.dir;
    if (i == 1) { d = normalize(s.dir + s.dir1); } else if (i == 2) { d = s.dir1; }
    let tb = dot(w, d);
    if (tb <= 0.0) { continue; }
    if (0.5 * (beam.x + beam.y * tb) > LENS_PX * length(cross(w, d)) * pa) { return true; }
  }
  return false;
}

// Does the gather draw this one? A sweep, wide (in_pass's test) when there's
// a half size, not fanning, not near the lens. vs_rest and vs_splat both
// ask with the gather's own Frame, so each sweep goes to one of them
fn gathered(s: Step, o: vec3f, beam: vec2f, ol: Outline) -> bool {
  if (s.duration <= 0.0 || !ol.lines[0].ok || !ol.lines[2].ok) { return false; }
  if (frame.shutter.w != 0.0 && !in_pass(s, ol, false)) { return false; }
  return !fans(s, o) && !near_lens(s, o, beam);
}

// What this pass has (in_pass) that the gather doesn't, as main_vertex draws
// it: the half size's wide sweeps near the lens or fanning; with no half
// size, all but the gathered sweeps. Frame.shutter.w 2 (render.clj, the
// full size in pieces) leaves the fanning ones to the full size's vs_fans
@vertex
fn vs_rest(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> Varyings {
  let s = steps[ii];
  let p = projectors[u32(s.projector)];
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  if (frame.shutter.w > 1.5 && fans(s, o)) { return off_screen(); }
  let ol = outline_of(o, s, beam);
  if (!ol.ok || !in_pass(s, ol, false) || gathered(s, o, beam, ol)) { return off_screen(); }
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

// Where direction d falls in map m: columns of phi and bins of theta from
// the block's corner. phi is wrapped to within half a turn of the block's
// middle, so a partial block's neighbours stay neighbours
fn map_xy(m: GMap, d: vec3f) -> vec2f {
  let th = acos(clamp(dot(d, m.axis.xyz), -1.0, 1.0));
  let half = 0.5 * f32(m.grid.z) * m.e2.w;
  var ph = atan2(dot(d, m.e2.xyz), dot(d, m.e1.xyz)) - m.e1.w - half;
  ph = ph - TAU * floor((ph + PI) / TAU) + half;
  return vec2f(ph * m.theta.z, (th - m.axis.w) * m.theta.y);
}

struct SplatVaryings {
  @builtin(position) position: vec4f,
  @location(0) @interpolate(flat) seg: vec4f,   // the sweep's ends in its block (columns, bins)
  @location(1) @interpolate(flat) light: vec3f, // joules a line
  @location(2) @interpolate(flat) projector: u32,
}

fn off_splat() -> SplatVaryings {
  var v: SplatVaryings;
  v.position = vec4f(2.0, 2.0, 2.0, 1.0);
  return v;
}

// A quad a cell wider than the sweep's segment all round, so every cell it
// touches is shaded (a cell it touches has its centre within 0.71 of it).
// Vertices 6 to 11 draw it again a turn round when it crosses the seam of
// a block that goes all round
@vertex
fn vs_splat(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> SplatVaryings {
  let s = steps[ii];
  let pi = u32(s.projector);
  let p = projectors[pi];
  let m = maps[pi];
  if (m.grid.z == 0u) { return off_splat(); }
  let o = p.origin.xyz;
  let beam = vec2f(p.origin.w, p.beam.x);
  let ol = outline_of(o, s, beam);
  if (!ol.ok || !gathered(s, o, beam, ol)) { return off_splat(); }
  var c0 = map_xy(m, s.dir);
  var c1 = map_xy(m, s.dir1);
  let n = f32(m.grid.z);
  let full = m.theta.w > 0.5;
  if (full && c1.x - c0.x > 0.5 * n) { c1.x -= n; } else if (full && c0.x - c1.x > 0.5 * n) { c1.x += n; }
  if (vi >= 6u) {
    if (!full) { return off_splat(); }
    if (min(c0.x, c1.x) < 0.0) { c0.x += n; c1.x += n; }
    else if (max(c0.x, c1.x) > n) { c0.x -= n; c1.x -= n; }
    else { return off_splat(); }
  }
  let dv = c1 - c0;
  let len = length(dv);
  let u = select(vec2f(1.0, 0.0), dv / len, len > 1e-6);
  let nn = vec2f(-u.y, u.x);
  let k = vi % 6u;
  let corner = vec2f(f32((0x32u >> k) & 1u), f32((0x2cu >> k) & 1u));
  let q = mix(c0 - u, c1 + u, corner.x) + nn * mix(-1.0, 1.0, corner.y) + vec2f(f32(m.grid.x), f32(m.grid.y));
  var v: SplatVaryings;
  v.position = vec4f(q.x / gparams.size.x * 2.0 - 1.0, 1.0 - q.y / gparams.size.y * 2.0, 0.5, 1.0);
  v.seg = vec4f(c0, c1);
  v.light = s.light;
  v.projector = pi;
  return v;
}

// The share of the segment this cell clips (Liang-Barsky), its light over
// sin(theta) there, and that times the row for the centroid
@fragment
fn fs_splat(in: SplatVaryings) -> @location(0) vec4f {
  let m = maps[in.projector];
  let cell = floor(in.position.xy) - vec2f(f32(m.grid.x), f32(m.grid.y));
  if (cell.x < 0.0 || cell.x >= f32(m.grid.z) || cell.y < 0.0 || cell.y >= f32(BINS)) { discard; }
  let a = in.seg.xy;
  let d = in.seg.zw - a;
  var lo = 0.0;
  var hi = 1.0;
  if (length(d) < 1e-6) {
    // A point: the one cell it's in, half-open
    if (any(a < cell) || any(a >= cell + 1.0)) { discard; }
  } else {
    let p = vec4f(-d.x, d.x, -d.y, d.y);
    let q = vec4f(a.x - cell.x, cell.x + 1.0 - a.x, a.y - cell.y, cell.y + 1.0 - a.y);
    for (var i = 0; i < 4; i++) {
      if (abs(p[i]) < 1e-9) {
        // Along an edge: half-open, so the cell on one side has it. A
        // projector whose beams all lie in one plane through the camera
        // puts them on a column's edge exactly (render.clj's margin)
        if (q[i] < 0.0 || (q[i] <= 0.0 && (i & 1) == 1)) { discard; }
      } else if (p[i] < 0.0) {
        lo = max(lo, q[i] / p[i]);
      } else {
        hi = min(hi, q[i] / p[i]);
      }
    }
    if (hi <= lo) { discard; }
  }
  let y = a.y + d.y * 0.5 * (lo + hi);
  let th = m.axis.w + y * m.theta.x;
  // D sin(theta) is the camera's distance from the beam's line: kept a
  // millimetre or more (a beam nearer than that is near_lens's anyway)
  let e = in.light * ((hi - lo) / max(sin(th), 1e-3 / m.origin.w));
  return vec4f(e, (e.r + e.g + e.b) * y);
}

@vertex
fn vs_full(@builtin(vertex_index) vi: u32) -> @builtin(position) vec4f {
  return vec4f(f32((vi << 1u) & 2u) * 2.0 - 1.0, f32(vi & 2u) * 2.0 - 1.0, 0.5, 1.0);
}

// Level l's column k, bin b: level 0 is the atlas the splat drew, the rest
// gather_mip.wgsl's, at a column offset of nphi - 2 (nphi >> l)
fn gather_texel(at: vec2i, l: u32, b: u32) -> vec4f {
  if (l == 0u) { return textureLoad(level0, at + vec2i(0, i32(b)), 0); }
  return textureLoad(levels, at + vec2i(0, i32(b)), 0);
}

@fragment
fn fs_gather(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let ndc = vec2f(position.x / frame.viewport.x * 2.0 - 1.0, 1.0 - position.y / frame.viewport.y * 2.0);
  let ray = normalize(frame.forward.xyz + ndc.x * frame.right.w * frame.right.xyz + ndc.y * frame.up.w * frame.up.xyz);
  let cam = frame.camera.xyz;
  let pa = frame.viewport.z;
  let span = box_span(cam, ray);
  if (span.y <= 0.0) { return vec4f(0.0, 0.0, 0.0, 1.0); }
  let sigma = 0.6;
  var total = vec3f(0.0);
  let count = u32(gparams.size.z);
  for (var pi = 0u; pi < count; pi++) {
    // Field by field, not the whole GMap: most projectors are passed over
    // after a few of them, and a copy of all forty is registers
    let grid = maps[pi].grid;
    let nphi = grid.z;
    if (nphi == 0u) { continue; }
    let axis = maps[pi].axis;
    let cr = clamp(dot(ray, axis.xyz), -1.0, 1.0);
    let th_r = acos(cr);
    let th_lo = axis.w;
    if (th_r <= th_lo) { continue; }
    let sr = sqrt(max(1.0 - cr * cr, 0.0));
    let d = maps[pi].origin.w;
    let theta = maps[pi].theta;
    // The bins of theta the ray meets in the haze: from where it enters the
    // box to where it leaves, or to its own direction, never reached
    let th_in = atan2(span.x * sr, d + span.x * cr);
    let th_out = min(atan2(span.y * sr, d + span.y * cr), th_r);
    let y_in = (th_in - th_lo) * theta.y;
    let y_out = (th_out - th_lo) * theta.y;
    if (y_out < 0.0 || y_in >= f32(BINS)) { continue; }
    let b_lo = u32(clamp(floor(y_in), 0.0, f32(BINS - 1u)));
    let b_hi = u32(clamp(floor(y_out), 0.0, f32(BINS - 1u)));
    let rows = (0xffffffffu >> (31u - b_hi)) & (0xffffffffu << b_lo);

    let e1 = maps[pi].e1;
    let h0 = maps[pi].e2.w;
    let half = 0.5 * f32(nphi) * h0;
    var ph = atan2(dot(ray, maps[pi].e2.xyz), dot(ray, e1.xyz)) - e1.w - half;
    ph = ph - TAU * floor((ph + PI) / TAU) + half;
    let x = ph * theta.z;
    let full = theta.w > 0.5;

    // The level: columns at least 1.67 sigma wide here, so four of them
    // span the Gaussian to 2.5 sigma either side
    let px_column = sr * h0 / pa;
    let want = 1.67 * sigma / max(px_column, 1e-9);
    let l = u32(clamp(ceil(log2(max(want, 1.0))), 0.0, f32(grid.w - 1u)));
    let nl = i32(nphi >> l);
    let scale = f32(1u << l);
    if (!full && (x < -2.0 * scale || x > f32(nphi) + 2.0 * scale)) { continue; }
    let xl = x / scale;
    // All round, fewer than four columns are each read once, at their
    // nearest turn
    let taps = select(4, min(4, nl), full);
    let k0 = i32(round(xl)) - taps / 2;
    // Where level l's columns start in the atlas, and its masks
    let column0 = i32(grid.x) + select(i32(nphi) - 2 * nl, 0, l == 0u);
    let mask0 = maps[pi].masks.x + 2u * nphi - 2u * u32(nl);
    var ks = vec4i(-1);
    var mask = 0u;
    for (var j = 0; j < taps; j++) {
      var k = k0 + j;
      // nl is a power of two: a mask, not an integer modulo (15% of the pass)
      if (full) { k = k & (nl - 1); }
      if (k >= 0 && k < nl) {
        ks[j] = k;
        mask |= masks[mask0 + u32(k)];
      }
    }
    mask &= rows;
    if (mask == 0u) { continue; }

    // Each column's share: the Gaussian over it, the light being even in it
    let width = px_column * scale;
    var w = vec4f(0.0);
    for (var j = 0; j < taps; j++) {
      let lo_px = (f32(k0 + j) - xl) * width;
      if (ks[j] >= 0) {
        if (width > 0.02 * sigma) {
          w[j] = normal_between(lo_px / sigma, (lo_px + width) / sigma) / width;
        } else {
          let c = lo_px + 0.5 * width;
          w[j] = exp(-0.5 * c * c / (sigma * sigma)) / (2.5066283 * sigma);
        }
      }
    }

    // Where the beams enter the box matters only for a projector outside it
    let o = maps[pi].origin.xyz;
    let outside = any(o < frame.box_min.xyz) || any(o > frame.box_max.xyz);
    let off_axis = (ray - axis.xyz * cr) / max(sr, 1e-6);

    let row0 = i32(grid.y);
    var sum = vec3f(0.0);
    loop {
      if (mask == 0u) { break; }
      let b = firstTrailingBit(mask);
      mask &= mask - 1u;
      var v = vec4f(0.0);
      for (var j = 0; j < taps; j++) {
        if (w[j] > 0.0) { v += w[j] * gather_texel(vec2i(column0 + ks[j], row0), l, b); }
      }
      let e = v.r + v.g + v.b;
      if (e <= 0.0) { continue; }
      let th = th_lo + (v.a / e) * theta.x;
      let sa = sin(th_r - th);
      if (th >= th_r || sa < 1e-5) { continue; }
      let s = d * sin(th) / sa;
      if (s < span.x || s > span.y) { continue; }
      let t = d * sr / sa;
      let point = cam + ray * s;
      // The beam and the ray are theta_r - theta apart: from the angles,
      // not (point - o) / t, which is nothing over nothing where the ray
      // passes through the projector
      let scattering = frame.haze.x * density_at(point) * phase(-cos(th_r - th));
      // Only what's in the box is haze (beams.wgsl's haze_path): the ray's
      // from span.x, the beam's from where it enters
      var entry = 0.0;
      if (outside) { entry = min(box_span(o, axis.xyz * cos(th) + off_axis * sin(th)).x, t); }
      let transmittance = exp(-frame.haze.y * (t - entry + s - span.x));
      sum += v.rgb * (scattering * transmittance);
    }
    total += (maps[pi].red.rgb * sum.r + maps[pi].green.rgb * sum.g + maps[pi].blue.rgb * sum.b) / d;
  }
  return vec4f(total * frame.viewport.w, 1.0);
}
