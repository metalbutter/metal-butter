// tests.metal: which groups and which faces can be seen. Rule: a wrong "yes" costs a little time, a wrong "no" is a hole in the picture. So every limit has a margin on the side of "yes".
#include "terrain_shared.h"

constant bool DEPTH_TEST [[function_constant(0)]];         // between the passes: also test against the depth of the first pass, and hand the groups on to the face test

// Smallest upright rectangle around some corners, in pixels, and the depth of the nearest one
struct Rect {
    float2 low = 1e9f, high = -1e9f;
    float nearest = 0;                                     // vanilla's depth is reversed: 1 is near, 0 is far
    uint beyond = 31;                                      // one bit per side of the picture that all corners lie beyond
    bool whole = true;                                     // false = a corner lies behind the eye or closer than the near plane, then the rectangle says nothing

    // Returns the place in the picture
    float2 add(float4 h, float2 size) {
        beyond &= (h.x < -h.w ? 1u : 0u) | (h.x > h.w ? 2u : 0u) | (h.y < -h.w ? 4u : 0u) | (h.y > h.w ? 8u : 0u) | (h.w <= 0 ? 16u : 0u);
        if (h.w < 0.05f) { whole = false; return 0; }
        float part = 1 / h.w; float2 at = (h.xy * part * 0.5f + 0.5f) * size;                 // row 0 is the bottom of the picture, as in vanilla
        low = min(low, at); high = max(high, at); nearest = max(nearest, h.z * part); return at;
    }
};

// The pyramid, one texture per level: gather() cannot choose a level by itself
typedef array<texture2d<float>, CULL_LEVELS> Cells;
static inline float4 four(depth2d<float> depth, Cells pyramid, int level, float x, float y) {          // the 2 x 2 cells around this corner
    constexpr sampler cells(coord::pixel, address::clamp_to_edge, filter::nearest); return level ? pyramid[level - 1].gather(cells, float2(x, y)) : depth.gather(cells, float2(x, y));
}

// Is every pixel of the rectangle already covered by something nearer? Looks at WIDE x WIDE cells at most, in the finest level where that is enough. It brings 2 x 2 cells at a time and compares only once at the end: waiting for each cell before the next one is asked for took longer
template <int WIDE> static bool hidden(thread const Rect& r, float2 size, depth2d<float> depth, Cells pyramid) {
    float near = r.nearest + 1e-7f + r.nearest * 1e-6f;                                      // rounding of our own arithmetic and of the chip's
    float2 low = max(r.low - 0.01f, 0.0f), high = min(r.high + 0.01f, size); if (any(high < low)) return false;
    int2 last = int2(size) - 1, a = clamp(int2(ceil(low - 0.5f)), 0, last), b = clamp(int2(floor(high - 0.5f)), a, last);     // first and last pixel whose centre is inside. The limit is the full size: with "size - 1" the last row and column would lose faces
    int level = max((WIDE == 8 ? 29 : 30) - int(clz(uint(max(b.x - a.x, b.y - a.y)))), 0); level += any((b >> level) - (a >> level) >= WIDE);           // the length alone says it, but for one cell border more
    if (level > CULL_LEVELS) return false;
    a >>= level; b >>= level; float2 p = float2(a) + 1, q = select(float2(b), p, a == b); float4 far = 2;     // from the corner behind the first cell to the one before the last cell
    for (int y = 0; y < WIDE && y <= b.y - a.y; y += 2) {
        float v = min(p.y + y, q.y); far = min(far, min(four(depth, pyramid, level, p.x, v), four(depth, pyramid, level, min(p.x + 2, q.x), v)));
        if (WIDE == 8) far = min(far, min(four(depth, pyramid, level, min(p.x + 4, q.x), v), four(depth, pyramid, level, min(p.x + 6, q.x), v)));
    }
    bool2 one = a == b; far = select(far, float4(2), bool4(one.y, one.x || one.y, one.x, false));             // a single column or row: the second one of each four is a neighbour
    return min(min(far.x, far.y), min(far.z, far.w)) > near;
}

static inline float4 clip(constant cull_view& view, float3 p) { return view.clip[0] * p.x + (view.clip[1] * p.y + (view.clip[2] * p.z + view.clip[3])); }
static inline float3 place(const device mf_group& group, constant cull_view& view) {          // of the section's lowest corner, relative to the camera
    return float3(int3(group.origin[0], group.origin[1], group.origin[2]) - int3(view.block[0], view.block[1], view.block[2])) + float3(view.offset[0], view.offset[1], view.offset[2]);
}

