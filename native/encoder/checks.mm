// checks.mm: MF_OPEN_CHECKS. Reads a whole stream before anything is drawn and says in words which record is wrong and why. For tests and for hunting faults: Metal itself would only stop the program, or draw something wrong without a word.
#include "decoder.h"
#include <malloc/malloc.h>

namespace mf {
const char* op_name(uint32_t op) {
    switch (op) {
        case MF_OP_CLEAR: return "clear"; case MF_OP_COPY_BUFFER: return "copy buffer"; case MF_OP_BUFFER_TO_TEXTURE: return "buffer to texture"; case MF_OP_TEXTURE_TO_BUFFER: return "texture to buffer"; case MF_OP_COPY_TEXTURE: return "copy texture";
        case MF_OP_PASS_BEGIN: return "pass begin"; case MF_OP_SURFACE_BLIT: return "surface blit"; case MF_OP_TERRAIN_UPDATE: return "terrain update"; case MF_OP_PASS_END: return "pass end"; case MF_OP_NEXT_SUBPASS: return "next subpass";
        case MF_OP_PIPELINE: return "pipeline"; case MF_OP_UNIFORM_BUFFER: return "uniform buffer"; case MF_OP_UNIFORM_TEXTURE: return "uniform texture"; case MF_OP_PUSH_CONSTANTS: return "push constants"; case MF_OP_VERTEX_BUFFER: return "vertex buffer";
        case MF_OP_INDEX_BUFFER: return "index buffer"; case MF_OP_VIEWPORT: return "viewport"; case MF_OP_SCISSOR: return "scissor"; case MF_OP_DRAW: return "draw"; case MF_OP_DRAW_INDEXED: return "draw indexed"; case MF_OP_DRAW_INDIRECT: return "draw indirect";
        case MF_OP_DRAW_INDEXED_INDIRECT: return "draw indexed indirect"; case MF_OP_TERRAIN_DRAW: return "terrain draw"; case MF_OP_TIMESTAMP: return "timestamp"; case MF_OP_DEBUG_PUSH: return "debug push"; case MF_OP_DEBUG_POP: return "debug pop"; default: return "unknown";
    }
}
namespace {
size_t record_size(uint32_t op) {
    switch (op) {
        case MF_OP_CLEAR: return sizeof(mf_rec_clear); case MF_OP_COPY_BUFFER: return sizeof(mf_rec_copy); case MF_OP_BUFFER_TO_TEXTURE: case MF_OP_TEXTURE_TO_BUFFER: return sizeof(mf_rec_image); case MF_OP_COPY_TEXTURE: return sizeof(mf_rec_texture_copy);
        case MF_OP_PASS_BEGIN: return sizeof(mf_rec_pass); case MF_OP_SURFACE_BLIT: return sizeof(mf_rec_surface); case MF_OP_TERRAIN_UPDATE: case MF_OP_TERRAIN_DRAW: return sizeof(mf_rec_terrain); case MF_OP_PASS_END: case MF_OP_NEXT_SUBPASS: case MF_OP_DEBUG_POP: return sizeof(mf_rec_plain);
        case MF_OP_PIPELINE: return sizeof(mf_rec_pipeline); case MF_OP_UNIFORM_BUFFER: case MF_OP_PUSH_CONSTANTS: case MF_OP_VERTEX_BUFFER: case MF_OP_INDEX_BUFFER: return sizeof(mf_rec_buffer); case MF_OP_UNIFORM_TEXTURE: return sizeof(mf_rec_texture);
        case MF_OP_VIEWPORT: case MF_OP_SCISSOR: return sizeof(mf_rec_rect); case MF_OP_DRAW: case MF_OP_DRAW_INDEXED: return sizeof(mf_rec_draw); case MF_OP_DRAW_INDIRECT: case MF_OP_DRAW_INDEXED_INDIRECT: return sizeof(mf_rec_draw_indirect);
        case MF_OP_TIMESTAMP: return sizeof(mf_rec_stamp); case MF_OP_DEBUG_PUSH: return sizeof(mf_rec_text); default: return 0;
    }
}
bool everywhere(uint32_t op) { return op == MF_OP_TIMESTAMP || op == MF_OP_DEBUG_PUSH || op == MF_OP_DEBUG_POP; }
bool depth_format(uint32_t f) { return f == MTLPixelFormatDepth32Float || f == MTLPixelFormatDepth32Float_Stencil8 || f == MTLPixelFormatStencil8 || f == MTLPixelFormatDepth16Unorm; }
const char* kind_name(Kind k) { switch (k) { case Kind::Buffer: return "a buffer"; case Kind::Texture: return "a texture"; case Kind::View: return "a view"; case Kind::Sampler: return "a sampler"; case Kind::Queries: return "a query pool"; case Kind::Pipeline: return "a pipeline"; } return "no object"; }

struct Checker {
    char text[400] = ""; uint32_t number = 0, begin = 0;
    // the open pass
    bool open = false; const mf_rec_pass* pass = nullptr; const mf_attachment* a = nullptr; uint32_t formats[MF_MAX_COLORS] = {}, width = 0, height = 0, subpass = 0, groups = 0; const Pipeline* pipeline = nullptr; bool indices = false; uint64_t index_bytes = 0; uint32_t index_size = 0;

