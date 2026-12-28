// proof.metal: proof mode. It asks the finished picture whether the lists have forgotten a face. Slow, only for tests. See native/cull/proof.mm.
#include "terrain_shared.h"

static void add(device atomic_uint& to, bool one) { uint n = simd_sum(uint(one)); if (simd_is_first() && n) atomic_fetch_add_explicit(&to, n, memory_order_relaxed); }

// After the terrain every kept face has been drawn once more with the test "strictly nearer than the picture". Where the depth has changed since then, the picture lacked a face
kernel void mf_proof_depth(depth2d<float> before [[texture(0)]], depth2d<float> after [[texture(1)]], device atomic_uint& missing [[buffer(0)]], uint2 p [[thread_position_in_grid]]) {
    add(missing, before.read(p) != after.read(p));
}

// Translucent layer: per pixel, the depths of all faces in front of the opaque ones are added for the full list and subtracted for the short one. The whole numbers behind the depths are used, so nothing is rounded.
// Colours cannot prove anything: this chip gives the same face a slightly different colour, depending on what is drawn together with it (about 1 pixel in 50,000, mostly by 1 of 255)
[[early_fragment_tests]] fragment void mf_proof_layers(float4 at [[position]], device atomic_uint* sums [[buffer(0)]], constant int2& how [[buffer(1)]]) {      // how: pixels per row, 1 = add or -1 = subtract
    atomic_fetch_add_explicit(&sums[uint(at.y) * uint(how.x) + uint(at.x)], as_type<uint>(at.z) * uint(how.y), memory_order_relaxed);
}
kernel void mf_proof_water(device uint* sums [[buffer(0)]], device atomic_uint& different [[buffer(1)]], uint i [[thread_position_in_grid]]) {
    add(different, sums[i] != 0); sums[i] = 0;                                      // ready for the next frame
}
