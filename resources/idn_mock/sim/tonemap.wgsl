// The float image of light to the 8-bit frame: exposure is already in the
// light; here 1 - exp(-x) per channel (it never clips, and saturates where
// beams stack), sRGB's transfer curve, and a little triangular dither so the
// haze's gradients don't band once a video encoder has them.

@group(0) @binding(0) var hdr: texture_2d<f32>;

struct Params {
  frame: f32,   // the video frame's number, so the dither moves
  pad0: f32,
  pad1: f32,
  pad2: f32,
}

@group(0) @binding(1) var<uniform> params: Params;

@vertex
fn vs_main(@builtin(vertex_index) v: u32) -> @builtin(position) vec4f {
  // One triangle over the whole target: (-1,-1) (3,-1) (-1,3)
  let p = vec2f(f32((v << 1u) & 2u), f32(v & 2u));
  return vec4f(p * 2.0 - 1.0, 0.0, 1.0);
}

fn encode_srgb(c: vec3f) -> vec3f {
  let low = c * 12.92;
  let high = 1.055 * pow(c, vec3f(1.0 / 2.4)) - 0.055;
  return select(high, low, c <= vec3f(0.0031308));
}

fn hash(p: vec3u) -> f32 {
  var h = p.x * 73856093u ^ p.y * 19349663u ^ p.z * 83492791u;
  h = (h ^ (h >> 13u)) * 1274126177u;
  return f32(h & 0xffffu) / 65535.0;
}

@fragment
fn fs_main(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let light = max(textureLoad(hdr, vec2i(position.xy), 0).rgb, vec3f(0.0));
  let mapped = encode_srgb(vec3f(1.0) - exp(-light));
  let p = vec3u(vec2u(position.xy), u32(params.frame));
  let dither = (hash(p) + hash(p + vec3u(7u, 3u, 1u)) - 1.0) / 255.0;
  return vec4f(clamp(mapped + dither, vec3f(0.0), vec3f(1.0)), 1.0);
}
