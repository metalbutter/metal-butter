// mf_terrain.h: the terrain tables. One text for three readers: Java (through generated offsets), C++ and the Metal shaders.
// Style rule for the generator: one field per line, no commas between fields.
#ifndef MF_TERRAIN_H
#define MF_TERRAIN_H
#ifdef __METAL_VERSION__
#include <metal_stdlib>
#define MF_ADDRESS(type) const device type*
#else
#include <stdint.h>
#define MF_ADDRESS(type) uint64_t
#endif

// Layers, in vanilla's order
#define MF_LAYER_SOLID 0
#define MF_LAYER_CUTOUT 1
#define MF_LAYER_TRANSLUCENT 2

#define MF_GROUP_FACES 64          // most faces in one group
#define MF_FACE_BITS 6             // a drawn face is one number: group << 6 | face inside the group. So there are at most 2^26 groups

// Bits of mf_group.info
#define MF_GROUP_COUNT_MASK 127    // bits 0 to 6: number of faces, 0 to 64
#define MF_GROUP_LAYER_SHIFT 8     // bits 8 and 9: layer
#define MF_GROUP_FACING_SHIFT 12   // bits 12 to 14: 0 = faces look in different directions, else 1 + vanilla's Direction number (down, up, north, south, west, east)

// Bits of mf_terrain_frame.flags
#define MF_TERRAIN_TWO_PASSES 1    // stage G2: last frame's visible faces first, then the missing ones. Without it: one pass (stage G1)
#define MF_TERRAIN_PROOF 2         // after the finished terrain, draw every kept face once more and count pixels that lack one
#define MF_TERRAIN_TEST_WATER 4    // stage G3: translucent faces go through the tests too
#define MF_TERRAIN_KEEP_STILL 8    // stage G5: reuse the lists while neither camera nor terrain changed

// Up to 64 faces of one section, one layer and one direction, neighbours together. 32 bytes
typedef struct mf_group {
    int32_t origin[3];             // block position of the section's lowest corner
    uint32_t first;                // number of its first face in the tables of mf_face and mf_face_light
    uint32_t info;                 // MF_GROUP_* bits
    uint32_t section;              // RenderSection.index, row in the table of mf_section
    uint32_t spare[2];
} mf_group;

// Smallest box around all corners of the group, relative to the section's origin. 32 bytes
typedef struct mf_group_box {
    float low[3];
    float high[3];
    uint32_t spare[2];
} mf_group_box;

// What every test reads: 8 bytes per face
typedef struct mf_face {
    uint32_t position;             // vanilla's bytes 0 to 3 unchanged: x, y, z as (byte - 7) / 15 blocks
    uint32_t shape;                // row in the table of mf_shape
} mf_face;

// What only drawn faces read: 16 bytes per face, vanilla's bytes unchanged
typedef struct mf_face_light {
    uint32_t tint;                 // bytes 4 to 7: unused, red, green, blue
    uint32_t shade;                // bytes 8 to 11: brightness of the four corners
    uint32_t light01;              // bytes 12 to 15: block and sky light of corners 0 and 1
    uint32_t light23;              // bytes 16 to 19: the same for corners 2 and 3
} mf_face_light;

// One block face as the model describes it, shared by the whole world. 80 bytes. Bit for bit vanilla's floats
typedef struct mf_shape {
    float position[12];            // x, y, z of the corners 0 to 3
    float uv[8];                   // u, v of the corners 0 to 3
} mf_shape;

// One row per RenderSection.index
typedef struct mf_section {
    int32_t uploaded_ms;           // when it became visible first, on the clock of mf_terrain_frame.now_ms
    uint32_t spare;
} mf_section;

// Everything one frame of terrain needs. Java writes it into frame memory, the decoder and the shaders read it.
typedef struct mf_terrain_frame {
    MF_ADDRESS(void) projection;             // vanilla's uniform block "Projection" of this frame (bobbing, hurt and nausea are inside)
    MF_ADDRESS(void) globals;                // block "Globals": camera block, camera fraction, screen size
    MF_ADDRESS(void) transform;              // block "TerrainUniform": view rotation, size of the block atlas
    MF_ADDRESS(void) fog;                    // block "Fog"
    MF_ADDRESS(mf_group) groups;
    MF_ADDRESS(mf_group_box) boxes;
    MF_ADDRESS(mf_face) faces;
    MF_ADDRESS(mf_face_light) lights;
    MF_ADDRESS(mf_shape) shapes;
    MF_ADDRESS(mf_section) sections;
    MF_ADDRESS(uint32_t) kept;               // group numbers of vanilla's visible sections: solid near to far, cutout near to far, translucent back to front
    MF_ADDRESS(uint32_t) removed;            // groups that must not be drawn any more, although last frame's lists may still name them
    uint32_t kept_solid;                     // numbers of groups in the three parts of `kept`
    uint32_t kept_cutout;
    uint32_t kept_translucent;
    uint32_t removed_count;
    uint32_t faces_solid;                    // numbers of faces in the three parts, they size the face lists
    uint32_t faces_cutout;
    uint32_t faces_translucent;
    uint32_t group_capacity;                 // highest group number in use + 1, sizes the visibility bits
    uint32_t version;                        // changes whenever `kept`, a group, a face or a picture of the block textures changed (textures have holes)
    uint32_t flags;                          // MF_TERRAIN_*
    int32_t now_ms;
    float fade_ms;                           // vanilla's fade-in time of new sections, 0 = no fade
    float fog_near;                          // no fog closer than this many blocks (already 2 blocks of margin). 0 = fog can be everywhere
    uint32_t spare[3];
} mf_terrain_frame;
#endif
