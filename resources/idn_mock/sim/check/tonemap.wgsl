// The float target to 8 bits for the PNG and the preview, and a test pattern
// whose every texel is known, to check row padding in the read-back.

@group(0) @binding(0) var hdr: texture_2d<f32>;

struct Params {
  exposure: f32,
  pad0: f32,
  pad1: f32,
  pad2: f32,
}

@group(0) @binding(1) var<uniform> params: Params;

@vertex
fn vs_main(@builtin(vertex_index) v: u32) -> @builtin(position) vec4f {
  // One triangle over the whole target: (-1,-1) (3,-1) (-1,3).
  let p = vec2f(f32((v << 1u) & 2u), f32(v & 2u));
  return vec4f(p * 2.0 - 1.0, 0.0, 1.0);
}

// Linear to sRGB's transfer curve: the target is unorm, not -srgb, so the
// encoding is ours.
fn encode_srgb(c: vec3f) -> vec3f {
  let low = c * 12.92;
  let high = 1.055 * pow(c, vec3f(1.0 / 2.4)) - 0.055;
  return select(high, low, c <= vec3f(0.0031308));
}

@fragment
fn fs_main(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let light = textureLoad(hdr, vec2i(position.xy), 0).rgb;
  // Exponential exposure: never clips, saturates smoothly where beams stack.
  let mapped = vec3f(1.0) - exp(-params.exposure * max(light, vec3f(0.0)));
  return vec4f(encode_srgb(mapped), 1.0);
}

@fragment
fn fs_pattern(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let p = vec2u(position.xy);
  let k = vec3u(p.x & 255u, p.y & 255u, (p.x * 7u + p.y * 3u) & 255u);
  return vec4f(vec3f(k) / 255.0, 1.0);
}
