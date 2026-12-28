// memory.mm: buffers, textures, views, samplers and queries, what the GPU may touch (residency), and freeing at the right moment.
//
// Metal 4 keeps nothing alive and watches nothing. Three rules do it instead:
//  1. What the game makes waits in `newcomers` until collect(), the first step of mf_submit. Nothing can use it earlier, and one commit for all of them saves about 5 us each.
//  2. A residency set that frames have used prepares every new page when it is committed, on the thread that commits: 64 MB cost 1.1 ms. A set that is new to the queue costs 5 to 20 us at any size.
//     So more than 128 KB of newcomers get a set of their own, and the GPU prepares the pages when it starts their first frame. If that frame has no work for the GPU, nobody does: 64 MB would cost 1.8 ms later.
//     So when the frame is done the helper thread makes sure of it, and only then they move into the main set.
//  3. What is released dies in collect(), when the frame that was being recorded at that moment is done. The helper thread drops the last reference: that costs up to 5 us per MB.
// Buffers that nobody uses at the moment are in spares.mm.
#include "spares.h"
#include <algorithm>
#include <deque>
#include <malloc/malloc.h>
#include <memory>
#include <pthread.h>
#include <unordered_map>

namespace mf {
struct Dead { uint64_t frame; Object* object; MF_REF id metal; };                     // either an object of the game or something from retire()
struct Pages { id<MTLResidencySet> own; std::atomic<bool> ready{false}; };             // from the helper thread: a second set for the same objects that keeps their pages ready
struct Arrivals { uint64_t frame; id<MTLResidencySet> set; std::shared_ptr<Pages> pages; };      // frame: the first one that uses the set. pages: none until that frame is done
struct Block { uint64_t frame, address; uint8_t* contents; id<MTLBuffer> buffer; };
struct TexelView { uint64_t offset, bytes; uint32_t format; id<MTLTexture> texture; };
using TexelViews = std::vector<TexelView>;
enum class State : uint8_t { Live, Released, Gone };
struct Known { Kind kind; State state; };

constexpr uint64_t LITTLE = 128 << 10;                                                // of news in one frame. More of it gets an extra set, which costs the render thread about 60 us in all at any size. In the main set 256 KB cost as much, 2 MB 200 us
constexpr uint64_t OWN_WORK = 2 << 20;                                                // from here on another thread prepares its new objects itself
constexpr uint64_t BLOCK = 1 << 20;
constexpr size_t MOST_SETS = 12;                                                      // a queue takes 32, and other packages attach some of their own
constexpr uint64_t PATIENCE = 12;                                                     // frames that we wait for the helper thread. A busy Mac may not let it run for a while, and nothing can die meanwhile
constexpr size_t DEATHS = 64;                                                         // so many objects may die per frame, and a 128th of those that wait, so that they cannot pile up. Most of the cost is inside the commit of the set, so a look at the clock would come too early
constexpr size_t GRAVES = 50'000;

Counts counts;
static FairLock gate;                                                                 // guards everything from here to `graves`
static id<MTLResidencySet> everything;
static std::vector<MF_REF id<MTLAllocation>> newcomers; static uint64_t new_bytes;
static std::vector<Arrivals> arrivals, emptied;                                       // emptied: detached from the queue, but frames up to this one may still count on them
static std::deque<Dead> dead;                                                         // sorted by frame
static std::vector<MF_REF id> bodies;                                                 // the last reference to each, for the helper thread
static uint64_t collected;                                                            // the frame whose collect() has run
static std::unordered_map<Object*, Known> known; static std::deque<Object*> graves;   // only with MF_OPEN_CHECKS
static bool checks, at_once;                                                          // at_once: nothing waits in `newcomers`

static std::atomic<pthread_t> render_thread; bool on_render_thread() { return pthread_equal(pthread_self(), render_thread); }
static uint64_t ticks_per_second; static uint32_t largest;                            // of a timestamp, side of a texture
static std::vector<Block> blocks; static size_t block; static uint64_t used;          // native frame memory, render thread only
static uint64_t full_from = UINT64_MAX;                                               // from this frame on there is none, to try out what happens then. See frame_memory_full

// ---------- residency ----------
id<MTLResidencySet> new_set(NSString* name, NSUInteger room) {
    NSError* e = nil; MTLResidencySetDescriptor* d = [MTLResidencySetDescriptor new]; d.label = name; d.initialCapacity = room;
    id<MTLResidencySet> s = [ctx->device newResidencySetWithDescriptor:d error:&e]; if (!s) fail(MF_ERR_METAL, e, "residency set"); return s;
}
id<MTLResidencySet> wire(NSArray<id<MTLAllocation>>* what) { id<MTLResidencySet> s = new_set(@"metalbutter spare", what.count); for (id<MTLAllocation> x in what) [s addAllocation:x]; [s commit]; [s requestResidency]; return s; }
// The first frame of these arrivals is done: the helper thread makes sure that their pages are ready. We stop waiting for it after a while, mostly the GPU has done it anyway
static void prepare(Arrivals& a) {
    auto p = a.pages = std::make_shared<Pages>(); NSArray<id<MTLAllocation>>* all = a.set.allAllocations; if (!on_helper(^{ p->own = wire(all); p->ready = true; })) p->ready = true;
}
static bool ready(const Arrivals& a) { return a.pages && (a.pages->ready || a.frame + PATIENCE < frame_recording()); }
static void commit() { [everything commit]; counts.commits++; }

// The next command buffer may use them. gate is held. True = they are in the main set and the caller must commit it
static bool let_in(const MF_REF id<MTLAllocation>* what, size_t n, uint64_t bytes) {
    if (bytes > LITTLE && arrivals.size() < MOST_SETS && on_render_thread()) if (id<MTLResidencySet> s = new_set(@"metalbutter arrivals", n)) {
        for (size_t i = 0; i < n; i++) [s addAllocation:what[i]];
        [s commit]; [ctx->queue addResidencySet:s]; arrivals.push_back({frame_recording(), s, nullptr}); counts.sets++; return false;
    }
    for (size_t i = 0; i < n; i++) [everything addAllocation:what[i]];
    return true;
}
void make_resident(id<MTLAllocation> what) {
    NS_VALID_UNTIL_END_OF_SCOPE id<MTLResidencySet> own = nil; uint64_t bytes = what.allocatedSize;           // it must not end before the main set holds the pages
    if (bytes > LITTLE && !on_render_thread()) { own = wire(@[what]); bytes = 0; }      // another thread prepares the pages itself. Nobody waits for the lock meanwhile, and the next frame does not either
    MF_REF id<MTLAllocation> one = what; Guard g(gate); if (let_in(&one, 1, bytes)) commit();
}
void end_residency(id<MTLAllocation> what) {
    Guard g(gate); if ([everything containsAllocation:what]) { [everything removeAllocation:what]; commit(); }
    for (Arrivals& a : arrivals) if ([a.set containsAllocation:what]) { [a.set removeAllocation:what]; [a.set commit]; }
}
// For objects of the game. While a frame is being decoded, that is between collect() and the end of mf_submit, native packages may make objects that this very frame uses: they cannot wait.
// A big one made by another thread is prepared there and now, or the next frame would wait for it: 10 ms for 256 MB, 29 ms for 1,200 MB (found by package terrain with its growing tables)
static void welcome(id<MTLAllocation> what, uint64_t bytes) {
    if (bytes <= OWN_WORK || on_render_thread()) { Guard g(gate); if (!at_once && collected != frame_recording()) { newcomers.push_back(what); new_bytes += bytes; return; } }
    make_resident(what);
}

// ---------- checks ----------
static const char* name(Kind k) {
    switch (k) { case Kind::Buffer: return "buffer"; case Kind::Texture: return "texture"; case Kind::View: return "texture view"; case Kind::Sampler: return "sampler"; case Kind::Queries: return "query pool"; case Kind::Pipeline: return "pipeline"; }
    return "dead object";
}
static mf_status complain(mf_status code, const char* who, const std::string& what) { log_line("%s: %s", who, what.c_str()); return fail(code, "%s: %s", who, what.c_str()); }
// Is this a living object of ours? gate is held. Without MF_OPEN_CHECKS only the kind is compared
static mf_status examine(mf_handle h, const char* who, const Kind* wanted) {
    Object* o = as<Object>(h); if (!o) return fail(MF_ERR_ARGUMENT, "%s: no %s given", who, wanted ? name(*wanted) : "object");
    if (checks) {
        auto k = known.find(o); char number[32]; snprintf(number, sizeof number, "0x%llx", h);
        if (k == known.end()) {                                                       // pipelines are made by package shader, so we meet them here for the first time
            if (h % 16 || malloc_size(o) < sizeof(Pipeline) || o->kind != Kind::Pipeline) return complain(MF_ERR_ARGUMENT, who, std::string(number) + " is not a handle of this library");
            k = known.insert({o, {Kind::Pipeline, State::Live}}).first;
        }
        if (k->second.state != State::Live) return complain(MF_ERR_STATE, who, std::string("the ") + name(k->second.kind) + " " + number + " has been released before");
    }
    if (wanted && o->kind != *wanted) return complain(MF_ERR_ARGUMENT, who, std::string("this is a ") + name(o->kind) + ", not a " + name(*wanted));
    return MF_OK;
}
static void enrol(Object* o) { if (checks) { Guard g(gate); known[o] = {o->kind, State::Live}; } }
static void erase(Object* o, Kind k) {
    switch (k) {
        case Kind::Buffer: delete (Buffer*)o; break; case Kind::Texture: delete (Texture*)o; break; case Kind::View: delete (View*)o; break;
        case Kind::Sampler: delete (Sampler*)o; break; case Kind::Queries: delete (Queries*)o; break; case Kind::Pipeline: delete (Pipeline*)o; break;
    }
}
// The end of the struct itself. With checks its memory stays readable for the next 50,000 deaths and its kind is none, so that the decoder too can recognise a handle that is used after its release
static void bury(Object* o) {
    counts.freed++; if (!checks) return erase(o, o->kind);
    known[o] = {o->kind, State::Gone}; o->kind = (Kind)0; graves.push_back(o);
    if (graves.size() > GRAVES) { Object* old = graves.front(); graves.pop_front(); auto k = known.find(old); erase(old, k->second.kind); known.erase(k); }
}

// ---------- the end of objects. gate is held. True = the main set has changed ----------
static void part(id x) { if (x) bodies.push_back(x); }
static bool let_go(Texture* t) { if (t->users.fetch_sub(1) != 1) return false; [everything removeAllocation:t->mtl]; part(t->mtl); t->mtl = nil; bury(t); return true; }
static bool destroy(Object* o) {
    bool changed = false;
    switch (o->kind) {
        case Kind::Texture: return let_go((Texture*)o);                               // its views keep it alive
        case Kind::Buffer: {
            Buffer* b = (Buffer*)o; if (TexelViews* v = (TexelViews*)b->texels) { for (TexelView& t : *v) { keep(t.texture); part(t.texture); } delete v; b->texels = nullptr; }
            if (shelve(b->mtl, b->bytes)) drop(b->mtl); else { [everything removeAllocation:b->mtl]; part(b->mtl); changed = true; } b->mtl = nil; break; }
        case Kind::View: { View* v = (View*)o; part(v->mtl); v->mtl = nil; changed = let_go(v->texture); v->texture = nullptr; break; }
        case Kind::Sampler: { Sampler* s = (Sampler*)o; part(s->mtl); s->mtl = nil; break; }
        case Kind::Queries: { Queries* q = (Queries*)o; part(q->heap); q->heap = nil; delete[] q->frame; q->frame = nullptr; break; }
        case Kind::Pipeline: { Pipeline* p = (Pipeline*)o; for (id x : {(id)p->mtl, (id)p->terrain, (id)p->depth, (id)p->descriptor}) part(x); p->mtl = p->terrain = nil; p->depth = nil; p->descriptor = nil; break; }
    }
    bury(o); return changed;
}
static bool put_down(id what) {                                                       // the end of something from retire()
    bool changed = [what conformsToProtocol:@protocol(MTLAllocation)] && [everything containsAllocation:what]; if (changed) [everything removeAllocation:what];
    part(what); return changed;
}
static void later(id what) { keep(what); dead.push_back({frame_recording(), nullptr, what}); }
void retire(id what) { if (!what) return; Guard g(gate); dead.push_back({frame_recording(), nullptr, what}); }

void collect(uint64_t done) { @autoreleasepool {
    const int64_t start = now_ns(); std::vector<id<MTLResidencySet>> joined; std::vector<id> leaving; bool changed = false;
    Guard g(gate); collected = frame_recording(); render_thread = pthread_self();
    std::erase_if(emptied, [&](const Arrivals& a) { if (a.frame > done) return false; keep(a.set); part(a.set); return true; });
    if (!newcomers.empty()) { changed = let_in(newcomers.data(), newcomers.size(), new_bytes); newcomers.clear(); new_bytes = 0; }
    for (Arrivals& a : arrivals) if (a.frame <= done && !a.pages) prepare(a);
    std::erase_if(arrivals, [&](const Arrivals& a) {
        if (!ready(a)) return false;
        for (id<MTLAllocation> x in a.set.allAllocations) [everything addAllocation:x];
        joined.push_back(a.set); if (a.pages->ready && a.pages->own) leaving.push_back(a.pages->own); return changed = true;
    });
    uint64_t until = done; for (const Arrivals& a : arrivals) until = std::min(until, a.frame - 1);       // whoever dies before he has moved would be put into the main set afterwards and stay there for ever
    size_t dying = std::upper_bound(dead.begin(), dead.end(), until, [](uint64_t d, const Dead& x) { return d < x.frame; }) - dead.begin();
    if (done != UINT64_MAX) dying = std::min(dying, DEATHS + dying / 128);           // the rest next time
    while (dying--) { Dead d = dead.front(); dead.pop_front(); changed |= d.object ? destroy(d.object) : put_down(d.metal); }
    changed |= spares_tidy(everything, leaving); for (id x : leaving) later(x);         // after the deaths, so that the helper clears what they left on the shelf at once
    if (changed) commit();
    for (id<MTLResidencySet> s : joined) { [ctx->queue removeResidencySet:s]; emptied.push_back({frame_recording(), s, nullptr}); }      // only now, with its contents in the main set
    end_on_helper(bodies);                                                              // only now: until the commit the set holds a reference too, and would do the work on this thread
    at_least(counts.slowest_collect, now_ns() - start);
} }

// ---------- native frame memory ----------
[[noreturn]] static void no_memory(uint64_t bytes) { log_line("no memory for %llu bytes that the frame being drawn needs", bytes); throw std::bad_alloc(); }
static Block new_block(uint64_t frame, uint64_t bytes) { @autoreleasepool {            // `contents` puts a reference into the surrounding pool, and callers may have none
    id<MTLBuffer> m = [ctx->device newBufferWithLength:bytes options:MTLResourceStorageModeShared]; if (!m) no_memory(bytes);
    m.label = @"metalbutter native frame memory"; make_resident(m); return {frame, m.gpuAddress, (uint8_t*)m.contents, m};
} }
void frame_memory_full(uint64_t from) { full_from = from; }
id<MTLBuffer> frame_buffer(uint64_t bytes, uint64_t* address, void** contents) {
    bytes = (MAX(bytes, 1ull) + 255) & ~255ull; const uint64_t frame = frame_recording(); if (frame >= full_from) no_memory(bytes);
    if (bytes > BLOCK) { Block b = new_block(frame, bytes); keep(b.buffer); retire(b.buffer); *address = b.address; *contents = b.contents; return b.buffer; }
    if (block >= blocks.size() || blocks[block].frame != frame || used + bytes > BLOCK) {
        const uint64_t done = frame_done(); block = 0; while (block < blocks.size() && blocks[block].frame > done) block++;
        if (block == blocks.size()) blocks.push_back(new_block(frame, BLOCK));
        blocks[block].frame = frame; used = 0;
    }
    Block& b = blocks[block]; *address = b.address + used; *contents = b.contents + used; used += bytes; return b.buffer;
}

// ---------- start and end ----------
mf_status memory_open() {
    render_thread = pthread_self(); everything = new_set(@"metalbutter everything", 1024); if (!everything) return MF_ERR_METAL;
    [ctx->queue addResidencySet:everything]; ticks_per_second = ctx->device.queryTimestampFrequency; largest = [ctx->device supportsFamily:MTLGPUFamilyApple10] ? 32768 : 16384;
    const char* e = getenv("METALBUTTER_PLAIN_MEMORY"); const bool plain = e && *e == '1'; checks = ctx->flags & MF_OPEN_CHECKS; at_once = checks || plain;      // plain: nothing waits and nothing is used again, to find out whether a mistake comes from here. Tests with checks send command buffers of their own, without mf_submit
    const char* f = getenv("METALBUTTER_MEMORY_FULL"); full_from = f && *f ? strtoull(f, nullptr, 10) : UINT64_MAX;                                     // the number of a frame, for trying it in the real game
    counts.~Counts(); new (&counts) Counts; collected = 0; block = 0; if (!plain) spares_open();
    return MF_OK;
}
void memory_close() {
    spares_close(); { Guard g(gate); newcomers.clear(); new_bytes = 0; for (Arrivals& a : arrivals) [ctx->queue removeResidencySet:a.set]; arrivals.clear(); emptied.clear(); }
    collect(UINT64_MAX); blocks.clear();
    if (everything) { [ctx->queue removeResidencySet:everything]; everything = nil; }
    Guard g(gate); for (Object* o : graves) erase(o, known[o].kind);
    graves.clear(); known.clear(); checks = false;
    if (shared->frame_submitted >= 10'000) log_line("memory: %llu buffers, %llu textures, %llu views made, %llu objects freed. %llu buffers came from the shelf (%llu did not), %llu big spares used (%llu missed). %llu commits, %llu extra sets. Slowest: making %.3f ms, collecting %.3f ms",      // a real game, not a test
        counts.buffers.load(), counts.textures.load(), counts.views.load(), counts.freed.load(), counts.shelf_hits.load(), counts.shelf_misses.load(), counts.spare_hits.load(), counts.spare_misses.load(), counts.commits.load(), counts.sets.load(), counts.slowest_make * 1e-6, counts.slowest_collect * 1e-6);
}
static NSString* text(const char* s) { return s ? @(s) : nil; }
static mf_status closed() { return fail(MF_ERR_STATE, "mf_open has not been called"); }
}
using namespace mf;

