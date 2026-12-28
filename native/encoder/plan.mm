// plan.mm: looks through a whole frame before the first command and decides which encoders there are and in which order they run.
//
// Every record outside of passes and every pass is one step. Without MF_OPEN_JOIN_PASSES the steps run in the order of the records, each pass and clear in its own encoder. With it:
//  * a clear waits in Texture::pending until somebody uses the picture. A pass that starts with it gets a load action, everybody else a clear just in time, and a second clear in between costs nothing
//  * a pass on the same pictures as an earlier one goes into the same encoder, if nothing that ran in between touches what it uses. What it needs from in between moves to the front (uploads for the hand and the gui)
//  * a picture is stored only if somebody in this or a later frame can still see it
// Without MF_OPEN_STRICT_BARRIERS an encoder waits only for the stages that wrote something it reads, or read something it writes. For that the plan notes per picture and per written buffer which encoders used it.
#include "decoder.h"
#include <algorithm>
#include <unordered_map>

namespace mf {
namespace {
constexpr uint32_t DRAWING = 1 << VERTEX | 1 << FRAGMENT, COMPUTING = 1 << DISPATCH | 1 << BLIT, LIMIT = 64;       // LIMIT: from the 65th encoder on nothing moves any more and everything waits for everything
constexpr uint64_t NEAR = 1 << 16;                                                                                 // two pieces of memory closer than this count as one piece

struct Read { uint64_t lo, hi; uint32_t stages; };                                                                 // addresses that a pass reads
struct Look { Texture* texture; const Pipeline* pipeline; uint32_t binding; };                                     // a picture that a pass samples
struct Seen { uint32_t read = 0, reads = 0, look = 0, looks = 0; const mf_terrain_frame* terrain = nullptr; bool unknown = false; };   // of one pass
struct Use { uint64_t write = 0, read[STAGES] = {}; uint32_t writers = 0; uint64_t readers() const { return read[0] | read[1] | read[2] | read[3]; } };   // who used it in this frame. writers: stages
struct Picture : Use { Texture* texture = nullptr; uint32_t mips = 0, holder = NONE, slot = 0; bool nothing = false; };   // holder: the encoder that has it as an attachment and has not been told yet whether to store it. nothing: its last pass said that nobody needs it
struct Block : Use { const Buffer* buffer = nullptr; };                                                            // a buffer that copies write in this frame
struct Touch { uint64_t lo, hi; uint32_t place, x0, y0, x1, y1; bool write; };                                    // what a copy uses: addresses, or a rectangle of a texture (lo = hi = the texture, place = mip and layer)

inline bool has_stencil(uint32_t format) { return format == MTLPixelFormatDepth32Float_Stencil8 || format == MTLPixelFormatStencil8; }
inline uint32_t parts(uint32_t format) { return format == MTLPixelFormatDepth32Float || format == MTLPixelFormatDepth16Unorm ? MF_CLEAR_DEPTH : format == MTLPixelFormatDepth32Float_Stencil8 ? MF_CLEAR_DEPTH | MF_CLEAR_STENCIL : format == MTLPixelFormatStencil8 ? MF_CLEAR_STENCIL : MF_CLEAR_COLOR; }
inline uint32_t wide(const Texture* t, uint32_t mip) { return MAX(1u, t->desc.width >> mip); }
inline uint32_t high(const Texture* t, uint32_t mip) { return MAX(1u, t->desc.height >> mip); }
inline bool can_wait(const Texture* t) { return t->desc.mips == 1 && t->layers == 1; }
inline uint32_t waiting(const Texture* t) { return t->pending.what & PENDING; }

// Which textures the vertex function of a pipeline reads. Metal knows it from the compiled function; asking takes about 5 µs, so only once per pipeline and only when a pass samples what an earlier pass of the frame drew
struct Stages { MTL4RenderPipelineDescriptor* descriptor; uint32_t vertex; };                                       // descriptor is held here, so its address cannot be used again and says for sure which pipeline this is. The address of a Pipeline cannot: a resource reload frees and makes all of them
std::unordered_map<const Pipeline*, Stages> stages_of;
uint32_t vertex_textures(const Pipeline* p) {
    if (stages_of.size() > 400) stages_of.clear();
    Stages& s = stages_of[p]; if (s.descriptor && s.descriptor == p->descriptor) return s.vertex;
    uint32_t found = ~0u; MTL4FunctionDescriptor* f = p->descriptor.vertexFunctionDescriptor; while ([f isKindOfClass:MTL4SpecializedFunctionDescriptor.class]) f = ((MTL4SpecializedFunctionDescriptor*)f).functionDescriptor;
    if ([f isKindOfClass:MTL4LibraryFunctionDescriptor.class]) {
        MTL4LibraryFunctionDescriptor* l = (MTL4LibraryFunctionDescriptor*)f; MTLFunctionReflection* r = l.name ? [l.library reflectionForFunctionWithName:l.name] : nil;
        if (r) { found = 0; for (id<MTLBinding> b in r.bindings) if (b.type == MTLBindingTypeTexture && b.index < 32) found |= 1u << b.index; }
    }
    s = {p->descriptor, found}; return found;
}

struct Planner {
    Plan* plan = nullptr; bool join = false, strict = false, known = false, foreign = false;                       // known, foreign: records with and without handles have been seen since mf_open
    std::vector<Seen> seen; std::vector<Read> reads; std::vector<Look> looks; std::vector<Picture> pictures; std::vector<Block> blocks; std::vector<std::vector<Touch>> touches; uint32_t lists = 0;
    Use terrain; bool guard = false; uint64_t fence = 0; uint32_t tail = NONE; uint64_t newest = 0; const Buffer* last_miss = nullptr;

