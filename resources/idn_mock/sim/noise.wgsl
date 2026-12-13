// The haze's noise, made once: three octaves of value noise in a 3D texture
// that tiles, for the beams to sample with the hardware's trilinear filter
// rather than hashing 48 lattice points a pixel (beams.wgsl).
//
// The texture spans PERIOD lattice cells of the first octave each way. The
// octaves' lattices are 1, 2 and 4 to the cell, each hashed modulo its
// period, so the sum tiles exactly. Texels go out as f16, two to a u32, for
// a copy into an r16float texture.

const SIZE: u32 = 128u;          // texels each way
const PERIOD: f32 = 16.0;        // lattice cells across the texture

@group(0) @binding(0) var<storage, read_write> texels: array<u32>;

fn hash3(p: vec3i, period: i32) -> f32 {
  let q = ((p % period) + period) % period;
  var h = u32(q.x) * 73856093u ^ u32(q.y) * 19349663u ^ u32(q.z) * 83492791u;
  h = (h ^ (h >> 13u)) * 1274126177u;
  h = h ^ (h >> 16u);
  return f32(h & 0xffffu) / 65535.0;
}

// Value noise in 0..1, smooth between lattice points, tiling every period
fn value_noise(p: vec3f, period: i32) -> f32 {
  let i = vec3i(floor(p));
  let f = fract(p);
  let u = f * f * (3.0 - 2.0 * f);
  let a = mix(mix(hash3(i, period), hash3(i + vec3i(1, 0, 0), period), u.x),
              mix(hash3(i + vec3i(0, 1, 0), period), hash3(i + vec3i(1, 1, 0), period), u.x), u.y);
  let b = mix(mix(hash3(i + vec3i(0, 0, 1), period), hash3(i + vec3i(1, 0, 1), period), u.x),
              mix(hash3(i + vec3i(0, 1, 1), period), hash3(i + vec3i(1, 1, 1), period), u.x), u.y);
  return mix(a, b, u.z);
}

fn fbm(p: vec3f) -> f32 {
  let n = i32(PERIOD);
  return 0.5 * value_noise(p, n) + 0.3 * value_noise(p * 2.0 + 17.0, 2 * n) + 0.2 * value_noise(p * 4.0 + 31.0, 4 * n);
}

@compute @workgroup_size(64)
fn main(@builtin(global_invocation_id) id: vec3u) {
  // Two texels an invocation: x and x + 1
  let x = id.x * 2u;
  if (x >= SIZE || id.y >= SIZE || id.z >= SIZE) { return; }
  let per = PERIOD / f32(SIZE);
  let p0 = (vec3f(f32(x), f32(id.y), f32(id.z)) + 0.5) * per;
  let p1 = p0 + vec3f(per, 0.0, 0.0);
  texels[(id.z * SIZE + id.y) * (SIZE / 2u) + id.x] = pack2x16float(vec2f(fbm(p0), fbm(p1)));
}
