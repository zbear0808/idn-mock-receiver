// The fallback when a GPU can blend neither float format precisely enough:
// the same quads added as fixed point into four atomic<u32> per pixel.

struct Quad {
  rect: vec4f,
  colour: vec4f,
}

struct Params {
  width: u32,
  height: u32,
  count: u32,
  scale: f32,     // fixed-point units per 1.0
  groups_x: u32,  // workgroups per row of the dispatch: 1M quads is more than one dimension allows
  pad0: u32,
  pad1: u32,
  pad2: u32,
}

@group(0) @binding(0) var<storage, read> quads: array<Quad>;
@group(0) @binding(1) var<uniform> params: Params;
@group(0) @binding(2) var<storage, read_write> accum: array<atomic<u32>>;

@compute @workgroup_size(64)
fn main(@builtin(workgroup_id) group: vec3u, @builtin(local_invocation_index) lane: u32) {
  let qi = group.x + group.y * params.groups_x;
  if (qi >= params.count) {
    return;
  }
  let q = quads[qi];
  let x0 = i32(q.rect.x);
  let y0 = i32(q.rect.y);
  let w = u32(q.rect.z);
  let h = u32(q.rect.w);
  let add = vec4u(round(q.colour * params.scale));
  // A workgroup per quad, its 64 lanes striding over the quad's pixels.
  for (var k = lane; k < w * h; k += 64u) {
    let x = x0 + i32(k % w);
    let y = y0 + i32(k / w);
    if (x >= 0 && y >= 0 && u32(x) < params.width && u32(y) < params.height) {
      let base = (u32(y) * params.width + u32(x)) * 4u;
      atomicAdd(&accum[base], add.x);
      atomicAdd(&accum[base + 1u], add.y);
      atomicAdd(&accum[base + 2u], add.z);
      atomicAdd(&accum[base + 3u], add.w);
    }
  }
}
