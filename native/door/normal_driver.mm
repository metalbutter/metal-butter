// normal_driver.mm: the normal way to the screen. The game's pictures lie in a ring of three, an own thread copies them one after the other into macOS's drawables.
//
// Frames without a picture never come here, so the driver counts its own pictures from 1. Picture n lies in ring place n % 3. Two events carry these numbers:
//   rendered = n   the GPU has drawn picture n. Signalled on the queue "scenes"
//   copied = n     picture n and all before it have left the ring. Signalled on the queue "copies", always in order, also for a picture that got no drawable
// The scene of picture n waits on the GPU for copied = n - 3, so a missing `copied` would stop the GPU for good. But nextDrawable may block for a second or give nothing at all (hidden window, sleeping
// screen). That is why there are two threads: the presenter fetches drawables and copies, the watchman lets pictures go when no drawable has come for a while. Nobody else uses the queue "copies".
#include "mf_internal.h"
#import <AppKit/AppKit.h>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <pthread.h>
#include <thread>

namespace mf {
namespace {
constexpr uint64_t RING = 3, ALLOCATORS = 4, KNOWN = 64;
constexpr int64_t MS = 1'000'000;
constexpr int64_t PATIENCE = 250 * MS;      // no drawable for this long: let pictures go. Far above every normal wait (one refresh at 24 Hz is 42 ms), far below the 6 s after which a frame counts as hung
constexpr int64_t HIDDEN = 16 * MS;         // from then on one picture every 16 ms, until a drawable comes. So the game goes on with about 60 fps behind a hidden window
std::atomic<uint32_t> failed_copy{0};       // 1 + error code of a failed copy. Not inside the driver, because Metal may call back when the driver is gone

struct Picture { uint64_t number = 0, frame = 0; id<MTLTexture> texture; bool sync = true; int64_t since = 0; };
struct Place { id<MTLTexture> texture; uint64_t last = 0; };                                  // last: the newest picture that was drawn into it
struct Question { id<MTLBuffer> into; uint32_t width = 0, height = 0; mf_status status = MF_OK; const char* why = ""; bool answered = false; };

struct NormalDriver final : SurfaceDriver {
    CAMetalLayer* const layer; NSWindow* const window;
    id<MTL4CommandQueue> copies; id<MTLSharedEvent> rendered, copied; id<MTLResidencySet> pictures;
    // render thread
    Place ring[RING]; std::deque<Place> old; uint32_t width = 0, height = 0; bool sync = true; uint64_t number = 0, frame = 0; std::string trouble;
    // any thread
    std::atomic<uint64_t> sent{0}, frames[KNOWN] = {};                                        // sent: newest picture on its way. frames: which frame a picture was
    // m guards these. It is only held for moments
    std::mutex m; std::condition_variable wake, watch, answered, taken; std::deque<Picture> waiting; std::shared_ptr<Question> question; bool stopping = false, idle = false, starving = false; int64_t moved = 0; uint64_t skipped = 0;
    // `order` guards the queue "copies" and what belongs to it. Whoever takes a picture out of `waiting` holds it until the commands of that picture are in the queue. Taken before m, never the other way round
    std::mutex order; id<MTL4CommandBuffer> commands; id<MTL4CommandAllocator> allocators[ALLOCATORS]; uint64_t used[ALLOCATORS] = {}, turn = 0; id<MTLTexture> last; bool complained = false;
    std::thread presenter, watchman;

    NormalDriver(CAMetalLayer* l, NSWindow* w) : layer(l), window(w) {}

