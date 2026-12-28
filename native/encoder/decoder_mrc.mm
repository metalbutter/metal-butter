// decoder_mrc.mm: makes the Metal calls that plan.mm has decided. Compiled without ARC: counting references took a quarter of the time of each draw.
// The encoder and the argument table keep what was set, so everything that is already set is skipped. `now` and `bindings` say what that is.
#include "decoder.h"

namespace mf {
void (*terrain_update_call)(Work&, const mf_terrain_frame*, uint64_t) = terrain_update;
void (*terrain_draw_call)(Pass&, const mf_terrain_frame*, uint64_t, uint32_t) = terrain_draw;

namespace {
constexpr MTLStages STAGE[STAGES] = {MTLStageVertex, MTLStageFragment, MTLStageDispatch, MTLStageBlit}, COPYING = MTLStageDispatch | MTLStageBlit, DRAWING = MTLStageVertex | MTLStageFragment, EVERY = COPYING | DRAWING;
constexpr MTLRenderStages BOTH = MTLRenderStageVertex | MTLRenderStageFragment;
constexpr MTL4VisibilityOptions SEEN = MTL4VisibilityOptionDevice;
MTLStages stages(uint32_t set) { MTLStages s = 0; for (uint32_t i = 0; i < STAGES; i++) if (set >> i & 1) s |= STAGE[i]; return s; }
bool has_stencil(uint32_t f) { return f == MTLPixelFormatDepth32Float_Stencil8 || f == MTLPixelFormatStencil8; }
void log_once(bool& said, const char* what) { if (!said) log_line("%s", what); said = true; }

struct ClearPipeline { uint32_t format[MF_MAX_COLORS]; id<MTLRenderPipelineState> state; };                         // format: pixel format << 1 | this slot is cleared

struct Decoder final : Work, Pass {
    // ---------- lives as long as the device ----------
    id<MTL4ArgumentTable> table = nil, own = nil;                                                                  // vanilla's bindings, and those of the passes that belong to this package
    id<MTLRenderPipelineState> flip = nil; id<MTLDepthStencilState> writes[2][2] = {};                             // writes[depth][stencil]: no test, only writing. [0][0] does nothing at all
    std::vector<ClearPipeline> clears; MTL4RenderPassDescriptor* descriptor = nil; MTLRenderPassColorAttachmentDescriptor* colors[MF_MAX_COLORS] = {}; uint32_t used = 0;
    Plan plan;
    // ---------- one frame ----------
    id<MTL4ComputeCommandEncoder> copies = nil; id<MTL4RenderCommandEncoder> open = nil; const Group* group = nullptr; bool picture = false, strict = false;
    Bindings bindings = {}; uint32_t set_buffers = 0, set_textures = 0, set_samplers = 0;                          // what the table holds, and which places were set in this frame. Older ones may belong to dead objects
    // ---------- one encoder: what is set. nil or an impossible value = unknown ----------
    struct Now { id table, pipeline, depth; MTLViewport view; MTLScissorRect cut; uint32_t cull, fill, front, back; float bias, slope; bool winding; } now;
    void forget() { now = {}; now.view.width = now.view.zfar = -1; now.cut.width = ~0ul; now.cull = now.fill = now.front = now.back = ~0u; now.bias = now.slope = NAN; now.winding = false; }
    // ---------- one pass ----------
    const Pipeline* pipe = nullptr; MTLPrimitiveType shape = MTLPrimitiveTypeTriangle; bool fan = false; MTLViewport view = {}; MTLScissorRect cut = {}; uint64_t index_address = 0, index_bytes = 0; uint32_t index_shift = 1; MTLIndexType index_type = MTLIndexTypeUInt16;
    std::vector<NSString*> labels;                                                                                 // open debug groups of the encoder, for suspend()

