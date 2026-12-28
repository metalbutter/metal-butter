// spares.h: private to package memory and its tests. memory.mm owns the objects and what the GPU may touch, spares.mm the buffers that nobody uses at the moment.
#pragma once
#include "mf_internal.h"
#include <mutex>
#include <os/lock.h>

namespace mf {
// The helper thread runs at low priority. While somebody waits for this lock, its holder gets the waiting thread's priority. std::mutex does not do that, and the render thread could end up behind another program.
struct FairLock { os_unfair_lock l = OS_UNFAIR_LOCK_INIT; void lock() { os_unfair_lock_lock(&l); } void unlock() { os_unfair_lock_unlock(&l); } };
using Guard = std::lock_guard<FairLock>;

constexpr uint64_t SHELF_FROM = 64 << 10;    // smaller buffers are not kept: vanilla makes nearly none, and a new one costs 2 to 8 us
constexpr uint64_t BIG = 8 << 20;            // below: closed buffers are cleared and used again. From here on the helper thread makes one new spare per size

bool on_render_thread();
id<MTLResidencySet> new_set(NSString* name, NSUInteger room) NS_RETURNS_RETAINED;     // nil = see mf_last_error
id<MTLResidencySet> wire(NSArray<id<MTLAllocation>>* what) NS_RETURNS_RETAINED;       // prepares their pages for the GPU on this thread, 64 MB: 1.3 ms. They stay ready as long as the set lives

// spares.mm. All of it may be called from any thread, except where noted
void spares_open(); void spares_close();                                              // render thread, the GPU is idle at the end
id<MTLBuffer> take_spare(uint64_t bytes);                                             // zero filled and already in the main set. nil = none there, then the caller makes one. The render thread also orders the next spare by asking for a big size. Other threads have time and get none
bool shelve(id<MTLBuffer> buffer, uint64_t bytes);                                    // true = the shelf keeps this closed buffer, it must stay in the main set. No frame may use it any more
bool spares_tidy(id<MTLResidencySet> everything, std::vector<id>& leaving);           // from collect() on the render thread: finished spares join the main set (true = it has changed), what nobody asked for goes to `leaving`
bool on_helper(dispatch_block_t work);                                                // does it on the helper thread, one after the other. false = there is none, nothing was done
void end_on_helper(std::vector<MF_REF id>& bodies);                                   // drops one reference to each on the helper thread, or here if there is none, and empties the list. The end of 64 MB takes about 0.3 ms
void spares_level(int level);                                                         // for tests: as if macOS had said how short memory is. 1 = normal, 2 = warning, 4 = critical, 0 = ask macOS again

void frame_memory_full(uint64_t from);                                                // memory.mm, for tests: as if the Mac had no memory for frame_buffer() from this frame on. UINT64_MAX = as usual

// For the line in the log at the end, and for tests
struct Counts {
    std::atomic<uint64_t> buffers{0}, textures{0}, views{0}, freed{0};                // objects made for the game, objects destroyed
    std::atomic<uint64_t> shelf_hits{0}, shelf_misses{0}, spare_hits{0}, spare_misses{0};
    std::atomic<uint64_t> commits{0}, sets{0};                                        // commits of the main set, extra sets for many new bytes
    std::atomic<int64_t> slowest_make{0}, slowest_collect{0};                         // ns, longest call of mf_buffer_create or mf_texture_create and of collect()
};
extern Counts counts;
inline void at_least(std::atomic<int64_t>& most, int64_t v) { int64_t old = most.load(std::memory_order_relaxed); while (v > old && !most.compare_exchange_weak(old, v, std::memory_order_relaxed)) {} }
}