    // ==================== first walk: steps, and what each pass reads ====================
    struct Piece { uint64_t lo, hi; } open[MF_MAX_UNIFORMS + MF_MAX_VERTEX_BUFFERS + 2];
    static constexpr uint32_t VERTICES = MF_MAX_UNIFORMS, INDICES = VERTICES + MF_MAX_VERTEX_BUFFERS, ARGUMENTS = INDICES + 1, PIECES = ARGUMENTS + 1;
    void put(uint32_t slot) { reads.push_back({open[slot].lo, open[slot].hi, slot < VERTICES ? DRAWING : 1u << VERTEX}); }
    inline void reading(uint32_t slot, uint64_t lo, uint64_t bytes) {
        uint64_t hi = lo + MAX(bytes, 1ull); Piece& o = open[slot]; if (lo >= o.lo && hi <= o.hi) return; if (!lo) return;
        if (o.hi && lo <= o.hi + NEAR && hi + NEAR >= o.lo) { o.lo = MIN(o.lo, lo); o.hi = MAX(o.hi, hi); return; }
        if (o.hi) put(slot); o = {lo, hi};
    }
    // p: the first record behind the begin. Returns the end of the pass, or nullptr and *bad = the record that breaks it
    const uint8_t* walk_pass(const uint8_t* p, const uint8_t* end, uint32_t& number, const uint8_t** bad) {
        Seen s; s.read = (uint32_t)reads.size(); s.look = (uint32_t)looks.size(); const uint8_t* done = nullptr; const bool look = join || !strict; *bad = nullptr;
        const Pipeline* pipeline = nullptr; Texture* bound[MF_MAX_UNIFORMS] = {}; Look last[MF_MAX_UNIFORMS] = {}; uint32_t used = 0, fresh = 0;      // used: bindings at which the pipeline samples a picture. fresh: those that changed since the last draw
        auto drawing = [&] { for (uint32_t f = fresh & used; f; f &= f - 1) { const uint32_t i = (uint32_t)__builtin_ctz(f); if (!bound[i] || (last[i].texture == bound[i] && last[i].pipeline == pipeline)) continue; last[i] = {bound[i], pipeline, i}; looks.push_back(last[i]); } fresh = 0; };
        for (; p < end; number++) {
            const mf_head& h = *(const mf_head*)p; const uint8_t* next = p + h.units * 32; if (!h.units || next > end) { *bad = p; break; }
            switch (h.op) {
                case MF_OP_PASS_END: done = next; break;
                case MF_OP_NEXT_SUBPASS: pipeline = nullptr; used = 0; break;
                case MF_OP_PIPELINE: {
                    const Pipeline* o = as<Pipeline>(((const mf_rec_pipeline*)p)->pipeline); if (o == pipeline || !look) break; pipeline = o; used = 0; fresh = ~0u;
                    if (o) for (uint32_t i = 0; i < o->desc.uniform_count; i++) if (o->desc.uniforms[i].type == MF_UNIFORM_TEXTURE) used |= 1u << (o->desc.uniforms[i].binding & 31); break;
                }
                case MF_OP_UNIFORM_BUFFER: if (look) { const mf_rec_buffer& b = *(const mf_rec_buffer*)p; reading(h.a & 15, b.address, b.bytes); } break;
                case MF_OP_VERTEX_BUFFER: if (look) { const mf_rec_buffer& b = *(const mf_rec_buffer*)p; reading(VERTICES + (h.a & 7), b.address, b.bytes); } break;
                case MF_OP_INDEX_BUFFER: if (look) { const mf_rec_buffer& b = *(const mf_rec_buffer*)p; reading(INDICES, b.address, b.bytes); } break;
                case MF_OP_UNIFORM_TEXTURE: {
                    const mf_rec_texture& t = *(const mf_rec_texture*)p; if (!look || !t.texture) break; if (!(h.a & HANDLE_IN_SPARE)) { s.unknown = true; break; }
                    uint32_t binding = h.a & 15; Object* o = as<Object>(t.spare); if (o->kind == Kind::Buffer) { const Buffer* b = (const Buffer*)o; bound[binding] = nullptr; reading(binding, b->address, b->bytes); break; }
                    bound[binding] = ((const View*)o)->texture; fresh |= 1u << binding; break;
                }
                case MF_OP_DRAW: case MF_OP_DRAW_INDEXED: if (fresh) drawing(); break;
                case MF_OP_DRAW_INDIRECT: case MF_OP_DRAW_INDEXED_INDIRECT: if (fresh) drawing(); if (look) { const mf_rec_draw_indirect& d = *(const mf_rec_draw_indirect*)p; if (!d.arguments) reading(ARGUMENTS, d.address, (uint64_t)h.a * d.stride); } break;
                case MF_OP_TERRAIN_DRAW: if (fresh) drawing(); s.terrain = (const mf_terrain_frame*)((const mf_rec_terrain*)p)->frame; break;
                case MF_OP_PUSH_CONSTANTS: case MF_OP_VIEWPORT: case MF_OP_SCISSOR: case MF_OP_TIMESTAMP: case MF_OP_DEBUG_PUSH: case MF_OP_DEBUG_POP: break;
                default: *bad = p;
            }
            if (*bad) break; p = next; if (done) { number++; break; }
        }
        for (uint32_t i = 0; i < PIECES; i++) if (open[i].hi) { put(i); open[i] = {}; }
        s.reads = (uint32_t)reads.size() - s.read; s.looks = (uint32_t)looks.size() - s.look; seen.push_back(s); return done;
    }
    mf_status walk(const uint8_t* p, uint64_t bytes) {
        uint32_t number = 0;
        for (const uint8_t* end = p + bytes; p < end;) {
            const mf_head& h = *(const mf_head*)p; const uint8_t* next = p + h.units * 32;
            if (!h.units || next > end) return fail(MF_ERR_ARGUMENT, "record %u (%s) is broken, its length is %u", number, op_name(h.op), h.units * 32);
            Step s; s.record = p; s.end = next; bool pass = false;
            switch (h.op) {
                case MF_OP_COPY_BUFFER: written(as<Buffer>(((const mf_rec_copy*)p)->dst)); break;
                case MF_OP_TEXTURE_TO_BUFFER: written(as<Buffer>(((const mf_rec_image*)p)->buffer)); break;
                case MF_OP_CLEAR: case MF_OP_BUFFER_TO_TEXTURE: case MF_OP_COPY_TEXTURE: case MF_OP_SURFACE_BLIT: case MF_OP_TERRAIN_UPDATE: case MF_OP_TIMESTAMP: case MF_OP_DEBUG_PUSH: case MF_OP_DEBUG_POP: break;
                case MF_OP_PASS_BEGIN: {
                    number++; pass = true; const uint8_t* bad; s.end = walk_pass(next, end, number, &bad); if (s.end) break;
                    s.end = bad ? bad : end; plan->steps.push_back(s); if (!bad) return fail(MF_ERR_STATE, "the last pass was not closed, %u records", number);
                    const mf_head& b = *(const mf_head*)bad; return fail(MF_ERR_ARGUMENT, "record %u (%s) %s", number, op_name(b.op), !b.units || bad + b.units * 32 > end ? "is broken" : "cannot be inside a pass");
                }
                case MF_OP_PASS_END: case MF_OP_NEXT_SUBPASS: case MF_OP_PIPELINE: case MF_OP_UNIFORM_BUFFER: case MF_OP_UNIFORM_TEXTURE: case MF_OP_PUSH_CONSTANTS: case MF_OP_VERTEX_BUFFER: case MF_OP_INDEX_BUFFER: case MF_OP_VIEWPORT: case MF_OP_SCISSOR:
                case MF_OP_DRAW: case MF_OP_DRAW_INDEXED: case MF_OP_DRAW_INDIRECT: case MF_OP_DRAW_INDEXED_INDIRECT: case MF_OP_TERRAIN_DRAW: return fail(MF_ERR_STATE, "record %u (%s) is outside of a pass", number, op_name(h.op));
                default: return fail(MF_ERR_ARGUMENT, "record %u is unknown (%u)", number, h.op);
            }
            if (!pass) { number++; seen.push_back({}); }
            plan->steps.push_back(s); p = s.end;
        }
        return MF_OK;
    }