    mf_status start() {
        NSError* e = nil; MTL4ArgumentTableDescriptor* t = [[MTL4ArgumentTableDescriptor new] autorelease]; t.maxBufferBindCount = 31; t.maxTextureBindCount = MF_MAX_UNIFORMS; t.maxSamplerStateBindCount = 16;
        table = [ctx->device newArgumentTableWithDescriptor:t error:&e]; own = [ctx->device newArgumentTableWithDescriptor:t error:&e]; if (!table || !own) return fail(MF_ERR_METAL, e, "argument table");
        MTL4RenderPipelineDescriptor* d = [[MTL4RenderPipelineDescriptor new] autorelease]; d.label = @"flip"; d.vertexFunctionDescriptor = own_function("mf_flip_vertex", nil); d.fragmentFunctionDescriptor = own_function("mf_flip_fragment", nil); d.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
        flip = own_pipeline(d); if (!flip) return MF_ERR_SHADER;
        for (int i = 0; i < 2; i++) for (int k = 0; k < 2; k++) {
            MTLDepthStencilDescriptor* z = [[MTLDepthStencilDescriptor new] autorelease]; z.depthWriteEnabled = i; if (k) { MTLStencilDescriptor* s = [[MTLStencilDescriptor new] autorelease]; s.stencilFailureOperation = s.depthFailureOperation = s.depthStencilPassOperation = MTLStencilOperationReplace; z.frontFaceStencil = z.backFaceStencil = s; }
            writes[i][k] = [ctx->device newDepthStencilStateWithDescriptor:z];
        }
        descriptor = [MTL4RenderPassDescriptor new]; for (uint32_t i = 0; i < MF_MAX_COLORS; i++) colors[i] = [descriptor.colorAttachments[i] retain]; return MF_OK;
    }
    void stop() {
        for (ClearPipeline& c : clears) [c.state release]; for (auto& x : writes) for (id<MTLDepthStencilState>& y : x) [y release]; for (auto& c : colors) [c release]; [descriptor release]; [flip release]; [table release]; [own release];
    }

    // ==================== waiting ====================
    template <class E> void wait(E e, const Group& g) {
        if (g.all) { [e barrierAfterQueueStages:MTLStageAll beforeStages:EVERY visibilityOptions:SEEN]; return; }
        uint8_t left[STAGES]; memcpy(left, g.wait, sizeof left);
        for (uint32_t t = 0; t < STAGES; t++) if (left[t]) { uint32_t same = 0; for (uint32_t i = t; i < STAGES; i++) if (left[i] == left[t]) same |= 1 << i; MTLStages mine = stages(left[t]); for (uint32_t i = t; i < STAGES; i++) if (same >> i & 1) left[i] = 0; [e barrierAfterQueueStages:stages(same) beforeStages:mine visibilityOptions:SEEN]; }
    }
    template <class E> void end(E e, const Group& g) { if (g.release_vertex) [e barrierAfterStages:MTLStageFragment beforeQueueStages:MTLStageVertex visibilityOptions:SEEN]; [e endEncoding]; }

