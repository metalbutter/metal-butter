// lists.mm: which faces are drawn, in which order. The work itself happens in shaders/cull/tests.metal, pyramid.metal and lists.metal, this file owns their memory and starts them.
#include "cull.h"

namespace mf::cull {
static_assert(sizeof(cull_input) == 48 && sizeof(cull_view) == 112 && sizeof(cull_draw) == 20 && sizeof(cull_report) == 64 && sizeof(cull_state) == 416, "private structs, see the same line in terrain.metal");
static_assert(offsetof(cull_report, trouble) == sizeof(mf_terrain_stats) && offsetof(mf_terrain_stats, groups_tested) == offsetof(cull_report, groups_tested) && offsetof(mf_terrain_stats, still) == offsetof(cull_report, still), "the report starts like mf_terrain_stats");
static_assert(offsetof(cull_state, faces_tested) == offsetof(cull_state, face_test) + 12, "mf_cull_groups counts both in one array");

Watch* watch = nullptr;
void (*step_done)(id<MTL4CommandEncoder>, const char*) = nullptr;

static id<MTLComputePipelineState> camera, steps, groups_plain, groups_depth, faces, count[3], sum[3], write, pyramid;
static id<MTL4ArgumentTable> table;
static id<MTLBuffer> state, reports, list, answers, first, chosen, work_list, blocks;
static id<MTLTexture> cells, cell_levels[CULL_LEVELS]; static uint32_t cells_width, cells_height;     // the pyramid and a view of each of its levels

id<MTL4ArgumentTable> argument_table(NSString* label) {
    MTL4ArgumentTableDescriptor* d = [MTL4ArgumentTableDescriptor new]; d.maxBufferBindCount = 31; d.maxTextureBindCount = MF_MAX_UNIFORMS; d.maxSamplerStateBindCount = 16; d.label = label;
    NSError* e = nil; id<MTL4ArgumentTable> t = [ctx->device newArgumentTableWithDescriptor:d error:&e]; if (!t) fail(MF_ERR_METAL, e, "argument table"); return t;
}
id<MTLBuffer> new_buffer(uint64_t bytes, MTLResourceOptions options, NSString* label) {
    id<MTLBuffer> b = [ctx->device newBufferWithLength:bytes options:options]; if (!b) { fail(MF_ERR_METAL, "no memory for a buffer of %llu bytes", bytes); return nil; }
    b.label = label; make_resident(b); return b;
}
void give_back(id<MTLAllocation> what) { if (what) { keep(what); retire(what); } }

static id<MTLComputePipelineState> kernel(const char* name, int number = -1) {      // number: value of function constant 0, a bool for the groups and a number for the lists
    MTLFunctionConstantValues* v = nil;
    if (number >= 0) { v = [MTLFunctionConstantValues new]; if (!strcmp(name, "mf_cull_groups")) { bool b = number; [v setConstantValue:&b type:MTLDataTypeBool atIndex:0]; } else { uint32_t u = number; [v setConstantValue:&u type:MTLDataTypeUInt atIndex:0]; } }
    return own_kernel(name, v);
}
mf_status lists_open() {
    if (!(camera = kernel("mf_cull_camera")) || !(steps = kernel("mf_cull_steps")) || !(groups_plain = kernel("mf_cull_groups", 0)) || !(groups_depth = kernel("mf_cull_groups", 1)) || !(faces = kernel("mf_cull_faces")) || !(write = kernel("mf_cull_write")) || !(pyramid = kernel("mf_cull_pyramid"))) return MF_ERR_SHADER;
    for (int i = 0; i < 3; i++) if (!(count[i] = kernel("mf_cull_count", i)) || !(sum[i] = kernel("mf_cull_sum", i))) return MF_ERR_SHADER;
    // The answers are gathered per SIMD group of 32 threads, 64 threads per group of faces. All chips with Metal 4 can do that
    for (id<MTLComputePipelineState> p : {groups_plain, groups_depth, faces, count[0], count[1], count[2], sum[0], sum[1], sum[2], write}) if (p.threadExecutionWidth != CULL_BLOCK || p.maxTotalThreadsPerThreadgroup < 64) return fail(MF_ERR_NO_METAL4, "terrain needs SIMD groups of 32 threads, this GPU has %lu", p.threadExecutionWidth);
    if (!(table = argument_table(@"terrain compute"))) return MF_ERR_METAL;
    if (!(state = new_buffer(sizeof(cull_state), MTLResourceStorageModePrivate, @"terrain state")) || !(reports = new_buffer(MF_FRAME_SLOTS * sizeof(cull_report), MTLResourceStorageModeShared, @"terrain reports"))) return MF_ERR_METAL;
    memset(reports.contents, 0, reports.length); return MF_OK;
}
static void forget(id<MTLAllocation> b) { if (b) end_residency(b); }
void lists_close() {
    for (id<MTLAllocation> b : {(id<MTLAllocation>)state, (id<MTLAllocation>)reports, (id<MTLAllocation>)list, (id<MTLAllocation>)answers, (id<MTLAllocation>)first, (id<MTLAllocation>)chosen, (id<MTLAllocation>)work_list, (id<MTLAllocation>)blocks, (id<MTLAllocation>)cells}) forget(b);
    state = reports = list = answers = first = chosen = work_list = blocks = nil; cells = nil; for (auto& l : cell_levels) l = nil; cells_width = cells_height = 0; table = nil;
    camera = steps = groups_plain = groups_depth = faces = write = pyramid = nil; for (int i = 0; i < 3; i++) count[i] = sum[i] = nil;
}

cull_report* report(uint64_t frame) { return (cull_report*)reports.contents + frame % MF_FRAME_SLOTS; }
uint64_t report_address(uint64_t frame) { return reports.gpuAddress + frame % MF_FRAME_SLOTS * sizeof(cull_report); }
uint64_t list_address() { return list.gpuAddress; }
uint64_t draw_address(int part, int piece) { return state.gpuAddress + offsetof(cull_state, draws) + (part * 2 + piece) * sizeof(cull_draw); }

// ---------- memory: grows by half more than is needed, so that it grows rarely. A bigger buffer starts empty, only the answers are carried over ----------
static bool grown;                                                              // stays true until the lists have been emptied, also if another one gets no memory meanwhile
static uint32_t lost;                                                           // frames_lost when they were emptied. A frame that was given up may have been the one that did it, so then everything starts empty again
static bool room(id<MTLBuffer> __strong& b, uint64_t bytes, uint64_t least, NSString* label) {
    if (b && b.length >= bytes) return true;
    id<MTLBuffer> n = new_buffer(MAX(least, bytes + bytes / 2), MTLResourceStorageModePrivate, label); if (!n) { CULL_TROUBLE("%s", mf_last_error()); return false; }
    give_back(b); b = n; grown = true; return true;
}
static bool memory(id<MTL4ComputeCommandEncoder> e, const mf_terrain_frame* f) {
    uint64_t groups = (uint64_t)f->kept_solid + f->kept_cutout + f->kept_translucent, listed = (uint64_t)f->faces_solid + f->faces_cutout + f->faces_translucent, numbers = f->group_capacity;
    if (numbers > 1ull << (32 - MF_FACE_BITS) || groups > numbers || listed > INT32_MAX / 4) { CULL_TROUBLE("%llu groups with %llu faces in the kept list, %llu group numbers: more than a face list can name. No blocks are drawn", groups, listed, numbers); return false; }
    id<MTLBuffer> old = answers; const bool again = lost != frames_lost;
    if (!room(list, listed * 4, 16 << 20, @"terrain faces") || !room(first, groups * 8, 1 << 20, @"terrain first faces") || !room(chosen, groups * 8, 1 << 20, @"terrain chosen faces") || !room(work_list, groups * 4, 512 << 10, @"terrain groups to test")
        || !room(blocks, (groups + CULL_BLOCK - 1) / CULL_BLOCK * 16, 64 << 10, @"terrain blocks") || !room(answers, numbers * 8, 4 << 20, @"terrain answers")) return false;
    if (again) old = nil;
    if (answers != old) {
        uint64_t kept = old ? old.length : 0; if (kept) [e copyFromBuffer:old sourceOffset:0 toBuffer:answers destinationOffset:0 size:kept];
        [e fillBuffer:answers range:NSMakeRange(kept, answers.length - kept) value:0];
    }
    if (grown || again) { grown = false; lost = frames_lost; uint64_t from = old ? offsetof(cull_state, still) : 0, to = old ? offsetof(cull_state, drawn) : state.length; [e fillBuffer:state range:NSMakeRange(from, to - from) value:0]; in_order(e); }      // still and answered: a list that was just made is empty, whatever the camera does
    return true;
}
static bool pyramid_memory(uint32_t width, uint32_t height) {
    uint32_t w = (width + CULL_TILE - 1) / CULL_TILE * (CULL_TILE / 2), h = (height + CULL_TILE - 1) / CULL_TILE * (CULL_TILE / 2); if (cells && cells_width == w && cells_height == h) return true;
    MTLTextureDescriptor* d = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float width:w height:h mipmapped:YES]; d.mipmapLevelCount = CULL_LEVELS; d.storageMode = MTLStorageModePrivate; d.usage = MTLTextureUsageShaderRead | MTLTextureUsageShaderWrite;
    id<MTLTexture> t = [ctx->device newTextureWithDescriptor:d]; if (!t) { CULL_TROUBLE("no memory for the depth pyramid of %u x %u", width, height); return false; }
    t.label = @"terrain depth pyramid"; make_resident(t); give_back(cells); for (id<MTLTexture> l : cell_levels) if (l) { keep(l); retire(l); }
    cells = t; cells_width = w; cells_height = h; for (int i = 0; i < CULL_LEVELS; i++) cell_levels[i] = [t newTextureViewWithPixelFormat:MTLPixelFormatR32Float textureType:MTLTextureType2D levels:NSMakeRange(i, 1) slices:NSMakeRange(0, 1)];
    return true;
}

