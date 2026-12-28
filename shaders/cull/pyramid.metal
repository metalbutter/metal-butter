// pyramid.metal: smaller copies of the depth. Each cell holds the FARTHEST depth of the pixels below it (the smallest number, depth is reversed), so "nearer than the cell" means "nearer than all of them".
#include "terrain_shared.h"

// One threadgroup turns 16 x 16 pixels into 8 x 8, 4 x 4, 2 x 2 and 1 cell. Pixels beyond the edge of the picture repeat the last row and column, which lie in the same cells
kernel void mf_cull_pyramid(depth2d<float> depth [[texture(0)]], texture2d<float, access::write> half_size [[texture(1)]], texture2d<float, access::write> quarter [[texture(2)]], texture2d<float, access::write> eighth [[texture(3)]],
                            texture2d<float, access::write> sixteenth [[texture(4)]], uint2 tile [[threadgroup_position_in_grid]], uint i [[thread_index_in_threadgroup]], threadgroup float* cells [[threadgroup(0)]]) {
    constexpr sampler pixels(coord::pixel, address::clamp_to_edge, filter::nearest);
    uint2 p = uint2(i & 7, i >> 3), at = tile * 8 + p; float4 four = depth.gather(pixels, float2(at * 2 + 1)); float d = min(min(four.x, four.y), min(four.z, four.w));
    half_size.write(float4(d), at); cells[i] = d;
    threadgroup_barrier(mem_flags::mem_threadgroup);
    if (!((p.x | p.y) & 1)) { cells[i] = d = min(min(cells[i], cells[i + 1]), min(cells[i + 8], cells[i + 9])); quarter.write(float4(d), at >> 1); }           // each thread reads and writes only its own square
    threadgroup_barrier(mem_flags::mem_threadgroup);
    if (!((p.x | p.y) & 3)) { cells[i] = d = min(min(cells[i], cells[i + 2]), min(cells[i + 16], cells[i + 18])); eighth.write(float4(d), at >> 2); }
    threadgroup_barrier(mem_flags::mem_threadgroup);
    if (!i) sixteenth.write(float4(min(min(cells[0], cells[4]), min(cells[32], cells[36]))), tile);
}