    // ==================== outside of passes ====================
    id<MTL4ComputeCommandEncoder> compute() override { return copies; }                                            // the plan opens it before terrain_update is called
    void copy_group(const Group& g) {
        copies = [commands computeCommandEncoder]; wait(copies, g);
        for (uint32_t i = g.first; i != NONE; i = plan.steps[i].next) { const Step& s = plan.steps[i]; if (s.wait) [copies barrierAfterEncoderStages:COPYING beforeEncoderStages:COPYING visibilityOptions:SEEN]; copy(s.record); }
        end(copies, g); copies = nil;
    }
    void copy(const uint8_t* p) {
        switch (((const mf_head*)p)->op) {
            case MF_OP_COPY_BUFFER: { const mf_rec_copy& c = *(const mf_rec_copy*)p; if (c.bytes) [copies copyFromBuffer:as<Buffer>(c.src)->mtl sourceOffset:c.src_offset toBuffer:as<Buffer>(c.dst)->mtl destinationOffset:c.dst_offset size:c.bytes]; break; }
            case MF_OP_BUFFER_TO_TEXTURE: { const mf_rec_image& i = *(const mf_rec_image*)p; [copies copyFromBuffer:as<Buffer>(i.buffer)->mtl sourceOffset:i.offset sourceBytesPerRow:i.row_bytes sourceBytesPerImage:(uint64_t)i.row_bytes * i.height sourceSize:MTLSizeMake(i.width, i.height, 1)
                toTexture:as<Texture>(i.texture)->mtl destinationSlice:i.layer destinationLevel:i.mip destinationOrigin:MTLOriginMake(i.x, i.y, 0)]; break; }
            case MF_OP_TEXTURE_TO_BUFFER: { const mf_rec_image& i = *(const mf_rec_image*)p; [copies copyFromTexture:as<Texture>(i.texture)->mtl sourceSlice:i.layer sourceLevel:i.mip sourceOrigin:MTLOriginMake(i.x, i.y, 0) sourceSize:MTLSizeMake(i.width, i.height, 1)
                toBuffer:as<Buffer>(i.buffer)->mtl destinationOffset:i.offset destinationBytesPerRow:i.row_bytes destinationBytesPerImage:(uint64_t)i.row_bytes * i.height]; break; }
            case MF_OP_COPY_TEXTURE: { const mf_rec_texture_copy& c = *(const mf_rec_texture_copy*)p; [copies copyFromTexture:as<Texture>(c.src)->mtl sourceSlice:0 sourceLevel:c.mip sourceOrigin:MTLOriginMake(c.src_x, c.src_y, 0) sourceSize:MTLSizeMake(c.width, c.height, 1)
                toTexture:as<Texture>(c.dst)->mtl destinationSlice:0 destinationLevel:c.mip destinationOrigin:MTLOriginMake(c.dst_x, c.dst_y, 0)]; break; }
            case MF_OP_TERRAIN_UPDATE: { const mf_rec_terrain& t = *(const mf_rec_terrain*)p; terrain_update_call(*this, (const mf_terrain_frame*)t.frame, t.frame_address); break; }
        }
    }
    // One empty pass per mip level and layer
    void clear_group(const Group& g) {
        const Clear& c = plan.clears[plan.steps[g.first].clear]; Texture *color = c.color, *depth_texture = c.depth; const uint32_t levels = MAX(color ? color->desc.mips : 1, depth_texture ? depth_texture->desc.mips : 1), layers = color ? color->layers : 1; bool begun = false;
        for (uint32_t layer = 0; layer < layers; layer++) for (uint32_t level = 0; level < levels; level++) {
            MTL4RenderPassDescriptor* d = [[MTL4RenderPassDescriptor new] autorelease];
            if (color && level < color->desc.mips) { MTLRenderPassColorAttachmentDescriptor* a = d.colorAttachments[0]; a.texture = color->mtl; a.level = level; a.slice = layer; a.loadAction = MTLLoadActionClear; a.storeAction = MTLStoreActionStore; a.clearColor = MTLClearColorMake(c.rgba[0], c.rgba[1], c.rgba[2], c.rgba[3]); }
            if (depth_texture && layer == 0 && level < depth_texture->desc.mips) {
                const uint32_t f = depth_texture->desc.pixel_format;
                if (f != MTLPixelFormatStencil8) { d.depthAttachment.texture = depth_texture->mtl; d.depthAttachment.level = level; d.depthAttachment.loadAction = c.what & MF_CLEAR_DEPTH ? MTLLoadActionClear : MTLLoadActionLoad; d.depthAttachment.storeAction = MTLStoreActionStore; d.depthAttachment.clearDepth = c.depth_value; }
                if (has_stencil(f)) { d.stencilAttachment.texture = depth_texture->mtl; d.stencilAttachment.level = level; d.stencilAttachment.loadAction = c.what & MF_CLEAR_STENCIL ? MTLLoadActionClear : MTLLoadActionLoad; d.stencilAttachment.storeAction = MTLStoreActionStore; d.stencilAttachment.clearStencil = c.stencil_value; }
            }
            id<MTL4RenderCommandEncoder> r = [commands renderCommandEncoderWithDescriptor:d]; if (!begun || strict) wait(r, g); begun = true; if (layer + 1 == layers && level + 1 == levels) end(r, g); else [r endEncoding];
        }
    }
    void surface_group(const Group& g) {
        const mf_rec_surface& s = *(const mf_rec_surface*)plan.steps[g.first].record; id<MTLTexture> target = ctx->surface ? ctx->surface->target(frame_number()) : nil; if (!target) return;
        MTL4RenderPassDescriptor* d = [[MTL4RenderPassDescriptor new] autorelease]; d.colorAttachments[0].texture = target; d.colorAttachments[0].loadAction = MTLLoadActionDontCare; d.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTL4RenderCommandEncoder> r = [commands renderCommandEncoderWithDescriptor:d]; wait(r, g); [own setTexture:(MTLResourceID){as<View>(s.view)->resource_id} atIndex:0]; [r setArgumentTable:own atStages:BOTH]; [r setRenderPipelineState:flip];
        [r drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3]; end(r, g); picture = true;
    }
    void mark_group(const Group& g) {
        const uint8_t* p = plan.steps[g.first].record; const mf_head& h = *(const mf_head*)p;
        if (h.op == MF_OP_DEBUG_PUSH) [commands pushDebugGroup:text(p)]; else if (h.op == MF_OP_DEBUG_POP) [commands popDebugGroup]; else { Queries* q = as<Queries>(((const mf_rec_stamp*)p)->queries); q->frame[h.a] = frame_number(); [commands writeTimestampIntoHeap:q->heap atIndex:h.a]; }
    }
    static NSString* text(const uint8_t* p) { const mf_rec_text& t = *(const mf_rec_text*)p; NSString* s = [[[NSString alloc] initWithBytes:(const void*)t.text length:t.head.a encoding:NSUTF8StringEncoding] autorelease]; return s ? s : @"?"; }
    uint64_t frame_number() const { return Work::frame; }