    // ==================== notes ====================
    std::vector<Group>& groups() { return plan->groups; }
    static uint64_t bit(uint32_t g) { return g < LIMIT ? 1ull << g : 0; }
    uint32_t latest(uint64_t set) { uint32_t best = NONE; for (; set; set &= set - 1) { uint32_t g = (uint32_t)__builtin_ctzll(set); if (best == NONE || groups()[g].key > groups()[best].key) best = g; } return best; }
    void written(const Buffer* b) { if (!blocks.empty() && blocks.back().buffer == b) return; for (Block& x : blocks) if (x.buffer == b) return; blocks.emplace_back(); blocks.back().buffer = b; }
    Block* block(const Buffer* b) { if (b == last_miss) return nullptr; for (Block& x : blocks) if (x.buffer == b) return &x; last_miss = b; return nullptr; }
    uint32_t note(Texture* t) {
        uint32_t i = t->pending.what >> INDEX_SHIFT; if (i < pictures.size() && pictures[i].texture == t) return i;
        i = (uint32_t)pictures.size(); pictures.emplace_back(); pictures[i].texture = t; t->pending.what = (t->pending.what & ((1 << INDEX_SHIFT) - 1)) | i << INDEX_SHIFT; return i;
    }
    // g waits with the stages `mine` for the stages `theirs` of the groups in the set
    void depend(uint32_t g, uint64_t set, uint32_t theirs, uint32_t mine) {
        Group& n = groups()[g]; set &= ~bit(g); if (!set) return; n.behind |= set;
        for (uint32_t t = 0; t < STAGES; t++) if (theirs >> t & 1) for (uint32_t m = 0; m < STAGES; m++) if (mine >> m & 1) n.need[t][m] |= set;
    }
    void read(Use& u, uint32_t g, uint32_t mine) { depend(g, u.write, u.writers, mine); for (uint32_t m = 0; m < STAGES; m++) if (mine >> m & 1) u.read[m] |= bit(g); }
    void write(Use& u, uint32_t g, uint32_t mine, bool past_writers = false) {                                      // past_writers: they wrote another mip level
        if (!past_writers) depend(g, u.write, u.writers, mine); for (uint32_t t = 0; t < STAGES; t++) if (u.read[t]) depend(g, u.read[t], 1 << t, mine);
        u.write |= bit(g); u.writers |= mine;
    }
    // Somebody still needs what the last pass left in this picture
    void keep_contents(Picture& p) { if (p.holder != NONE && !p.nothing) groups()[p.holder].targets[p.slot].store = true; }

