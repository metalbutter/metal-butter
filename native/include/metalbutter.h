// metalbutter.h: the only border between Java and native code.
// tools/AbiGen.java reads it and writes the Java side (Abi, Native, Mtl), so nobody types an offset or a signature by hand.
// Style rules for the generator: one field, constant or function per line. Functions start with MF_API (or MF_API MF_QUICK) and end with ");" on the same line. No commas between fields.
//
// Rules for everybody
//  * One device per process. mf_open comes first, mf_close last.
//  * Unless a function says otherwise it belongs to the render thread.
//  * Functions return MF_OK or a negative MF_ERR_*; the reason in words is in mf_last_error(), per thread.
//  * An mf_handle stays valid until mf_release. mf_release is legal while the GPU still uses the object: it dies when the frame being recorded is finished.
//  * All times are nanoseconds on the clock of Java's System.nanoTime().
//  * Pointers cross the border as plain 64-bit numbers.
#ifndef METALBUTTER_H
#define METALBUTTER_H
#include <stdint.h>
#include "mf_terrain.h"
#ifdef __cplusplus
extern "C" {
#endif
#define MF_API __attribute__((visibility("default")))
#define MF_QUICK                   // returns within nanoseconds and never waits: Java may call it as a "critical" function

typedef int32_t mf_status;
typedef uint64_t mf_handle;        // 0 = none

#define MF_ABI_VERSION 1

// ---------- results ----------
#define MF_OK 0
#define MF_ERR_NO_METAL4 -1        // no GPU that can do Metal 4, or macOS too old
#define MF_ERR_ARGUMENT -2         // the caller passed something wrong
#define MF_ERR_METAL -3            // Metal refused, mf_last_error() has its text
#define MF_ERR_SHADER -4           // a shader or pipeline did not compile
#define MF_ERR_TIMEOUT -5
#define MF_ERR_GPU -6              // the GPU reported an error for a frame
#define MF_ERR_STATE -7            // right call, wrong moment
#define MF_ERR_NOT_BUILT -8        // this part does not exist yet (skeleton)
#define MF_ERR_SURFACE -9          // the window cannot take a picture now, for example minimised

// ---------- limits ----------
#define MF_FRAME_SLOTS 4           // three frames can be in work, the fourth is being recorded
#define MF_LOG_FRAMES 4096
#define MF_MAX_UNIFORMS 16         // vanilla uses at most 14 (with improved fog). The binding number is at the same time the buffer, texture and sampler index, in both stages
#define MF_BIND_PUSH 19            // buffer index of the push constants
#define MF_BIND_VERTEX 20          // buffer index of vertex buffer slot 0
#define MF_MAX_VERTEX_BUFFERS 8
#define MF_MAX_ATTRIBUTES 16
#define MF_MAX_COLORS 8

// ==================== start and end (package door) ====================
#define MF_OPEN_LABELS 1           // names on Metal objects, for traces
#define MF_OPEN_STRICT_BARRIERS 2  // everything waits for everything after each pass, copy and clear, as in vanilla
#define MF_OPEN_CHECKS 4           // check handles and records, for tests
#define MF_OPEN_JOIN_PASSES 8      // clears become load actions, passes on the same attachments become one, nothing is stored that nobody reads. Without it every pass and clear stands alone, as in vanilla

typedef struct mf_open_desc {
    const char* metallib_path;     // inside the instance folder
    const char* cache_folder;      // <instance>/metalbutter/cache, 0 = keep no pipeline archive
    uint32_t flags;                // MF_OPEN_*
    uint32_t spare;
} mf_open_desc;

typedef struct mf_device_info {
    char name[64];                 // "Apple M5 Max"
    char system[32];               // "macOS 27.3.1"
    uint64_t max_buffer_bytes;
    uint64_t working_set_bytes;
    uint32_t max_texture_size;
    uint32_t gpu_family;           // 10 = Apple10
} mf_device_info;

// ---------- memory that Java reads without a call ----------
// How the picture gets to the screen right now
#define MF_MODE_NONE 0
#define MF_MODE_MAC_SYNC 1         // normal hand-over, macOS VSync
#define MF_MODE_MAC_FREE 2         // normal hand-over, VSync off
#define MF_MODE_BEAM_SYNC 3        // on-screen copy, one whole new picture per refresh
#define MF_MODE_BEAM_FREE 4        // on-screen copy the moment a picture is finished

#define MF_FRAME_LATE 1            // missed the refresh it was made for
#define MF_FRAME_TICK 2            // contained a game tick
#define MF_FRAME_NO_PICTURE 4      // never went to the screen (loading, minimised)

// One row per frame, row number = frame % MF_LOG_FRAMES. Every field has exactly one writer, named in brackets. 0 = unknown
// mf_pace_wait empties the row of the frame that starts and sets frame, started and lead. If mf_submit finds another frame's row (pace was not called), it empties the row itself.
typedef struct mf_frame_times {
    uint64_t frame;                // [pace, else encoder]
    int64_t started;               // the game began this frame [pace]
    int64_t submitted;             // sent to the GPU [encoder]
    int64_t gpu_start;             // [encoder, commit feedback]
    int64_t gpu_end;               // [encoder, commit feedback]
    int64_t refresh;               // the refresh it was made for [screen. Before that: pace, if there is a frame limit, and then the picture must not come earlier]
    int64_t shown;                 // on screen from then on, 0 = not seen or not known (also after a pointer or window event until macOS has shown a new present: it may show none of our copies then) [screen, else door]
    int64_t lead;                  // how long before `refresh` it was allowed to start [pace]
    uint32_t mode;                 // MF_MODE_* [screen, else door]
    uint32_t flags;                // MF_FRAME_* [screen, pace: atomic or]
} mf_frame_times;

typedef struct mf_shared {
    uint64_t frame_recording;      // number of the frame that the next mf_submit sends, starts at 1 [encoder]
    uint64_t frame_submitted;      // [encoder]
    uint64_t frame_done;           // this frame and all before it are finished on the GPU [encoder]
    int64_t next_refresh;          // [screen], 0 = no refresh clock
    int64_t refresh_period;        // [screen]
    int64_t next_visible;          // when the frame being recorded will be seen, for the world clock [pace], 0 = unknown
    uint32_t mode;                 // MF_MODE_* [screen, else door]
    uint32_t gpu_error;            // 1 + error code of the first failed commit, 0 = none, or it was forgotten because everything is fine again [core: gpu_result]
    uint32_t late_frames;          // [screen]
    uint32_t terrain_missing;      // 1 = the blocks of a frame could not be drawn. Vanilla shall draw them from now on [cull]
    uint32_t log_lines;            // how many lines native code has written so far. More than last time = fetch them with mf_log_next [core]
    uint32_t spare;
    mf_frame_times log[MF_LOG_FRAMES];
} mf_shared;

MF_API MF_QUICK uint32_t mf_abi_version(void);
MF_API MF_QUICK uint64_t mf_abi_hash(void);
MF_API const char* mf_last_error(void);
// For the game's log: the next line that native code has written and nobody has fetched yet, 0 = none. Any thread, also without an open device. Valid until the next call on the same thread. Never waits
MF_API const char* mf_log_next(void);
MF_API mf_status mf_open(const mf_open_desc* desc, mf_device_info* out);
MF_API void mf_close(void);
MF_API mf_shared* mf_shared_memory(void);

// ==================== resources (package memory). Any thread ====================
typedef struct mf_object_info {
    mf_handle handle;
    uint64_t resource_id;          // what an argument table takes. 0 for buffers
    uint64_t address;              // buffers: GPU address
    void* contents;                // buffers: CPU address, always writable
} mf_object_info;

typedef struct mf_texture_desc {
    uint32_t pixel_format;         // MTLPixelFormat
    uint32_t width;
    uint32_t height;
    uint32_t mips;
    uint32_t cube;                 // 1 = cube map with six layers
    uint32_t usage;                // vanilla's GpuTexture usage bits
} mf_texture_desc;

typedef struct mf_sampler_desc {
    uint32_t min_linear;
    uint32_t mag_linear;
    uint32_t mip_linear;
    uint32_t clamp_u;              // 1 = clamp to edge, 0 = repeat
    uint32_t clamp_v;
    uint32_t max_anisotropy;
    float max_lod;
    uint32_t spare;
} mf_sampler_desc;

// Shared memory, zero filled, resident when the call returns. The caller pays about 1.1 ms for 64 MB, so big buffers belong on the helper thread.
MF_API mf_status mf_buffer_create(uint64_t bytes, const char* label, mf_object_info* out);
// A view of a buffer range as texel buffer. Lives as long as the buffer; asking again for the same range is cheap.
MF_API mf_status mf_buffer_texels(mf_handle buffer, uint64_t offset, uint64_t bytes, uint32_t pixel_format, uint64_t* out_resource_id);
MF_API mf_status mf_texture_create(const mf_texture_desc* desc, const char* label, mf_object_info* out);
// A view keeps its texture alive: release both in any order.
MF_API mf_status mf_view_create(mf_handle texture, uint32_t base_mip, uint32_t mips, mf_object_info* out);
MF_API mf_status mf_sampler_create(const mf_sampler_desc* desc, mf_object_info* out);
MF_API mf_status mf_queries_create(uint32_t count, mf_handle* out);
// Writes one time per query, -1 = not ready. Never waits.
MF_API mf_status mf_queries_read(mf_handle queries, uint32_t first, uint32_t count, int64_t* out_ns);
// Any object of any kind, pipelines included. 0 is ignored.
MF_API void mf_release(mf_handle object);

// ==================== pipelines (package shader). Any thread, several at once ====================
#define MF_TOPOLOGY_TRIANGLES 0    // vanilla's TRIANGLES, QUADS and LINES: lists with an index buffer
#define MF_TOPOLOGY_STRIP 1
#define MF_TOPOLOGY_FAN 2          // Metal has none: the decoder draws it through a small index buffer
#define MF_TOPOLOGY_LINES 3
#define MF_TOPOLOGY_LINE_STRIP 4
#define MF_TOPOLOGY_POINTS 5

#define MF_UNIFORM_BUFFER 0
#define MF_UNIFORM_TEXTURE 1       // texture and sampler
#define MF_UNIFORM_TEXELS 2        // texel buffer
#define MF_UNIFORM_INPUT 3         // input attachment, read through framebuffer fetch: nothing to bind

typedef struct mf_vertex_buffer {
    uint32_t slot;
    uint32_t stride;
    uint32_t step_rate;            // 0 = per vertex, else one step every n instances
    uint32_t spare;
} mf_vertex_buffer;

typedef struct mf_attribute {
    uint32_t slot;
    uint32_t location;
    uint32_t offset;
    uint32_t vertex_format;        // MTLVertexFormat
} mf_attribute;

typedef struct mf_uniform {
    const char* name;              // vanilla's name, so that native code can find "Projection" by name
    uint32_t binding;
    uint32_t type;                 // MF_UNIFORM_*
} mf_uniform;

typedef struct mf_color_target {
    uint32_t pixel_format;         // MTLPixelFormat, 0 = this slot does not exist in the pass
    uint32_t write_mask;           // MTLColorWriteMask
    uint32_t blend;                // 1 = blending on
    uint32_t rgb_op;               // MTLBlendOperation
    uint32_t rgb_src;              // MTLBlendFactor
    uint32_t rgb_dst;
    uint32_t alpha_op;
    uint32_t alpha_src;
    uint32_t alpha_dst;
    uint32_t spare;
} mf_color_target;

typedef struct mf_stencil_face {
    uint32_t compare;              // MTLCompareFunction
    uint32_t fail;                 // MTLStencilOperation
    uint32_t depth_fail;
    uint32_t pass;
    uint32_t read_mask;
    uint32_t write_mask;
    uint32_t reference;
    uint32_t spare;
} mf_stencil_face;

typedef struct mf_pipeline_desc {
    const char* name;
    const char* vertex_msl;        // Metal source, entry point main0
    const char* fragment_msl;      // 0 = no fragment stage
    uint32_t topology;             // MF_TOPOLOGY_*
    uint32_t wireframe;
    uint32_t cull_back;
    uint32_t depth_compare;        // MTLCompareFunction. "always" and no writing = no depth test
    uint32_t depth_write;
    float bias_constant;
    float bias_slope;
    uint32_t stencil;              // 1 = the two faces below count
    uint32_t vertex_buffer_count;
    uint32_t attribute_count;
    uint32_t uniform_count;
    uint32_t color_count;          // number of physical colour slots of the pass, also those this pipeline does not write
    mf_stencil_face front;
    mf_stencil_face back;
    mf_vertex_buffer vertex_buffers[MF_MAX_VERTEX_BUFFERS];
    mf_attribute attributes[MF_MAX_ATTRIBUTES];
    mf_uniform uniforms[MF_MAX_UNIFORMS];
    mf_color_target colors[MF_MAX_COLORS];    // position = physical colour slot
} mf_pipeline_desc;

MF_API mf_status mf_pipeline_create(const mf_pipeline_desc* desc, mf_handle* out);
// Writes the pipeline archive once, after the first full load. Slow: helper thread.
MF_API mf_status mf_pipeline_save(void);

// ==================== the command stream (package encoder) ====================
// Java writes records into one block of memory. mf_submit reads them once, in order, and sends the frame.
// A record starts with mf_head and is a multiple of 32 bytes long. Everything a record points to lies in frame memory and stays valid until the frame is done.
typedef struct mf_head {
    uint16_t op;                   // MF_OP_*
    uint16_t units;                // length of the record / 32
    uint32_t a;                    // small number, meaning depends on op
} mf_head;

// outside a pass
#define MF_OP_CLEAR 1              // mf_rec_clear, a = MF_CLEAR_* bits
#define MF_OP_COPY_BUFFER 2        // mf_rec_copy
#define MF_OP_BUFFER_TO_TEXTURE 3  // mf_rec_image
#define MF_OP_TEXTURE_TO_BUFFER 4  // mf_rec_image
#define MF_OP_COPY_TEXTURE 5       // mf_rec_texture_copy
#define MF_OP_PASS_BEGIN 6         // mf_rec_pass, a = number of mf_attachment that follow
#define MF_OP_SURFACE_BLIT 7       // mf_rec_surface: turn the picture upright and give it to the screen
#define MF_OP_TERRAIN_UPDATE 8     // mf_rec_terrain: compute work before the first pass that shows terrain
// inside a pass
#define MF_OP_PASS_END 16          // mf_rec_plain
#define MF_OP_NEXT_SUBPASS 17      // mf_rec_plain
#define MF_OP_PIPELINE 18          // mf_rec_pipeline
#define MF_OP_UNIFORM_BUFFER 19    // mf_rec_buffer, a = binding
#define MF_OP_UNIFORM_TEXTURE 20   // mf_rec_texture, a = binding
#define MF_OP_PUSH_CONSTANTS 21    // mf_rec_buffer
#define MF_OP_VERTEX_BUFFER 22     // mf_rec_buffer, a = slot
#define MF_OP_INDEX_BUFFER 23      // mf_rec_buffer, a = bytes per index
#define MF_OP_VIEWPORT 24          // mf_rec_rect
#define MF_OP_SCISSOR 25           // mf_rec_rect
#define MF_OP_DRAW 26              // mf_rec_draw, a = vertices
#define MF_OP_DRAW_INDEXED 27      // mf_rec_draw, a = indices
#define MF_OP_DRAW_INDIRECT 28     // mf_rec_draw_indirect, a = number of draws
#define MF_OP_DRAW_INDEXED_INDIRECT 29 // mf_rec_draw_indirect, a = number of draws
#define MF_OP_TERRAIN_DRAW 30      // mf_rec_terrain, a = MF_LAYER_*. Vanilla's own terrain pipeline and uniforms are already set
// everywhere
#define MF_OP_TIMESTAMP 40         // mf_rec_stamp, a = query number
#define MF_OP_DEBUG_PUSH 41        // mf_rec_text, a = bytes of text
#define MF_OP_DEBUG_POP 42         // mf_rec_plain

#define MF_CLEAR_COLOR 1
#define MF_CLEAR_DEPTH 2
#define MF_CLEAR_STENCIL 4

#define MF_LOAD_DISCARD 0
#define MF_LOAD_KEEP 1
#define MF_LOAD_CLEAR 2
#define MF_SLOT_DEPTH 255          // the depth and stencil attachment

typedef struct mf_rec_plain {
    mf_head head;
    uint64_t spare[3];
} mf_rec_plain;

typedef struct mf_rec_clear {
    mf_head head;
    mf_handle color;               // texture, all its mips
    mf_handle depth;               // texture with depth or stencil
    float rgba[4];
    float depth_value;
    uint32_t stencil_value;
    uint32_t spare[4];
} mf_rec_clear;

typedef struct mf_rec_copy {
    mf_head head;
    mf_handle src;
    uint64_t src_offset;
    mf_handle dst;
    uint64_t dst_offset;
    uint64_t bytes;
    uint64_t spare[2];
} mf_rec_copy;

typedef struct mf_rec_image {
    mf_head head;
    mf_handle buffer;
    uint64_t offset;               // first byte of the first row
    mf_handle texture;
    uint32_t row_bytes;            // from one row to the next
    uint32_t mip;
    uint32_t layer;
    uint32_t x;
    uint32_t y;
    uint32_t width;
    uint32_t height;
    uint32_t spare;
} mf_rec_image;

typedef struct mf_rec_texture_copy {
    mf_head head;
    mf_handle src;
    mf_handle dst;
    uint32_t mip;
    uint32_t src_x;
    uint32_t src_y;
    uint32_t dst_x;
    uint32_t dst_y;
    uint32_t width;
    uint32_t height;
    uint32_t spare[3];
} mf_rec_texture_copy;

typedef struct mf_attachment {
    mf_handle view;
    uint32_t slot;                 // physical colour slot, or MF_SLOT_DEPTH
    uint32_t load;                 // MF_LOAD_*
    uint32_t store;                // 1 = the contents are needed after the pass
    float clear_depth;
    uint32_t clear_stencil;
    uint32_t spare;
    float clear_color[4];
    uint32_t spare2[4];
} mf_attachment;

typedef struct mf_rec_pass {
    mf_head head;
    uint32_t x;                    // render area. MF_LOAD_CLEAR and _DISCARD count only inside it, the rest of the attachment keeps its contents (as in Vulkan, tested). Metal's load action knows no area
    uint32_t y;
    uint32_t width;
    uint32_t height;
    uint32_t subpasses;
    uint32_t spare;
} mf_rec_pass;

typedef struct mf_rec_surface {
    mf_head head;
    mf_handle view;                // the finished picture, still upside down
    uint64_t spare[2];
} mf_rec_surface;

typedef struct mf_rec_terrain {
    mf_head head;
    const mf_terrain_frame* frame;
    uint64_t frame_address;        // the same struct for the GPU
    uint64_t spare;
} mf_rec_terrain;

typedef struct mf_rec_pipeline {
    mf_head head;
    mf_handle pipeline;
    uint64_t spare[2];
} mf_rec_pipeline;

typedef struct mf_rec_buffer {
    mf_head head;
    uint64_t address;              // GPU address, 0 = nothing bound
    uint64_t bytes;                // from there to the end of the buffer or slice
    uint64_t spare;
} mf_rec_buffer;

typedef struct mf_rec_texture {
    mf_head head;
    uint64_t texture;              // resource id, 0 = nothing bound
    uint64_t sampler;              // resource id, 0 for texel buffers
    uint64_t spare;
} mf_rec_texture;

typedef struct mf_rec_rect {
    mf_head head;
    int32_t x;                     // in vanilla's rows: row 0 is the bottom of the picture. No flip here
    int32_t y;
    int32_t width;
    int32_t height;
    uint64_t spare;
} mf_rec_rect;

typedef struct mf_rec_draw {
    mf_head head;
    uint32_t instances;
    uint32_t first;                // first vertex or first index
    int32_t vertex_offset;         // added to every index
    uint32_t first_instance;
    uint64_t spare;
} mf_rec_draw;

typedef struct mf_rec_draw_indirect {
    mf_head head;
    uint64_t address;              // GPU address of the arguments
    const void* arguments;         // a copy that the CPU may read, 0 if the GPU wrote them
    uint32_t stride;
    uint32_t spare;
} mf_rec_draw_indirect;

typedef struct mf_rec_stamp {
    mf_head head;
    mf_handle queries;
    uint64_t spare[2];
} mf_rec_stamp;

typedef struct mf_rec_text {
    mf_head head;
    const char* text;              // UTF-8, no end mark
    uint64_t spare[2];
} mf_rec_text;

// Encodes all records, sends them as frame mf_shared.frame_recording and adds 1 to it. Waits only if the frame MF_FRAME_SLOTS before is not finished, which pacing prevents.
MF_API mf_status mf_submit(const void* records, uint64_t bytes);
// Waits until the GPU has finished that frame. timeout_ns -1 = forever, 0 = only look. MF_ERR_TIMEOUT if not finished, MF_ERR_STATE if it was never sent.
MF_API mf_status mf_wait_frame(uint64_t frame, int64_t timeout_ns);
// For the game's fences: back as soon as the GPU has finished the commands of that frame. Its times and errors may not be known yet: they come with Metal's report, which can be late (mf::commands_done).
// The time spent in here does not count as the frame's CPU time (mf_pace_wait).
MF_API mf_status mf_wait_commands(uint64_t frame, int64_t timeout_ns);

// ==================== terrain on the GPU (package cull) ====================
typedef struct mf_terrain_stats {
    uint64_t frame;                // the newest finished frame with terrain
    uint32_t groups_tested;
    uint32_t faces_tested;
    uint32_t faces_first;          // drawn in the first pass
    uint32_t faces_second;         // missing ones, drawn after the test
    uint32_t faces_translucent;
    uint32_t proof_missing;        // proof mode: pixels that lacked a face. Must be 0
    uint32_t proof_water;          // proof mode: difference of touched pixels between short and full translucent list. Must be 0
    uint32_t still;                // 1 = the lists were reused
} mf_terrain_stats;

MF_API mf_status mf_terrain_read(mf_terrain_stats* out);

// ==================== the window (package door: start, end and normal hand-over. Package screen: on-screen copy) ====================
#define MF_PRESENT_SYNC 0          // VSync on
#define MF_PRESENT_FREE 1          // VSync off

#define MF_EVENT_POINTER 1         // the game grabbed, released, showed, hid or moved the pointer
#define MF_EVENT_ACTIVE 2          // the game came to the front
#define MF_EVENT_FULLSCREEN 3      // full screen was entered or left
#define MF_EVENT_HIDDEN 4          // minimised or not visible

// Main thread. metal_layer: CAMetalLayer*, ns_window: NSWindow*. on_screen_copy 0 = always the normal hand-over
MF_API mf_status mf_surface_create(void* metal_layer, void* ns_window, uint32_t on_screen_copy);
MF_API mf_status mf_surface_configure(uint32_t width, uint32_t height, uint32_t present);
// After mf_submit of a frame with MF_OP_SURFACE_BLIT. Does not wait.
MF_API mf_status mf_surface_present(uint64_t frame);
// Any thread
MF_API void mf_surface_event(uint32_t event);
// Main thread, any time. Normal presents per second beside the on-screen copy. The standard is 60: programs that only see normal presents, like recorders, get an even 60 pictures per second. 0 = as few as macOS needs (20)
MF_API void mf_surface_presents(uint32_t per_second);
// Main thread, any time. 0 = never look whether macOS records or shares the screen, for good. For the case that a later macOS marks buffers in another way and the game stays on the normal way for no reason
MF_API void mf_surface_watch_capture(uint32_t on);
// For tests: the last picture that was given to the screen, BGRA, top row first. out may be 0 to ask for the size.
MF_API mf_status mf_surface_read(void* out, uint64_t bytes, uint32_t* out_width, uint32_t* out_height);
MF_API void mf_surface_destroy(void);

// ==================== when a frame starts (package pace) ====================
#define MF_START_EARLY 0           // as soon as fewer than two frames are in work, like vanilla
#define MF_START_LEARNED 1         // as late as the last second allows
#define MF_START_FIXED 2           // always fixed_lead_ns before the refresh

typedef struct mf_pace_desc {
    uint32_t start;                // MF_START_*
    uint32_t every;                // show a new picture every n-th refresh, 1 = all. 0 = choose by load
    uint32_t third_frame;          // 1 = without VSync a third frame may be in work around ticks and slow frames
    uint32_t spare;
    int64_t fixed_lead_ns;
    int64_t limit_period_ns;       // frame limit as time per frame, 0 = none
} mf_pace_desc;

MF_API mf_status mf_pace_set(const mf_pace_desc* desc);
// End of present(): waits until the next frame should start, writes mf_shared.next_visible and the new frame's `started`. next_tick_ns: when the next game tick is due, 0 = unknown
MF_API mf_status mf_pace_wait(int64_t next_tick_ns);
// How long this frame may still work on things that can wait (chunk packets, uploads). 0 = stop now
MF_API MF_QUICK int64_t mf_pace_left(void);

#ifdef __cplusplus
}
#endif
#endif
