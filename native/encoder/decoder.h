// decoder.h: private to package encoder. The way of a frame: checks.mm (only with MF_OPEN_CHECKS) -> plan.mm looks through all records and decides what runs when -> decoder_mrc.mm makes the Metal calls.
#pragma once
#include "mf_internal.h"

namespace mf {
// ---------- how a record names what it binds ----------
// A pass record holds resource ids and addresses, and nobody can get from those to the object. Our Java side therefore puts the handle of the view (texel buffers: of the buffer) into
// mf_rec_texture.spare and says so with this bit of head.a. Records without the bit are drawn correctly too, but nothing moves past their pass, because it could read anything.
constexpr uint32_t HANDLE_IN_SPARE = 0x80000000, BINDING = 0xffff;

// ---------- the plan of one frame ----------
enum Stage : uint32_t { VERTEX, FRAGMENT, DISPATCH, BLIT, STAGES };                                // sets of stages are bits: 1 << VERTEX ...
constexpr uint32_t NONE = ~0u;
constexpr uint32_t HOLDS_SHIFT = 4, PENDING = 7, INDEX_SHIFT = 8;                                 // Texture::pending.what: bits 0 to 2 a waiting clear, bits 4 to 6 the picture holds exactly this clear, from bit 8 on a hint where plan.mm keeps its notes
struct Area { uint32_t x, y, width, height; bool operator==(const Area& o) const { return x == o.x && y == o.y && width == o.width && height == o.height; } };

// A clear that stands alone: from its record, or one that waited until somebody wanted to read the picture
struct Clear { Texture *color, *depth; uint32_t what; float rgba[4], depth_value; uint32_t stencil_value; };
// A clear inside an encoder, drawn before the pass it belongs to. what: bit 0 to 7 colour slots, bit 8 depth, bit 9 stencil
struct Quad { Area area; uint32_t what; float color[MF_MAX_COLORS][4], depth; uint32_t stencil; };
constexpr uint32_t QUAD_DEPTH = 256, QUAD_STENCIL = 512;

// One record outside of passes, or one whole pass
struct Step {
    const uint8_t *record, *end;       // a pass: from its begin to behind its end. nullptr = only a clear that had to be carried out
    uint32_t next = NONE;              // the next step in the same encoder
    uint32_t clear = NONE;
    uint32_t quad = 0, quads = 0;
    bool wait = false;                 // copies: wait for the copies before it in the same encoder
};
struct Target {                        // one attachment of an encoder
    Texture* texture = nullptr; MF_REF id<MTLTexture> mtl = nil; uint32_t mip = 0; uint8_t load = MF_LOAD_KEEP, stencil_load = MF_LOAD_KEEP; bool store = false; float color[4] = {}, depth = 0; uint32_t stencil = 0;
};
constexpr uint32_t DEPTH_TARGET = MF_MAX_COLORS;                                                  // targets[8]: depth and stencil
enum class Do : uint8_t { Copies, Passes, Clear, Surface, Mark };                                  // Mark: a timestamp or a debug group outside of passes. Nothing moves past it
struct Group {                         // one encoder
    uint64_t key = 0;                  // grows in the order of execution
    uint32_t first = NONE, last = NONE, number = 0, notes = 0;
    Do kind = Do::Copies; uint8_t colors = 0;                                                      // colors: bit per colour slot in use
    bool terrain = false, all = false, release_vertex = false;                                    // all: waits for everything before it. release_vertex: later vertex stages wait for the pixels of this and all earlier encoders
    uint8_t wait[STAGES] = {};                                                                     // per stage of earlier encoders: the stages of this and all later encoders that wait for it
    uint64_t behind = 0, need[STAGES][STAGES] = {};                                                // sets of groups, bit = place in Plan::groups. behind: they must run before this one. need: [stage of the earlier one][stage of this one]
    Target targets[MF_MAX_COLORS + 1];
};
struct Plan {
    std::vector<Step> steps; std::vector<Group> groups; std::vector<Quad> quads; std::vector<Clear> clears;
    std::vector<uint32_t> order;       // the groups as they run
};
// Looks through the records of one frame. After an error the plan holds everything before the broken record, so the rest of the frame is still drawn.
mf_status plan_frame(Plan& plan, const uint8_t* records, uint64_t bytes, uint32_t flags);
void plan_close();

// MF_OPEN_CHECKS: every handle, size and order of a stream. Stops at the first mistake and names the record. good = bytes in front of it, they can still be drawn
mf_status check_records(const uint8_t* records, uint64_t bytes, uint64_t* good);
const char* op_name(uint32_t op);

// ---------- the Metal calls ----------
mf_status decoder_open();
void decoder_close();
// Turns the records into Metal commands. picture = the frame has something for the screen
mf_status decode(id<MTL4CommandBuffer> commands, uint64_t frame, const uint8_t* records, uint64_t bytes, bool* picture);
// What draws the terrain. Tests put their own functions here, everybody else leaves cull's in place
extern void (*terrain_update_call)(Work&, const mf_terrain_frame*, uint64_t);
extern void (*terrain_draw_call)(Pass&, const mf_terrain_frame*, uint64_t, uint32_t);
}
