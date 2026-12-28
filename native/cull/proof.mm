// proof.mm: proof mode. The lists must never lack a face that could be seen, and here the finished picture itself is asked. Slow, only for tests.
// Opaque layers: every face of the kept list is drawn once more, straight from the tables, with vanilla's pixel shader and the test "strictly nearer". A face that is in the picture has the same depth and changes nothing. So each pixel whose depth changes lacked a face.
// Translucent layer: it blends, so the nearest face says too little. For each pixel the depths of all faces in front of the opaque ones are added up, once for the full list and once for the short one.
#include "cull.h"
#include <map>

namespace mf::cull {
struct Every { MTL4RenderPipelineDescriptor* from; id<MTLRenderPipelineState> depth, all_layers, some_layers; };     // holds on to the description of vanilla's pipeline, so its address stays unique
static std::map<const void*, Every> every;
static id<MTL4ArgumentTable> table;
static id<MTLComputePipelineState> compare_depth, compare_water;
static id<MTLDepthStencilState> in_front;                                                          // not hidden by the opaque faces, but without hiding each other
static id<MTLTexture> before;                                                                      // the depth without the second drawing
static id<MTLBuffer> sums; static bool sums_empty;                                                 // one number per pixel
static struct { uint64_t frames, bad, pixels, water_frames, water_bad, water_pixels; } total;

// Vanilla's pipeline without colours and with our vertex function. For the layers also without vanilla's pixel shader
static id<MTLRenderPipelineState> pipeline(const Pipeline* p, id<MTLRenderPipelineState> __strong Every::* which) {
    Every& e = every[(__bridge const void*)p->descriptor]; e.from = p->descriptor; __strong id<MTLRenderPipelineState>& state = e.*which; if (state) return state; bool layers = which != &Every::depth;
    MTL4RenderPipelineDescriptor* d = [p->descriptor copy]; d.vertexFunctionDescriptor = own_function("mf_terrain_vertex", corner_constants(p, which != &Every::some_layers)); d.vertexDescriptor = nil; if (layers) d.fragmentFunctionDescriptor = own_function("mf_proof_layers", nil);
    for (int i = 0; i < MF_MAX_COLORS; i++) { d.colorAttachments[i].writeMask = MTLColorWriteMaskNone; if (layers) d.colorAttachments[i].blendingState = MTL4BlendStateDisabled; }
    state = own_pipeline(d); if (!state) CULL_TROUBLE("no proof for %s: %s", name_of(p), mf_last_error()); return state;
}
static bool ready(id<MTLTexture> depth) {
    if (!table) {
        table = argument_table(@"terrain proof"); compare_depth = own_kernel("mf_proof_depth", nil); compare_water = own_kernel("mf_proof_water", nil);
        MTLDepthStencilDescriptor* d = [MTLDepthStencilDescriptor new]; d.depthCompareFunction = MTLCompareFunctionGreaterEqual; in_front = [ctx->device newDepthStencilStateWithDescriptor:d];
    }
    bool ok = table && compare_depth && compare_water && in_front && depth.usage & MTLTextureUsageShaderRead;
    if (ok && (!before || before.width != depth.width || before.height != depth.height || before.pixelFormat != depth.pixelFormat)) {
        MTLTextureDescriptor* d = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:depth.pixelFormat width:depth.width height:depth.height mipmapped:NO]; d.storageMode = MTLStorageModePrivate; d.usage = MTLTextureUsageShaderRead;
        id<MTLTexture> t = [ctx->device newTextureWithDescriptor:d]; id<MTLBuffer> b = new_buffer(depth.width * depth.height * 4, MTLResourceStorageModePrivate, @"terrain proof layers"); ok = t && b; if (ok) { t.label = @"terrain proof depth"; make_resident(t); give_back(before); give_back(sums); before = t; sums = b; sums_empty = false; }
    }
    if (!ok) CULL_TROUBLE("proof mode does not work: %s", mf_last_error()); return ok;
}
static void copy(id<MTL4ComputeCommandEncoder> e, id<MTLTexture> from, id<MTLTexture> to) {        // the first level is all that a picture has
    [e copyFromTexture:from sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(to.width, to.height, 1) toTexture:to destinationSlice:0 destinationLevel:0 destinationOrigin:MTLOriginMake(0, 0, 0)];
}
static id<MTL4ComputeCommandEncoder> after_pass(Pass& pass) { id<MTL4ComputeCommandEncoder> e = pass.suspend(); wait_for(e, MTLStageFragment | MTLStageVertex | MTLStageDispatch | MTLStageBlit, MTLStageDispatch | MTLStageBlit); return e; }

