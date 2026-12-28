// cull.h: private to package cull and its tests.
#pragma once
#include "mf_internal.h"
#include "../../shaders/cull/terrain_shared.h"

namespace mf::cull {
// Says it at most five times per place: these are mistakes that would come back in every frame
#define CULL_TROUBLE(...) do { static int said = 0; if (said < 5) { said++; log_line("terrain: " __VA_ARGS__); } } while (0)
// The same, and the frame has no blocks: Java reads this and lets vanilla draw them from the next frame on
#define CULL_MISSING(...) do { CULL_TROUBLE(__VA_ARGS__); __atomic_store_n(&shared->terrain_missing, 1, __ATOMIC_RELEASE); } while (0)

extern int passes;                                                                                 // 0 = worth_it() decides. 1 or 2 = always so many, for tests and if a second pass turns out to be impossible
extern uint32_t too_long;                                                                          // more drawn faces than this in a single pass: it is cut in two. See cull.mm
// Does a second pass save more than it costs? Its cost follows the size of the picture, its gain the number of groups. Measured on an M5 Max with 3 to 16 chunks: worth it from about 7,300 groups at 3840 x 2160 and from about 4,300 at 1920 x 1080
inline bool worth_it(uint64_t opaque_groups, uint64_t pixels) { return opaque_groups >= 3200 + pixels / 2000; }

inline void wait_for(id<MTL4CommandEncoder> e, MTLStages earlier, MTLStages now) { [e barrierAfterQueueStages:earlier beforeStages:now visibilityOptions:MTL4VisibilityOptionDevice]; }       // for the work of earlier encoders
inline void in_order(id<MTL4ComputeCommandEncoder> e) { [e barrierAfterEncoderStages:MTLStageDispatch | MTLStageBlit beforeEncoderStages:MTLStageDispatch | MTLStageBlit visibilityOptions:MTL4VisibilityOptionDevice]; }
id<MTL4ArgumentTable> argument_table(NSString* label);
id<MTLBuffer> new_buffer(uint64_t bytes, MTLResourceOptions options, NSString* label);              // resident
void give_back(id<MTLAllocation> what);                                                            // when the frame being recorded is finished
inline const char* name_of(const Pipeline* p) { return p->descriptor.label.UTF8String ?: "a pipeline without a name"; }

// ---------- lists.mm: everything that ends in lists of faces ----------
mf_status lists_open(); void lists_close();
bool lists_before(Work& work, const mf_terrain_frame* f, uint64_t address, bool two);              // before the pass. One pass: tests and all lists. Two passes: the list of the faces that were visible in the last frame. false = not possible, the reason is in the log
bool lists_between(id<MTL4ComputeCommandEncoder> e, const mf_terrain_frame* f, uint64_t address, uint64_t frame, id<MTLTexture> depth);      // between the passes: pyramid, tests, lists of the missing faces and of the water. false = not possible, then the first lists hold everything
uint64_t list_address();                                                                           // the face list
uint64_t draw_address(int part, int piece);                                                        // the arguments of one draw
cull_report* report(uint64_t frame);                                                               // this frame's row, the shaders and the processor write into it
uint64_t report_address(uint64_t frame);

// For tests: copies of what the graphics chip has decided in a frame. nil = not wanted. The buffers must be big enough and resident
struct Watch { id<MTLBuffer> state = nil, list = nil, first = nil, more = nil, answers = nil, depth = nil; uint64_t answers_from = 0; /* group number */ };
extern Watch* watch;
extern void (*step_done)(id<MTL4CommandEncoder> encoder, const char* step);                        // for tests that take times: called behind the commands of each step

// ---------- cull.mm ----------
struct Layer { const Pipeline* pipeline = nullptr; Bindings bound = {}; };                         // how the game wants one layer drawn
extern id<MTLDepthStencilState> nearer;                                                            // vanilla's terrain wins at equal depth, with this state it loses
MTLFunctionConstantValues* corner_constants(const Pipeline* p, bool every_face);                   // for mf_terrain_vertex
void set_layer(id<MTL4RenderCommandEncoder> r, const mf_terrain_frame* f, uint64_t address, const Layer& layer, id<MTLRenderPipelineState> state, id<MTLDepthStencilState> depth, bool own_pixels);     // own_pixels: the decoder's table holds the bindings of another layer, or none
void draw_part(id<MTL4RenderCommandEncoder> r, int part);                                          // one part of the face list
void draw_every(id<MTL4RenderCommandEncoder> r, const mf_terrain_frame* f, uint32_t layer);        // all faces of all kept groups, without any list. Needs a pipeline with every_face

// ---------- proof.mm ----------
void proof_opaque(Pass& pass, const mf_terrain_frame* f, uint64_t address, const Layer& solid, const Layer& cutout);        // after the last opaque face
void proof_water(Pass& pass, const mf_terrain_frame* f, uint64_t address, const Layer& water);     // before the translucent layer is drawn
void proof_result(const cull_report& r);                                                           // a frame is finished: adds up and tells
void proof_close();
}