    // ==================== the encoder of one or more passes ====================
    // again: the second half after suspend(), everything is loaded
    void begin(const Group& g, bool again) {
        const bool late = g.terrain; uint32_t mine = 0;                                                            // late: suspend() must be able to store what the end of the pass throws away
        for (uint32_t i = 0; i < MF_MAX_COLORS; i++) if (g.colors >> i & 1) {
            const Target& t = g.targets[i]; MTLRenderPassColorAttachmentDescriptor* a = colors[i]; mine |= 1 << i; a.texture = t.mtl; a.loadAction = again || t.load == MF_LOAD_KEEP ? MTLLoadActionLoad : t.load == MF_LOAD_CLEAR ? MTLLoadActionClear : MTLLoadActionDontCare; a.storeAction = store(t, late);
            if (t.load == MF_LOAD_CLEAR) a.clearColor = MTLClearColorMake(t.color[0], t.color[1], t.color[2], t.color[3]);
        }
        // Never "don't care" for depth: a pass that draws into such a picture does not obey a wait for pixels, its depth lands in memory while an earlier pass still reads the picture (100 of 100 frames in pure Metal). Clearing costs nothing
        const Target& z = g.targets[DEPTH_TARGET]; const uint32_t f = z.texture ? z.texture->desc.pixel_format : 0; auto load = [&](uint8_t l) { return again || l == MF_LOAD_KEEP ? MTLLoadActionLoad : MTLLoadActionClear; };
        if (z.texture && f != MTLPixelFormatStencil8) { MTLRenderPassDepthAttachmentDescriptor* a = descriptor.depthAttachment; mine |= 256; a.texture = z.mtl; a.loadAction = load(z.load); a.storeAction = store(z, late); a.clearDepth = z.depth; }
        if (z.texture && has_stencil(f)) { MTLRenderPassStencilAttachmentDescriptor* a = descriptor.stencilAttachment; mine |= 512; a.texture = z.mtl; a.loadAction = load(z.stencil_load); a.storeAction = store(z, late); a.clearStencil = z.stencil; }
        for (uint32_t old = used & ~mine; old; old &= old - 1) { uint32_t i = (uint32_t)__builtin_ctz(old); if (i < 8) colors[i].texture = nil; else if (i == 8) descriptor.depthAttachment.texture = nil; else descriptor.stencilAttachment.texture = nil; } used = mine;
        open = [commands renderCommandEncoderWithDescriptor:descriptor]; render = open; forget();
    }
    static MTLStoreAction store(const Target& t, bool late) { return late ? MTLStoreActionUnknown : t.store ? MTLStoreActionStore : MTLStoreActionDontCare; }
    void store_late(const Group& g, bool all) {
        for (uint32_t i = 0; i < MF_MAX_COLORS; i++) if (g.colors >> i & 1) [open setColorStoreAction:all ? MTLStoreActionStore : store(g.targets[i], false) atIndex:i];
        const Target& z = g.targets[DEPTH_TARGET]; if (!z.texture) return; const uint32_t f = z.texture->desc.pixel_format; const MTLStoreAction s = all ? MTLStoreActionStore : store(z, false); if (f != MTLPixelFormatStencil8) [open setDepthStoreAction:s]; if (has_stencil(f)) [open setStencilStoreAction:s];
    }
    void pass_group(const Group& g) {
        group = &g; begin(g, false); wait(open, g); for (uint32_t i = g.first; i != NONE; i = plan.steps[i].next) pass(plan.steps[i]);
        if (g.terrain) store_late(g, false); end(open, g); open = nil; render = nil; group = nullptr;
    }
    // Ends the encoder in the middle of a pass, for work that needs its pictures
    id<MTL4ComputeCommandEncoder> suspend() override {
        for (size_t i = 0; i < labels.size(); i++) [open popDebugGroup]; store_late(*group, true); [open endEncoding]; open = nil; render = nil;
        copies = [commands computeCommandEncoder]; [copies barrierAfterQueueStages:MTLStageAll beforeStages:COPYING visibilityOptions:SEEN]; return copies;
    }
    void resume() override {
        [copies endEncoding]; copies = nil; begin(*group, true); [open barrierAfterQueueStages:MTLStageAll beforeStages:DRAWING visibilityOptions:SEEN]; for (NSString* s : labels) [open pushDebugGroup:s]; apply();
    }

