// mf_internal.h: what the native packages know about each other.
// Included by files with ARC (*.mm) and without ARC (*_mrc.mm). So structs hold Metal objects as __unsafe_unretained pointers, and keep() / drop() count the references by hand.
#pragma once
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <atomic>
#include <functional>
#include <cstdint>
#include <string>
#include <time.h>
#include <vector>
#include "metalbutter.h"

@class NSWindow;
#define MF_REF __unsafe_unretained

namespace mf {

// ---------- small tools (core) ----------
inline int64_t now_ns() { return (int64_t)clock_gettime_nsec_np(CLOCK_UPTIME_RAW); }            // the clock of System.nanoTime(), of commit feedback and of CACurrentMediaTime
inline int64_t to_ns(double seconds) { return (int64_t)(seconds * 1e9); }
mf_status fail(mf_status code, const char* format, ...) __attribute__((format(printf, 2, 3)));   // remembers the text for mf_last_error() of this thread and returns code
mf_status fail(mf_status code, NSError* error, const char* what);
void log_line(const char* format, ...) __attribute__((format(printf, 1, 2)));                    // stderr, with the prefix [metalbutter], and the game's log, where Java writes it with the next frame. Any thread
void gpu_result(NSError* error);                                                                 // keeps shared->gpu_error. Called for every finished frame with its error or nil, and for a copy into the window that has failed. Any thread
uint32_t pixel_bytes(uint32_t pixel_format);                                                     // bytes per pixel of the formats in Mtl.PixelFormat*, 0 = not one of them. Depth with stencil: 4, the depth part alone
#if __has_feature(objc_arc)
static inline void keep(id x) { if (x) CFRetain((__bridge CFTypeRef)x); }
static inline void drop(id x) { if (x) CFRelease((__bridge CFTypeRef)x); }
#else
static inline void keep(id x) { [x retain]; }
static inline void drop(id x) { [x release]; }
#endif

// ---------- objects behind an mf_handle. A handle is the address of one of these ----------
enum class Kind : uint32_t { Buffer = 0x4D463401, Texture, View, Sampler, Queries, Pipeline };
struct Object { Kind kind; std::atomic<uint32_t> users{1}; explicit Object(Kind k) : kind(k) {} };   // users: the handle itself, and for a texture each of its views

struct Buffer : Object { Buffer() : Object(Kind::Buffer) {}
    MF_REF id<MTLBuffer> mtl = nil; uint64_t address = 0, bytes = 0; uint8_t* contents = nullptr; void* texels = nullptr; /* memory's own list of texel views */ };
struct PendingClear { uint32_t what = 0; /* MF_CLEAR_* bits */ float rgba[4] = {}, depth = 0; uint32_t stencil = 0; };
struct Texture : Object { Texture() : Object(Kind::Texture) {}
    MF_REF id<MTLTexture> mtl = nil; mf_texture_desc desc = {}; uint32_t layers = 1; PendingClear pending; /* [encoder] a recorded clear that no pass has carried out yet */ };
struct View : Object { View() : Object(Kind::View) {}
    MF_REF id<MTLTexture> mtl = nil; Texture* texture = nullptr; uint32_t base_mip = 0, mips = 1; uint64_t resource_id = 0; };
struct Sampler : Object { Sampler() : Object(Kind::Sampler) {}
    MF_REF id<MTLSamplerState> mtl = nil; uint64_t resource_id = 0; };
struct Queries : Object { Queries() : Object(Kind::Queries) {}
    MF_REF id<MTL4CounterHeap> heap = nil; uint32_t count = 0; std::atomic<uint64_t>* frame = nullptr; /* the frame that writes each query [encoder] */ };
struct Pipeline : Object { Pipeline() : Object(Kind::Pipeline) {}
    MF_REF id<MTLRenderPipelineState> mtl = nil; MF_REF id<MTLDepthStencilState> depth = nil;       // state that Metal keeps outside the pipeline is set by the decoder from `desc`
    MF_REF MTL4RenderPipelineDescriptor* descriptor = nil;                                         // kept so that cull can build the same pipeline with its own vertex function
    MF_REF id<MTLRenderPipelineState> terrain = nil;                                               // [cull] the same pipeline with our own vertex function, only for vanilla's terrain pipelines. Dies with this object
    mf_pipeline_desc desc = {}; char names[MF_MAX_UNIFORMS][32] = {};                              // the text pointers inside desc are not valid any more; uniforms[i].name points into names
    int binding(const char* uniform) const { for (uint32_t i = 0; i < desc.uniform_count; i++) if (!strcmp(names[i], uniform)) return (int)desc.uniforms[i].binding; return -1; } };

template <class T> inline T* as(mf_handle h) { return reinterpret_cast<T*>(h); }
template <class T> inline mf_handle handle(T* o) { return reinterpret_cast<mf_handle>(o); }

// ---------- the one device ----------
struct SurfaceDriver;
struct Context {
    MF_REF id<MTLDevice> device = nil; MF_REF id<MTL4CommandQueue> queue = nil;                    // the queue "scenes": one command buffer per frame
    MF_REF id<MTL4Compiler> compiler = nil; MF_REF id<MTLLibrary> library = nil;                   // our own shaders, from metalbutter.metallib
    MF_REF id<MTLSharedEvent> frame_event = nil;                                                   // reaches n when frame n is finished
    uint32_t flags = 0; std::string cache_folder;
    SurfaceDriver* surface = nullptr;                                                              // nullptr while there is no window
};
extern Context* ctx;                                                                               // nullptr before mf_open and after mf_close
extern mf_shared* shared;                                                                          // lives for the whole process
inline uint64_t frame_recording() { return __atomic_load_n(&shared->frame_recording, __ATOMIC_ACQUIRE); }
inline uint64_t frame_done() { return __atomic_load_n(&shared->frame_done, __ATOMIC_ACQUIRE); }
extern uint32_t frames_lost;                                                                       // [encoder] frames that were given up in the middle and never sent. Whatever their commands should have done has not happened. Render thread
uint64_t commands_done();                                                                          // [encoder] the same by the queue's event, not by Metal's report. For whoever reads what the GPU wrote
inline mf_frame_times& row(uint64_t frame) { return shared->log[frame % MF_LOG_FRAMES]; }

// Every package has one start and one end. door calls them in the order memory, shader, encoder, cull and backwards at the end; the GPU is idle at the end.
mf_status memory_open(); void memory_close();
mf_status shader_open(); void shader_close();
mf_status encoder_open(); void encoder_close();
mf_status terrain_open(); void terrain_close();

// ---------- memory ----------
void make_resident(id<MTLAllocation> what);       // usable by the GPU when this returns. Any thread. Big ones cost: 64 MB about 1.1 ms
void end_residency(id<MTLAllocation> what);       // call it when no frame uses the object any more
void retire(id what);                             // takes over one reference and gives it back when the frame being recorded is finished. Ends residency too
void collect(uint64_t done);                      // [encoder calls it as the first step of mf_submit] frees everything whose frame is finished
id<MTLBuffer> frame_buffer(uint64_t bytes, uint64_t* address, void** contents);   // native frame memory, valid until the frame being recorded is finished. Render thread, only while a frame is encoded. Never nil: without memory it throws std::bad_alloc, and the decoder gives the frame up

// ---------- shader ----------
// The pipeline of vanilla's terrain layer with our own vertex function from metalbutter.metallib and vanilla's translated fragment function.
// The vertex function must write what the fragment function reads: [[position]] and [[user(locn0)]], [[user(locn1)]] ... with the same types. Vanilla's own shaders have no "invariant" mark. New object, the caller owns it. nil = see mf_last_error
id<MTLRenderPipelineState> pipeline_with_vertex(const Pipeline* base, const char* vertex_function, MTLFunctionConstantValues* constants) NS_RETURNS_RETAINED;
id<MTLRenderPipelineState> own_pipeline(MTL4RenderPipelineDescriptor* descriptor) NS_RETURNS_RETAINED;          // through the archive
id<MTLComputePipelineState> own_kernel(const char* function, MTLFunctionConstantValues* constants) NS_RETURNS_RETAINED;
MTL4FunctionDescriptor* own_function(const char* name, MTLFunctionConstantValues* constants);                   // for own_pipeline

// ---------- what the decoder lends to cull while it encodes a frame ----------
struct Bindings { uint64_t buffer[31]; uint64_t texture[MF_MAX_UNIFORMS]; uint64_t sampler[MF_MAX_UNIFORMS]; };  // GPU addresses and resource ids at vanilla's binding numbers

struct Work {                                                                                      // outside a pass
    uint64_t frame = 0; MF_REF id<MTL4CommandBuffer> commands = nil;
    virtual id<MTL4ComputeCommandEncoder> compute() = 0;                                           // the open compute encoder, or a new one that waits for all earlier work. Barriers between your own dispatches are yours
    virtual ~Work() {}
};
struct Pass {                                                                                      // inside a pass
    Work* work = nullptr; MF_REF id<MTL4RenderCommandEncoder> render = nil;
    const Pipeline* pipeline = nullptr; const Bindings* bound = nullptr;                           // vanilla's terrain pipeline of this layer and everything the game has bound for it
    MF_REF id<MTLTexture> color = nil, depth = nil; uint32_t width = 0, height = 0;
    virtual id<MTL4ComputeCommandEncoder> suspend() = 0;                                           // ends `render`, keeps all attachments, returns a compute encoder that waits for them
    virtual void resume() = 0;                                                                     // ends that encoder and goes on with the same attachments; `render` is a new encoder that waits for the compute work
    virtual ~Pass() {}
};
// ---------- cull ----------
void pipeline_created(Pipeline* pipeline);                                                         // [shader calls it after each creation, on the thread that builds it, before anyone else can see the pipeline] time to build `terrain`, so that no frame has to
void terrain_update(Work& work, const mf_terrain_frame* frame, uint64_t address);
void terrain_draw(Pass& pass, const mf_terrain_frame* frame, uint64_t address, uint32_t layer);    // may change any state of the encoder: the decoder sets all of its own state again afterwards

// ---------- the way to the screen: door has the normal hand-over, screen the on-screen copy ----------
struct SurfaceDriver {
    virtual ~SurfaceDriver() {}                                                                    // main thread, the GPU is idle
    virtual mf_status configure(uint32_t width, uint32_t height, uint32_t present) = 0;            // main thread
    virtual id<MTLTexture> target(uint64_t frame) = 0;                                             // BGRA8Unorm, window size, render target. The decoder writes the upright picture into it. nil = no picture this time
    virtual void before_commit(uint64_t frame) = 0;                                                // only for frames with a picture: waits that belong in front of the scene on ctx->queue
    virtual void after_commit(uint64_t frame) = 0;                                                 // signals that belong behind it
    virtual mf_status present(uint64_t frame) = 0;                                                 // from the game's present(). Must not wait
    virtual void watch_capture(bool) {}                                                           // see mf_surface_watch_capture
    virtual void set_presents(uint32_t) {}                                                         // see mf_surface_presents. The normal way presents every picture anyway
    virtual void event(uint32_t event) = 0;                                                        // any thread
    virtual uint64_t handed_over() = 0;                                                            // newest frame whose copy or present has been done. Any thread
    virtual bool wait_handed_over(uint64_t frame, int64_t until_ns) = 0;                           // false = time is up. Any thread
    virtual bool wait_taken(uint64_t, int64_t) { return true; }                                    // frame, until_ns: until macOS has given the picture of the frame sent last a buffer of the window, or it was let go. Only the normal way has something to wait for. false = time is up. Render thread
    virtual bool refresh(uint64_t frame, int64_t* when, int64_t* period) = 0;                      // the refresh at which this frame can be seen at the earliest. false = no refresh clock that can be trusted
    virtual mf_status read(void* out, uint64_t bytes, uint32_t* width, uint32_t* height) = 0;      // see mf_surface_read
    std::atomic<uint32_t> buffers[2] = {3, 3};                                                     // how many buffers the window's layer shall have for pictures without and with VSync, 2 or 3. Whoever knows the screen sets it, the normal driver follows with its next picture
    std::function<void(id<MTLTexture>, double)> presented;                                         // if set: told about every buffer of the window's layer that this driver presents. With 0 immediately before the present, then with the time at which the copy of the picture into it ended on the GPU. Any thread. Set it before the first picture
};
SurfaceDriver* normal_driver(CAMetalLayer* layer, NSWindow* window);                               // door
SurfaceDriver* screen_driver(CAMetalLayer* layer, NSWindow* window, SurfaceDriver* normal);        // screen. Takes over `normal` and uses it while the on-screen copy cannot be trusted. nullptr = this part does not exist, `normal` is untouched

// ---------- pace ----------
extern std::atomic<int64_t> fence_waits;                                                           // [encoder adds, pace takes] how long the game has waited in mf_wait_commands since the last mf_pace_wait. That is not work
void frame_finished(uint64_t frame);                                                               // [encoder, from the commit feedback, on Metal's thread] the row of this frame has its GPU times

} // namespace mf
