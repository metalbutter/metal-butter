// door.mm: opens and closes the device, owns the window's driver. The normal way to the screen is in normal_driver.mm.
#include "mf_internal.h"

namespace mf {
static mf_status build(Context* c, const mf_open_desc* desc) {
    NSError* e = nil; id<MTLDevice> d = MTLCreateSystemDefaultDevice(); if (!d) return fail(MF_ERR_NO_METAL4, "no GPU found");
    c->device = d; keep(d); if (![d supportsFamily:MTLGPUFamilyMetal4]) return fail(MF_ERR_NO_METAL4, "%s cannot do Metal 4", d.name.UTF8String);
    MTL4CommandQueueDescriptor* q = [MTL4CommandQueueDescriptor new]; q.label = @"metalbutter scenes"; id<MTL4CommandQueue> queue = [d newMTL4CommandQueueWithDescriptor:q error:&e]; if (!queue) return fail(MF_ERR_METAL, e, "command queue"); c->queue = queue; keep(queue);
    id<MTL4Compiler> compiler = [d newCompilerWithDescriptor:[MTL4CompilerDescriptor new] error:&e]; if (!compiler) return fail(MF_ERR_METAL, e, "compiler"); c->compiler = compiler; keep(compiler);
    id<MTLLibrary> library = [d newLibraryWithURL:[NSURL fileURLWithPath:@(desc->metallib_path)] error:&e]; if (!library) return fail(MF_ERR_METAL, e, desc->metallib_path); c->library = library; keep(library);
    id<MTLSharedEvent> event = [d newSharedEvent]; if (!event) return fail(MF_ERR_METAL, "no event for the frames"); c->frame_event = event; keep(event); event.signaledValue = shared->frame_submitted;
    c->flags = desc->flags; if (desc->cache_folder) c->cache_folder = desc->cache_folder; return MF_OK;
}
static void take_apart(Context* c) { drop(c->frame_event); drop(c->library); drop(c->compiler); drop(c->queue); drop(c->device); delete c; }
static const struct { mf_status (*open)(); void (*close)(); } parts[] = {{memory_open, memory_close}, {shader_open, shader_close}, {encoder_open, encoder_close}, {terrain_open, terrain_close}};
static void close_parts(int n) { while (n-- > 0) parts[n].close(); }
static void wait_for_gpu(const char* why) { if (uint64_t last = shared->frame_submitted) if (mf_wait_frame(last, 6'000'000'000)) log_line("%s although the graphics chip has not finished: %s", why, mf_last_error()); }
}
using namespace mf;

mf_status mf_open(const mf_open_desc* desc, mf_device_info* out) { @autoreleasepool {
    if (ctx) return fail(MF_ERR_STATE, "the device is already open");
    Context* c = new Context; if (mf_status s = build(c, desc)) { take_apart(c); return s; }
    ctx = c; for (int i = 0; i < 4; i++) if (mf_status s = parts[i].open()) { std::string why = mf_last_error(); close_parts(i); ctx = nullptr; take_apart(c); return fail(s, "%s", why.c_str()); }
    *out = {}; strlcpy(out->name, c->device.name.UTF8String, sizeof out->name);
    NSOperatingSystemVersion v = NSProcessInfo.processInfo.operatingSystemVersion; snprintf(out->system, sizeof out->system, "macOS %ld.%ld.%ld", (long)v.majorVersion, (long)v.minorVersion, (long)v.patchVersion);
    out->max_buffer_bytes = c->device.maxBufferLength; out->working_set_bytes = c->device.recommendedMaxWorkingSetSize; out->max_texture_size = [c->device supportsFamily:MTLGPUFamilyApple10] ? 32768 : 16384;
    for (int f = 1; f <= 10; f++) if ([c->device supportsFamily:(MTLGPUFamily)(MTLGPUFamilyApple1 + f - 1)]) out->gpu_family = f;
    return MF_OK;
} }
void mf_close(void) { @autoreleasepool {
    if (!ctx) return; wait_for_gpu("closing the device"); mf_surface_destroy(); close_parts(4); Context* c = ctx; ctx = nullptr; take_apart(c);
} }

mf_status mf_surface_create(void* metal_layer, void* ns_window, uint32_t on_screen_copy) { @autoreleasepool {
    if (!ctx || ctx->surface) return fail(MF_ERR_STATE, ctx ? "there is a window already" : "the device is not open");
    if (!NSThread.isMainThread) return fail(MF_ERR_STATE, "windows belong to the main thread");
    CAMetalLayer* layer = (__bridge CAMetalLayer*)metal_layer; NSWindow* window = (__bridge NSWindow*)ns_window; if (![layer isKindOfClass:CAMetalLayer.class]) return fail(MF_ERR_ARGUMENT, "the window has no Metal layer");
    SurfaceDriver* d = normal_driver(layer, window); if (!d) return MF_ERR_METAL;
    if (on_screen_copy) { if (SurfaceDriver* s = screen_driver(layer, window, d)) d = s; else log_line("the on-screen copy was asked for, but it does not exist in this build or refuses this window. The normal way to the screen is used"); }
    ctx->surface = d; return MF_OK;
} }
mf_status mf_surface_configure(uint32_t width, uint32_t height, uint32_t present) { return ctx && ctx->surface ? ctx->surface->configure(width, height, present) : fail(MF_ERR_STATE, "no window"); }
mf_status mf_surface_present(uint64_t frame) { return ctx && ctx->surface ? ctx->surface->present(frame) : fail(MF_ERR_STATE, "no window"); }
void mf_surface_watch_capture(uint32_t on) { if (ctx && ctx->surface) ctx->surface->watch_capture(on); }
void mf_surface_presents(uint32_t per_second) { if (ctx && ctx->surface) ctx->surface->set_presents(per_second); }
void mf_surface_event(uint32_t event) { if (ctx && ctx->surface) ctx->surface->event(event); }
mf_status mf_surface_read(void* out, uint64_t bytes, uint32_t* width, uint32_t* height) { return ctx && ctx->surface ? ctx->surface->read(out, bytes, width, height) : fail(MF_ERR_STATE, "no window"); }
// The game closes its window before the device, with frames still in work. The driver goes on until the scenes are drawn, only then it may die.
void mf_surface_destroy(void) { if (ctx && ctx->surface) { wait_for_gpu("closing the window"); SurfaceDriver* d = ctx->surface; ctx->surface = nullptr; delete d; } }