void proof_opaque(Pass& pass, const mf_terrain_frame* f, uint64_t address, const Layer& solid, const Layer& cutout) {
    if (!ready(pass.depth)) return; const Layer* layers[2] = {&solid, &cutout}; id<MTLRenderPipelineState> states[2] = {}; for (int i = 0; i < 2; i++) if (layers[i]->pipeline && !(states[i] = pipeline(layers[i]->pipeline, &Every::depth))) return;
    copy(after_pass(pass), pass.depth, before); pass.resume();
    for (uint32_t i = 0; i < 2; i++) if (states[i]) { set_layer(pass.render, f, address, *layers[i], states[i], nearer, true); draw_every(pass.render, f, i); }
    id<MTL4ComputeCommandEncoder> e = after_pass(pass); [table setTexture:before.gpuResourceID atIndex:0]; [table setTexture:pass.depth.gpuResourceID atIndex:1]; [table setAddress:report_address(pass.work->frame) + offsetof(cull_report, proof_missing) atIndex:0];
    [e setArgumentTable:table]; [e setComputePipelineState:compare_depth]; [e dispatchThreads:MTLSizeMake(before.width, before.height, 1) threadsPerThreadgroup:MTLSizeMake(32, 8, 1)]; in_order(e);
    copy(e, before, pass.depth); pass.resume(); report(pass.work->frame)->proof |= 1;               // the game goes on with the picture as it was
}

void proof_water(Pass& pass, const mf_terrain_frame* f, uint64_t address, const Layer& water) {
    if (!ready(pass.depth)) return; id<MTLRenderPipelineState> all = pipeline(water.pipeline, &Every::all_layers), some = pipeline(water.pipeline, &Every::some_layers); if (!all || !some) return;
    if (!sums_empty) { [after_pass(pass) fillBuffer:sums range:NSMakeRange(0, sums.length) value:0]; pass.resume(); sums_empty = true; }
    for (int sign : {1, -1}) {
        set_layer(pass.render, f, address, water, sign > 0 ? all : some, in_front, false); uint64_t to; void* at; frame_buffer(8, &to, &at); ((int*)at)[0] = (int)before.width; ((int*)at)[1] = sign;
        [table setAddress:sums.gpuAddress atIndex:0]; [table setAddress:to atIndex:1]; [pass.render setArgumentTable:table atStages:MTLRenderStageFragment]; if (sign > 0) draw_every(pass.render, f, MF_LAYER_TRANSLUCENT); else draw_part(pass.render, CULL_WATER);
    }
    id<MTL4ComputeCommandEncoder> e = after_pass(pass); [table setAddress:sums.gpuAddress atIndex:0]; [table setAddress:report_address(pass.work->frame) + offsetof(cull_report, proof_water) atIndex:1];
    [e setArgumentTable:table]; [e setComputePipelineState:compare_water]; [e dispatchThreads:MTLSizeMake(before.width * before.height, 1, 1) threadsPerThreadgroup:MTLSizeMake(256, 1, 1)]; in_order(e); pass.resume(); report(pass.work->frame)->proof |= 2;
}

static void tell(const char* when) {
    log_line("terrain proof%s: %llu frames, %llu of them lacked a face, %llu pixels in total. Water: %llu frames, %llu of them differed, %llu pixels in total", when, total.frames, total.bad, total.pixels, total.water_frames, total.water_bad, total.water_pixels);
}
void proof_result(const cull_report& r) {
    if (r.proof & 1) { total.frames++; total.bad += r.proof_missing != 0; total.pixels += r.proof_missing; }
    if (r.proof & 2) { total.water_frames++; total.water_bad += r.proof_water != 0; total.water_pixels += r.proof_water; }
    static int said = 0; if ((r.proof_missing || r.proof_water) && said < 200) { said++; log_line("terrain proof FAILED in frame %llu: %u pixels lack a face, %u pixels of the water differ", (unsigned long long)r.frame[1] << 32 | r.frame[0], r.proof_missing, r.proof_water); }
    if (total.frames % 1000 == 0 && r.proof & 1) tell("");
}
void proof_close() {
    if (total.frames || total.water_frames) tell(" at the end"); total = {}; every.clear(); if (before) end_residency(before); if (sums) end_residency(sums); before = nil; sums = nil; table = nil; compare_depth = compare_water = nil; in_front = nil;
}
}
