// The GPU check's additive quads: every instance is a pixel-aligned
// rectangle, so it covers exactly w x h pixel centres and the target's sum
// has an exact expected value.

struct Quad {
  rect: vec4f,    // x0, y0, width, height in pixels, y down
  colour: vec4f,  // added to every covered pixel
}

struct Frame {
  size: vec2f,    // target width, height in pixels
  pad: vec2f,
}

@group(0) @binding(0) var<storage, read> quads: array<Quad>;
@group(0) @binding(1) var<uniform> frame: Frame;

struct Varyings {
  @builtin(position) position: vec4f,
  @location(0) colour: vec4f,
}

@vertex
fn vs_main(@builtin(vertex_index) v: u32, @builtin(instance_index) i: u32) -> Varyings {
  let q = quads[i];
  // Two triangles, (0,0) (1,0) (0,1) and (0,1) (1,0) (1,1), from bit masks:
  // no vertex buffer.
  let corner = vec2f(f32((0x32u >> v) & 1u), f32((0x2cu >> v) & 1u));
  let p = q.rect.xy + corner * q.rect.zw;
  let ndc = vec2f(p.x / frame.size.x * 2.0 - 1.0, 1.0 - p.y / frame.size.y * 2.0);
  return Varyings(vec4f(ndc, 0.0, 1.0), q.colour);
}

@fragment
fn fs_main(in: Varyings) -> @location(0) vec4f {
  return in.colour;
}