    // ==================== groups ====================
    uint32_t make(Do kind, uint64_t key) {
        uint32_t g = (uint32_t)groups().size(); groups().emplace_back(); Group& n = groups()[g]; n.kind = kind; n.key = key; n.behind = fence & ~bit(g); n.all = guard; if (kind == Do::Copies) { n.notes = lists++; if (touches.size() < lists) touches.emplace_back(); touches[n.notes].clear(); }
        if (tail == NONE || key > groups()[tail].key) { tail = g; newest = key; } return g;
    }
    static constexpr uint64_t START = 1ull << 62, GAP = 1ull << 40;
    uint64_t at_end() const { return tail == NONE ? START : newest + GAP; }
    // A free key right behind or right in front of a group. 0 = there is no room
    uint64_t behind(uint32_t g) { uint64_t k = groups()[g].key, n = ~0ull; for (const Group& x : groups()) if (x.key > k && x.key < n) n = x.key; return n == ~0ull ? k + GAP : n - k < 2 ? 0 : k + (n - k) / 2; }
    uint64_t before(uint32_t g) { uint64_t k = groups()[g].key, n = 0; for (const Group& x : groups()) if (x.key < k && x.key > n) n = x.key; return !n ? k - GAP : k - n < 2 ? 0 : n + (k - n) / 2; }
    bool moving() const { return join && groups_small(); }
    bool groups_small() const { return plan->groups.size() < LIMIT; }
    Step& add(uint32_t g, uint32_t step) { Group& n = groups()[g]; if (n.last == NONE) n.first = step; else plan->steps[n.last].next = step; n.last = step; return plan->steps[step]; }
    uint32_t extra_step() { plan->steps.emplace_back(); Step& s = plan->steps.back(); s.record = s.end = nullptr; return (uint32_t)plan->steps.size() - 1; }

    // ==================== clears ====================
    uint32_t clear_group(const Clear& c, uint32_t step) {
        uint32_t g = make(Do::Clear, at_end()); plan->clears.push_back(c); add(g, step).clear = (uint32_t)plan->clears.size() - 1;
        for (Texture* t : {c.color, c.depth}) if (t) {
            Picture& p = pictures[note(t)]; if (t == c.depth && parts(t->desc.pixel_format) & ~c.what) keep_contents(p);     // the other half of a depth and stencil picture stays
            write(p, g, 1 << FRAGMENT); p.mips = ~0u; p.holder = NONE; p.nothing = false; t->pending.what &= ~(PENDING | PENDING << HOLDS_SHIFT);
        }
        return g;
    }
    // The clear that waits for this texture has to happen now
    void carry_out(Texture* t) {
        uint32_t what = waiting(t); if (!what) return; const PendingClear& w = t->pending; bool color = what & MF_CLEAR_COLOR; Clear c = {color ? t : nullptr, color ? nullptr : t, what, {w.rgba[0], w.rgba[1], w.rgba[2], w.rgba[3]}, w.depth, w.stencil};
        clear_group(c, extra_step()); t->pending.what |= what << HOLDS_SHIFT;
    }
    void wait_with(Texture* t, uint32_t what, const mf_rec_clear& c) {
        note(t); what &= parts(t->desc.pixel_format); if (!what) return; PendingClear& w = t->pending; uint32_t holds = w.what >> HOLDS_SHIFT & PENDING;
        bool same = (!(what & MF_CLEAR_COLOR) || !memcmp(w.rgba, c.rgba, 16)) && (!(what & MF_CLEAR_DEPTH) || !memcmp(&w.depth, &c.depth_value, 4)) && (!(what & MF_CLEAR_STENCIL) || w.stencil == c.stencil_value);
        if (known && !foreign && (holds & what) == what && same) return;                                                                 // the water mask is cleared to the same value in every frame, and mostly nobody draws into it
        if (what & MF_CLEAR_COLOR) memcpy(w.rgba, c.rgba, 16); if (what & MF_CLEAR_DEPTH) w.depth = c.depth_value; if (what & MF_CLEAR_STENCIL) w.stencil = c.stencil_value;
        w.what = (w.what | what) & ~(what << HOLDS_SHIFT);
    }
    void clear(uint32_t step) {
        const mf_rec_clear& r = *(const mf_rec_clear*)plan->steps[step].record; Clear c = {r.head.a & MF_CLEAR_COLOR ? as<Texture>(r.color) : nullptr, r.head.a & (MF_CLEAR_DEPTH | MF_CLEAR_STENCIL) ? as<Texture>(r.depth) : nullptr, r.head.a, {r.rgba[0], r.rgba[1], r.rgba[2], r.rgba[3]}, r.depth_value, r.stencil_value};
        if (!join) { clear_group(c, step); return; }
        if (c.color && can_wait(c.color)) { wait_with(c.color, MF_CLEAR_COLOR, r); c.color = nullptr; }
        if (c.depth && can_wait(c.depth)) { wait_with(c.depth, r.head.a & (MF_CLEAR_DEPTH | MF_CLEAR_STENCIL), r); c.depth = nullptr; }
        if (c.color || c.depth) { c.what = (c.color ? MF_CLEAR_COLOR : 0) | (c.depth ? r.head.a & (MF_CLEAR_DEPTH | MF_CLEAR_STENCIL) : 0); clear_group(c, step); }
    }