// One thread per group of the kept list
kernel void mf_cull_groups(constant mf_terrain_frame& frame [[buffer(0)]], constant cull_input& in [[buffer(1)]], constant cull_view& view [[buffer(2)]], device atomic_uint* tested [[buffer(3)]], device atomic_uint& trouble [[buffer(4)]],
                           device uint2* masks [[buffer(5)]], device uint* work [[buffer(6)]],
                           depth2d<float> depth [[texture(0), function_constant(DEPTH_TEST)]], Cells pyramid [[texture(1), function_constant(DEPTH_TEST)]], uint i [[thread_position_in_grid]]) {
    uint g = 0, faces = 0; bool seen = false;
    if (i < in.groups) {
        g = frame.kept[i];
        if (g >= frame.group_capacity) atomic_fetch_or_explicit(&trouble, CULL_TROUBLE_GROUP, memory_order_relaxed);
        else {
            const device mf_group& group = frame.groups[g]; const device mf_group_box& box = frame.boxes[g];
            uint info = group.info, facing = info >> MF_GROUP_FACING_SHIFT & 7; faces = min(info & MF_GROUP_COUNT_MASK, uint(MF_GROUP_FACES)); seen = faces != 0;
            float3 base = place(group, view), low = float3(box.low[0], box.low[1], box.low[2]), high = float3(box.high[0], box.high[1], box.high[2]);
            if (seen && facing && view.eye_known) {                                          // all faces look the same way: is the eye on their back side? With a margin for groups that are seen edge-on: far away such a face is thinner than the chip's steps of 1/256 pixel, so rounding can turn it to the front, in vanilla too, and it still
                // covers a pixel now and then. A thickness of 0.02 pixels, as in the face test, needs about distance^2 / 75,000 blocks (4K, 70 degrees)
                uint f = facing - 1; int axis = f < 2 ? 1 : f < 4 ? 2 : 0; float eye = view.eye[axis] - base[axis]; float3 far = float3(view.eye[0], view.eye[1], view.eye[2]) - base; far -= clamp(far, low, high); float margin = 0.001f + dot(far, far) * 2e-5f;
                seen = f & 1 ? eye >= low[axis] - margin : eye <= high[axis] + margin;
            }
            if (seen) {
                float2 size = DEPTH_TEST ? float2(in.width, in.height) : 1; Rect r;
                for (uint k = 0; k < 8; k++) r.add(clip(view, base + select(low, high, bool3(k & 1, k & 2, k & 4))), size);
                seen = !r.beyond;
                if (DEPTH_TEST && seen && r.whole && (i < in.opaque || in.mode & MF_TERRAIN_TEST_WATER)) seen = !hidden<CULL_GROUP_CELLS>(r, size, depth, pyramid);
            }
        }
    }
    if (!DEPTH_TEST) { if (i < in.groups) masks[i] = seen ? cull_all_faces(faces) : 0; return; }          // by place in the kept list

    bool each = seen && (i < in.opaque || in.mode & MF_TERRAIN_TEST_WATER);                                // by group number: this is also next frame's first guess
    if (i < in.groups && g < frame.group_capacity && !each) masks[g] = seen ? cull_all_faces(faces) : 0;
    uint one = each, all = simd_sum(one), before = simd_prefix_exclusive_sum(one), sum = simd_sum(each ? faces : 0), at = 0;
    if (simd_is_first() && all) { at = atomic_fetch_add_explicit(&tested[0], all, memory_order_relaxed); atomic_fetch_add_explicit(&tested[3], sum, memory_order_relaxed); }
    at = simd_broadcast_first(at); if (each) work[at + before] = g;
}

// One threadgroup of 64 per group that is left, one thread per face
kernel void mf_cull_faces(constant mf_terrain_frame& frame [[buffer(0)]], constant cull_input& in [[buffer(1)]], constant cull_view& view [[buffer(2)]], device uint* masks [[buffer(5)]], const device uint* work [[buffer(6)]],
                          depth2d<float> depth [[texture(0)]], Cells pyramid [[texture(1)]], uint t [[threadgroup_position_in_grid]], uint i [[thread_index_in_threadgroup]]) {
    uint g = work[t]; const device mf_group& group = frame.groups[g]; bool seen = i < (group.info & MF_GROUP_COUNT_MASK);
    if (seen) {
        mf_face face = frame.faces[group.first + i]; const device mf_shape& shape = frame.shapes[face.shape];
        float2 size = float2(in.width, in.height), at[4]; const int3 origin(group.origin[0], group.origin[1], group.origin[2]), block(view.block[0], view.block[1], view.block[2]); const float3 offset(view.offset[0], view.offset[1], view.offset[2]); Rect r;
        for (uint k = 0; k < 4; k++) at[k] = r.add(clip(view, cull_corner(face.position, float3(shape.position[k * 3], shape.position[k * 3 + 1], shape.position[k * 3 + 2]), origin, block, offset)), size);
        seen = !r.beyond;
        if (seen && r.whole) {
            seen = all(ceil(r.low - 0.51f) <= floor(r.high - 0.49f));                        // does it touch the centre of any pixel? 1/100 pixel of margin
            // Both triangles as the chip sees them. A face thinner than about 0.02 pixels is never called "back side", because rounding could turn it around
            float2 a = at[1] - at[0], b = at[2] - at[0], c = at[3] - at[0], wide = r.high - r.low; float thin = (wide.x + wide.y + 0.02f) * 0.02f;
            if (a.x * b.y - a.y * b.x < -thin && b.x * c.y - b.y * c.x < -thin) seen = false;
            if (seen) seen = !hidden<CULL_FACE_CELLS>(r, size, depth, pyramid);
        }
    }
    uint bits = simd_or(seen ? 1u << (i & 31) : 0u); if (simd_is_first()) masks[g * 2 + (i >> 5)] = bits;
}
