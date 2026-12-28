// cull.mm: the GPU decides which block faces are drawn, this file draws them.
// One pass (G1): whole groups are tested before the pass, every layer is one list.
// Two passes (G2): first the faces that were visible in the last frame. Their depth decides about all other faces, and those that are missing follow. So nothing is ever left out because of an old picture.
#include "cull.h"

namespace mf::cull {
id<MTLDepthStencilState> nearer; int passes = 0;
static id<MTL4ArgumentTable> corners, pixels;                                   // for the vertex stage, and for the pixel stage if the decoder's table does not fit
static id<MTLBuffer> quads;                                                     // corners 0 1 2, 2 3 0 of CULL_DRAW_FACES faces
static struct { uint64_t address; bool ready, two, cut, finished; uint32_t drawn; Layer solid; } now;      // the terrain that is being encoded. cut: see too_long. drawn: a bit per layer. finished: all opaque faces are on their way
// The corners of all faces of a pass are calculated in one go, 0.48 us per 1000 faces on an M5 Max. If that lasts longer than about 900 us, a small job of the system can stop it for a whole millisecond.
// So a single pass with this many faces is cut in two between solid and cutout. That costs 0.13 ms. Two passes (G2) draw far fewer faces and never need it
uint32_t too_long = 1750000;
static uint64_t pixels_before;                                                  // size of the last picture with terrain. The size of the new one is not known before its pass

MTLFunctionConstantValues* corner_constants(const Pipeline* p, bool every_face) {
    MTLFunctionConstantValues* v = [MTLFunctionConstantValues new]; bool light_map = p->binding("Sampler2") >= 0; [v setConstantValue:&light_map type:MTLDataTypeBool atIndex:0]; [v setConstantValue:&every_face type:MTLDataTypeBool atIndex:1]; return v;
}
void set_layer(id<MTL4RenderCommandEncoder> r, const mf_terrain_frame* f, uint64_t address, const Layer& l, id<MTLRenderPipelineState> state, id<MTLDepthStencilState> depth, bool own_pixels) {
    const Pipeline* p = l.pipeline; [r setRenderPipelineState:state]; [r setDepthStencilState:depth]; [r setCullMode:p->desc.cull_back ? MTLCullModeBack : MTLCullModeNone]; [r setTriangleFillMode:p->desc.wireframe ? MTLTriangleFillModeLines : MTLTriangleFillModeFill];
    [r setDepthBias:p->desc.bias_constant slopeScale:p->desc.bias_slope clamp:0];
    [corners setAddress:address atIndex:0]; [corners setAddress:f->globals atIndex:1]; [corners setAddress:f->projection atIndex:2]; [corners setAddress:f->transform atIndex:3]; [corners setAddress:list_address() atIndex:4];
    int light = p->binding("Sampler2"); if (light >= 0) { [corners setTexture:(MTLResourceID){l.bound.texture[light]} atIndex:0]; [corners setSamplerState:(MTLResourceID){l.bound.sampler[light]} atIndex:0]; }
    [r setArgumentTable:corners atStages:MTLRenderStageVertex]; if (!own_pixels) return;
    for (uint32_t i = 0; i < p->desc.uniform_count; i++) {
        uint32_t b = p->desc.uniforms[i].binding; if (b >= MF_MAX_UNIFORMS) continue;
        if (l.bound.buffer[b]) [pixels setAddress:l.bound.buffer[b] atIndex:b]; if (l.bound.texture[b]) [pixels setTexture:(MTLResourceID){l.bound.texture[b]} atIndex:b]; if (l.bound.sampler[b]) [pixels setSamplerState:(MTLResourceID){l.bound.sampler[b]} atIndex:b];
    }
    [r setArgumentTable:pixels atStages:MTLRenderStageFragment];
}
void draw_part(id<MTL4RenderCommandEncoder> r, int part) {
    for (int piece = 0; piece < 2; piece++) [r drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexType:MTLIndexTypeUInt16 indexBuffer:quads.gpuAddress indexBufferLength:quads.length indirectBuffer:draw_address(part, piece)];
}
void draw_every(id<MTL4RenderCommandEncoder> r, const mf_terrain_frame* f, uint32_t layer) {
    uint32_t groups[3] = {f->kept_solid, f->kept_cutout, f->kept_translucent}, first = 0; for (uint32_t i = 0; i < layer; i++) first += groups[i]; if (!groups[layer]) return;
    [r drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:MF_GROUP_FACES * 6 indexType:MTLIndexTypeUInt16 indexBuffer:quads.gpuAddress indexBufferLength:quads.length instanceCount:groups[layer] baseVertex:0 baseInstance:first];
}

static bool same_pixels(const Bindings& a, const Bindings& b) { return !memcmp(a.buffer, b.buffer, MF_MAX_UNIFORMS * 8) && !memcmp(a.texture, b.texture, sizeof a.texture) && !memcmp(a.sampler, b.sampler, sizeof a.sampler); }

// All opaque faces of the first pass are drawn. Two passes: now the missing ones
static void finish(Pass& pass, const mf_terrain_frame* f, uint64_t address, const Layer& cutout) {
    now.finished = true; bool solid = now.drawn & 1 << MF_LAYER_SOLID, leaves = now.drawn & 1 << MF_LAYER_CUTOUT;
    if (now.two) {
        bool more = lists_between(pass.suspend(), f, address, pass.work->frame, pass.depth); pass.resume(); bool own = solid && !same_pixels(now.solid.bound, *pass.bound);
        // A solid face and a cutout face can lie in the same place, for example dirt and the grass that hangs over it. The cutout one must win, also if it was already drawn in the first pass
        if (solid) { const Pipeline* p = now.solid.pipeline; bool usual = p->desc.depth_compare == MTLCompareFunctionGreaterEqual && p->desc.depth_write; set_layer(pass.render, f, address, now.solid, p->terrain, usual ? nearer : p->depth, own); draw_part(pass.render, more ? CULL_MORE_SOLID : CULL_FIRST_SOLID); }
        if (leaves) { set_layer(pass.render, f, address, cutout, cutout.pipeline->terrain, cutout.pipeline->depth, own); draw_part(pass.render, more ? CULL_MORE_CUTOUT : CULL_FIRST_CUTOUT); }
        if (step_done) step_done(pass.render, "second pass");
    }
    if (f->flags & MF_TERRAIN_PROOF) proof_opaque(pass, f, address, solid ? now.solid : Layer(), leaves ? cutout : Layer());
}

// The row of an old frame is used again: what has it found out? Also called for the last frames when the device closes
static void settle(cull_report& r) {
    if (!r.frame[0] && !r.frame[1]) return;
    if (r.trouble & CULL_TROUBLE_LIST) CULL_TROUBLE("the groups in the kept list have more faces than mf_terrain_frame.faces_* say. Blocks were missing");
    if (r.trouble & CULL_TROUBLE_GROUP) CULL_TROUBLE("the kept list names a group beyond mf_terrain_frame.group_capacity. Blocks were missing");
    if (r.proof) proof_result(r);
    r.frame[0] = r.frame[1] = 0;
}
}

