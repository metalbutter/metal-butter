// terrain.metal: the corners of the block faces, and the camera that all other shaders of this package use.
#include "terrain_shared.h"

static_assert(sizeof(mf_group) == 32 && sizeof(mf_group_box) == 32 && sizeof(mf_face) == 8 && sizeof(mf_face_light) == 16 && sizeof(mf_shape) == 80 && sizeof(mf_section) == 8, "tables");
static_assert(sizeof(mf_terrain_frame) == 160, "frame");
static_assert(sizeof(cull_input) == 48 && sizeof(cull_view) == 112 && sizeof(cull_draw) == 20 && sizeof(cull_report) == 64 && sizeof(cull_state) == 416, "private structs, see the same line in lists.mm");

// Number of faces in a group, as a first use of the tables. mod/tests/common/device.mm calls it
kernel void mf_terrain_count(constant mf_terrain_frame& frame [[buffer(0)]], device atomic_uint* total [[buffer(1)]], uint i [[thread_position_in_grid]]) {
    atomic_fetch_add_explicit(total, frame.groups[frame.kept[i]].info & MF_GROUP_COUNT_MASK, memory_order_relaxed);
}

// ---------- the vertex function that replaces vanilla's. Vanilla's own pixel shader reads what it writes ----------
constant bool LIGHT_MAP [[function_constant(0)]];          // false for the pipelines of improved transparency that need no light
constant bool EVERY_FACE [[function_constant(1)]];         // for the proof: instance = place in the kept list, corners 0 to 255 = its 64 faces. No face list and no test is involved
constant bool FROM_LIST = !EVERY_FACE;

struct TerrainCorner {
    float sphere [[user(locn0)]];                          // distances for the fog
    float cylinder [[user(locn1)]];
    float4 color [[user(locn2)]];
    float2 uv [[user(locn3)]];
    float fade [[user(locn4)]];
    float4 position [[position]];
};

static inline float4 unorm(uint v) { return float4(float(v & 255), float(v >> 8 & 255), float(v >> 16 & 255), float(v >> 24)) / 255.0f; }

vertex TerrainCorner mf_terrain_vertex(uint v [[vertex_id]], uint instance [[instance_id]], constant mf_terrain_frame& frame [[buffer(0)]], constant Globals& globals [[buffer(1)]], constant Projection& projection [[buffer(2)]],
                                       constant Transform& transform [[buffer(3)]], const device uint* list [[buffer(4), function_constant(FROM_LIST)]],
                                       texture2d<float> light_map [[texture(0), function_constant(LIGHT_MAP)]], sampler light_sampler [[sampler(0), function_constant(LIGHT_MAP)]]) {
    uint g, i = v >> 2, k = v & 3;
    if (EVERY_FACE) g = frame.kept[instance]; else { uint e = list[i + instance * CULL_DRAW_FACES]; g = e >> MF_FACE_BITS; i = e & (MF_GROUP_FACES - 1); }
    const device mf_group& group = frame.groups[g];
    TerrainCorner out = {};
    if (EVERY_FACE && i >= (group.info & MF_GROUP_COUNT_MASK)) return out;          // all four corners in one point: no pixel
    uint at = group.first + i; mf_face face = frame.faces[at]; mf_face_light light = frame.lights[at]; const device mf_shape& shape = frame.shapes[face.shape];

    float3 p = cull_corner(face.position, float3(shape.position[k * 3], shape.position[k * 3 + 1], shape.position[k * 3 + 2]), int3(group.origin[0], group.origin[1], group.origin[2]), int3(globals.block), float3(globals.offset));
    out.position = (projection.matrix * transform.view) * float4(p, 1); out.position.y = -out.position.y;
    out.sphere = length(p);
    out.cylinder = max(length(p.xz), abs(p.y));

    float shade = float(light.shade >> (8 * k) & 255) / 255.0f;
    out.color = float4(unorm(light.tint).yzw * shade, 1);
    if (LIGHT_MAP) {
        uint two = (k >> 1 ? light.light23 : light.light01) >> (16 * (k & 1)) & 65535;
        out.color *= light_map.sample(light_sampler, clamp(unorm(two).xy + 0.03125f, 0.03125f, 0.96875f), level(0));
    }
    out.uv = float2(shape.uv[k * 2], shape.uv[k * 2 + 1]);
    out.fade = 1;
    if (frame.fade_ms > 0) {                                                        // vanilla's RenderSection.getVisibility. Unsigned, so that the clock may wrap around
        uint age = as_type<uint>(frame.now_ms) - as_type<uint>(frame.sections[group.section].uploaded_ms);
        float seen = float(age) >= frame.fade_ms ? 1.0f : float(age) / frame.fade_ms;
        out.fade = mix(1.0f, seen, clamp((out.sphere - 16.0f) / 16.0f, 0.0f, 1.0f));
    }
    return out;
}