    // ==================== copies ====================
    static bool meet(const Touch& a, const Touch& b) {
        if (!a.write && !b.write) return false; if (!a.hi || !b.hi) return true;                                    // hi = 0: could be anything
        if ((a.lo == a.hi) != (b.lo == b.hi)) return false; if (a.lo != a.hi) return a.lo < b.hi && b.lo < a.hi;
        return a.lo == b.lo && a.place == b.place && a.x0 < b.x1 && b.x0 < a.x1 && a.y0 < b.y1 && b.y0 < a.y1;
    }
    // Finds or makes the encoder for something that must run behind the groups in the set
    uint32_t copies_behind(uint64_t set) {
        if (!moving()) return tail != NONE && groups()[tail].kind == Do::Copies ? tail : make(Do::Copies, at_end());
        uint32_t after = latest(set | fence), best = NONE; uint64_t k = after == NONE ? 0 : groups()[after].key;
        for (uint32_t i = 0; i < groups().size(); i++) { const Group& x = groups()[i]; if (x.kind == Do::Copies && x.key >= k && (best == NONE || x.key < groups()[best].key)) best = i; }
        if (best != NONE) return best; if (tail == NONE) return make(Do::Copies, START); if (after != NONE) { uint64_t n = behind(after); return make(Do::Copies, n ? n : at_end()); }
        uint64_t lowest = ~0ull; for (const Group& x : groups()) lowest = MIN(lowest, x.key); return make(Do::Copies, lowest - GAP);
    }
    // Two copies in one encoder run at the same time unless they are told to wait
    void in_order(Step& s, uint32_t g, const Touch* t, uint32_t count) {
        std::vector<Touch>& list = touches[groups()[g].notes]; bool wait = strict ? !list.empty() : list.size() > 30; for (uint32_t i = 0; i < count && !wait; i++) for (const Touch& x : list) if (meet(x, t[i])) { wait = true; break; }
        if (wait) { s.wait = true; list.clear(); } list.insert(list.end(), t, t + count);
    }
    static Touch bytes(const Buffer* b, uint64_t offset, uint64_t size, bool write) { return {b->address + offset, b->address + offset + size, 0, 0, 0, 0, 0, write}; }
    static Touch rectangle(const Texture* t, uint32_t mip, uint32_t layer, uint32_t x, uint32_t y, uint32_t w, uint32_t h, bool write) { return {(uint64_t)t, (uint64_t)t, mip | layer << 8, x, y, x + w, y + h, write}; }
    void copy(uint32_t step) {
        const uint8_t* r = plan->steps[step].record; uint32_t op = ((const mf_head*)r)->op; Texture *from = nullptr, *to = nullptr; const Buffer *source = nullptr, *target = nullptr; Touch t[2]; bool whole = false;
        if (op == MF_OP_COPY_BUFFER) { const mf_rec_copy& c = *(const mf_rec_copy*)r; source = as<Buffer>(c.src); target = as<Buffer>(c.dst); t[0] = bytes(source, c.src_offset, c.bytes, false); t[1] = bytes(target, c.dst_offset, c.bytes, true); }
        else if (op == MF_OP_COPY_TEXTURE) { const mf_rec_texture_copy& c = *(const mf_rec_texture_copy*)r; from = as<Texture>(c.src); to = as<Texture>(c.dst); t[0] = rectangle(from, c.mip, 0, c.src_x, c.src_y, c.width, c.height, false); t[1] = rectangle(to, c.mip, 0, c.dst_x, c.dst_y, c.width, c.height, true); whole = !c.dst_x && !c.dst_y && c.width == to->desc.width && c.height == to->desc.height; }
        else { const mf_rec_image& i = *(const mf_rec_image*)r; const Buffer* b = as<Buffer>(i.buffer); Texture* x = as<Texture>(i.texture); bool up = op == MF_OP_BUFFER_TO_TEXTURE; uint32_t pixel = pixel_bytes(x->desc.pixel_format);
            t[0] = bytes(b, i.offset, (uint64_t)i.row_bytes * (i.height - 1) + (uint64_t)i.width * (pixel ? pixel : 16), !up); t[1] = rectangle(x, i.mip, i.layer, i.x, i.y, i.width, i.height, up); if (up) { source = b; to = x; whole = !i.x && !i.y && i.width == x->desc.width && i.height == x->desc.height; } else { from = x; target = b; } }
        if (from) { carry_out(from); keep_contents(pictures[note(from)]); }
        if (to) { if (whole && can_wait(to)) to->pending.what &= ~PENDING; else { carry_out(to); keep_contents(pictures[note(to)]); } to->pending.what &= ~(PENDING << HOLDS_SHIFT); }
        Block *in = source ? block(source) : nullptr, *out = target ? block(target) : nullptr; Picture *seen_from = from ? &pictures[note(from)] : nullptr, *drawn_to = to ? &pictures[note(to)] : nullptr; if (from && to) seen_from = &pictures[note(from)];
        uint64_t set = (in ? in->write : 0) | (out ? out->write | out->readers() : 0) | (seen_from ? seen_from->write : 0) | (drawn_to ? drawn_to->write | drawn_to->readers() : 0);
        uint32_t g = copies_behind(set); in_order(add(g, step), g, t, 2);
        if (in) read(*in, g, 1 << BLIT); if (seen_from) read(*seen_from, g, 1 << BLIT); if (out) write(*out, g, 1 << BLIT); if (drawn_to) { write(*drawn_to, g, 1 << BLIT); drawn_to->mips = ~0u; if (whole && can_wait(to)) drawn_to->holder = NONE; drawn_to->nothing = false; }
    }

