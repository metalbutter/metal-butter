// terrain_shared.h: private to package cull. First part: numbers and structs that native/cull/*.mm and the shaders share. Second part: what the shaders share with each other.
#ifndef MF_TERRAIN_SHARED_H
#define MF_TERRAIN_SHARED_H
#include "mf_terrain.h"
#ifdef __METAL_VERSION__
#define CULL_MATRIX metal::float4x4
#else
#include <simd/simd.h>
#define CULL_MATRIX simd_float4x4
#endif

#ifndef CULL_DRAW_FACES
#define CULL_DRAW_FACES 8192       // faces per instance of a draw. 32,768 corners fit into a 16 bit index, so one small index buffer serves lists of any length
#endif
#define CULL_BLOCK 32              // groups per block of the prefix sum: one SIMD group
#define CULL_SUM_THREADS 1024      // the blocks are added up by one threadgroup
#define CULL_LEVELS 4              // smaller copies of the depth: cells of 2, 4, 8 and 16 pixels
#define CULL_TILE 16               // pixels per side that one threadgroup of the pyramid turns into cells of all four levels
#define CULL_GROUP_CELLS 8         // a box is tested in the finest level where it lies in at most this many cells per direction: the box of a group,
#define CULL_FACE_CELLS 4          // and the rectangle of a single face

// The parts of the face list. All of them lie in one buffer, one behind the other
#define CULL_FIRST_SOLID 0         // one pass: all solid faces that may be visible. Two passes: those of the last frame
#define CULL_FIRST_CUTOUT 1
#define CULL_MORE_SOLID 2          // two passes: visible, but not in the first two parts
#define CULL_MORE_CUTOUT 3
#define CULL_WATER 4               // translucent faces
#define CULL_PARTS 5

// Where mf_cull_count takes its faces from
#define CULL_FROM_GROUPS 0         // one pass: whole groups, chosen by mf_cull_groups
#define CULL_FROM_LAST 1           // before the first pass: the answers of the last frame
#define CULL_FROM_TEST 2           // before the second pass: the answers of this frame, without what the first pass has drawn

// Steps that a still camera leaves out, in the order of cull_state.steps
#define CULL_STEP_GROUPS 0         // also the first of the steps before the pass
#define CULL_STEP_COUNT 1
#define CULL_STEP_SUM 2
#define CULL_STEP_WRITE 3
#define CULL_STEP_PYRAMID 4
#define CULL_STEPS 5

// Written by the processor, once for the work before the pass and once for the work between the passes
typedef struct cull_input {
    uint32_t solid;                // number of solid groups in the kept list
    uint32_t opaque;               // solid and cutout
    uint32_t groups;               // how many groups of the kept list this work looks at, counted from its start
    uint32_t blocks;               // groups / CULL_BLOCK, rounded up
    uint32_t list_capacity;        // entries that fit into the face list
    uint32_t mode;                 // MF_TERRAIN_* bits that change the lists. MF_TERRAIN_TWO_PASSES only if this frame really has two
    uint32_t from;                 // CULL_FROM_*
    uint32_t width;                // size of the picture, only known between the passes
    uint32_t height;
    uint32_t tiles[2];             // threadgroups of the pyramid
    uint32_t spare;
} cull_input;

// The camera, as the shaders of vanilla see it. A still camera is one where nothing of this changes, see mf_cull_camera
typedef struct cull_view {
    CULL_MATRIX clip;              // ProjMat * ModelViewMat
    float eye[3];                  // the point the picture is seen from. It is not the camera position: vanilla puts walking, damage and nausea into ProjMat
    uint32_t eye_known;            // 0 = there is none (no perspective, or a mirrored one). Then no group is left out because of its direction
    int32_t block[3];              // CameraBlockPos
    uint32_t version;              // of the terrain tables
    float offset[3];               // CameraOffset
    uint32_t mode;                 // cull_input.mode
} cull_view;

typedef struct cull_draw {         // MTLDrawIndexedPrimitivesIndirectArguments
    uint32_t indices;
    uint32_t instances;
    uint32_t first_index;
    int32_t first_vertex;
    uint32_t first_instance;
} cull_draw;

// Lives on the GPU only, from frame to frame. The frames follow each other there, so one is enough
typedef struct cull_state {
    cull_view view;                // this frame
    uint32_t still;                // for how many frames in a row nothing has changed, at most 2. 1: last frame's answers are still right. 2: so is the list made from them
    uint32_t answered;             // 1 = all lists and answers of the last frame with terrain were finished
    uint32_t drawn;                // faces that the first pass draws, the parts for the second pass start behind them
    uint32_t trouble;              // CULL_TROUBLE_*
    uint32_t face_test[3];         // threadgroups of the face test, one per group that passed the group test
    uint32_t faces_tested;
    uint32_t steps[CULL_STEPS][3]; // threadgroups of the steps, 0 if the camera is still
    uint32_t spare;
    cull_draw draws[CULL_PARTS][2];// each part is drawn in two pieces: whole instances of CULL_DRAW_FACES, then the rest
    uint32_t size[2];              // of the picture that the answers belong to
} cull_state;

#define CULL_TROUBLE_LIST 1        // more faces than mf_terrain_frame.faces_* say
#define CULL_TROUBLE_GROUP 2       // a group number beyond group_capacity in the kept list

typedef struct cull_report {       // read by the processor when the frame is finished. The first ten words are mf_terrain_stats
    uint32_t frame[2];             // written by the processor
    uint32_t groups_tested;        // groups of the kept list that went through the group test
    uint32_t faces_tested;         // faces that were tested one by one
    uint32_t faces_first;
    uint32_t faces_second;
    uint32_t faces_translucent;
    uint32_t proof_missing;
    uint32_t proof_water;
    uint32_t still;
    uint32_t trouble;              // CULL_TROUBLE_*
    uint32_t proof;                // written by the processor: 1 = the opaque layers were proved in this frame, 2 = so was the water
    uint32_t spare[4];
} cull_report;

#ifdef __METAL_VERSION__
// ==================== shaders only ====================
using namespace metal;

// Vanilla's uniform blocks (std140)
struct Globals { packed_int3 block; float glint; packed_float3 offset; float time; float2 screen; int blur; int rgss; };
struct Projection { float4x4 matrix; };
struct Transform { float4x4 view; int2 atlas; };


// THE position of a corner, relative to the camera. Every pass and the test of the faces use this one function, in vanilla's order of rounding: then the picture is vanilla's to the last digit of the depth, and the test never
// judges a corner that is drawn 0.04 pixels further away (that happens close to the camera). Vanilla's bytes: x, y, z as (byte - 7) / 15 blocks
static inline float3 cull_corner(uint position, float3 corner, int3 origin, int3 block, float3 offset) {
    #pragma METAL fp math_mode(safe)
    #pragma METAL fp contract(off)
    float3 q = float3(int3(position & 255, position >> 8 & 255, position >> 16 & 255) - 7); return fma(q, 1.0f / 15.0f, corner + (float3(origin - block) + offset));
}

static inline uint2 cull_all_faces(uint count) { return uint2(count >= 32 ? ~0u : (1u << count) - 1, count >= 64 ? ~0u : count > 32 ? (1u << (count - 32)) - 1 : 0); }
static inline uint cull_layer(uint i, constant cull_input& in) { return i < in.solid ? MF_LAYER_SOLID : i < in.opaque ? MF_LAYER_CUTOUT : MF_LAYER_TRANSLUCENT; }
#endif
#endif