namespace mf {
using namespace cull;

mf_status terrain_open() {
    if (mf_status s = lists_open()) return s;
    if (!(corners = argument_table(@"terrain corners")) || !(pixels = argument_table(@"terrain pixels")) || !(quads = new_buffer(CULL_DRAW_FACES * 12, MTLResourceStorageModeShared, @"terrain corner numbers"))) return MF_ERR_METAL;
    static const uint16_t six[6] = {0, 1, 2, 2, 3, 0}; for (uint32_t i = 0; i < CULL_DRAW_FACES * 6; i++) ((uint16_t*)quads.contents)[i] = i / 6 * 4 + six[i % 6];
    MTLDepthStencilDescriptor* d = [MTLDepthStencilDescriptor new]; d.depthCompareFunction = MTLCompareFunctionGreater; d.depthWriteEnabled = YES; if (!(nearer = [ctx->device newDepthStencilStateWithDescriptor:d])) return fail(MF_ERR_METAL, "depth state");
    now = {}; return MF_OK;
}
void terrain_close() {
    for (int i = 0; i < MF_FRAME_SLOTS; i++) settle(*report(frame_recording() + i));
    proof_close(); if (quads) end_residency(quads); quads = nil; corners = pixels = nil; nearer = nil; now = {}; lists_close();
}

void pipeline_created(Pipeline* p) {
    if (p->binding("TerrainVertexBuffer") < 0) return;
    id<MTLRenderPipelineState> t = pipeline_with_vertex(p, "mf_terrain_vertex", corner_constants(p, false)); if (!t) { log_line("terrain: %s does not work with our own vertex function: %s", name_of(p), mf_last_error()); return; }
    keep(t); p->terrain = t;
}

void terrain_update(Work& work, const mf_terrain_frame* f, uint64_t address) {
    if (now.two && now.drawn && !now.finished) CULL_TROUBLE("only the solid layer of the last frame was drawn, so faces that had just come into sight were missing");
    cull_report* r = report(work.frame); settle(*r); uint32_t faces_before = r->faces_first + r->faces_translucent /* four frames ago */; memset(r, 0, sizeof *r); memcpy(r->frame, &work.frame, 8);
    now = {}; now.address = address; now.two = f->flags & MF_TERRAIN_TWO_PASSES && (passes ? passes == 2 : worth_it((uint64_t)f->kept_solid + f->kept_cutout, pixels_before)); now.cut = !now.two && faces_before > too_long; now.ready = lists_before(work, f, address, now.two);
}

void terrain_draw(Pass& pass, const mf_terrain_frame* f, uint64_t address, uint32_t layer) {
    const Pipeline* p = pass.pipeline; if (layer > MF_LAYER_TRANSLUCENT) { CULL_TROUBLE("there is no layer %u", layer); return; }
    if (address != now.address) { CULL_MISSING("layer %u is drawn with tables that no terrain_update has seen, its blocks are missing", layer); return; }
    if (!now.ready) { CULL_MISSING("no lists for this frame, the reason is in the line above. Its blocks are missing"); return; }
    if (!p->terrain) { CULL_MISSING("%s cannot draw our terrain, its blocks are missing", name_of(p)); return; }
    if (!pass.depth) { CULL_MISSING("%s draws terrain without a depth picture, its blocks are missing", name_of(p)); return; }
    if (!now.drawn || layer == MF_LAYER_TRANSLUCENT) wait_for(pass.render, MTLStageDispatch | MTLStageBlit, MTLStageVertex);          // for the lists. Between the blocks and the water the game draws other things, so the water can be in another encoder
    if (!now.drawn) pixels_before = (uint64_t)pass.width * pass.height;
    Layer l{p, *pass.bound}; now.drawn |= 1 << layer;
    if (layer == MF_LAYER_TRANSLUCENT) {
        if (!now.finished) finish(pass, f, address, {});                         // vanilla always draws the cutout layer before, this is only for safety
        if (f->flags & MF_TERRAIN_PROOF) proof_water(pass, f, address, l);
        set_layer(pass.render, f, address, l, p->terrain, p->depth, false); draw_part(pass.render, CULL_WATER); if (step_done) step_done(pass.render, "water"); return;
    }
    if (now.finished) return;                                                   // no cutout group: everything opaque was drawn with the solid layer
    if (layer == MF_LAYER_SOLID) now.solid = l; else if (now.cut && now.drawn & 1 << MF_LAYER_SOLID) { id<MTL4ComputeCommandEncoder> e = pass.suspend(); if (step_done) step_done(e, "cut"); pass.resume(); }
    set_layer(pass.render, f, address, l, p->terrain, p->depth, false); draw_part(pass.render, layer == MF_LAYER_SOLID ? CULL_FIRST_SOLID : CULL_FIRST_CUTOUT); if (step_done) step_done(pass.render, layer == MF_LAYER_SOLID ? "first solid" : "first cutout");
    if (layer == MF_LAYER_CUTOUT || !f->kept_cutout) finish(pass, f, address, l);
}
}

mf_status mf_terrain_read(mf_terrain_stats* out) {
    if (!mf::ctx) return mf::fail(MF_ERR_STATE, "mf_open has not been called");
    static_assert(sizeof(mf_terrain_stats) == 40, "see cull_report"); *out = {}; uint64_t done = mf::commands_done();
    for (int i = 0; i < MF_FRAME_SLOTS; i++) { mf_terrain_stats s; memcpy(&s, mf::cull::report(i), sizeof s); if (s.frame <= done && s.frame > out->frame) *out = s; }
    return out->frame ? MF_OK : mf::fail(MF_ERR_STATE, "no finished frame with terrain yet");
}