    // ==================== terrain ====================
    // The terrain part reads what its frame block points to, and has lists of its own that only it uses
    template <class F> void terrain_blocks(const mf_terrain_frame* f, F each) {
        if (!f) return; const uint64_t places[] = {f->projection, f->globals, f->transform, f->fog, f->groups, f->boxes, f->faces, f->lights, f->shapes, f->sections, f->kept, f->removed};
        for (Block& b : blocks) for (uint64_t p : places) if (p >= b.buffer->address && p < b.buffer->address + b.buffer->bytes) { each(b); break; }
    }
    void terrain_update(uint32_t step) {
        const mf_terrain_frame* f = (const mf_terrain_frame*)((const mf_rec_terrain*)plan->steps[step].record)->frame; uint64_t set = terrain.write | terrain.readers(); terrain_blocks(f, [&](Block& b) { set |= b.write; });
        uint32_t g = copies_behind(set); Touch any = {0, 0, 0, 0, 0, 0, 0, true}; in_order(add(g, step), g, &any, 1); terrain_blocks(f, [&](Block& b) { read(b, g, COMPUTING); }); write(terrain, g, COMPUTING);
    }

    // ==================== passes ====================
    static bool whole(const mf_rec_pass& p, const View* v) { return !p.x && !p.y && p.width >= wide(v->texture, v->base_mip) && p.height >= high(v->texture, v->base_mip); }
    static uint32_t slot(const mf_attachment& a) { return a.slot == MF_SLOT_DEPTH ? DEPTH_TARGET : a.slot & 7; }
    // Everything that must have run before a group may move in front of another one. false = something of it cannot move
    bool collect_movers(uint64_t set, uint32_t target, uint64_t& movers, int depth) {
        for (set &= ~movers; set; set &= set - 1) {
            uint32_t g = (uint32_t)__builtin_ctzll(set); const Group& x = groups()[g]; if (x.key < groups()[target].key || movers & bit(g)) continue;
            if (g == target || depth > 4 || x.kind == Do::Mark || x.kind == Do::Copies || x.terrain) return false; movers |= bit(g); if (!collect_movers(x.behind, target, movers, depth + 1)) return false;
        }
        return true;
    }
    // The encoder that this pass can join, or NONE
    uint32_t partner(const mf_rec_pass& p, const mf_attachment* a, const Seen& s, uint64_t needs) {
        if (s.unknown || !p.head.a) return NONE; const View* main = as<View>(a[0].view); uint32_t g = pictures[note(main->texture)].holder; if (g == NONE || g >= LIMIT || groups()[g].kind != Do::Passes) return NONE;
        const Group& x = groups()[g]; uint64_t me = bit(g); uint32_t colors = 0; bool kept = false;
        for (uint32_t i = 0; i < p.head.a; i++) {
            const View* v = as<View>(a[i].view); uint32_t n = slot(a[i]); const Target& t = x.targets[n]; const Picture& c = pictures[note(v->texture)]; if (n != DEPTH_TARGET) colors |= 1 << n; needs |= c.readers();
            if (t.texture) { if (t.texture != v->texture || t.mip != v->base_mip || c.holder != g) return NONE; needs |= c.write & ~me; kept |= !whole(p, v) || (a[i].load == MF_LOAD_KEEP && !waiting(v->texture)); }
            else { if (n != DEPTH_TARGET) return NONE; needs |= c.write; const Texture* o = nullptr; for (const Target& y : x.targets) if (y.texture) { o = y.texture; if (wide(o, y.mip) != wide(v->texture, v->base_mip) || high(o, y.mip) != high(v->texture, v->base_mip)) return NONE; } }   // the depth comes in late: then nobody in this encoder or behind it may have used it
        }
        if (colors != x.colors || !kept) return NONE;                                                               // if everything is cleared, a new encoder is cheaper: the old pictures need not be stored
        if (!(p.head.a > 1 || slot(a[0]) == DEPTH_TARGET) && x.targets[DEPTH_TARGET].texture) { const Target& d = x.targets[DEPTH_TARGET]; if (wide(d.texture, d.mip) != wide(main->texture, main->base_mip) || high(d.texture, d.mip) != high(main->texture, main->base_mip)) return NONE; }
        uint64_t movers = 0; if (!collect_movers(needs | fence, g, movers, 0)) return NONE;
        while (movers) { uint32_t first = NONE; for (uint64_t m = movers; m; m &= m - 1) { uint32_t i = (uint32_t)__builtin_ctzll(m); if (first == NONE || groups()[i].key < groups()[first].key) first = i; } uint64_t k = before(g); if (!k) return NONE; groups()[first].key = k; movers &= ~bit(first); }
        tail = NONE; newest = 0; for (uint32_t i = 0; i < groups().size(); i++) if (groups()[i].key > newest) { newest = groups()[i].key; tail = i; }
        return g;
    }
    Quad& quad(uint32_t step, const Area& area) {
        Step& s = plan->steps[step]; if (s.quads && plan->quads.back().area == area) return plan->quads.back(); if (!s.quads) s.quad = (uint32_t)plan->quads.size(); s.quads++; plan->quads.emplace_back(); Quad& q = plan->quads.back(); q = {}; q.area = area; return q;
    }
    void pass(uint32_t step) {
        const mf_rec_pass& p = *(const mf_rec_pass*)plan->steps[step].record; const mf_attachment* a = (const mf_attachment*)(&p + 1); const uint32_t count = p.head.a; const Seen s = seen[step];
        // what it reads
        if (join) for (uint32_t i = 0; i < s.looks; i++) if (waiting(looks[s.look + i].texture)) carry_out(looks[s.look + i].texture);
        uint64_t needs = 0; for (uint32_t i = 0; i < s.looks; i++) needs |= pictures[note(looks[s.look + i].texture)].write;
        auto each_read = [&](auto what) { for (Block& b : blocks) { uint64_t lo = b.buffer->address, hi = lo + b.buffer->bytes; uint32_t stages = 0; for (uint32_t i = 0; i < s.reads; i++) { const Read& r = reads[s.read + i]; if (r.lo < hi && r.hi > lo) stages |= r.stages; } if (stages) what(b, stages); } };
        each_read([&](Block& b, uint32_t) { needs |= b.write; });
        if (s.terrain) { needs |= terrain.write | terrain.readers(); terrain_blocks(s.terrain, [&](Block& b) { needs |= b.write; }); }
        if (s.unknown) { foreign = true; for (uint32_t i = 0; i < pictures.size(); i++) { Texture* t = pictures[i].texture; bool mine = false; for (uint32_t k = 0; k < count; k++) mine |= as<View>(a[k].view)->texture == t; if (mine) continue; if (join) carry_out(t); keep_contents(pictures[i]); } } else if (s.looks) known = true;
        // where it runs
        uint32_t g = moving() ? partner(p, a, s, needs) : NONE; const bool fresh = g == NONE; if (fresh) g = make(Do::Passes, at_end()); add(g, step); if (s.terrain) groups()[g].terrain = true;
        // its pictures: first everything about the clears that cover them completely, then the smaller ones
        Area all = {}; if (count) { const View* v = as<View>(a[0].view); all = {0, 0, wide(v->texture, v->base_mip), high(v->texture, v->base_mip)}; } const Area part = {p.x, p.y, p.width, p.height};
        for (uint32_t i = 0; i < count; i++) {
            const View* v = as<View>(a[i].view); Texture* t = v->texture; const uint32_t n = slot(a[i]), format = t->desc.pixel_format; Picture& c = pictures[note(t)]; Group& x = groups()[g]; Target& o = x.targets[n]; const bool full = whole(p, v), first = !o.texture; const uint32_t wait = waiting(t);
            if (first) {
                o.texture = t; o.mtl = v->mtl; o.mip = v->base_mip; if (n != DEPTH_TARGET) x.colors |= 1 << n; const bool new_values = full && a[i].load == MF_LOAD_CLEAR; const PendingClear& w = t->pending;
                memcpy(o.color, new_values ? a[i].clear_color : w.rgba, 16); o.depth = new_values ? a[i].clear_depth : w.depth; o.stencil = new_values ? a[i].clear_stencil : w.stencil;
                if (full && a[i].load != MF_LOAD_KEEP) o.load = o.stencil_load = (uint8_t)a[i].load; else { if (wait & (MF_CLEAR_COLOR | MF_CLEAR_DEPTH)) o.load = MF_LOAD_CLEAR; if (wait & MF_CLEAR_STENCIL) o.stencil_load = MF_LOAD_CLEAR; }
                if (o.load == MF_LOAD_KEEP || (has_stencil(format) && o.stencil_load == MF_LOAD_KEEP) || (c.holder != NONE && v->base_mip != groups()[c.holder].targets[c.slot].mip)) keep_contents(c);
            } else if (full && a[i].load == MF_LOAD_CLEAR) { Quad& q = quad(step, all); fill(q, n, format, parts(format), a[i].clear_color, a[i].clear_depth, a[i].clear_stencil); }
            else if (wait && !(full && a[i].load == MF_LOAD_DISCARD)) { Quad& q = quad(step, all); fill(q, n, format, wait, t->pending.rgba, t->pending.depth, t->pending.stencil); }
            t->pending.what &= ~(PENDING | PENDING << HOLDS_SHIFT);
            uint32_t mip = 1u << MIN(v->base_mip, 31u); bool other = !(c.mips & mip) && c.writers == 1 << FRAGMENT && t->layers == 1; write(c, g, 1 << FRAGMENT, other); c.mips |= mip;
            c.holder = g; c.slot = n; c.nothing = full && !a[i].store; if (!join) { o.store = !c.nothing; }
        }
        for (uint32_t i = 0; i < count; i++) { const View* v = as<View>(a[i].view); if (a[i].load == MF_LOAD_CLEAR && !whole(p, v)) { uint32_t f = v->texture->desc.pixel_format; fill(quad(step, part), slot(a[i]), f, parts(f), a[i].clear_color, a[i].clear_depth, a[i].clear_stencil); } }
        // notes
        for (uint32_t i = 0; i < s.looks; i++) {
            const Look& l = looks[s.look + i]; Picture& c = pictures[note(l.texture)]; keep_contents(c); uint32_t mine = 1 << FRAGMENT; if (!strict && (c.write & ~bit(g)) && (!l.pipeline || vertex_textures(l.pipeline) >> l.binding & 1)) mine |= 1 << VERTEX; else if (strict || !c.write) mine = DRAWING; read(c, g, mine);
        }
        each_read([&](Block& b, uint32_t stages) { read(b, g, stages); });
        if (s.terrain) { terrain_blocks(s.terrain, [&](Block& b) { read(b, g, DRAWING | COMPUTING); }); write(terrain, g, DRAWING | COMPUTING); }
        if (s.unknown) { uint64_t earlier = 0; for (uint32_t i = 0; i < groups().size() && i < LIMIT; i++) earlier |= bit(i); groups()[g].all = guard = true; groups()[g].behind |= earlier & ~bit(g); fence |= earlier | bit(g); }   // guard: nobody knows what it read, so whatever comes later waits for it
    }
    static void fill(Quad& q, uint32_t n, uint32_t format, uint32_t what, const float* rgba, float depth, uint32_t stencil) {
        if (n != DEPTH_TARGET) { q.what |= 1 << n; memcpy(q.color[n], rgba, 16); return; } if (what & MF_CLEAR_DEPTH) { q.what |= QUAD_DEPTH; q.depth = depth; } if (what & MF_CLEAR_STENCIL) { q.what |= QUAD_STENCIL; q.stencil = stencil; } (void)format;
    }

