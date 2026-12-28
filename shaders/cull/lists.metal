// lists.metal: from answers (one bit per face) to lists of faces. Prefix sums give every group its own place, so the lists always keep the order of the kept list, and faces that are neighbours in memory are drawn together.
// The same faces in random order take 365 instead of 93 microseconds to draw.
#include "terrain_shared.h"

constant uint FROM [[function_constant(0)]];               // CULL_FROM_*

// Counts the faces of each block of 32 groups, and writes down which ones they are
kernel void mf_cull_count(constant mf_terrain_frame& frame [[buffer(0)]], constant cull_input& in [[buffer(1)]], device atomic_uint& trouble [[buffer(4)]], const device uint2* answers [[buffer(5)]], device uint2* first [[buffer(6)]],
                          device uint2* chosen [[buffer(7)]], device uint4* blocks [[buffer(8)]], uint i [[thread_position_in_grid]], uint b [[threadgroup_position_in_grid]]) {
    uint2 faces = 0;
    if (i < in.groups) {
        if (FROM == CULL_FROM_GROUPS) faces = chosen[i];
        else {
            uint g = frame.kept[i];
            if (g >= frame.group_capacity) atomic_fetch_or_explicit(&trouble, CULL_TROUBLE_GROUP, memory_order_relaxed);
            else if (FROM == CULL_FROM_LAST) faces = answers[g] & cull_all_faces(min(frame.groups[g].info & MF_GROUP_COUNT_MASK, uint(MF_GROUP_FACES)));    // the number may belong to another group than last frame: only faces that exist
            else faces = i < in.opaque ? answers[g] & ~first[i] : answers[g];
            if (FROM == CULL_FROM_LAST) first[i] = faces; else chosen[i] = faces;
        }
    }
    uint n = popcount(faces.x) + popcount(faces.y), layer = cull_layer(i, in); uint3 sum = simd_sum(select(uint3(0), uint3(n), layer == uint3(0, 1, 2)));
    if (simd_is_first()) blocks[b] = uint4(sum, 0);
}

static void draw(device cull_draw* two, uint faces, uint first) {
    two[0] = {6 * CULL_DRAW_FACES, faces / CULL_DRAW_FACES, 0, int(first * 4), 0};
    two[1] = {6 * (faces % CULL_DRAW_FACES), 1, 0, int(first * 4), faces / CULL_DRAW_FACES};
}

// One threadgroup: where does each block start in the list? Also writes the arguments of the draws
kernel void mf_cull_sum(constant cull_input& in [[buffer(1)]], device cull_state& state [[buffer(2)]], device cull_report& report [[buffer(3)]], device uint4* blocks [[buffer(8)]], threadgroup uint3* sums [[threadgroup(0)]],
                        uint i [[thread_index_in_threadgroup]], uint s [[simdgroup_index_in_threadgroup]], uint l [[thread_index_in_simdgroup]], uint threads [[threads_per_threadgroup]]) {
    uint each = (in.blocks + threads - 1) / threads, from = min(i * each, in.blocks), to = min(from + each, in.blocks); uint3 own = 0; for (uint b = from; b < to; b++) own += blocks[b].xyz;
    uint3 at = simd_prefix_exclusive_sum(own), all = simd_sum(own); if (l == 0) sums[s] = all;
    threadgroup_barrier(mem_flags::mem_threadgroup);
    uint3 total = 0; for (uint k = 0; k < (threads + 31) / 32; k++) { if (k < s) at += sums[k]; total += sums[k]; }
    uint start = FROM == CULL_FROM_TEST ? state.drawn : 0; at += start + uint3(0, total.x, total.x + total.y);                 // solid, cutout and translucent follow each other in the list
    for (uint b = from; b < to; b++) { uint3 n = blocks[b].xyz; blocks[b] = uint4(at, 0); at += n; }
    if (i) return;

    uint solid = start, cutout = solid + total.x, water = cutout + total.y, end = water + total.z;
    if (end > in.list_capacity) { state.trouble |= CULL_TROUBLE_LIST; total = 0; }                                             // a wrong count from Java must not become a write beyond the end. The report tells it
    if (FROM == CULL_FROM_TEST) {
        draw(state.draws[CULL_MORE_SOLID], total.x, solid); draw(state.draws[CULL_MORE_CUTOUT], total.y, cutout); draw(state.draws[CULL_WATER], total.z, water);
        report.faces_second = total.x + total.y; report.faces_translucent = total.z; report.faces_tested = state.faces_tested; report.groups_tested = in.groups;
    } else {
        draw(state.draws[CULL_FIRST_SOLID], total.x, solid); draw(state.draws[CULL_FIRST_CUTOUT], total.y, cutout); draw(state.draws[CULL_MORE_SOLID], 0, 0); draw(state.draws[CULL_MORE_CUTOUT], 0, 0);
        if (FROM == CULL_FROM_GROUPS) { draw(state.draws[CULL_WATER], total.z, water); report.faces_translucent = total.z; report.groups_tested = in.groups; }
        state.drawn = total.x + total.y; report.faces_first = total.x + total.y; report.faces_second = 0;
    }
    if (FROM != CULL_FROM_LAST) state.answered = 1;
    report.trouble |= state.trouble;
}

kernel void mf_cull_write(constant mf_terrain_frame& frame [[buffer(0)]], constant cull_input& in [[buffer(1)]], const device uint2* chosen [[buffer(7)]], const device uint4* blocks [[buffer(8)]], device uint* list [[buffer(9)]],
                          uint i [[thread_position_in_grid]], uint b [[threadgroup_position_in_grid]]) {
    uint2 faces = i < in.groups ? chosen[i] : 0; uint n = popcount(faces.x) + popcount(faces.y), layer = cull_layer(i, in); uint3 before = simd_prefix_exclusive_sum(select(uint3(0), uint3(n), layer == uint3(0, 1, 2)));
    if (!n) return;
    uint at = blocks[b][layer] + before[layer], entry = frame.kept[i] << MF_FACE_BITS; if (at + n > in.list_capacity) return;
    for (uint m = faces.x; m; m &= m - 1) list[at++] = entry | ctz(m);
    for (uint m = faces.y; m; m &= m - 1) list[at++] = entry | 32 | ctz(m);
}
