// flip.metal: vanilla's pictures lie upside down in memory. This pass writes one upright into the window's BGRA picture, pixel for pixel, without filter or colour conversion.
#include <metal_stdlib>
using namespace metal;

vertex float4 mf_flip_vertex(uint i [[vertex_id]]) { return float4(i == 1 ? 3 : -1, i == 2 ? 3 : -1, 0, 1); }

fragment float4 mf_flip_fragment(float4 position [[position]], texture2d<float> picture [[texture(0)]]) {
    uint2 at = uint2(position.xy);
    return float4(picture.read(uint2(at.x, picture.get_height() - 1 - at.y)).rgb, 1);   // the window is opaque
}