mf_status mf_buffer_create(uint64_t bytes, const char* label, mf_object_info* out) { @autoreleasepool {
    if (!ctx) return closed();
    if (!bytes || bytes > ctx->device.maxBufferLength) return fail(MF_ERR_ARGUMENT, "a buffer of %llu bytes is not possible, the limit is %llu", bytes, (uint64_t)ctx->device.maxBufferLength);
    const int64_t start = now_ns(); id<MTLBuffer> m = take_spare(bytes); const bool spare = m; if (!m) m = [ctx->device newBufferWithLength:bytes options:MTLResourceStorageModeShared]; if (!m) return fail(MF_ERR_METAL, "no memory for a buffer of %llu bytes", bytes);
    if (ctx->flags & MF_OPEN_LABELS) m.label = text(label);
    Buffer* b = new Buffer; b->mtl = m; keep(m); b->bytes = bytes; b->address = m.gpuAddress; b->contents = (uint8_t*)m.contents; if (!spare) welcome(m, bytes); enrol(b);
    *out = {handle(b), 0, b->address, b->contents}; counts.buffers++; at_least(counts.slowest_make, now_ns() - start); return MF_OK;
} }
mf_status mf_buffer_texels(mf_handle buffer, uint64_t offset, uint64_t bytes, uint32_t pixel_format, uint64_t* out) { @autoreleasepool {
    if (!ctx) return closed();
    const Kind kind = Kind::Buffer; Guard g(gate); if (mf_status s = examine(buffer, "texel buffer", &kind)) return s;
    Buffer* b = as<Buffer>(buffer); if (!b->texels) b->texels = new TexelViews; TexelViews& views = *(TexelViews*)b->texels;
    for (const TexelView& v : views) if (v.offset == offset && v.bytes == bytes && v.format == pixel_format) { *out = v.texture.gpuResourceID._impl; return MF_OK; }
    const uint32_t size = pixel_bytes(pixel_format); if (!size) return fail(MF_ERR_ARGUMENT, "texel buffer: Metal has no pixel format %u for it", pixel_format);
    if (bytes < size || bytes > b->bytes || offset > b->bytes - bytes || bytes / size > 1 << 28) return fail(MF_ERR_ARGUMENT, "texel buffer: %llu bytes from byte %llu do not fit into a buffer of %llu", bytes, offset, b->bytes);
    if (const uint64_t step = [ctx->device minimumTextureBufferAlignmentForPixelFormat:(MTLPixelFormat)pixel_format]; offset % step) return fail(MF_ERR_ARGUMENT, "texel buffer: byte %llu is not a multiple of %llu", offset, step);
    MTLTextureDescriptor* d = [MTLTextureDescriptor textureBufferDescriptorWithPixelFormat:(MTLPixelFormat)pixel_format width:bytes / size resourceOptions:MTLResourceStorageModeShared usage:MTLTextureUsageShaderRead];
    id<MTLTexture> t = [b->mtl newTextureWithDescriptor:d offset:offset bytesPerRow:bytes / size * size]; if (!t) return fail(MF_ERR_METAL, "Metal refused a texel buffer of format %u", pixel_format);
    if (views.size() == 256) { for (int i = 0; i < 128; i++) later(views[i].texture); views.erase(views.begin(), views.begin() + 128); }      // vanilla always takes whole buffers. Somebody else might ask for another range in every frame, for ever
    views.push_back({offset, bytes, pixel_format, t}); *out = t.gpuResourceID._impl; return MF_OK;
} }
mf_status mf_texture_create(const mf_texture_desc* desc, const char* label, mf_object_info* out) { @autoreleasepool {
    if (!ctx) return closed();
    const uint32_t w = desc->width, h = desc->height; if (!pixel_bytes(desc->pixel_format)) return fail(MF_ERR_ARGUMENT, "Metal has no pixel format %u for a texture", desc->pixel_format);
    if (!w || !h || w > largest || h > largest || (desc->cube && w != h)) return fail(MF_ERR_ARGUMENT, "a %s of %u x %u is not possible, the limit is %u", desc->cube ? "cube map" : "texture", w, h, largest);
    if (!desc->mips || desc->mips > 32u - __builtin_clz(MAX(w, h))) return fail(MF_ERR_ARGUMENT, "a texture of %u x %u cannot have %u mip levels", w, h, desc->mips);
    const int64_t start = now_ns(); MTLTextureDescriptor* d = desc->cube ? [MTLTextureDescriptor textureCubeDescriptorWithPixelFormat:(MTLPixelFormat)desc->pixel_format size:w mipmapped:NO]
                                                                         : [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:(MTLPixelFormat)desc->pixel_format width:w height:h mipmapped:NO];
    d.mipmapLevelCount = desc->mips; d.storageMode = MTLStorageModePrivate; d.usage = MTLTextureUsageShaderRead | (desc->usage & 8 ? MTLTextureUsageRenderTarget : 0);
    id<MTLTexture> m = [ctx->device newTextureWithDescriptor:d]; if (!m) return fail(MF_ERR_METAL, "no memory for a texture of %u x %u", w, h);
    if (ctx->flags & MF_OPEN_LABELS) m.label = text(label);
    Texture* t = new Texture; t->mtl = m; keep(m); t->desc = *desc; t->layers = desc->cube ? 6 : 1; welcome(m, m.allocatedSize); enrol(t);
    *out = {handle(t), m.gpuResourceID._impl, 0, nullptr}; counts.textures++; at_least(counts.slowest_make, now_ns() - start); return MF_OK;
} }
mf_status mf_view_create(mf_handle texture, uint32_t base_mip, uint32_t mips, mf_object_info* out) { @autoreleasepool {
    if (!ctx) return closed();
    const Kind kind = Kind::Texture; { Guard g(gate); if (mf_status s = examine(texture, "texture view", &kind)) return s; }
    Texture* t = as<Texture>(texture); if (!mips || mips > t->desc.mips || base_mip > t->desc.mips - mips) return fail(MF_ERR_ARGUMENT, "%u mip levels from level %u, but the texture has %u", mips, base_mip, t->desc.mips);
    id<MTLTexture> m = [t->mtl newTextureViewWithPixelFormat:t->mtl.pixelFormat textureType:t->mtl.textureType levels:NSMakeRange(base_mip, mips) slices:NSMakeRange(0, t->layers)]; if (!m) return fail(MF_ERR_METAL, "Metal refused a texture view");
    View* v = new View; v->mtl = m; keep(m); v->texture = t; t->users++; v->base_mip = base_mip; v->mips = mips; v->resource_id = m.gpuResourceID._impl; enrol(v);
    *out = {handle(v), v->resource_id, 0, nullptr}; counts.views++; return MF_OK;
} }
mf_status mf_sampler_create(const mf_sampler_desc* desc, mf_object_info* out) { @autoreleasepool {
    if (!ctx) return closed();
    MTLSamplerDescriptor* d = [MTLSamplerDescriptor new]; d.supportArgumentBuffers = YES;
    d.minFilter = desc->min_linear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest; d.magFilter = desc->mag_linear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
    d.mipFilter = desc->mip_linear ? MTLSamplerMipFilterLinear : MTLSamplerMipFilterNearest; d.maxAnisotropy = std::clamp(desc->max_anisotropy, 1u, 16u); d.lodMaxClamp = desc->max_lod;
    d.sAddressMode = desc->clamp_u ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat; d.tAddressMode = desc->clamp_v ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat;
    id<MTLSamplerState> m = [ctx->device newSamplerStateWithDescriptor:d]; if (!m) return fail(MF_ERR_METAL, "Metal refused a sampler");
    Sampler* s = new Sampler; s->mtl = m; keep(m); s->resource_id = m.gpuResourceID._impl; enrol(s); *out = {handle(s), s->resource_id, 0, nullptr}; return MF_OK;
} }
mf_status mf_queries_create(uint32_t count, mf_handle* out) { @autoreleasepool {
    if (!ctx) return closed();
    if (!count) return fail(MF_ERR_ARGUMENT, "a query pool needs at least one query");
    NSError* e = nil; MTL4CounterHeapDescriptor* d = [MTL4CounterHeapDescriptor new]; d.type = MTL4CounterHeapTypeTimestamp; d.count = count;
    id<MTL4CounterHeap> m = [ctx->device newCounterHeapWithDescriptor:d error:&e]; if (!m) return fail(MF_ERR_METAL, e, "query pool");          // Metal gives a process at most 32
    Queries* q = new Queries; q->heap = m; keep(m); q->count = count; q->frame = new std::atomic<uint64_t>[count](); enrol(q); *out = handle(q); return MF_OK;
} }
mf_status mf_queries_read(mf_handle queries, uint32_t first, uint32_t count, int64_t* out) { @autoreleasepool {
    if (!ctx) return closed();
    const Kind kind = Kind::Queries; { Guard g(gate); if (mf_status s = examine(queries, "reading queries", &kind)) return s; }
    Queries* q = as<Queries>(queries); if ((uint64_t)first + count > q->count) return fail(MF_ERR_ARGUMENT, "%u queries from query %u, but the pool has %u", count, first, q->count);
    const uint64_t done = commands_done(); auto ready = [&](uint32_t i) { uint64_t f = q->frame[first + i]; return f && f <= done; };
    for (uint32_t i = 0; i < count;) {
        uint32_t n = 0; while (i + n < count && ready(i + n)) n++;                    // Metal hands out whole ranges, and none of it may still be written
        if (!n) { out[i++] = -1; continue; }
        NSData* d = [q->heap resolveCounterRange:NSMakeRange(first + i, n)]; const auto* t = (const MTL4TimestampHeapEntry*)d.bytes;
        for (uint32_t k = 0; k < n; k++) { uint64_t v = d.length >= (k + 1) * sizeof *t ? t[k].timestamp : 0; out[i + k] = v ? (int64_t)(v / ticks_per_second * 1'000'000'000 + v % ticks_per_second * 1'000'000'000 / ticks_per_second) : -1; }
        i += n;
    }
    return MF_OK;
} }
void mf_release(mf_handle object) {
    if (!object) return; Guard g(gate); if (checks && examine(object, "releasing", nullptr)) return;
    Object* o = as<Object>(object); if (!ctx) { destroy(o); end_on_helper(bodies); return; }     // the game closes some objects after the device
    if (checks) known[o].state = State::Released;
    dead.push_back({frame_recording(), o, nil});
}