// ---------- the steps ----------
struct Run {
    id<MTL4ComputeCommandEncoder> e; const cull_input& in; bool may_stand;      // may_stand: the shaders decide with cull_state.steps whether a step is needed at all
    void one(id<MTLComputePipelineState> p) { [e setComputePipelineState:p]; [e dispatchThreadgroups:MTLSizeMake(1, 1, 1) threadsPerThreadgroup:MTLSizeMake(1, 1, 1)]; in_order(e); }
    void step(id<MTLComputePipelineState> p, int which, MTLSize groups, MTLSize size) {
        if (!groups.width) return; [e setComputePipelineState:p];
        if (may_stand) [e dispatchThreadgroupsWithIndirectBuffer:state.gpuAddress + offsetof(cull_state, steps) + which * 12 threadsPerThreadgroup:size]; else [e dispatchThreadgroups:groups threadsPerThreadgroup:size];
        in_order(e);
    }
    void each_block(id<MTLComputePipelineState> p, int which) { step(p, which, MTLSizeMake(in.blocks, 1, 1), MTLSizeMake(CULL_BLOCK, 1, 1)); }
    void lists(int from) {                                                      // answers to lists
        each_block(count[from], CULL_STEP_COUNT);
        uint32_t threads = (uint32_t)MIN((NSUInteger)CULL_SUM_THREADS, sum[from].maxTotalThreadsPerThreadgroup / 32 * 32); [e setThreadgroupMemoryLength:CULL_SUM_THREADS / 32 * 16 atIndex:0];
        step(sum[from], CULL_STEP_SUM, MTLSizeMake(1, 1, 1), MTLSizeMake(threads, 1, 1));
        each_block(write, CULL_STEP_WRITE);
    }
};
static void bind(const mf_terrain_frame* f, uint64_t address, const cull_input& in) {
    uint64_t to; void* at; frame_buffer(sizeof in, &to, &at); memcpy(at, &in, sizeof in);
    [table setAddress:address atIndex:0]; [table setAddress:to atIndex:1]; [table setAddress:state.gpuAddress atIndex:2];
}
// The numbers that the kernels of tests.metal and lists.metal use
static void bind_tests(id<MTLBuffer> masks) {
    [table setAddress:state.gpuAddress + offsetof(cull_state, view) atIndex:2]; [table setAddress:state.gpuAddress + offsetof(cull_state, face_test) atIndex:3]; [table setAddress:state.gpuAddress + offsetof(cull_state, trouble) atIndex:4];
    [table setAddress:masks.gpuAddress atIndex:5]; [table setAddress:work_list.gpuAddress atIndex:6];
}
static void bind_lists(uint64_t frame, id<MTLBuffer> faces_of_groups) {
    [table setAddress:state.gpuAddress atIndex:2]; [table setAddress:report_address(frame) atIndex:3]; [table setAddress:state.gpuAddress + offsetof(cull_state, trouble) atIndex:4]; [table setAddress:answers.gpuAddress atIndex:5]; [table setAddress:first.gpuAddress atIndex:6];
    [table setAddress:faces_of_groups.gpuAddress atIndex:7]; [table setAddress:blocks.gpuAddress atIndex:8]; [table setAddress:list.gpuAddress atIndex:9];
}
static cull_input input(const mf_terrain_frame* f, bool two, int from) {
    cull_input in = {}; in.solid = f->kept_solid; in.opaque = in.solid + f->kept_cutout; in.groups = in.opaque + (from == CULL_FROM_LAST ? 0 : f->kept_translucent); in.blocks = (in.groups + CULL_BLOCK - 1) / CULL_BLOCK; in.from = from;
    in.list_capacity = (uint32_t)MIN(list.length / 4, (uint64_t)INT32_MAX / 4); in.mode = f->flags & (MF_TERRAIN_TEST_WATER | MF_TERRAIN_KEEP_STILL); if (two) in.mode |= MF_TERRAIN_TWO_PASSES; return in;
}
static void whole_groups(Run& run, uint64_t frame) {                            // lists without a look at the depth: all faces of the groups that are inside the picture and do not look away
    bind_tests(first); run.each_block(groups_plain, CULL_STEP_GROUPS); bind_lists(frame, first); run.lists(CULL_FROM_GROUPS);
}
static void copy(id<MTL4ComputeCommandEncoder> e, id<MTLBuffer> from, id<MTLBuffer> to, uint64_t skip = 0) { if (to) [e copyFromBuffer:from sourceOffset:skip toBuffer:to destinationOffset:0 size:MIN(from.length - skip, to.length)]; }

