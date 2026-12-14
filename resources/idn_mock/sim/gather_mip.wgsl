// The gather's levels (gather.wgsl): each projector's block of the atlas
// summed into coarser columns of phi, two at a time, up to 256 columns a
// bin, and a mask a column of which of its 32 bins of theta have light.
// A workgroup takes 256 columns of one bin of one projector, in workgroup
// memory; the masks gather the bins' bits from every workgroup with
// atomicOr, so they're zeroed first (clear).

struct GMap {
  origin: vec4f,
  axis: vec4f,
  e1: vec4f,
  e2: vec4f,
  theta: vec4f,
  red: vec4f,
  green: vec4f,
  blue: vec4f,
  grid: vec4u,        // x, y: the block's corner; z: columns at level 0; w: levels
  masks: vec4u,       // x: its first mask
}

struct Counts {
  n: vec4u,           // x: masks in all; y: projectors
}

@group(0) @binding(0) var<storage, read> maps: array<GMap>;
@group(0) @binding(1) var level0: texture_2d<f32>;
@group(0) @binding(2) var levels: texture_storage_2d<rgba32float, write>;
@group(0) @binding(3) var<storage, read_write> masks: array<atomic<u32>>;
@group(0) @binding(4) var<uniform> counts: Counts;

const CHUNK: u32 = 256u;
const MAX_LEVEL: u32 = 8u;

var<workgroup> row: array<vec4f, 256>;

@compute @workgroup_size(64)
fn clear(@builtin(global_invocation_id) g: vec3u) {
  if (g.x < counts.n.x) { atomicStore(&masks[g.x], 0u); }
}

@compute @workgroup_size(256)
fn build(@builtin(workgroup_id) wg: vec3u, @builtin(local_invocation_index) li: u32) {
  let m = maps[wg.z];
  let nphi = m.grid.z;
  let bin = wg.y;
  let bit = 1u << bin;
  let col = wg.x * CHUNK + li;
  let here = col < nphi;
  var v = vec4f(0.0);
  if (here) { v = textureLoad(level0, vec2i(i32(m.grid.x + col), i32(m.grid.y + bin)), 0); }
  if (here && v.r + v.g + v.b > 0.0) { atomicOr(&masks[m.masks.x + col], bit); }
  row[li] = v;
  var n = CHUNK;
  // A fixed count, so the barriers stay in uniform control flow
  for (var l = 1u; l <= MAX_LEVEL; l++) {
    workgroupBarrier();
    n = n / 2u;
    var s = vec4f(0.0);
    if (li < n) { s = row[2u * li] + row[2u * li + 1u]; }
    workgroupBarrier();
    if (li < n) {
      row[li] = s;
      let nl = nphi >> l;
      let k = wg.x * n + li;
      if (l < m.grid.w && k < nl) {
        textureStore(levels, vec2i(i32(m.grid.x + nphi - 2u * nl + k), i32(m.grid.y + bin)), s);
        if (s.r + s.g + s.b > 0.0) { atomicOr(&masks[m.masks.x + 2u * nphi - 2u * nl + k], bit); }
      }
    }
  }
}