    // ==================== state ====================
    void use_table(id<MTL4ArgumentTable> t) { if (now.table == t) return; now.table = t; [open setArgumentTable:t atStages:BOTH]; }
    void use_state(id<MTLRenderPipelineState> p) { if (now.pipeline == p) return; now.pipeline = p; [open setRenderPipelineState:p]; }
    void use_depth(id<MTLDepthStencilState> d) { if (now.depth == d) return; now.depth = d; [open setDepthStencilState:d]; }
    void use_view(const MTLViewport& v) { if (!memcmp(&now.view, &v, sizeof v)) return; now.view = v; [open setViewport:v]; }
    void use_cut(const MTLScissorRect& c) { if (!memcmp(&now.cut, &c, sizeof c)) return; now.cut = c; [open setScissorRect:c]; }
    void use_faces(uint32_t cull, uint32_t fill) { if (now.cull != cull) { now.cull = cull; [open setCullMode:(MTLCullMode)cull]; } if (now.fill != fill) { now.fill = fill; [open setTriangleFillMode:(MTLTriangleFillMode)fill]; } }
    void use_bias(float bias, float slope) { if (now.bias == bias && now.slope == slope) return; now.bias = bias; now.slope = slope; [open setDepthBias:bias slopeScale:slope clamp:0]; }
    void use_reference(uint32_t front, uint32_t back) { if (now.front == front && now.back == back) return; now.front = front; now.back = back; [open setStencilFrontReferenceValue:front backReferenceValue:back]; }
    // vanilla's rows start at the bottom. The vertex shaders turn y, as vanilla's driver does it (SpirvToMsl, terrain.metal). A negative height here would round differently: lines on top of each other then come out in another order
    void set_viewport(int x, int y, int w, int h) { view = {(double)x, (double)y, (double)w, (double)h, 0, 1}; use_view(view); }
    void set_scissor(uint32_t x, uint32_t y, uint32_t w, uint32_t h) { cut = {x, y, w, h}; use_cut(cut); }
    // Everything that lives in the encoder. At the start of a pass, and after somebody else used the encoder
    void apply() { use_table(table); if (!now.winding) { now.winding = true; [open setFrontFacingWinding:MTLWindingClockwise]; } use_view(view); use_cut(cut); if (pipe) apply_pipeline(); }
    void apply_pipeline() {
        const mf_pipeline_desc& d = pipe->desc; use_state(pipe->mtl); use_depth(depth ? pipe->depth : writes[0][0]); use_faces(d.cull_back ? MTLCullModeBack : MTLCullModeNone, d.wireframe ? MTLTriangleFillModeLines : MTLTriangleFillModeFill); use_bias(d.bias_constant, d.bias_slope); if (d.stencil) use_reference(d.front.reference, d.back.reference);
    }
    void set_pipeline(const Pipeline* p) {
        if (p == pipe) return; pipe = p; fan = false; if (!p) return;
        switch (p->desc.topology) { case MF_TOPOLOGY_STRIP: shape = MTLPrimitiveTypeTriangleStrip; break; case MF_TOPOLOGY_LINES: shape = MTLPrimitiveTypeLine; break; case MF_TOPOLOGY_LINE_STRIP: shape = MTLPrimitiveTypeLineStrip; break; case MF_TOPOLOGY_POINTS: shape = MTLPrimitiveTypePoint; break; case MF_TOPOLOGY_FAN: fan = true; [[fallthrough]]; default: shape = MTLPrimitiveTypeTriangle; }
        apply_pipeline();
    }
    inline void set_buffer(uint32_t i, uint64_t address) { if (set_buffers >> i & 1 && bindings.buffer[i] == address) return; set_buffers |= 1u << i; bindings.buffer[i] = address; [table setAddress:address atIndex:i]; }
    inline void set_texture(uint32_t i, uint64_t id_) { if (set_textures >> i & 1 && bindings.texture[i] == id_) return; set_textures |= 1u << i; bindings.texture[i] = id_; [table setTexture:(MTLResourceID){id_} atIndex:i]; }
    inline void set_sampler(uint32_t i, uint64_t id_) { if (set_samplers >> i & 1 && bindings.sampler[i] == id_) return; set_samplers |= 1u << i; bindings.sampler[i] = id_; [table setSamplerState:(MTLResourceID){id_} atIndex:i]; }

