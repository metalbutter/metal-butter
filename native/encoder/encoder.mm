// encoder.mm: sends frames and knows when they are finished. The records are read in plan.mm and decoder_mrc.mm.
#include "decoder.h"
#include <condition_variable>
#include <mutex>

namespace mf {
static id<MTL4CommandAllocator> allocators[MF_FRAME_SLOTS];
static id<MTL4CommandBuffer> buffers[MF_FRAME_SLOTS];
static std::mutex lock;
static std::condition_variable finished;
static uint32_t gpu_errors;                                                                       // Metal's thread. A chip that is gone fails in every frame
static uint32_t failed_in_a_row; static int64_t failing_since;                                     // Metal's thread
static std::atomic<bool> gone; static char gone_why[600];                                         // macOS does not let us draw any more, see in_a_row(). The text is written once, before `gone`
static uint64_t bad_from, bad_to;                                                                 // these frames shall look as if they had failed. METALBUTTER_GPU_ERROR=2600-2601, or 2600 for all from there on. To try out what happens then without crashing the chip
std::atomic<int64_t> fence_waits; uint32_t frames_lost;
constexpr int64_t STEP = 100'000'000;
uint64_t commands_done() { const uint64_t reported = frame_done(); return ctx ? std::max<uint64_t>(reported, ctx->frame_event.signaledValue) : reported; }

mf_status encoder_open() {
    const char* e = getenv("METALBUTTER_GPU_ERROR"); char* end = nullptr; bad_from = e && *e ? strtoull(e, &end, 10) : UINT64_MAX; bad_to = end && *end == '-' ? strtoull(end + 1, nullptr, 10) : UINT64_MAX;
    gpu_errors = failed_in_a_row = 0; gone = false; for (int i = 0; i < MF_FRAME_SLOTS; i++) { allocators[i] = [ctx->device newCommandAllocator]; buffers[i] = [ctx->device newCommandBuffer]; if (!allocators[i] || !buffers[i]) return fail(MF_ERR_METAL, "no command buffer"); }
    return decoder_open();
}
void encoder_close() {
    if (shared->frame_submitted) if (mf_wait_frame(shared->frame_submitted, 2'000'000'000)) log_line("the encoder ends although the graphics chip has not finished: %s", mf_last_error());     // not forever: after a hang the game must still be able to quit
    for (int i = 0; i < MF_FRAME_SLOTS; i++) { allocators[i] = nil; buffers[i] = nil; }
    decoder_close();
}
// Metal's own words. The real reason often is an error inside the error, for example that macOS refuses all work of this program
static std::string words(NSError* e) {
    const char* s = e.localizedDescription.UTF8String; std::string all = s ? s : "no reason given"; NSError* inner = e.userInfo[NSUnderlyingErrorKey];
    if ([inner isKindOfClass:NSError.class]) all += " [" + std::string(inner.domain.UTF8String ?: "?") + " " + std::to_string(inner.code) + "]"; return all;
}
// Whoever crashes the graphics chip twice is locked out by macOS until the program ends: every frame fails, and the picture stands still while the world goes on. Then the game has to end, as it does with vanilla's Vulkan: crash report, world saved, Vulkan at the next start.
// If another program was it, the one to three frames in work are lost and the next one is fine. So it takes many failed frames in a row and a clear time: the number alone would be reached in a moment if macOS refuses quickly, the time alone by two errors with a pause in the game between them.
constexpr uint32_t MANY = 10; constexpr int64_t CLEAR_TIME = 2'000'000'000;
static void in_a_row(NSError* error) {
    if (!error) { failed_in_a_row = 0; return; } const int64_t now = now_ns(); if (!failed_in_a_row++) failing_since = now;
    if (failed_in_a_row < MANY || now - failing_since < CLEAR_TIME || gone.load(std::memory_order_relaxed)) return;
    snprintf(gone_why, sizeof gone_why, "the graphics chip has drawn none of the last %u frames, for %.1f seconds: %s", failed_in_a_row, (now - failing_since) * 1e-9, words(error).c_str()); log_line("%s", gone_why); gone.store(true, std::memory_order_release);
}
static void done(uint64_t frame, id<MTL4CommitFeedback> f) {
    mf_frame_times& r = row(frame); r.gpu_start = to_ns(f.GPUStartTime); r.gpu_end = to_ns(f.GPUEndTime);
    NSError* error = f.error; if (frame >= bad_from && frame <= bad_to) error = [NSError errorWithDomain:MTL4CommandQueueErrorDomain code:MTL4CommandQueueErrorTimeout userInfo:@{NSLocalizedDescriptionKey: @"made up, see METALBUTTER_GPU_ERROR"}];
    if (error && ++gpu_errors <= 10) log_line("GPU error in frame %llu: %s%s", frame, words(error).c_str(), gpu_errors == 10 ? " (more will not be written down)" : "");
    gpu_result(error); in_a_row(error);
    { std::lock_guard<std::mutex> g(lock); if (frame > shared->frame_done) __atomic_store_n(&shared->frame_done, frame, __ATOMIC_RELEASE); }
    finished.notify_all(); frame_finished(frame);
}
}
using namespace mf;

mf_status mf_submit(const void* records, uint64_t bytes) { @autoreleasepool {
    if (!ctx) return fail(MF_ERR_STATE, "mf_open has not been called");
    if (bytes % 32) return fail(MF_ERR_ARGUMENT, "%llu bytes are not a whole number of records", bytes);
    if (bytes && (!records || (uintptr_t)records % 8)) return fail(MF_ERR_ARGUMENT, "the records are at 0x%llx", (uint64_t)records);
    if (gone.load(std::memory_order_acquire)) return fail(MF_ERR_GPU, "%s", gone_why);              // the frame keeps its number, as if it had been given up below
    uint64_t frame = frame_recording(); int slot = frame % MF_FRAME_SLOTS;
    if (frame > MF_FRAME_SLOTS) if (mf_status s = mf_wait_frame(frame - MF_FRAME_SLOTS, 6'000'000'000)) return s;
    collect(frame_done());
    [allocators[slot] reset]; id<MTL4CommandBuffer> c = buffers[slot]; [c beginCommandBufferWithAllocator:allocators[slot]];
    const uint32_t lost = frames_lost; bool picture = false; mf_status bad = decode(c, frame, (const uint8_t*)records, bytes, &picture); std::string why; if (bad) why = mf_last_error(); [c endCommandBuffer];     // a broken stream still ends as a frame, so that nobody waits forever
    if (frames_lost != lost) return fail(bad, "frame %llu could not be sent: %s", frame, why.c_str());     // given up in the middle. Neither the graphics chip nor the window has heard of it, so nobody waits for it, and a next call takes its number again. The game writes a crash report and saves the world
    if (picture) ctx->surface->before_commit(frame);
    mf_frame_times& r = row(frame); if (r.frame != frame) { r = {}; r.frame = frame; } r.submitted = now_ns();
    MTL4CommitOptions* o = [MTL4CommitOptions new]; [o addFeedbackHandler:^(id<MTL4CommitFeedback> f) { done(frame, f); }];
    [ctx->queue commit:&c count:1 options:o]; [ctx->queue signalEvent:ctx->frame_event value:frame];
    if (picture) ctx->surface->after_commit(frame);
    __atomic_store_n(&shared->frame_submitted, frame, __ATOMIC_RELEASE); __atomic_store_n(&shared->frame_recording, frame + 1, __ATOMIC_RELEASE);
    return bad ? fail(bad, "frame %llu: %s", frame, why.c_str()) : MF_OK;
} }
mf_status mf_wait_frame(uint64_t frame, int64_t timeout_ns) {
    if (frame <= frame_done()) return MF_OK;
    if (frame > __atomic_load_n(&shared->frame_submitted, __ATOMIC_ACQUIRE)) return fail(MF_ERR_STATE, "frame %llu has not been sent", frame);
    std::unique_lock<std::mutex> g(lock); auto ready = [&] { return shared->frame_done >= frame; };
    if (timeout_ns < 0) finished.wait(g, ready);                                                    // in steps, each counts as one step at most: if the whole process stood still for longer than the limit, that says nothing about the graphics chip
    else for (int64_t left = timeout_ns; !finished.wait_for(g, std::chrono::nanoseconds(std::min(left, STEP)), ready);) if ((left -= STEP) <= 0) return fail(MF_ERR_TIMEOUT, "frame %llu is not finished", frame);
    return MF_OK;
}
// By the queue's event, because Metal's report (done() above, frame_done) can be late. Measured in the game with VSync: a frame that waited for the report was sent 3.8 ms after the end of the frame it waited for, always just after the next scene had started.
// With the event it is 0.2 ms. A small test program (tests/pace/waiting.mm) does not show the delay, so its reason is not known.
mf_status mf_wait_commands(uint64_t frame, int64_t timeout_ns) { @autoreleasepool {
    if (!ctx) return fail(MF_ERR_STATE, "mf_open has not been called");
    if (frame > __atomic_load_n(&shared->frame_submitted, __ATOMIC_ACQUIRE)) return fail(MF_ERR_STATE, "frame %llu has not been sent", frame);
    auto over = [&] { return frame <= frame_done() || frame <= commands_done(); }; if (over()) return MF_OK;
    const int64_t from = now_ns(); int64_t left = timeout_ns < 0 ? INT64_MAX : timeout_ns, at = from; bool ended;
    while (!(ended = over()) && left > 0) { [ctx->frame_event waitUntilSignaledValue:frame timeoutMS:(uint64_t)std::clamp<int64_t>(left / 1'000'000, 1, STEP / 1'000'000)]; const int64_t n = now_ns(); left -= std::min(n - at, STEP); at = n; }     // in steps: after an error only the report may come
    fence_waits += now_ns() - from; return ended ? MF_OK : fail(MF_ERR_TIMEOUT, "frame %llu is not finished", frame);
} }