    void surface(uint32_t step) {
        Texture* t = as<View>(((const mf_rec_surface*)plan->steps[step].record)->view)->texture; if (join) carry_out(t); Picture& c = pictures[note(t)]; keep_contents(c); uint32_t after = latest(c.write | fence); uint64_t k = moving() && after != NONE ? behind(after) : 0;   // as early as possible: the screen waits for it
        uint32_t g = make(Do::Surface, k ? k : at_end()); add(g, step); read(c, g, 1 << FRAGMENT);
    }
    void mark(uint32_t step) {
        if (join && ((const mf_head*)plan->steps[step].record)->op != MF_OP_TIMESTAMP) return;                       // a debug group around encoders that change their places would say something wrong. Those inside of passes stay
        uint32_t g = make(Do::Mark, at_end()); add(g, step); uint64_t earlier = 0; for (uint32_t i = 0; i < groups().size() && i < LIMIT; i++) earlier |= bit(i); groups()[g].behind = earlier & ~bit(g); fence = earlier;
    }

    // ==================== the end: order, and who waits for whom ====================
    void finish() {
        if (join) {
            if (foreign || !known) for (uint32_t i = 0; i < pictures.size(); i++) carry_out(pictures[i].texture);      // somebody else writes these records and may look at a texture without our notice
            for (Picture& p : pictures) if (p.holder != NONE && !p.nothing && (parts(p.texture->desc.pixel_format) & ~waiting(p.texture))) groups()[p.holder].targets[p.slot].store = true;
        }
        std::vector<Group>& all = groups(); std::vector<uint32_t>& order = plan->order; order.resize(all.size()); for (uint32_t i = 0; i < order.size(); i++) order[i] = i;
        std::sort(order.begin(), order.end(), [&](uint32_t x, uint32_t y) { return all[x].key < all[y].key; });
        // The first encoder waits for the whole frame before. A timestamp has no encoder, and the one for the window is missing when the window has no picture for us: nobody may rely on what they wait for
        bool started = false; for (uint32_t i = 0; i < order.size(); i++) { Group& g = all[order[i]]; g.number = i; if (strict || !started || order[i] >= LIMIT) g.all = true; started |= certain(g); }
        if (strict) return;
        // The last group of a set that has any work of this stage: corners and pixels in passes, the rest in copies, and with the terrain a pass can have everything
        auto last = [&](uint64_t set, uint32_t stage) { int n = -1; for (; set; set &= set - 1) { const Group& g = all[__builtin_ctzll(set)]; if (g.terrain || (g.kind == Do::Copies) == (stage > FRAGMENT)) n = MAX(n, (int)g.number); } return n; };
        for (Group& g : all) if (int n = last(g.need[FRAGMENT][VERTEX], FRAGMENT); n >= 0) all[order[n]].release_vertex = true;     // told by the earlier one, right behind it. Otherwise the corners would wait for every pass in between
        int covered[STAGES][STAGES]; for (auto& x : covered) for (int& y : x) y = -1;                                  // place of the last barrier for this pair of stages: 2n = in front of group n, 2n + 1 = behind it
        for (int n = 0; n < (int)order.size(); n++) {
            Group& g = all[order[n]]; if (g.kind == Do::Mark) continue; const bool sure = certain(g);
            if (g.all) { if (sure) for (auto& x : covered) for (int& y : x) y = 2 * n; }
            else for (uint32_t t = 0; t < STAGES; t++) for (uint32_t m = 0; m < STAGES; m++) if (g.need[t][m]) { int p = last(g.need[t][m], t); if (p < 0 || covered[t][m] > 2 * p) continue; g.wait[t] |= 1 << m; if (sure) covered[t][m] = 2 * n; }
            if (g.release_vertex && sure) covered[FRAGMENT][VERTEX] = 2 * n + 1;
        }
    }
    static bool certain(const Group& g) { return g.kind != Do::Mark && g.kind != Do::Surface; }