bool lists_before(Work& work, const mf_terrain_frame* f, uint64_t address, bool two) {
    id<MTL4ComputeCommandEncoder> e = work.compute(); wait_for(e, MTLStageVertex | MTLStageDispatch | MTLStageBlit, MTLStageDispatch | MTLStageBlit); in_order(e);     // the last frame may still read the lists, copies may still write the tables
    if (!memory(e, f)) return false;
    cull_input in = input(f, two, two ? CULL_FROM_LAST : CULL_FROM_GROUPS); Run run{e, in, (f->flags & MF_TERRAIN_KEEP_STILL) != 0}; bind(f, address, in); [e setArgumentTable:table];
    [table setAddress:f->globals atIndex:3]; [table setAddress:f->projection atIndex:4]; [table setAddress:f->transform atIndex:5]; [table setAddress:report_address(work.frame) atIndex:6]; run.one(camera);
    if (two) { bind_lists(work.frame, first); run.lists(CULL_FROM_LAST); } else whole_groups(run, work.frame);
    if (step_done) step_done(e, two ? "first list" : "groups and lists");
    if (watch && !two) { copy(e, state, watch->state); copy(e, list, watch->list); copy(e, first, watch->first); in_order(e); }
    return true;
}

bool lists_between(id<MTL4ComputeCommandEncoder> e, const mf_terrain_frame* f, uint64_t address, uint64_t frame, id<MTLTexture> depth) {
    uint32_t width = (uint32_t)depth.width, height = (uint32_t)depth.height; wait_for(e, MTLStageFragment | MTLStageVertex | MTLStageDispatch, MTLStageDispatch | MTLStageBlit); [e setArgumentTable:table];
    bool readable = depth && depth.textureType == MTLTextureType2D && depth.usage & MTLTextureUsageShaderRead; if (!readable) CULL_TROUBLE("the depth of this picture cannot be read by shaders");
    if (!readable || !pyramid_memory(width, height)) {                          // the first pass has drawn too little: draw everything instead, and never try two passes again
        CULL_TROUBLE("no second pass from now on, blocks are drawn in one pass"); passes = 1;
        cull_input in = input(f, true, CULL_FROM_GROUPS); bind(f, address, in); Run run{e, in, false}; whole_groups(run, frame); return false;
    }
    cull_input in = input(f, true, CULL_FROM_TEST); in.width = width; in.height = height; in.tiles[0] = (width + CULL_TILE - 1) / CULL_TILE; in.tiles[1] = (height + CULL_TILE - 1) / CULL_TILE;
    bind(f, address, in); Run run{e, in, (f->flags & MF_TERRAIN_KEEP_STILL) != 0}; if (run.may_stand) { [table setAddress:report_address(frame) atIndex:6]; run.one(steps); }
    [table setTexture:depth.gpuResourceID atIndex:0]; for (int i = 0; i < CULL_LEVELS; i++) [table setTexture:cell_levels[i].gpuResourceID atIndex:1 + i];
    [e setThreadgroupMemoryLength:64 * 4 atIndex:0]; run.step(pyramid, CULL_STEP_PYRAMID, MTLSizeMake(in.tiles[0], in.tiles[1], 1), MTLSizeMake(8, 8, 1)); if (step_done) step_done(e, "pyramid");
    bind_tests(answers); run.each_block(groups_depth, CULL_STEP_GROUPS); if (step_done) step_done(e, "groups");
    [e setComputePipelineState:faces]; [e dispatchThreadgroupsWithIndirectBuffer:state.gpuAddress + offsetof(cull_state, face_test) threadsPerThreadgroup:MTLSizeMake(MF_GROUP_FACES, 1, 1)]; in_order(e); if (step_done) step_done(e, "faces");
    bind_lists(frame, chosen); run.lists(CULL_FROM_TEST); if (step_done) step_done(e, "more lists");
    if (watch) {
        copy(e, state, watch->state); copy(e, list, watch->list); copy(e, first, watch->first); copy(e, chosen, watch->more); copy(e, answers, watch->answers, watch->answers_from * 8);
        if (watch->depth) [e copyFromTexture:depth sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(width, height, 1) toBuffer:watch->depth destinationOffset:0 destinationBytesPerRow:width * 4 destinationBytesPerImage:(NSUInteger)width * height * 4];
        in_order(e);
    }
    return true;
}
}
