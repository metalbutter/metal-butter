// spares.mm: buffers that nobody uses at the moment, so that the game gets a "new" one without waiting.
//
// Vanilla closes every vertex buffer it did not need in a frame and makes it again a few frames later: up to 37% of the frames make up to six buffers of 256 to 768 KB (counted with vanilla's own class).
// Six new ones of 512 KB cost the render thread 234 us, six used ones 44 us, clearing them included. So closed buffers up to 8 MB wait here for a few seconds. From 1 MB on the helper thread clears them.
// A new terrain buffer of 64 MB costs 1.1 ms. So a helper thread makes one spare of every big size the game has asked for, before it is needed. All sizes are exact, the game keeps asking for the same ones.
// Everything on a shelf stays in the main residency set and costs a frame nothing. When macOS says that memory is short, less of it is kept.
#include "spares.h"
#include <algorithm>
#include <deque>
#include <sys/sysctl.h>

namespace mf {
enum class Wash { Dirty, Now, Clean };
struct Closed { uint64_t bytes; int64_t since; id<MTLBuffer> buffer; Wash wash; };
enum class Stage { None, Making, Made, Ready };                       // Made: finished, but not in the main set yet
struct Size { uint64_t bytes; int64_t asked; Stage stage; id<MTLBuffer> buffer; id<MTLResidencySet> own; };

constexpr int64_t KEEP_NS = 3'000'000'000, LOOK_NS = 1'000'000'000;
constexpr uint64_t LEAST = 96 << 20, FEW = 16 << 20;                 // room for one spare of both kinds of terrain buffers, and for the vertex buffers of several frames
constexpr uint64_t WASH_FROM = 1 << 20, WASH_SELF = 2 << 20;         // the helper clears closed buffers from 1 MB on. If it is late, the caller clears up to 2 MB itself (15 us, on a busy machine 40) and makes a new one above
constexpr uint64_t TOUCH = 16 << 20;                                  // the game writes buffers up to this size with the processor. The helper writes them once first: the first write costs 36 us per MB, the next ones 7

static FairLock lock;                                                 // guards everything below. Held for less than a microsecond, never while waiting
static std::deque<Closed> closed; static uint64_t closed_bytes;       // oldest first
static bool washing;                                                  // the helper is at it, or will be soon
static std::vector<Size> sizes;                                       // every big size the game has asked for
static std::vector<id<MTLBuffer>> evicted;                            // must leave the main set at the next collect()
static uint64_t budget; static int64_t looked; static int level = 1, pretended;     // macOS' word for how short memory is: 1 = normal, 2 = warning, 4 = critical
static dispatch_queue_t helper;                                       // nil while the device is closed

static Size* find(uint64_t bytes) { for (Size& s : sizes) if (s.bytes == bytes) return &s; return nullptr; }
// How much may lie around. Small Macs reach level 2 often, and then the game needs its buffers just as quickly: only what helps in every frame stays. At level 4 nothing stays
static uint64_t for_spares() { return level >= 4 ? 0 : level >= 2 ? LEAST : budget; }
static uint64_t for_closed() { return level >= 4 ? 0 : level >= 2 ? FEW : budget / 2; }
// Once per second, it costs 1 us. The events that macOS offers for this come only when the level changes: a game that is started while memory is short would never get one
static void look(int64_t now) {
    if (now - looked < LOOK_NS) return; looked = now;
    int l = pretended; size_t n = sizeof l; if (!l && sysctlbyname("kern.memorystatus_vm_pressure_level", &l, &n, nullptr, 0)) l = 1;
    if (l == level) return; level = l; log_line("macOS says that memory is %s: at most %llu MB of spare buffers from now on", l >= 4 ? "very short" : l >= 2 ? "short" : "no longer short", (for_spares() + for_closed()) >> 20);
}
static void empty(Size& s) { if (s.stage == Stage::Ready) { evicted.push_back(s.buffer); s.buffer = nil; s.stage = Stage::None; } }

// Makes room by giving up the sizes that were not asked for the longest time
static bool room_for(uint64_t bytes) {
    const uint64_t most = for_spares(); if (bytes > most) return false;      // or one giant would drive out all others and still not fit
    uint64_t total = bytes; for (const Size& s : sizes) if (s.stage != Stage::None) total += s.bytes;
    while (total > most) {
        Size* oldest = nullptr; for (Size& s : sizes) if (s.stage == Stage::Ready && (!oldest || s.asked < oldest->asked)) oldest = &s;
        if (!oldest) return false;
        total -= oldest->bytes; empty(*oldest);
    }
    return true;
}
static void make(uint64_t bytes) { @autoreleasepool {                 // on the helper thread
    id<MTLBuffer> b = [ctx->device newBufferWithLength:bytes options:MTLResourceStorageModeShared]; id<MTLResidencySet> own = b ? wire(@[b]) : nil;
    if (own && bytes <= TOUCH) memset(b.contents, 0, bytes);
    Guard g(lock); Size* s = find(bytes); if (!s) return;
    if (own) { s->buffer = b; s->own = own; s->stage = Stage::Made; } else s->stage = Stage::None;                                          // no memory: the next buffer of this size is made by whoever needs it
} }
static Closed* dirty() { if (helper) for (Closed& c : closed) if (c.wash == Wash::Dirty && c.bytes >= WASH_FROM) return &c; return nullptr; }
static void wash() { @autoreleasepool {                               // on the helper thread, until nothing is dirty. Whoever is being washed cannot be taken, but it may be evicted: `b` keeps it alive
    for (;;) {
        id<MTLBuffer> b; uint64_t bytes; { Guard g(lock); Closed* c = dirty(); if (!c) { washing = false; return; } c->wash = Wash::Now; b = c->buffer; bytes = c->bytes; }
        memset(b.contents, 0, bytes);
        Guard g(lock); for (Closed& c : closed) if (c.buffer == b) c.wash = Wash::Clean;
    }
} }

void spares_open() {
    budget = std::clamp<uint64_t>(ctx->device.recommendedMaxWorkingSetSize / 64, LEAST, 320 << 20); level = 1; pretended = 0; looked = 0; look(now_ns());
    dispatch_queue_t q = dispatch_queue_create("metalbutter.spares", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_UTILITY, 0));     // low priority: busy threads at normal priority slow down the way to the screen
    Guard g(lock); helper = q;
}
void spares_close() {
    dispatch_queue_t q; { Guard g(lock); q = helper; helper = nil; } if (!q) return;
    dispatch_sync(q, ^{});                                                                                                                  // the last order still uses the device
    Guard g(lock); closed.clear(); closed_bytes = 0; sizes.clear(); evicted.clear(); washing = false;
}
void spares_level(int l) { Guard g(lock); pretended = l; looked = 0; look(now_ns()); }