    bool open() {
        id<MTLDevice> d = ctx->device; NSError* e = nil; failed_copy = 0;
        MTL4CommandQueueDescriptor* q = [MTL4CommandQueueDescriptor new]; q.label = @"metalbutter copies"; copies = [d newMTL4CommandQueueWithDescriptor:q error:&e]; if (!copies) { fail(MF_ERR_METAL, e, "command queue for the window"); return false; }
        MTLResidencySetDescriptor* r = [MTLResidencySetDescriptor new]; r.label = @"metalbutter window pictures"; pictures = [d newResidencySetWithDescriptor:r error:&e]; if (!pictures) { fail(MF_ERR_METAL, e, "residency set for the window"); return false; }
        rendered = [d newSharedEvent]; copied = [d newSharedEvent]; commands = [d newCommandBuffer]; bool all = rendered && copied && commands; for (auto& a : allocators) { a = [d newCommandAllocator]; all = all && a; }
        if (!all) { fail(MF_ERR_METAL, "no memory for the window's commands"); return false; }
        // As vanilla's Vulkan sets it: BGRA8, sRGB, opaque, three drawables (see `buffers` for the screens that get two), no extended range. framebufferOnly = NO because we copy into the drawable; it also was 3 to 6% faster
        layer.device = d; layer.pixelFormat = MTLPixelFormatBGRA8Unorm; CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB); layer.colorspace = srgb; CGColorSpaceRelease(srgb);
        layer.opaque = YES; layer.framebufferOnly = NO; layer.maximumDrawableCount = 3; layer.wantsExtendedDynamicRangeContent = NO; layer.presentsWithTransaction = NO; layer.allowsNextDrawableTimeout = YES;
        id<MTLResidencySet> drawables = layer.residencySet; if (!drawables) { fail(MF_ERR_METAL, "the window's layer has no residency set"); return false; }
        [copies addResidencySet:drawables]; [copies addResidencySet:pictures]; [ctx->queue addResidencySet:pictures]; [pictures requestResidency];
        presenter = std::thread([this] { pthread_setname_np("metalbutter presenter"); pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0); present_all(); });
        watchman = std::thread([this] { pthread_setname_np("metalbutter watchman"); pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED, 0); let_go_all(); }); return true;
    }
    // Pictures that are still waiting get their drawable, or are let go by the watchman. Both threads end when none is left.
    ~NormalDriver() override { @autoreleasepool {
        if (!presenter.joinable()) return;                                                      // open() has failed
        { std::lock_guard<std::mutex> g(m); stopping = true; } wake.notify_all(); watch.notify_all(); presenter.join();
        { std::lock_guard<std::mutex> g(m); } watch.notify_all(); watchman.join();                 // the queue is empty now, but the watchman may still sleep until the patience for a picture that has long been shown runs out
        if (uint64_t n = sent) if (![copied waitUntilSignaledValue:n timeoutMS:3000]) { log_line("the graphics chip has not finished the last pictures of the window, going on without them"); copied.signaledValue = n; }
        [ctx->queue removeResidencySet:pictures]; if (skipped) log_line("%llu of %llu pictures were not shown, because macOS gave no drawable for them (hidden window or sleeping screen)", skipped, sent.load());
        __atomic_store_n(&shared->mode, MF_MODE_NONE, __ATOMIC_RELEASE);
    } }

    // ---------- main thread, which is also the render thread ----------
    mf_status configure(uint32_t w, uint32_t h, uint32_t present) override {
        uint32_t most = [ctx->device supportsFamily:MTLGPUFamilyApple10] ? 32768 : 16384;
        if (!w || !h || w > most || h > most) return fail(MF_ERR_SURFACE, "a window of %u x %u pixels cannot take a picture", w, h);
        if (present != MF_PRESENT_SYNC && present != MF_PRESENT_FREE) return fail(MF_ERR_ARGUMENT, "unknown present mode %u", present);
        if (window && layer.contentsScale != window.backingScaleFactor) layer.contentsScale = window.backingScaleFactor;
        width = w; height = h; sync = present == MF_PRESENT_SYNC; return fit(ring[(sent + 1) % RING]) ? MF_OK : MF_ERR_METAL;     // the other two places follow when it is their turn
    }
    // Gives a ring place a picture of the window's size. The presenter still needs the old one until it has copied it: Metal 4 keeps nothing alive.
    bool fit(Place& p) {
        while (!old.empty() && old.front().last <= copied.signaledValue) { [pictures removeAllocation:old.front().texture]; [pictures commit]; old.pop_front(); }
        if (p.texture && p.texture.width == width && p.texture.height == height) return true;
        MTLTextureDescriptor* d = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:width height:height mipmapped:NO]; d.storageMode = MTLStorageModePrivate; d.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        id<MTLTexture> t = [ctx->device newTextureWithDescriptor:d]; if (!t) { fail(MF_ERR_METAL, "no memory for a window picture of %u x %u pixels", width, height); return false; }
        t.label = @"metalbutter window picture"; if (p.texture) { auto at = old.end(); while (at != old.begin() && (at - 1)->last > p.last) --at; old.insert(at, p); }
        [pictures addAllocation:t]; [pictures commit]; p = {t, 0}; return true;
    }
    id<MTLTexture> target(uint64_t f) override {
        if (f == frame) return ring[number % RING].texture;                                    // asked twice in one frame
        uint64_t n = sent + 1; if (!width) { trouble = "the window has no size yet"; return nil; }
        if (n > KNOWN && copied.signaledValue <= n - KNOWN) { trouble = "too many pictures are waiting for the screen"; return nil; }   // cannot happen with mf_submit, which lets at most three frames wait
        if (!fit(ring[n % RING])) { trouble = mf_last_error(); return nil; }
        number = n; frame = f; frames[n % KNOWN] = f; return ring[n % RING].texture;
    }
    void before_commit(uint64_t) override { if (number > RING && copied.signaledValue < number - RING) [ctx->queue waitForEvent:copied value:number - RING]; }
    void after_commit(uint64_t) override {
        [ctx->queue signalEvent:rendered value:number]; Place& p = ring[number % RING]; p.last = number; sent = number;
        uint32_t mode = sync ? MF_MODE_MAC_SYNC : MF_MODE_MAC_FREE; __atomic_store_n(&row(frame).mode, mode, __ATOMIC_RELAXED); __atomic_store_n(&shared->mode, mode, __ATOMIC_RELEASE);
        bool asleep; { std::lock_guard<std::mutex> g(m); waiting.push_back({number, frame, p.texture, sync, now_ns()}); asleep = idle; } wake.notify_one(); if (asleep) watch.notify_one();
    }
    // The picture is already on its way since after_commit, so that nothing hangs if the game never gets here. This only tells what went wrong since the last call.
    mf_status present(uint64_t) override {
        if (uint32_t e = failed_copy.exchange(0)) return fail(MF_ERR_GPU, "copying a picture into the window failed with GPU error %u", e - 1);
        if (!trouble.empty()) { std::string t; t.swap(trouble); return fail(MF_ERR_SURFACE, "%s", t.c_str()); } return MF_OK;
    }
    mf_status read(void* out, uint64_t bytes, uint32_t* w, uint32_t* h) override { @autoreleasepool {
        uint32_t x = 0, y = 0; if (mf_status s = ask(nil, &x, &y)) return s; if (w) *w = x; if (h) *h = y; if (!out) return MF_OK;
        uint64_t need = 4ull * x * y; if (bytes < need) return fail(MF_ERR_ARGUMENT, "%llu bytes are not enough for %u x %u pixels", bytes, x, y);
        id<MTLBuffer> b = [ctx->device newBufferWithLength:need options:MTLResourceStorageModeShared]; if (!b) return fail(MF_ERR_METAL, "no memory to read a picture back");
        [pictures addAllocation:b]; [pictures commit]; mf_status s = ask(b, &x, &y); if (s == MF_ERR_TIMEOUT) { keep(b); return s; }     // the GPU may still write into it, so it has to stay
        if (!s) memcpy(out, b.contents, need); [pictures removeAllocation:b]; [pictures commit]; return s;
    } }
    // Only the presenter knows the last drawable, so it answers. It does that when no picture is waiting any more.
    mf_status ask(id<MTLBuffer> into, uint32_t* w, uint32_t* h) {
        auto q = std::make_shared<Question>(); q->into = into; { std::unique_lock<std::mutex> l(m); question = q; wake.notify_one(); if (!answered.wait_for(l, std::chrono::seconds(10), [&] { return q->answered; })) { question = nullptr; return fail(MF_ERR_TIMEOUT, "the last picture could not be read in time"); } }
        if (q->status) return fail(q->status, "%s", q->why); *w = q->width; *h = q->height; return MF_OK;
    }

    // ---------- any thread ----------
    void event(uint32_t) override {}                                                           // the pointer, other windows, full screen: macOS puts the picture together itself on this way, nothing has to be repaired
    uint64_t handed_over() override { uint64_t n = copied.signaledValue; return n ? frames[n % KNOWN].load() : 0; }
    bool wait_handed_over(uint64_t f, int64_t until) override {
        uint64_t n = sent; while (n > copied.signaledValue && frames[n % KNOWN] > f) n--;       // the newest picture that is not younger than frame f. Frames without a picture have nothing to wait for
        while (copied.signaledValue < n) {
            int64_t left = until - now_ns(); if (left <= 0) return false;
            if (left >= 2 * MS) [copied waitUntilSignaledValue:n timeoutMS:(uint64_t)(left / MS - 1)]; else std::this_thread::sleep_for(std::chrono::microseconds(50));    // Metal's own wait knows only whole milliseconds
        } return true;
    }
    // Vanilla fetches the drawable on the game's own thread, so its next frame only starts when the picture before has one. A frame that starts earlier stands in line behind that picture, with VSync for a whole refresh, and shows an old mouse position.
    // The presenter ends this wait, and the watchman if no drawable comes
    bool wait_taken(uint64_t f, int64_t until) override { std::unique_lock<std::mutex> l(m); return taken.wait_for(l, std::chrono::nanoseconds(MAX((int64_t)0, until - now_ns())), [&] { return waiting.empty() || waiting.front().frame > f || waiting.back().frame < f; }); }
    bool refresh(uint64_t, int64_t*, int64_t*) override { return false; }                        // macOS does not say when it will show a picture

    // ---------- presenter ----------
    void present_all() {
        while (true) @autoreleasepool {
            Picture next; std::shared_ptr<Question> q;
            { std::unique_lock<std::mutex> l(m); wake.wait(l, [&] { return stopping || question || !waiting.empty(); }); if (!waiting.empty()) next = waiting.front(); else if (question) q = std::move(question); else return; }
            if (q) { answer(*q); { std::lock_guard<std::mutex> g(m); q->answered = true; } answered.notify_all(); continue; }
            if (![copied waitUntilSignaledValue:used[turn % ALLOCATORS] timeoutMS:100]) continue;                             // four copies are still in the queue: the memory of their commands is not free yet
            id<CAMetalDrawable> d = drawable(next); if (!d) { std::unique_lock<std::mutex> l(m); wake.wait_for(l, std::chrono::milliseconds(5)); continue; }
            std::lock_guard<std::mutex> o(order); { std::lock_guard<std::mutex> g(m); if (waiting.empty() || !fits(waiting.front(), d)) continue; next = waiting.front(); waiting.pop_front(); } taken.notify_all();     // the watchman may have been here in the meantime
            show(next, d); std::lock_guard<std::mutex> g(m); starving = false; moved = now_ns();
        }
    }
    static bool fits(const Picture& p, id<CAMetalDrawable> d) { return d.texture.width == p.texture.width && d.texture.height == p.texture.height; }
    // Every picture brings its own size and VSync mode, so older pictures still arrive as they were made. A drawable goes back to macOS when the last reference to it is gone, hence the pools.
    id<CAMetalDrawable> drawable(const Picture& p) {
        if (layer.displaySyncEnabled != p.sync) layer.displaySyncEnabled = p.sync; NSUInteger count = buffers[p.sync] == 2 ? 2 : 3; if (layer.maximumDrawableCount != count) layer.maximumDrawableCount = count; CGSize size = CGSizeMake(p.texture.width, p.texture.height);
        for (int i = 0; i < 3; i++) @autoreleasepool {
            if (!CGSizeEqualToSize(layer.drawableSize, size)) layer.drawableSize = size;
            id<CAMetalDrawable> d = [layer nextDrawable]; if (!d) break; if (fits(p, d)) return d;                             // else someone else has changed the layer just now
        }
        if (!complained) { complained = true; log_line("macOS gives no drawable of %.0f x %.0f pixels for the window. Pictures are skipped until it does", size.width, size.height); } return nil;
    }
    void show(const Picture& p, id<CAMetalDrawable> d) {
        id<MTL4CommandAllocator> a = allocators[turn % ALLOCATORS]; used[turn++ % ALLOCATORS] = p.number; last = d.texture; [a reset]; [commands beginCommandBufferWithAllocator:a];
        id<MTL4ComputeCommandEncoder> e = [commands computeCommandEncoder]; [e copyFromTexture:p.texture toTexture:last]; [e endEncoding]; [commands endCommandBuffer];
        uint64_t f = p.frame; [d addPresentedHandler:^(id<MTLDrawable> x) { int64_t t = to_ns(x.presentedTime); mf_frame_times& r = row(f); if (t > 0 && __atomic_load_n(&r.frame, __ATOMIC_ACQUIRE) == f) __atomic_store_n(&r.shown, t, __ATOMIC_RELEASE); }];   // time 0 = macOS has not shown it
        id<MTLTexture> to = last; auto tell = presented; if (tell) tell(to, 0);
        [copies waitForEvent:rendered value:p.number]; [copies waitForDrawable:d]; commit(commands, nil, tell ? ^(double end) { tell(to, end); } : (void (^)(double))nil); [copies signalDrawable:d]; [d present]; [copies signalEvent:copied value:p.number];
    }
    void commit(id<MTL4CommandBuffer> c, dispatch_semaphore_t done = nil, void (^ended)(double) = nil) {
        MTL4CommitOptions* o = [MTL4CommitOptions new]; [o addFeedbackHandler:^(id<MTL4CommitFeedback> f) {
            if (f.error) { log_line("GPU error while copying into the window: %s", f.error.localizedDescription.UTF8String); gpu_result(f.error); failed_copy = (uint32_t)f.error.code + 1; } if (ended) ended(f.GPUEndTime); if (done) dispatch_semaphore_signal(done); }];
        [copies commit:&c count:1 options:o];
    }
    void answer(Question& q) {
        std::lock_guard<std::mutex> o(order); if (!last) { q.status = MF_ERR_STATE; q.why = "no picture has been given to the screen yet"; return; }
        NSUInteger w = last.width, h = last.height; q.width = (uint32_t)w; q.height = (uint32_t)h; if (!q.into) return;
        id<MTL4CommandAllocator> a = [ctx->device newCommandAllocator]; id<MTL4CommandBuffer> c = [ctx->device newCommandBuffer]; dispatch_semaphore_t done = dispatch_semaphore_create(0); [c beginCommandBufferWithAllocator:a];
        id<MTL4ComputeCommandEncoder> e = [c computeCommandEncoder]; [e barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageAll visibilityOptions:MTL4VisibilityOptionDevice];
        [e copyFromTexture:last sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(w, h, 1) toBuffer:q.into destinationOffset:0 destinationBytesPerRow:4 * w destinationBytesPerImage:4 * w * h]; [e endEncoding]; [c endCommandBuffer]; commit(c, done);
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5'000 * MS))) { keep(a); keep(c); q.status = MF_ERR_TIMEOUT; q.why = "the graphics chip does not finish reading the picture"; }
        else if (failed_copy) { q.status = MF_ERR_GPU; q.why = "reading the picture back failed on the graphics chip"; }
    }

    // ---------- watchman ----------
    void let_go_all() {
        std::unique_lock<std::mutex> l(m);
        while (true) @autoreleasepool {
            if (waiting.empty()) { if (stopping) return; idle = true; watch.wait(l, [&] { return stopping || !waiting.empty(); }); idle = false; continue; }
            int64_t left = MAX(waiting.front().since, moved) + (starving ? HIDDEN : PATIENCE) - now_ns(); if (left > 0) { watch.wait_for(l, std::chrono::nanoseconds(left)); continue; }     // wakes about four times a second while all is well
            uint64_t n = waiting.front().number; l.unlock(); std::lock_guard<std::mutex> o(order); l.lock(); if (waiting.empty() || waiting.front().number != n) continue;                       // the presenter was faster
            uint64_t f = waiting.front().frame; waiting.pop_front(); starving = true; moved = now_ns(); skipped++; l.unlock(); taken.notify_all();
            [copies waitForEvent:rendered value:n]; [copies signalEvent:copied value:n]; mf_frame_times& r = row(f); if (__atomic_load_n(&r.frame, __ATOMIC_ACQUIRE) == f) __atomic_fetch_or(&r.flags, MF_FRAME_NO_PICTURE, __ATOMIC_RELAXED); l.lock();
        }
    }
};
}

SurfaceDriver* normal_driver(CAMetalLayer* layer, NSWindow* window) { @autoreleasepool { NormalDriver* d = new NormalDriver(layer, window); if (d->open()) return d; std::string why = mf_last_error(); delete d; fail(MF_ERR_METAL, "%s", why.c_str()); return nullptr; } }
}