    mf_status run(Plan& to, const uint8_t* records, uint64_t size, uint32_t flags) {
        plan = &to; to.steps.clear(); to.groups.clear(); to.quads.clear(); to.clears.clear(); to.order.clear(); join = flags & MF_OPEN_JOIN_PASSES; strict = flags & MF_OPEN_STRICT_BARRIERS;
        seen.clear(); reads.clear(); looks.clear(); pictures.clear(); blocks.clear(); lists = 0; terrain = {}; guard = false; fence = 0; tail = NONE; newest = 0; last_miss = nullptr;
        mf_status status = walk(records, size); const uint32_t count = (uint32_t)to.steps.size();
        for (uint32_t i = 0; i < count; i++) switch (((const mf_head*)to.steps[i].record)->op) {
            case MF_OP_CLEAR: clear(i); break;
            case MF_OP_PASS_BEGIN: pass(i); break;
            case MF_OP_SURFACE_BLIT: surface(i); break;
            case MF_OP_TERRAIN_UPDATE: terrain_update(i); break;
            case MF_OP_TIMESTAMP: case MF_OP_DEBUG_PUSH: case MF_OP_DEBUG_POP: mark(i); break;
            default: copy(i);
        }
        finish(); return status;
    }
} planner;
}

mf_status plan_frame(Plan& plan, const uint8_t* records, uint64_t bytes, uint32_t flags) { return planner.run(plan, records, bytes, flags); }
void plan_close() { stages_of.clear(); planner = Planner(); }
}
