// clear.metal: clears a part of the attachments. Vanilla's clears touch only the render area, Metal's load action always clears everything.
#include <metal_stdlib>
using namespace metal;

constant bool c0 [[function_constant(0)]];
constant bool c1 [[function_constant(1)]];
constant bool c2 [[function_constant(2)]];
constant bool c3 [[function_constant(3)]];
constant bool c4 [[function_constant(4)]];
constant bool c5 [[function_constant(5)]];
constant bool c6 [[function_constant(6)]];
constant bool c7 [[function_constant(7)]];

struct Values { float4 color[8]; float depth; };
struct Out {
    float4 v0 [[color(0), function_constant(c0)]];
    float4 v1 [[color(1), function_constant(c1)]];
    float4 v2 [[color(2), function_constant(c2)]];
    float4 v3 [[color(3), function_constant(c3)]];
    float4 v4 [[color(4), function_constant(c4)]];
    float4 v5 [[color(5), function_constant(c5)]];
    float4 v6 [[color(6), function_constant(c6)]];
    float4 v7 [[color(7), function_constant(c7)]];
};

vertex float4 mf_clear_vertex(uint i [[vertex_id]], constant Values& v [[buffer(0)]]) { return float4(i == 1 ? 3 : -1, i == 2 ? 3 : -1, v.depth, 1); }

fragment Out mf_clear_fragment(constant Values& v [[buffer(0)]]) {
    Out o;
    if (c0) o.v0 = v.color[0];
    if (c1) o.v1 = v.color[1];
    if (c2) o.v2 = v.color[2];
    if (c3) o.v3 = v.color[3];
    if (c4) o.v4 = v.color[4];
    if (c5) o.v5 = v.color[5];
    if (c6) o.v6 = v.color[6];
    if (c7) o.v7 = v.color[7];
    return o;
}
