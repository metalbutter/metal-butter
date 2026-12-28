// screen.mm: the driver behind the game's window. It decides for every picture which way it takes: the on-screen copy (presenter.mm) or door's normal driver.
// The on-screen copy is only used while everything it needs is true: the game fills the screen, the screen has a fixed rate, with VSync also a tested one whose rhythm is known, and copies have been on time.
#include "presenter.h"

namespace mf::screen {

Driver::Driver(CAMetalLayer* l, NSWindow* w, SurfaceDriver* n, const Settings& s) : layer(l), window(w), normal(n), settings(s) {
    if (window) watch = std::make_unique<Watch>(window, [this] { if (composition) composition->changed(); if (auto p = presenter()) p->changed(); }, [this](bool surely) { screens_changed(surely); });
    if (watch) { composition = std::make_shared<Composition>(watch->covered, watch->on_top); auto c = composition; normal->presented = [c](id<MTLTexture> t, double copied) { c->buffer(t, copied); }; }      // the normal way's buffers are asked too: that is how the end of a recording is noticed
}
Driver::~Driver() { @autoreleasepool { if (composition) composition->close(); dismiss(); watch.reset(); std::shared_ptr<Clock> c; { Guard g(lock); c.swap(clock); } } }       // the presenter reads the watch until its thread has ended. `normal` goes last

// ---------- main thread, which is also the render thread ----------
mf_status Driver::configure(uint32_t w, uint32_t h, uint32_t present) { @autoreleasepool {
    if (w == settings.width && h == settings.height && settings.vsync == (present == MF_PRESENT_SYNC) && presenter() && !presenter()->hopeless()) { if (watch) watch->aim(); asked = present; return normal->configure(w, h, present); }     // nothing new: do not interrupt
    dismiss(); settings.width = settings.height = 0; asked = present; if (mf_status s = normal->configure(w, h, present)) return s;                       // every picture of ours is out before the normal driver touches the layer
    settings.width = w; settings.height = h; settings.vsync = present == MF_PRESENT_SYNC; if (watch) watch->aim(); build(false); return MF_OK;
} }
void Driver::dismiss() { std::shared_ptr<Presenter> p = presenter(); if (!p) return; p->close(); if (composition) composition->forget(); Guard g(lock); beam = nullptr; generation++; last_beam = false; }
Driver::Place Driver::look() const { NSScreen* s = window.screen; if (!s) return {}; return {[s.deviceDescription[@"NSScreenNumber"] unsignedIntValue], [s convertRectToBacking:s.frame].size, s.minimumRefreshInterval, s.maximumRefreshInterval}; }
void Driver::build(bool new_clock) {
    const double pretend = settings.made_up; NSScreen* s = window.screen; const Place before = place; place = look(); if (!s && !pretend) return;     // no window, or not on any screen: only the normal way
    bool fits = pretend || (place.size.width == settings.width && place.size.height == settings.height);                                  // a picture of another size would be scaled by macOS, and its rows would not be the rows of the screen
    std::shared_ptr<Clock> c; { Guard g(lock); c = clock; } if (new_clock || !c || !(before == place)) { { Guard g(lock); clock = nullptr; } c = nullptr; c = pretend ? std::make_shared<Clock>(pretend) : std::make_shared<Clock>(s); restarted = now(); }
    auto p = std::make_shared<Presenter>(layer, c, watch ? watch->covered : covered, watch ? watch->on_top : on_top, composition ? composition->on : composed, fits, normal.get(), settings, composition); if (!p->open()) { log_line("screen: no on-screen copy, %s", mf_last_error()); p = nullptr; }
    normal->buffers[0] = c->fixed ? 3 : 2;                                                                                                // see below
    hoped = now(); Guard g(lock); clock = c; beam = p;
}
// Buffers of the window's layer: on a screen without a fixed refresh rate (the MacBook's own) the on-screen copy is not used, and without VSync macOS throws away 11 to 20% of the normal way's pictures unseen if the layer has
// three buffers. With two it shows every one, 10 to 47% more per second. With VSync, and on a screen with a fixed rate, it stays three, as measured there.
// Without VSync: pictures before the first on-screen copy and in a short break of it are presented with VSync all the same, also while the window has not reached its size yet. If a program ever presents without VSync, macOS 27.3 keeps 3 to 6
// of its full-screen pictures for ever when it ends, 32 MB each at 4K. They belong to no process, and only a restart of the Mac frees them. A program that always presents with VSync leaves nothing. After 3 s without the on-screen copy the game gets what it has asked for.
// While the screen is recorded or shared it gets that at once: with VSync macOS showed 148 of 240 pictures per second then, unevenly.
void Driver::gently() {
    auto p = presenter(); const bool recorded = composition ? composition->on.load() : composed.load(); uint32_t want = settings.vsync || (p && now() < hoped + 3 && !p->hopeless() && !recorded) ? MF_PRESENT_SYNC : MF_PRESENT_FREE;
    if (want != asked && settings.width) { asked = want; normal->configure(settings.width, settings.height, want); }
}
void Driver::screens_changed(bool surely) { @autoreleasepool { if (settings.width && (surely || !(look() == place))) { dismiss(); build(true); } } }     // another screen, another rate, or the screen woke up: everything is measured anew

id<MTLTexture> Driver::target(uint64_t frame) { @autoreleasepool {
    if (frame == current) return current_texture; current = frame; feed(); auto p = presenter(); current_beam = p && on_screen(p->way()); const bool hidden = watch ? watch->covered : covered;
    // away: the picture fills the screen, but the player is in another window. The 3 s of gently() do not run then, or the first 0.6 s after the return would be presented without VSync
    const bool away = hidden && clock && clock->fixed && (settings.made_up || (place.size.width == settings.width && place.size.height == settings.height));
    if (watch) watch->lazy = !current_beam; if (composition) composition->needed = current_beam || composition->on || (!hidden && p && now() < hoped + 3); if (current_beam || away) hoped = now(); if (!current_beam) gently();
    return current_texture = current_beam ? p->target() : normal->target(frame);
} }
void Driver::before_commit(uint64_t frame) {
    auto p = presenter(); if (current_beam) return p->before_commit();
    if (last_beam && p) p->leave(now() + .1); last_beam = false; normal->before_commit(frame);                                            // a few refreshes once per change. Without it an older picture could follow a newer one
}
void Driver::after_commit(uint64_t frame) {
    auto p = presenter(); Entry e{frame}; e.beam = current_beam; e.generation = generation;
    if (current_beam) { e.picture = p->after_commit(frame, normal_frame); last_beam = true; } else { if (clock) e.turn = clock->present(settings.vsync); normal->after_commit(frame); normal_frame = frame; } record(e);
}
mf_status Driver::present(uint64_t frame) { return current_beam && frame == current ? MF_OK : normal->present(frame); }                  // the picture is on its way since after_commit
bool Driver::wait_taken(uint64_t frame, int64_t until) { return current_beam || frame != current || normal->wait_taken(frame, until); }  // the on-screen copy never waits here, and a frame without a picture has nothing to wait for
// What the parts must learn about frames that are finished by now
void Driver::feed() {
    auto p = presenter(); uint64_t done = frame_done(), n = pictures; if (n - fed > 64) fed = n - 64;
    for (; fed < n && entries[fed % 64].frame <= done; fed++) { const mf_frame_times& r = row(entries[fed % 64].frame); if (p && r.frame == entries[fed % 64].frame && r.gpu_end > r.gpu_start) p->scene(r.gpu_start * 1e-9, r.gpu_end * 1e-9); }
    if (!clock) return; if (settings.vsync && clock->waits()) for (uint64_t i = n; i-- > 0 && i + 8 > n;) {                                // the clock learns only after a synced present was shown, also one of the normal way
        const Entry& e = entries[i % 64]; if (e.beam) break; const mf_frame_times& r = row(e.frame); int64_t t = __atomic_load_n(&r.shown, __ATOMIC_ACQUIRE); if (r.frame == e.frame && t > 0) { clock->shown(t * 1e-9, e.turn); break; } }
    if (watch && !watch->covered && clock->fixed && clock->silent() > 2 && now() > restarted + 10) { log_line("screen: the screen's clock has stopped, starting a new one"); dismiss(); build(true); }
}
void Driver::record(const Entry& e) { Guard g(lock); entries[pictures++ % 64] = e; }

// ---------- any thread ----------
Driver::Entry Driver::newest(uint64_t frame) { Guard g(lock); for (uint64_t i = pictures; i-- > 0 && i + 64 >= pictures;) if (entries[i % 64].frame <= frame) return entries[i % 64]; return {}; }
void Driver::event(uint32_t e) { normal->event(e); if (watch) watch->event(e); if (composition) composition->changed(); if (auto p = presenter()) p->changed(); }
uint64_t Driver::handed_over() {
    std::shared_ptr<Presenter> p; uint32_t mark; { Guard g(lock); p = beam; mark = generation; } uint64_t mine = p ? p->copied_pictures() : 0, theirs = normal->handed_over(); Guard g(lock);
    if (mark != generation) mine = 0;                                                                                                     // a new presenter since then: it counts from 0 again, so its pictures are not out as far as we know
    for (uint64_t i = pictures; i-- > 0 && i + 64 >= pictures;) { const Entry& e = entries[i % 64]; if (e.beam ? e.generation != generation || e.picture < mine : e.frame <= theirs) return e.frame; } return 0;
}
bool Driver::wait_handed_over(uint64_t frame, int64_t until) {
    while (frame > __atomic_load_n(&shared->frame_submitted, __ATOMIC_ACQUIRE)) { if (now_ns() >= until) return false; usleep(100); }     // not sent yet
    Entry e = newest(frame); if (!e.frame) return true; if (!e.beam) return normal->wait_handed_over(e.frame, until);                     // pictures come out in order, so the newest one is enough. Frames without a picture have nothing to wait for
    auto p = presenter(); return !p || e.generation != generation || p->wait_copied(e.picture + 1, until);                                // a presenter that was dismissed has brought out everything
}
bool Driver::refresh(uint64_t frame, int64_t* when, int64_t* period) {
    auto p = presenter(); if (!p) return false; uint64_t sent = __atomic_load_n(&shared->frame_submitted, __ATOMIC_ACQUIRE), mine = 0, newest_frame = 0;
    { Guard g(lock); for (uint64_t i = pictures; i-- > 0 && i + 64 >= pictures;) { const Entry& e = entries[i % 64]; if (!newest_frame) { newest_frame = e.frame; if (e.beam && e.generation == generation) mine = e.picture + 1; } if (e.frame != frame) continue;
        if (!e.beam || e.generation != generation) return false; mine = e.picture; newest_frame = frame; break; } }
    if (newest_frame != frame && frame <= sent) return false;                                                                             // a frame without a picture
    if (newest_frame != frame) mine += frame - sent - 1;                                                                                  // not sent yet: every frame until then will bring one picture
    if (p->refresh(mine, when, period)) return true; if (newest_frame != frame || mine >= p->copied_pictures()) return false;
    const mf_frame_times& r = row(frame); int64_t t = __atomic_load_n(&r.shown, __ATOMIC_ACQUIRE); if (r.frame != frame || !t || r.mode != MF_MODE_BEAM_SYNC) return false; *when = t; *period = __atomic_load_n(&shared->refresh_period, __ATOMIC_RELAXED); return true;     // already on the screen
}
mf_status Driver::read(void* out, uint64_t bytes, uint32_t* w, uint32_t* h) {
    Entry e = newest(UINT64_MAX); if (!e.beam) return normal->read(out, bytes, w, h); auto p = presenter(); if (!p || e.generation != generation) return fail(MF_ERR_STATE, "the window has changed since the last picture");
    if (w) *w = settings.width; if (h) *h = settings.height; return out ? p->read(out, bytes) : MF_OK;
}
void Driver::set_presents(uint32_t n) { settings.presents = n; if (auto p = presenter()) p->set_presents(n); }
void Driver::set_every(uint32_t n) { settings.every = n; if (auto p = presenter()) p->set_every(n); }

} // namespace mf::screen

namespace mf {
SurfaceDriver* screen_driver(CAMetalLayer* layer, NSWindow* window, SurfaceDriver* normal) { return ctx && layer && normal ? new screen::Driver(layer, window, normal) : nullptr; }
}
