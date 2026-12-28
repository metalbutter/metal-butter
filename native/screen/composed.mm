// composed.mm: notices that macOS puts the screen's picture together itself instead of handing our buffer to the display chips. It does so for as long as any program records or shares the screen or the game's window: a screen recorder with a
// macOS capture source, QuickTime, the screenshot tool, screen sharing in a call. The screen then shows only our normal presents, so every picture has to go the normal way until it is over.
// No public call tells a program that it is being recorded, and this file never looks at the screen itself, so it needs no permission. It asks only our own buffers whether somebody uses them (-[IOSurface isInUse]).
// Code inside the game's own process may read a buffer too, in the moment it is presented (for example an overlay). That marks the buffer in the same way and is no sign of
// macOS putting the picture together. It differs in time: such a reader waits for the picture and reads it in the moment our copy into the buffer has ended on the graphics chip, macOS reads it some milliseconds later, when
// it next builds the screen. So a find counts only if the buffer was seen free at least GRACE after that copy ended.
// The rule and its numbers: Composed in schedule.h.
#include "presenter.h"
#include <pthread.h>

namespace mf::screen {

constexpr double GRACE = .001;

Composition::Composition(const std::atomic<bool>& c, const std::atomic<bool>& t) : covered(c), on_top(t) { thread = std::thread([this] { run(); }); }
Composition::~Composition() { close(); }
void Composition::close() { if (!thread.joinable()) return; stop = true; thread.join(); forget(); }
// The layer has three buffers and hands them out in turn. The newest four are kept, so a layer that got new ones is followed without being told
void Composition::buffer(id<MTLTexture> texture, double copied) {
    IOSurface* s = (__bridge IOSurface*)texture.iosurface; if (!s || stop) return; Guard g(lock); for (Buffer& b : buffers) if (b.surface == s) { b.ready = copied > 0 ? copied : NEVER; return; }
    if (copied > 0) return; if (buffers.size() >= 4) buffers.erase(buffers.begin()); buffers.push_back({s, false, NEVER, 0});
}
void Composition::forget() { Guard g(lock); buffers.clear(); }
// With a window on top, or while the game does not fill its screen, macOS puts the picture together anyway and the on-screen copy has its own rules for that: nothing is learned then
void Composition::run() {
    pthread_setname_np("metalbutter composition");
    while (!stop) {
        { double t = now(); Guard g(lock); if (covered || on_top) rule.change(t); for (Buffer& b : buffers) { bool used = b.surface.inUse; if (!used) b.free = t; else if (!b.used) { delays[b.ready == NEVER ? 31 : std::clamp((int)((t - b.ready) * 2000), 0, 30)].fetch_add(1, std::memory_order_relaxed); if (b.free > b.ready + GRACE) { rule.read(t); reads.fetch_add(1, std::memory_order_relaxed); } else own.fetch_add(1, std::memory_order_relaxed); } b.used = used; } on = rule.look(t); }
        looks.fetch_add(1, std::memory_order_relaxed); usleep(needed ? 400 : 20000);
    }
}

} // namespace mf::screen
