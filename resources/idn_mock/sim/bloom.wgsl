// Bloom: the light's glow, the lens's and the eye's, not the haze's. The
// float image at a quarter of its size, blurred both ways; the tone map adds
// a share of it back.

@group(0) @binding(0) var source: texture_2d<f32>;
// fs_down's: the wide sweeps at half size (1x1 and dark when there are none)
@group(0) @binding(1) var low: texture_2d<f32>;

@vertex
fn vs_main(@builtin(vertex_index) v: u32) -> @builtin(position) vec4f {
  let p = vec2f(f32((v << 1u) & 2u), f32(v & 2u));
  return vec4f(p * 2.0 - 1.0, 0.0, 1.0);
}

// tonemap.wgsl's upsample: the half-size light at a full-size pixel
fn low_at(p: vec2i, full: vec2f) -> vec3f {
  let size = vec2i(textureDimensions(low));
  let q = (vec2f(p) + 0.5) * vec2f(size) / full - 0.5;
  let i = vec2i(floor(q));
  let f = fract(q);
  let a = textureLoad(low, clamp(i, vec2i(0), size - 1), 0).rgb;
  let b = textureLoad(low, clamp(i + vec2i(1, 0), vec2i(0), size - 1), 0).rgb;
  let c = textureLoad(low, clamp(i + vec2i(0, 1), vec2i(0), size - 1), 0).rgb;
  let d = textureLoad(low, clamp(i + vec2i(1, 1), vec2i(0), size - 1), 0).rgb;
  return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

// A 4x4 box of the full image a texel (the half-size light added, as the
// tone map adds it), its light clamped so one hot pixel doesn't glow like a
// beam
@fragment
fn fs_down(@builtin(position) position: vec4f) -> @location(0) vec4f {
  let size = vec2i(textureDimensions(source));
  let full = vec2f(size);
  let base = vec2i(position.xy) * 4;
  var sum = vec3f(0.0);
  for (var y = 0; y < 4; y++) {
    for (var x = 0; x < 4; x++) {
      let p = min(base + vec2i(x, y), size - 1);
      let c = textureLoad(source, p, 0).rgb + low_at(p, full);
      sum += clamp(c, vec3f(0.0), vec3f(50.0));
    }
  }
  return vec4f(sum / 16.0, 1.0);
}

// 13 taps of a Gaussian, sigma 3 quarter-size texels (12 of the full image)
fn blur(position: vec4f, step: vec2i) -> vec4f {
  let size = vec2i(textureDimensions(source));
  let p = vec2i(position.xy);
  var sum = vec3f(0.0);
  var weight = 0.0;
  for (var i = -6; i <= 6; i++) {
    let w = exp(-0.5 * f32(i * i) / 9.0);
    let q = clamp(p + step * i, vec2i(0), size - 1);
    sum += w * textureLoad(source, q, 0).rgb;
    weight += w;
  }
  return vec4f(sum / weight, 1.0);
}

@fragment
fn fs_blur_h(@builtin(position) position: vec4f) -> @location(0) vec4f {
  return blur(position, vec2i(1, 0));
}

@fragment
fn fs_blur_v(@builtin(position) position: vec4f) -> @location(0) vec4f {
  return blur(position, vec2i(0, 1));
}