    __attribute__((format(printf, 2, 3))) bool no(const char* format, ...) { va_list l; va_start(l, format); vsnprintf(text, sizeof text, format, l); va_end(l); return false; }
    // Is this number the address of a living object of that kind? malloc_size answers 0 for everything that is not the start of a block, without touching it
    template <class T> bool is(mf_handle h, Kind kind, const char* name) {
        if (!h) return no("has no %s", name); const size_t size = h & 7 ? 0 : malloc_size((const void*)h); if (size < sizeof(Object)) return no("has 0x%llx as %s, which is no living object", h, name);
        const Object* o = as<Object>(h); if (o->kind != kind || size < sizeof(T)) return no("has %s as %s", kind_name(o->kind), name); if (!o->users.load()) return no("uses a %s that has been released", name); return true;
    }
    bool buffer(mf_handle h, uint64_t offset, uint64_t bytes, const char* name) {
        if (!is<Buffer>(h, Kind::Buffer, name)) return false; uint64_t size = as<Buffer>(h)->bytes; if (offset > size || bytes > size - offset) return no("leaves the %s: bytes %llu to %llu of %llu", name, offset, offset + bytes, size); return true;
    }
    bool rectangle(mf_handle h, uint32_t mip, uint32_t layer, uint32_t x, uint32_t y, uint32_t w, uint32_t hh, const char* name) {
        if (!is<Texture>(h, Kind::Texture, name)) return false; const Texture* t = as<Texture>(h); if (mip >= t->desc.mips || layer >= t->layers) return no("wants mip %u, layer %u of the %s, it has %u and %u", mip, layer, name, t->desc.mips, t->layers);
        uint64_t tw = MAX(1u, t->desc.width >> mip), th = MAX(1u, t->desc.height >> mip); if (!w || !hh || (uint64_t)x + w > tw || (uint64_t)y + hh > th) return no("leaves the %s: %u x %u at %u, %u of %llu x %llu", name, w, hh, x, y, tw, th); return true;
    }
    bool attachment(mf_handle texture) const { for (uint32_t i = 0; i < pass->head.a; i++) if (as<View>(a[i].view)->texture == as<Texture>(texture)) return true; return false; }