    // ==================== clears inside an encoder ====================
    void quad(const Quad& q) {
        uint32_t format[MF_MAX_COLORS] = {}; for (uint32_t i = 0; i < MF_MAX_COLORS; i++) if (group->colors >> i & 1) format[i] = (uint32_t)group->targets[i].mtl.pixelFormat << 1 | (q.what >> i & 1);
        id<MTLRenderPipelineState> state = nil; for (const ClearPipeline& c : clears) if (!memcmp(c.format, format, sizeof format)) { state = c.state; break; }
        if (!state) {
            MTLFunctionConstantValues* v = [[MTLFunctionConstantValues new] autorelease]; MTL4RenderPipelineDescriptor* d = [[MTL4RenderPipelineDescriptor new] autorelease]; d.label = @"clear a part";
            for (uint32_t i = 0; i < MF_MAX_COLORS; i++) { bool on = format[i] & 1; [v setConstantValue:&on type:MTLDataTypeBool atIndex:i]; if (format[i]) { d.colorAttachments[i].pixelFormat = (MTLPixelFormat)(format[i] >> 1); d.colorAttachments[i].writeMask = on ? MTLColorWriteMaskAll : MTLColorWriteMaskNone; } }
            d.vertexFunctionDescriptor = own_function("mf_clear_vertex", nil); d.fragmentFunctionDescriptor = own_function("mf_clear_fragment", v); state = own_pipeline(d); if (!state) { log_line("%s", mf_last_error()); return; }
            ClearPipeline c; memcpy(c.format, format, sizeof format); c.state = state; clears.push_back(c);
        }
        struct { float color[MF_MAX_COLORS][4]; float depth, spare[3]; } values = {}; memcpy(values.color, q.color, sizeof values.color); values.depth = q.what & QUAD_DEPTH ? q.depth : 0;
        uint64_t address; void* to; frame_buffer(sizeof values, &address, &to); memcpy(to, &values, sizeof values); [own setAddress:address atIndex:0]; const Target& t = group->colors ? group->targets[__builtin_ctz(group->colors)] : group->targets[DEPTH_TARGET];
        use_table(own); use_state(state); const bool z = q.what & QUAD_DEPTH, s = q.what & QUAD_STENCIL; use_depth(writes[z][s]); if (s) use_reference(q.stencil, q.stencil); use_faces(MTLCullModeNone, MTLTriangleFillModeFill); use_bias(0, 0);
        use_view({0, 0, (double)t.mtl.width, (double)t.mtl.height, 0, 1}); use_cut({q.area.x, q.area.y, q.area.width, q.area.height}); [open drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    }

    // ==================== draws ====================
    void draw(uint32_t count, uint32_t instances, uint32_t first, uint32_t first_instance) {
        if (!count || !instances) return; if (!fan) { [open drawPrimitives:shape vertexStart:first vertexCount:count instanceCount:instances baseInstance:first_instance]; return; }
        if (count < 3) return; uint64_t address; void* to; const uint32_t n = (count - 2) * 3; frame_buffer(n * 4, &address, &to); uint32_t* q = (uint32_t*)to; for (uint32_t i = 1; i + 1 < count; i++) { *q++ = i; *q++ = i + 1; *q++ = 0; }   // Metal has no fans. This order, because "flat" values come from the first corner, and Vulkan does not count from the middle
        [open drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:n indexType:MTLIndexTypeUInt32 indexBuffer:address indexBufferLength:n * 4 instanceCount:instances baseVertex:first baseInstance:first_instance];
    }
    void draw_indirect(const mf_rec_draw_indirect& d, bool indexed) {
        if (!pipe || (indexed && !index_address)) return; const uint32_t count = d.head.a, stride = d.stride; id<MTL4RenderCommandEncoder> r = open; const MTLPrimitiveType s = shape; static bool said;
        if (fan && (indexed || !d.arguments)) { log_once(said, "triangle fans with an index buffer or with arguments from the graphics chip are not supported, they are missing in the picture"); return; }
        if (d.arguments) {                                                                                         // the CPU knows the arguments, so these become plain draws. All of vanilla's terrain comes through here
            const uint8_t *q = (const uint8_t*)d.arguments, *stop = q + (uint64_t)count * stride; if (!indexed) { for (; q < stop; q += stride) { const uint32_t* a = (const uint32_t*)q; draw(a[0], a[1], a[2], a[3]); } return; }
            const MTLIndexType type = index_type; const uint64_t address = index_address, bytes = index_bytes; const uint32_t shift = index_shift;
            for (; q < stop; q += stride) { const uint32_t* a = (const uint32_t*)q; const uint64_t skip = (uint64_t)a[2] << shift; if (a[0] && a[1] && skip < bytes) [r drawIndexedPrimitives:s indexCount:a[0] indexType:type indexBuffer:address + skip indexBufferLength:bytes - skip instanceCount:a[1] baseVertex:(int32_t)a[3] baseInstance:a[4]]; }
        } else for (uint32_t i = 0; i < count; i++) if (indexed) [r drawIndexedPrimitives:s indexType:index_type indexBuffer:index_address indexBufferLength:index_bytes indirectBuffer:d.address + (uint64_t)i * stride]; else [r drawPrimitives:s indirectBuffer:d.address + (uint64_t)i * stride];
    }
    void terrain(const mf_rec_terrain& t) { if (!pipe) return; work = this; render = open; Pass::pipeline = pipe; bound = &bindings; terrain_draw_call(*this, (const mf_terrain_frame*)t.frame, t.frame_address, t.head.a); forget(); apply(); }

    void pass(const Step& step) {
        const mf_rec_pass& b = *(const mf_rec_pass*)step.record; const mf_attachment* a = (const mf_attachment*)(&b + 1); color = depth = nil; width = height = 0;
        for (uint32_t i = 0; i < b.head.a; i++) { const View* v = as<View>(a[i].view); if (!i) { width = MAX(1u, v->texture->desc.width >> v->base_mip); height = MAX(1u, v->texture->desc.height >> v->base_mip); } if (a[i].slot == MF_SLOT_DEPTH) depth = v->mtl; else if (a[i].slot == 0) color = v->mtl; }
        for (uint32_t i = 0; i < step.quads; i++) quad(plan.quads[step.quad + i]);
        pipe = nullptr; index_address = index_bytes = 0; view = {0, 0, (double)width, (double)height, 0, 1}; cut = {b.x, b.y, b.width, b.height}; apply();
        for (const uint8_t *p = step.record + b.head.units * 32, *stop = step.end; p < stop; p += ((const mf_head*)p)->units * 32) {
            const mf_head& h = *(const mf_head*)p;
            switch (h.op) {
                case MF_OP_NEXT_SUBPASS: pipe = nullptr; break;
                case MF_OP_PIPELINE: set_pipeline(as<Pipeline>(((const mf_rec_pipeline*)p)->pipeline)); break;
                case MF_OP_UNIFORM_BUFFER: set_buffer(h.a & 15, ((const mf_rec_buffer*)p)->address); break;
                case MF_OP_UNIFORM_TEXTURE: { const mf_rec_texture& t = *(const mf_rec_texture*)p; const uint32_t i = h.a & 15; if (t.texture) set_texture(i, t.texture); if (t.sampler) set_sampler(i, t.sampler); break; }
                case MF_OP_PUSH_CONSTANTS: set_buffer(MF_BIND_PUSH, ((const mf_rec_buffer*)p)->address); break;
                case MF_OP_VERTEX_BUFFER: set_buffer(MF_BIND_VERTEX + (h.a & 7), ((const mf_rec_buffer*)p)->address); break;
                case MF_OP_INDEX_BUFFER: { const mf_rec_buffer& i = *(const mf_rec_buffer*)p; index_address = i.address; index_bytes = i.bytes & ~(uint64_t)(h.a - 1); index_shift = h.a == 4 ? 2 : 1; index_type = h.a == 4 ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16; break; }
                case MF_OP_VIEWPORT: { const mf_rec_rect& r = *(const mf_rec_rect*)p; set_viewport(r.x, r.y, r.width, r.height); break; }
                case MF_OP_SCISSOR: { const mf_rec_rect& r = *(const mf_rec_rect*)p; set_scissor(r.x, r.y, r.width, r.height); break; }
                case MF_OP_DRAW: { const mf_rec_draw& d = *(const mf_rec_draw*)p; if (pipe) draw(h.a, d.instances, d.first, d.first_instance); break; }
                case MF_OP_DRAW_INDEXED: {
                    const mf_rec_draw& d = *(const mf_rec_draw*)p; const uint64_t skip = (uint64_t)d.first << index_shift; if (!h.a || !d.instances || !pipe || !index_address || skip >= index_bytes) break; if (fan) { draw(h.a, d.instances, d.first + d.vertex_offset, d.first_instance); break; }     // vanilla sends its fans (the profiler's pie chart) with its shared indices 0, 1, 2, ..., so they can be left out. Other indices would come out wrong, vanilla has none
                    [open drawIndexedPrimitives:shape indexCount:h.a indexType:index_type indexBuffer:index_address + skip indexBufferLength:index_bytes - skip instanceCount:d.instances baseVertex:d.vertex_offset baseInstance:d.first_instance]; break;
                }
                case MF_OP_DRAW_INDIRECT: draw_indirect(*(const mf_rec_draw_indirect*)p, false); break;
                case MF_OP_DRAW_INDEXED_INDIRECT: draw_indirect(*(const mf_rec_draw_indirect*)p, true); break;
                case MF_OP_TERRAIN_DRAW: terrain(*(const mf_rec_terrain*)p); break;
                case MF_OP_TIMESTAMP: { Queries* q = as<Queries>(((const mf_rec_stamp*)p)->queries); q->frame[h.a] = frame_number(); [open writeTimestampWithGranularity:MTL4TimestampGranularityPrecise afterStage:MTLRenderStageFragment intoHeap:q->heap atIndex:h.a]; break; }
                case MF_OP_DEBUG_PUSH: { NSString* s = text(p); labels.push_back(s); [open pushDebugGroup:s]; break; }
                case MF_OP_DEBUG_POP: if (!labels.empty()) { labels.pop_back(); [open popDebugGroup]; } break;
                default: break;                                                                                    // the end. plan.mm has refused everything else
            }
        }
        for (; !labels.empty(); labels.pop_back()) [open popDebugGroup];                                           // a broken stream can end inside a group
    }

    // The Mac has no memory in the middle of a frame. An exception must not leave the library, it would end the process at once and the world would not be saved. So the open encoder ends here, and mf_submit does not send the frame
    mf_status break_off(mf_status code, const char* why) {
        if (copies) [copies endEncoding]; if (open) [open endEncoding]; copies = nil; open = nil; render = nil; group = nullptr; frames_lost++; return fail(code, "%s", why);
    }
    mf_status run(id<MTL4CommandBuffer> c, uint64_t number, const uint8_t* records, uint64_t bytes, bool* has_picture) {
        try { return carry_out(c, number, records, bytes, has_picture); }
        catch (const std::bad_alloc&) { return break_off(MF_ERR_METAL, "no memory"); } catch (NSException* e) { return break_off(MF_ERR_STATE, e.reason.UTF8String); } catch (...) { return break_off(MF_ERR_STATE, "an unexpected exception"); }
    }
    mf_status carry_out(id<MTL4CommandBuffer> c, uint64_t number, const uint8_t* records, uint64_t bytes, bool* has_picture) {
        commands = c; Work::frame = number; picture = false; strict = ctx->flags & MF_OPEN_STRICT_BARRIERS; set_buffers = set_textures = set_samplers = 0; labels.clear(); mf_status bad = MF_OK; std::string why;
        if (ctx->flags & MF_OPEN_CHECKS) { uint64_t good = bytes; bad = check_records(records, bytes, &good); if (bad) { why = mf_last_error(); bytes = good; } }
        const mf_status s = plan_frame(plan, records, bytes, ctx->flags); if (s && !bad) { bad = s; why = mf_last_error(); }
        for (uint32_t i : plan.order) { const Group& g = plan.groups[i]; switch (g.kind) { case Do::Copies: copy_group(g); break; case Do::Passes: pass_group(g); break; case Do::Clear: clear_group(g); break; case Do::Surface: surface_group(g); break; case Do::Mark: mark_group(g); break; } }
        commands = nil; *has_picture = picture; return bad ? fail(bad, "%s", why.c_str()) : MF_OK;
    }
};
Decoder* decoder;
}

mf_status decoder_open() { decoder = new Decoder(); return decoder->start(); }
void decoder_close() { if (decoder) { decoder->stop(); delete decoder; decoder = nullptr; } plan_close(); }
mf_status decode(id<MTL4CommandBuffer> commands, uint64_t frame, const uint8_t* records, uint64_t bytes, bool* picture) { return decoder->run(commands, frame, records, bytes, picture); }
}