id<MTLBuffer> take_spare(uint64_t bytes) {
    if (bytes < SHELF_FROM) return nil;
    const bool big = bytes >= BIG; if (big && !on_render_thread()) return nil; bool clean = big; id<MTLBuffer> b = nil; dispatch_queue_t order = nil; const int64_t now = now_ns();
    { Guard g(lock);
      if (!helper) return nil;
      if (!big) {
          size_t best = closed.size(); for (size_t i = closed.size(); i-- > 0 && !clean;) if (closed[i].bytes == bytes && closed[i].wash != Wash::Now) { clean = closed[i].wash == Wash::Clean; if (clean || (best == closed.size() && bytes <= WASH_SELF)) best = i; }      // a clean one, else the newest: its memory is still in the caches
          if (best < closed.size()) { b = closed[best].buffer; closed.erase(closed.begin() + best); closed_bytes -= bytes; }
      }
      else {
          if (!find(bytes)) { if (sizes.size() >= 32) std::erase_if(sizes, [](const Size& s) { return s.stage == Stage::None; }); sizes.push_back({bytes, now, Stage::None, nil, nil}); }
          Size& s = *find(bytes); s.asked = now; if (s.stage == Stage::Ready) { b = s.buffer; s.buffer = nil; s.stage = Stage::None; }
          if (s.stage == Stage::None && room_for(bytes)) { s.stage = Stage::Making; order = helper; }
      } }
    if (order) dispatch_async(order, ^{ make(bytes); });
    (big ? b ? counts.spare_hits : counts.spare_misses : b ? counts.shelf_hits : counts.shelf_misses)++;
    if (b && !clean) memset(b.contents, 0, bytes);
    return b;
}
bool on_helper(dispatch_block_t work) {
    dispatch_queue_t q; { Guard g(lock); q = helper; } if (!q) return false;
    dispatch_async(q, ^{ @autoreleasepool { work(); } }); return true;
}
void end_on_helper(std::vector<MF_REF id>& bodies) {
    if (bodies.empty()) return;
    auto* all = new std::vector<MF_REF id>; all->swap(bodies); dispatch_block_t end = ^{ for (MF_REF id x : *all) drop(x); delete all; }; if (!on_helper(end)) end();
}
bool shelve(id<MTLBuffer> buffer, uint64_t bytes) {
    if (bytes < SHELF_FROM || bytes >= BIG) return false;
    Guard g(lock); if (!helper || bytes > for_closed()) return false;
    closed.push_back({bytes, now_ns(), buffer, Wash::Dirty}); closed_bytes += bytes; return true;
}
bool spares_tidy(id<MTLResidencySet> everything, std::vector<id>& leaving) {
    const int64_t now = now_ns(); bool changed = false; Guard g(lock); look(now);
    for (Size& s : sizes)
        if (s.stage == Stage::Made) { [everything addAllocation:s.buffer]; leaving.push_back(s.own); s.own = nil; s.stage = Stage::Ready; changed = true; }      // 1.5 us: its pages are ready. Its own set holds them until this frame is done
    room_for(0);
    while (!closed.empty() && (closed_bytes > for_closed() || now - closed.front().since > KEEP_NS)) { evicted.push_back(closed.front().buffer); closed_bytes -= closed.front().bytes; closed.pop_front(); }
    leaving.insert(leaving.end(), evicted.begin(), evicted.end()); evicted.clear();
    if (!washing && dirty()) { washing = true; dispatch_async(helper, ^{ wash(); }); }
    return changed;
}
}