    bool outside(const uint8_t* p) {
        const mf_head& h = *(const mf_head*)p;
        switch (h.op) {
            case MF_OP_CLEAR: {
                const mf_rec_clear& c = *(const mf_rec_clear*)p; if (!(h.a & 7) || h.a > 7) return no("clears nothing or something unknown (%u)", h.a);
                if (h.a & MF_CLEAR_COLOR) { if (!is<Texture>(c.color, Kind::Texture, "colour texture")) return false; if (depth_format(as<Texture>(c.color)->desc.pixel_format)) return no("clears the colour of a depth texture"); }
                if (h.a & (MF_CLEAR_DEPTH | MF_CLEAR_STENCIL)) { if (!is<Texture>(c.depth, Kind::Texture, "depth texture")) return false; if (!depth_format(as<Texture>(c.depth)->desc.pixel_format)) return no("clears the depth of a colour texture"); }
                if (h.a & MF_CLEAR_COLOR && h.a & (MF_CLEAR_DEPTH | MF_CLEAR_STENCIL)) { const mf_texture_desc &x = as<Texture>(c.color)->desc, &y = as<Texture>(c.depth)->desc; if (x.width != y.width || x.height != y.height) return no("clears two textures of different sizes together"); }
                return true;
            }
            case MF_OP_COPY_BUFFER: {
                const mf_rec_copy& c = *(const mf_rec_copy*)p; if (!buffer(c.src, c.src_offset, c.bytes, "source buffer") || !buffer(c.dst, c.dst_offset, c.bytes, "target buffer")) return false;
                if (c.src == c.dst && c.src_offset < c.dst_offset + c.bytes && c.dst_offset < c.src_offset + c.bytes && c.bytes) return no("copies a buffer onto itself, and the two ranges overlap"); return true;
            }
            case MF_OP_BUFFER_TO_TEXTURE: case MF_OP_TEXTURE_TO_BUFFER: {
                const mf_rec_image& i = *(const mf_rec_image*)p; if (!rectangle(i.texture, i.mip, i.layer, i.x, i.y, i.width, i.height, "texture")) return false; const uint32_t pixel = pixel_bytes(as<Texture>(i.texture)->desc.pixel_format); if (!pixel) return no("copies a texture of an unknown format");
                if (i.row_bytes < i.width * pixel || i.row_bytes % pixel || i.offset % pixel) return no("has rows of %u bytes from byte %llu for %u pixels of %u bytes", i.row_bytes, i.offset, i.width, pixel); return buffer(i.buffer, i.offset, (uint64_t)i.row_bytes * (i.height - 1) + (uint64_t)i.width * pixel, "buffer");
            }
            case MF_OP_COPY_TEXTURE: {
                const mf_rec_texture_copy& c = *(const mf_rec_texture_copy*)p; if (!rectangle(c.src, c.mip, 0, c.src_x, c.src_y, c.width, c.height, "source texture") || !rectangle(c.dst, c.mip, 0, c.dst_x, c.dst_y, c.width, c.height, "target texture")) return false;
                if (as<Texture>(c.src)->desc.pixel_format != as<Texture>(c.dst)->desc.pixel_format) return no("copies between two pixel formats"); if (c.src == c.dst && c.src_x < c.dst_x + c.width && c.dst_x < c.src_x + c.width && c.src_y < c.dst_y + c.height && c.dst_y < c.src_y + c.height) return no("copies a texture onto itself, and the two parts overlap"); return true;
            }
            case MF_OP_SURFACE_BLIT: return is<View>(((const mf_rec_surface*)p)->view, Kind::View, "view");
            case MF_OP_TERRAIN_UPDATE: return terrain(p, false);
            case MF_OP_PASS_BEGIN: return start(p);
        }
        return no("is outside of a pass");
    }
    bool terrain(const uint8_t* p, bool draw) { const mf_rec_terrain& t = *(const mf_rec_terrain*)p; if (!t.frame || !t.frame_address) return no("has no mf_terrain_frame"); if (draw && t.head.a > MF_LAYER_TRANSLUCENT) return no("wants layer %u", t.head.a); return true; }
    bool start(const uint8_t* p) {
        pass = (const mf_rec_pass*)p; a = (const mf_attachment*)(pass + 1); const uint32_t count = pass->head.a; uint32_t slots = 0; bool z = false; memset(formats, 0, sizeof formats); width = height = 0;
        if (!count || count > MF_MAX_COLORS + 1) return no("has %u attachments", count); if (pass->head.units * 32 != sizeof(mf_rec_pass) + count * sizeof(mf_attachment)) return no("has %u attachments in %u bytes", count, pass->head.units * 32);
        for (uint32_t i = 0; i < count; i++) {
            if (!is<View>(a[i].view, Kind::View, "attachment")) return false; const View* v = as<View>(a[i].view); const mf_texture_desc& d = v->texture->desc; uint32_t w = MAX(1u, d.width >> v->base_mip), h = MAX(1u, d.height >> v->base_mip); if (!i) { width = w; height = h; }
            const bool is_depth = a[i].slot == MF_SLOT_DEPTH; if (!is_depth && a[i].slot >= MF_MAX_COLORS) return no("has an attachment in slot %u", a[i].slot); if (is_depth ? z : slots >> a[i].slot & 1) return no("has two attachments in slot %u", a[i].slot);
            if (is_depth != depth_format(d.pixel_format)) return no("has pixel format %u in %s", d.pixel_format, is_depth ? "the depth slot" : "a colour slot"); if (is_depth) z = true; else { slots |= 1 << a[i].slot; formats[a[i].slot] = d.pixel_format; }
            if (a[i].load > MF_LOAD_CLEAR) return no("has the unknown load action %u", a[i].load); if ((uint64_t)pass->x + pass->width > w || (uint64_t)pass->y + pass->height > h || !pass->width || !pass->height) return no("wants to draw %u x %u at %u, %u into an attachment of %u x %u", pass->width, pass->height, pass->x, pass->y, w, h);
            for (uint32_t k = 0; k < i; k++) if (as<View>(a[k].view)->texture == v->texture) return no("has one texture in two slots");
        }
        open = true; begin = number; subpass = groups = 0; pipeline = nullptr; indices = false; return true;
    }
    bool drawable(bool indexed) { if (!pipeline) return no("comes before a pipeline"); if (indexed && !indices) return no("comes before an index buffer"); return true; }
    bool inside(const uint8_t* p) {
        const mf_head& h = *(const mf_head*)p;
        switch (h.op) {
            case MF_OP_PASS_END: if (groups) return no("comes with %u open debug groups", groups); open = false; return true;
            case MF_OP_NEXT_SUBPASS: if (pass->subpasses && ++subpass >= pass->subpasses) return no("wants subpass %u, the pass has %u", subpass, pass->subpasses); pipeline = nullptr; return true;
            case MF_OP_PIPELINE: {
                mf_handle x = ((const mf_rec_pipeline*)p)->pipeline; if (!is<Pipeline>(x, Kind::Pipeline, "pipeline")) return false; pipeline = as<Pipeline>(x); if (!pipeline->mtl) return no("has a pipeline that was not built");
                for (uint32_t i = 0; i < MF_MAX_COLORS; i++) { uint32_t f = i < pipeline->desc.color_count ? pipeline->desc.colors[i].pixel_format : 0; if (f != formats[i]) return no("was built for pixel format %u in colour slot %u, the pass has %u", f, i, formats[i]); } return true;
            }
            case MF_OP_UNIFORM_BUFFER: if (h.a >= MF_MAX_UNIFORMS) return no("has binding %u", h.a); return true;
            case MF_OP_UNIFORM_TEXTURE: {
                const mf_rec_texture& t = *(const mf_rec_texture*)p; if ((h.a & ~HANDLE_IN_SPARE) >= MF_MAX_UNIFORMS) return no("has binding %u", h.a & ~HANDLE_IN_SPARE); if (!(h.a & HANDLE_IN_SPARE) || !t.texture) return true;
                if (t.spare && !(t.spare & 7) && malloc_size((const void*)t.spare) >= sizeof(Object) && as<Object>(t.spare)->kind == Kind::Buffer) return is<Buffer>(t.spare, Kind::Buffer, "texel buffer");
                if (!is<View>(t.spare, Kind::View, "view")) return false; const View* v = as<View>(t.spare); if (v->resource_id != t.texture) return no("has another resource id than its view"); if (attachment(handle(v->texture))) return no("reads a picture that this pass draws into"); return true;
            }
            case MF_OP_PUSH_CONSTANTS: if (!((const mf_rec_buffer*)p)->address) return no("has no address"); return true;
            case MF_OP_VERTEX_BUFFER: if (h.a >= MF_MAX_VERTEX_BUFFERS) return no("has slot %u", h.a); return true;
            case MF_OP_INDEX_BUFFER: { const mf_rec_buffer& b = *(const mf_rec_buffer*)p; if (h.a != 2 && h.a != 4) return no("has indices of %u bytes", h.a); if (b.address % h.a) return no("starts at 0x%llx, between two indices", b.address); indices = b.address != 0; index_bytes = b.bytes; index_size = h.a; return true; }
            case MF_OP_VIEWPORT: { const mf_rec_rect& r = *(const mf_rec_rect*)p; if (r.width <= 0 || r.height <= 0) return no("is %d x %d", r.width, r.height); return true; }
            case MF_OP_SCISSOR: { const mf_rec_rect& r = *(const mf_rec_rect*)p; if (r.x < 0 || r.y < 0 || r.width < 0 || r.height < 0 || (int64_t)r.x + r.width > width || (int64_t)r.y + r.height > height) return no("is %d x %d at %d, %d, the attachment is %u x %u", r.width, r.height, r.x, r.y, width, height); return true; }
            case MF_OP_DRAW: return drawable(false);
            case MF_OP_DRAW_INDEXED: { const mf_rec_draw& d = *(const mf_rec_draw*)p; if (!drawable(true)) return false; if (((uint64_t)d.first + h.a) * index_size > index_bytes) return no("reads indices %u to %llu of %llu", d.first, (uint64_t)d.first + h.a, index_bytes / index_size); return true; }
            case MF_OP_DRAW_INDIRECT: case MF_OP_DRAW_INDEXED_INDIRECT: {
                const mf_rec_draw_indirect& d = *(const mf_rec_draw_indirect*)p; const bool indexed = h.op == MF_OP_DRAW_INDEXED_INDIRECT; if (!drawable(indexed)) return false; if (h.a && !d.address && !d.arguments) return no("has no arguments"); if (h.a > 1 && (d.stride < (indexed ? 20 : 16) || d.stride % 4)) return no("has arguments every %u bytes", d.stride);
                if (pipeline->desc.topology == MF_TOPOLOGY_FAN && (indexed || !d.arguments)) return no("draws a triangle fan that the decoder cannot turn into triangles"); return true;
            }
            case MF_OP_TERRAIN_DRAW: return terrain(p, true) && drawable(false);
        }
        return no("cannot be inside a pass");
    }
    bool record(const uint8_t* p, uint64_t left) {
        const mf_head& h = *(const mf_head*)p; const size_t least = record_size(h.op); if (!least) return no("is unknown"); if (h.units * 32ull < least || h.units * 32ull > left) return no("is broken: %u bytes, it needs %zu and %llu are left", h.units * 32, least, left);
        if (!everywhere(h.op)) return open ? inside(p) : outside(p);
        if (h.op == MF_OP_TIMESTAMP) { mf_handle q = ((const mf_rec_stamp*)p)->queries; if (!is<Queries>(q, Kind::Queries, "query pool")) return false; if (h.a >= as<Queries>(q)->count) return no("wants query %u of %u", h.a, as<Queries>(q)->count); return true; }
        if (h.op == MF_OP_DEBUG_PUSH) { if (h.a && !((const mf_rec_text*)p)->text) return no("has no text"); if (open) groups++; return true; }
        if (open) { if (!groups) return no("closes a debug group that was not opened in this pass"); groups--; } return true;     // outside of passes the groups may span frames
    }
};
}

mf_status check_records(const uint8_t* records, uint64_t bytes, uint64_t* good) {
    Checker c; const uint8_t *p = records, *end = records + bytes;
    for (; p < end; p += ((const mf_head*)p)->units * 32, c.number++) if (!c.record(p, (uint64_t)(end - p))) { *good = (uint64_t)(p - records); const mf_head& h = *(const mf_head*)p; return fail(MF_ERR_ARGUMENT, "record %u (%s, %u) %s", c.number, op_name(h.op), h.op, c.text); }
    *good = bytes; return c.open ? fail(MF_ERR_STATE, "the pass that begins with record %u was not closed", c.begin) : MF_OK;
}
}
