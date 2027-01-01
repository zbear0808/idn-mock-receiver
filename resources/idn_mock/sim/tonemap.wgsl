// The float image of light to the 8-bit frame:
//  - the wide sweeps' light, drawn at half size, added back;
//  - the bloom (a share of the blurred image) added;
//  - out-of-gamut colours brought in by adding white until no component is
//    negative: laser lines are monochromatic, outside sRGB;
//  - a filmic curve (Narkowicz's fit of ACES, most of its toe gone), so bright
//    beams go towards white as they do on camera and dim ones still show;
//  - sRGB's transfer curve, a little grain, and a triangular dither so the
//    haze's gradients don't band once a video encoder has them.

@group(0) @binding(0) var hdr: texture_2d<f32>;

struct Params {
  frame: f32,   // the video frame's number, so the grain and dither move
  bloom: f32,   // its share
  grain: f32,   // its size, in display values
  low: f32,     // 1 when there's half-size light to add
}

@group(0) @binding(1) var<uniform> params: Params;
@group(0) @binding(2) var glow: texture_2d<f32>;
// The wide sweeps, at half size (1x1 and dark when render.clj draws none)
@group(0) @binding(3) var low: texture_2d<f32>;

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

// Narkowicz's fit of ACES has 0.03 and 0.59 here: a toe that shows dim light
// at a fifth of what it is, for a film's deep blacks. Beams from the side or
// far off are all in it, and an eye in a dark room sees them well. With
// these it starts at 0.86 of the light (more, and the haze behind a crowd's
// view goes grey), and from 1 up is within 0.01 of the fit
fn filmic(x: vec3f) -> vec3f {
  return clamp((x * (2.51 * x + 0.12)) / (x * (2.43 * x + 0.72) + 0.14), vec3f(0.0), vec3f(1.0));
}

fn hash(p: vec3u) -> f32 {
  var h = p.x * 73856093u ^ p.y * 19349663u ^ p.z * 83492791u;
  h = (h ^ (h >> 13u)) * 1274126177u;
  return f32(h & 0xffffu) / 65535.0;
}

// A smaller texture t at full-size pixel position, bilinear: texel
// centres sit at (i + 0.5) * full / small
fn upsample(t: texture_2d<f32>, position: vec2f, full: vec2f) -> vec3f {
  let size = vec2i(textureDimensions(t));
  let q = position * vec2f(size) / full - 0.5;
  let i = vec2i(floor(q));
  let f = fract(q);
  let a = textureLoad(t, clamp(i, vec2i(0), size - 1), 0).rgb;
  let b = textureLoad(t, clamp(i + vec2i(1, 0), vec2i(0), size - 1), 0).rgb;
  let c = textureLoad(t, clamp(i + vec2i(0, 1), vec2i(0), size - 1), 0).rgb;
  let d = textureLoad(t, clamp(i + vec2i(1, 1), vec2i(0), size - 1), 0).rgb;
  return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

@fragment
fn fs_main(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let full = vec2f(textureDimensions(hdr));
  var light = textureLoad(hdr, vec2i(position.xy), 0).rgb + params.bloom * upsample(glow, position.xy, full);
  if (params.low > 0.0) { light += upsample(low, position.xy, full); }
  light = light - min(min(min(light.r, light.g), light.b), 0.0);
  let mapped = encode_srgb(filmic(light));
  let p = vec3u(vec2u(position.xy), u32(params.frame));
  let grain = params.grain * (hash(p + vec3u(11u, 5u, 2u)) - 0.5);
  let dither = (hash(p) + hash(p + vec3u(7u, 3u, 1u)) - 1.0) / 255.0;
  return vec4f(clamp(mapped + grain + dither, vec3f(0.0), vec3f(1.0)), 1.0);
}