// ---------- the camera, one thread before everything else ----------
static uint faces_of(device cull_draw* two) { return two[0].instances * CULL_DRAW_FACES + two[1].indices / 6; }

kernel void mf_cull_camera(constant mf_terrain_frame& frame [[buffer(0)]], constant cull_input& in [[buffer(1)]], device cull_state& state [[buffer(2)]], constant Globals& globals [[buffer(3)]], constant Projection& projection [[buffer(4)]],
                           constant Transform& transform [[buffer(5)]], device cull_report& report [[buffer(6)]]) {
    cull_view view; float4x4 m = projection.matrix * transform.view; view.clip = m;
    // Where x, y and w are 0 there is the eye. Normal cameras have a negative determinant; with a positive one the picture would be mirrored and front faces would be back faces
    float3 x = float3(m[0].x, m[1].x, m[2].x), y = float3(m[0].y, m[1].y, m[2].y), w = float3(m[0].w, m[1].w, m[2].w); float det = dot(x, cross(y, w));
    float3 eye = det < -1e-9f ? -(m[3].x * cross(y, w) + m[3].y * cross(w, x) + m[3].w * cross(x, y)) / det : float3(0);
    view.eye_known = det < -1e-9f && all(isfinite(eye));
    for (int i = 0; i < 3; i++) { view.eye[i] = eye[i]; view.block[i] = globals.block[i]; view.offset[i] = globals.offset[i]; }
    view.version = frame.version; view.mode = in.mode;

    // Is it the camera of the last frame? The matrix in steps of 2^-40: after the last step of a player vanilla's walking animation fades out for 8 seconds and never quite reaches 0. Below that step it moves nothing by a millionth of a pixel.
    // Steps of a fixed grid, not a smallest difference: many tiny movements in the same direction cannot add up. The eye follows from the matrix
    cull_view last = state.view; bool same = state.answered != 0 && last.eye_known == view.eye_known && last.version == view.version && last.mode == view.mode;
    for (int i = 0; i < 4; i++) same = same && all(rint(last.clip[i] * 0x1p40f) == rint(view.clip[i] * 0x1p40f));
    for (int i = 0; i < 3; i++) same = same && last.block[i] == view.block[i] && last.offset[i] == view.offset[i];
    uint still = same && (in.mode & MF_TERRAIN_KEEP_STILL) ? min(state.still + 1, 2u) : 0;
    state.view = view; state.still = still; state.answered = still != 0; state.trouble = 0;
    if (still) {                                                                    // the steps that would report these numbers may be left out
        report.still = 1; report.faces_first = faces_of(state.draws[CULL_FIRST_SOLID]) + faces_of(state.draws[CULL_FIRST_CUTOUT]); report.faces_second = faces_of(state.draws[CULL_MORE_SOLID]) + faces_of(state.draws[CULL_MORE_CUTOUT]);
        report.faces_translucent = faces_of(state.draws[CULL_WATER]);
    }
    state.face_test[0] = 0; state.face_test[1] = state.face_test[2] = 1; state.faces_tested = 0;

    // The steps before the pass. With one pass nothing is left to do for a still camera. With two passes the list has to be made once more from the last answers
    bool two = in.mode & MF_TERRAIN_TWO_PASSES; uint skip = two ? 2 : 1; bool go = still < skip;
    uint blocks = go ? in.blocks : 0;
    for (uint s = CULL_STEP_GROUPS; s <= CULL_STEP_WRITE; s++) { state.steps[s][0] = s == CULL_STEP_SUM ? uint(go) : blocks; state.steps[s][1] = state.steps[s][2] = 1; }
}

// The same decision for the steps between the two passes
kernel void mf_cull_steps(constant cull_input& in [[buffer(1)]], device cull_state& state [[buffer(2)]], device cull_report& report [[buffer(6)]]) {
    if (state.size[0] != in.width || state.size[1] != in.height) state.still = report.still = 0;          // the same camera, but other pixels
    state.size[0] = in.width; state.size[1] = in.height; bool go = state.still == 0; uint blocks = go ? in.blocks : 0;
    for (uint s = CULL_STEP_GROUPS; s <= CULL_STEP_WRITE; s++) { state.steps[s][0] = s == CULL_STEP_SUM ? uint(go) : blocks; state.steps[s][1] = state.steps[s][2] = 1; }
    state.steps[CULL_STEP_PYRAMID][0] = go ? in.tiles[0] : 0; state.steps[CULL_STEP_PYRAMID][1] = in.tiles[1]; state.steps[CULL_STEP_PYRAMID][2] = 1;
}
