// core.mm: errors, version check and the memory that Java reads without a call.
#include "mf_internal.h"
#include "mf_abi_hash.h"
#include <cstdarg>
#include <cstdlib>
#include <mutex>
#include <os/lock.h>

namespace mf {
Context* ctx = nullptr;
mf_shared* shared = [] { mf_shared* s = (mf_shared*)aligned_alloc(16384, (sizeof(mf_shared) + 16383) / 16384 * 16384); memset(s, 0, sizeof *s); s->frame_recording = 1; return s; }();
static thread_local char last_error[2048];

mf_status fail(mf_status code, const char* format, ...) { va_list a; va_start(a, format); vsnprintf(last_error, sizeof last_error, format, a); va_end(a); return code; }
mf_status fail(mf_status code, NSError* error, const char* what) { return fail(code, "%s: %s", what, error ? error.localizedDescription.UTF8String : "no reason given"); }
uint32_t pixel_bytes(uint32_t f) {
    switch (f) {
        case MTLPixelFormatR8Unorm: case MTLPixelFormatR8Snorm: case MTLPixelFormatR8Uint: case MTLPixelFormatR8Sint: case MTLPixelFormatStencil8: return 1;
        case MTLPixelFormatRG8Unorm: case MTLPixelFormatRG8Snorm: case MTLPixelFormatRG8Uint: case MTLPixelFormatRG8Sint: case MTLPixelFormatR16Unorm: case MTLPixelFormatR16Snorm:
        case MTLPixelFormatR16Uint: case MTLPixelFormatR16Sint: case MTLPixelFormatR16Float: case MTLPixelFormatDepth16Unorm: return 2;
        case MTLPixelFormatRGBA8Unorm: case MTLPixelFormatRGBA8Snorm: case MTLPixelFormatRGBA8Uint: case MTLPixelFormatRGBA8Sint: case MTLPixelFormatBGRA8Unorm: case MTLPixelFormatRG16Unorm: case MTLPixelFormatRG16Snorm:
        case MTLPixelFormatRG16Uint: case MTLPixelFormatRG16Sint: case MTLPixelFormatRG16Float: case MTLPixelFormatR32Uint: case MTLPixelFormatR32Sint: case MTLPixelFormatR32Float:
        case MTLPixelFormatRGB10A2Unorm: case MTLPixelFormatRGB10A2Uint: case MTLPixelFormatRG11B10Float: case MTLPixelFormatDepth32Float: case MTLPixelFormatDepth32Float_Stencil8: return 4;
        case MTLPixelFormatRGBA16Unorm: case MTLPixelFormatRGBA16Snorm: case MTLPixelFormatRGBA16Uint: case MTLPixelFormatRGBA16Sint: case MTLPixelFormatRGBA16Float:
        case MTLPixelFormatRG32Uint: case MTLPixelFormatRG32Sint: case MTLPixelFormatRG32Float: return 8;
        case MTLPixelFormatRGBA32Uint: case MTLPixelFormatRGBA32Sint: case MTLPixelFormatRGBA32Float: return 16;
        default: return 0;
    }
}
// If another program crashes the graphics chip, macOS starts the chip again for everybody: one or two of our frames fail as if they had taken too long, and all later ones are fine. That error is forgotten after FINE good frames in a row.
// Whoever crashes the chip himself twice is locked out by macOS and fails in every frame from then on, so a mistake of our own that comes back is not forgotten. No other kind of error is. See LastFailure.java for what Java makes of it.
constexpr uint32_t TOO_LONG = 1 + MTL4CommandQueueErrorTimeout, FINE = 600;
void gpu_result(NSError* error) {
    if (!error && !__atomic_load_n(&shared->gpu_error, __ATOMIC_RELAXED)) return;
    static std::mutex m; static uint32_t fine; std::lock_guard<std::mutex> g(m); const uint32_t known = __atomic_load_n(&shared->gpu_error, __ATOMIC_RELAXED); uint32_t now = known;
    if (error) { fine = 0; if (!known || known == TOO_LONG) now = 1 + (uint32_t)error.code; } else if (known == TOO_LONG && ++fine >= FINE) { fine = 0; now = 0; }
    if (now != known) __atomic_store_n(&shared->gpu_error, now, __ATOMIC_RELEASE);
}
// stderr is all that is left after a hard crash, but launchers do not keep it. So each line also waits here until Java fetches it for the game's log (Log.fetchNative).
// Metal's callbacks and the presenter write lines too: the lock is held only while one text is copied, nothing is allocated, and nobody waits for Java. If it does not come for a long time, the oldest lines are lost.
constexpr uint32_t LINES = 64, LENGTH = 1000;
static struct { os_unfair_lock lock = OS_UNFAIR_LOCK_INIT; uint32_t written = 0, fetched = 0; char text[LINES][LENGTH]; } lines;
void log_line(const char* format, ...) {
    char text[2048]; va_list a; va_start(a, format); vsnprintf(text, sizeof text, format, a); va_end(a);
    os_unfair_lock_lock(&lines.lock); strlcpy(lines.text[lines.written++ % LINES], text, LENGTH); __atomic_store_n(&shared->log_lines, lines.written, __ATOMIC_RELEASE); os_unfair_lock_unlock(&lines.lock);
    fprintf(stderr, "[metalbutter] %s\n", text);
}
}

uint32_t mf_abi_version(void) { return MF_ABI_VERSION; }
uint64_t mf_abi_hash(void) { return MF_ABI_HASH; }
const char* mf_last_error(void) { return mf::last_error; }
const char* mf_log_next(void) {
    using namespace mf; static thread_local char line[LENGTH]; bool any = true;
    os_unfair_lock_lock(&lines.lock); const uint32_t left = lines.written - lines.fetched;
    if (left > LINES) { lines.fetched = lines.written - LINES; snprintf(line, sizeof line, "%u lines are missing here, there were too many at once", left - LINES); } else if (left) strlcpy(line, lines.text[lines.fetched++ % LINES], LENGTH); else any = false;
    os_unfair_lock_unlock(&lines.lock); return any ? line : nullptr;
}
mf_shared* mf_shared_memory(void) { return mf::shared; }
