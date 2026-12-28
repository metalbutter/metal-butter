// presenter.mm: brings finished pictures to the screen by copying them into the buffer that is already there. A native real-time thread that never enters Java, so no garbage collection can stop it.
// It shares the layer with door's normal driver, 16 rehearsal copies, every second refresh for heavy scenes, giving up for good, reading back.
//
// Pictures are counted from 0, without the frames that never had one. Two events carry the numbers:
//   rendered = k + 1   scene k is drawn. Signalled on the queue "scenes"
//   copied   = k + 1   picture k is in the buffer on the screen. Signalled on the queue "copies", always in order, also for a picture that could not be shown: the next scene waits for it on the graphics chip
#include "presenter.h"
#include <os/os_sync_wait_on_address.h>
#include <pthread.h>

namespace mf::screen {

constexpr double LEAD = .4, LAG = 1, PHASE = .5;        // refreshes. LAG: after a new buffer was shown the old one still gets every picture for so long. With .5 a few pictures of one run in four were never seen

Presenter::Presenter(CAMetalLayer* l, std::shared_ptr<Clock> c, const std::atomic<bool>& cover, const std::atomic<bool>& top, const std::atomic<bool>& mixed, bool f, SurfaceDriver* n, const Settings& s, std::shared_ptr<Composition> m)
    : layer(l), clock(std::move(c)), covered(cover), on_top(top), composed(mixed), composition(std::move(m)), fits(f), normal(n), o(s), W(s.width), H(s.height), C((NSUInteger)(s.height * CUT) / 32 * 32) {}
Presenter::~Presenter() { close(); }

bool Presenter::open() {
    id<MTLDevice> d = ctx->device; NSError* e = nil; MTL4CommandQueueDescriptor* q = [MTL4CommandQueueDescriptor new]; q.label = @"metalbutter screen"; copies = [d newMTL4CommandQueueWithDescriptor:q error:&e];
    if (!copies) { fail(MF_ERR_METAL, e, "command queue for the on-screen copy"); return false; }
    MTLResidencySetDescriptor* r = [MTLResidencySetDescriptor new]; r.label = @"metalbutter screen pictures"; pictures = [d newResidencySetWithDescriptor:r error:&e]; if (!pictures) { fail(MF_ERR_METAL, e, "residency set for the on-screen copy"); return false; }
    r.label = @"metalbutter window buffers"; lent = [d newResidencySetWithDescriptor:r error:&e]; if (!lent) { fail(MF_ERR_METAL, e, "residency set for the on-screen copy"); return false; }
    commands = [d newCommandBuffer]; rendered = [d newSharedEvent]; copied = [d newSharedEvent]; slots = [d newSharedEvent]; bool all = commands && rendered && copied && slots; for (auto& a : allocators) { a = [d newCommandAllocator]; all = all && a; }
    id<MTLResidencySet> drawables = layer.residencySet; if (!all || !drawables) { fail(MF_ERR_METAL, all ? "the window's layer has no residency set" : "no memory for the commands of the on-screen copy"); return false; }
    [copies addResidencySet:pictures]; [copies addResidencySet:drawables]; [copies addResidencySet:lent]; helper = dispatch_queue_create("metalbutter.drawables", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0));
    state->load.every = o.every; presents = o.presents; thread = std::thread([this] { run(); }); return true;
}
void Presenter::close() {
    if (!thread.joinable()) return; closing_since = now(); closing = true; ring_bell(); thread.join(); dispatch_sync(helper, ^{});
    if (slot && ![slots waitUntilSignaledValue:slot timeoutMS:3000]) log_line("screen: the graphics chip has not finished the last copies");
    if (rendered.signaledValue < given) { log_line("screen: closed while the graphics chip still draws pictures. Their memory stays"); for (id t : ring) keep(t); }     // Metal 4 keeps nothing alive
    if (copied.signaledValue < given) copied.signaledValue = given;                                  // whatever happened: no scene may wait for ever
    if (attached) [ctx->queue removeResidencySet:pictures]; attached = false;
}

// ==================== render thread ====================
void Presenter::before_commit() {
    if (!attached) { [ctx->queue addResidencySet:pictures]; attached = true; }
    leaving = false; [ctx->queue waitForEvent:copied value:sent];                                    // the scene starts only after the previous picture has been copied, so they never slow each other down. It also frees the ring place
}
uint64_t Presenter::after_commit(uint64_t frame, uint64_t before) {
    [ctx->queue signalEvent:rendered value:sent + 1]; info[sent % 16] = {frame, before}; given.store(++sent, std::memory_order_release); ring_bell(); return sent - 1;
}
void Presenter::leave(double until) {
    leaving = true; ring_bell(); while (out != given || held) { if (now() > until) { log_line("screen: the on-screen copy does not let go of the window in time"); return; } usleep(100); }
}

// ==================== any thread ====================
void Presenter::ring_bell() { bell++; os_sync_wake_by_address_all(&bell, sizeof bell, OS_SYNC_WAKE_BY_ADDRESS_NONE); }
void Presenter::wait_bell(uint32_t seen, double until) { double left = until - now(); if (left > 0) os_sync_wait_on_address_with_timeout(&bell, seen, sizeof bell, OS_SYNC_WAIT_ON_ADDRESS_NONE, OS_CLOCK_MACH_ABSOLUTE_TIME, (uint64_t)(left * 1e9)); }
void Presenter::changed() { if (!o.blind) state->unsure = now(); restless = now() + o.calm; nudge = true; ring_bell(); }
Facts Presenter::facts() {
    static const bool system = verified_system((int)NSProcessInfo.processInfo.operatingSystemVersion.majorVersion);
    Facts f; f.vsync = o.vsync; f.system = o.untested || system; f.fills = fits && !covered; f.composed = composed; f.fixed = clock->fixed; f.verified = o.untested || verified(clock->period()); f.steady = clock->steady(); f.ready = ready; double t = now(); Guard g(state->lock);
    f.heavy = state->load.heavy(t); f.doubt = state->trust.doubt(t); f.given_up = state->trust.given_up; return f;
}
Way Presenter::way(const char** why) { return choose(facts(), why); }
Counts Presenter::counts() { Guard g(state->lock); Counts c = state->counts; c.gear_changes = state->load.changes; c.step = state->load.step(); c.cost = state->load.cost; return c; }
bool Presenter::wait_copied(uint64_t n, int64_t until) {
    while (copied.signaledValue < n) {
        int64_t left = until - now_ns(); if (left <= 0) return false;
        if (left > 2'000'000) [copied waitUntilSignaledValue:n timeoutMS:(uint64_t)(left / 1'000'000 - 1)]; else usleep(20);                    // Metal's own wait knows only whole milliseconds
    } return true;
}
// Pictures come out in order, one per step. So the refresh of a picture is as many steps after the one that is being tried now as there are pictures in between.
bool Presenter::refresh(uint64_t picture, int64_t* when, int64_t* period) {
    if (!o.vsync || way() != Way::BeamSync) return false; double p = clock->period(), soon = clock->after(now() + LATEST); Guard g(plan_lock); if (!plan.valid || picture < plan.picture) return false;
    double t = plan.V + (picture - plan.picture) * plan.step * p; if (t < soon) t += std::ceil((soon - t) / p - .01) * p; asked_for[picture % 16] = {picture, t}; *when = to_ns(t); *period = to_ns(p); return true;
}
mf_status Presenter::read(void* out, uint64_t bytes) { @autoreleasepool {
    uint64_t need = 4ull * W * H; if (bytes < need) return fail(MF_ERR_ARGUMENT, "%llu bytes are not enough for %lu x %lu pixels", bytes, (unsigned long)W, (unsigned long)H);
    auto q = std::make_shared<Question>(); q->done = dispatch_semaphore_create(0); q->into = [ctx->device newBufferWithLength:need options:MTLResourceStorageModeShared]; q->set = [ctx->device newResidencySetWithDescriptor:[MTLResidencySetDescriptor new] error:nil];
    if (!q->into || !q->set) return fail(MF_ERR_METAL, "no memory to read the screen back"); [q->set addAllocation:q->into]; [q->set commit];
    { Guard g(question_lock); question = q; } ring_bell(); if (dispatch_semaphore_wait(q->done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC))) { Guard g(question_lock); question = nullptr; return fail(MF_ERR_TIMEOUT, "the screen could not be read in time"); }
    if (q->result != 1) return q->result == -1 ? fail(MF_ERR_STATE, "no picture has been given to the screen yet") : fail(MF_ERR_TIMEOUT, "the graphics chip does not finish the copies to the screen"); memcpy(out, q->into.contents, need); return MF_OK;
} }

// ==================== presenter thread ====================
void Presenter::run() {
    pthread_setname_np("metalbutter screen"); real_time();
    while (true) @autoreleasepool {
        const uint32_t b = bell; const char* why = ""; Way w = way(&why); bool waiting = k < given.load(std::memory_order_acquire); if (w != last_way) note(w, why); if (!waiting) answer();
        if (closing && (!waiting || now() > patience())) break;
        if (!waiting && (leaving || !on_screen(w) || live.empty())) rest(b); else if (!on_screen(w) || live.empty()) take_over(); else if (w == Way::BeamSync) show_synced(); else if (waiting) show_free(); else if (restless) { retire(); double t = catch_up(); keep_alive(true); wait_bell(b, std::min(t, now() + clock->period())); } else { double t = catch_up(); if (t < now() + .02) wait_bell(b, t); else idle(b); }
    }
    let_go();
}

// The normal way is in use, or nothing has been sent yet: let go of everything, and prepare the on-screen copy as soon as it could be used
void Presenter::rest(uint32_t b) {
    if (held || !live.empty()) let_go(); if (lent.allocationCount && slots.signaledValue >= slot) { before.clear(); [lent removeAllAllocations]; [lent commit]; }
    if (ready || no_memory || !rehearse()) idle(b); }
void Presenter::idle(uint32_t b) { clock->publish(); wait_bell(b, now() + .02); }                    // b: the bell before this turn began, so nothing that has happened since is slept over
bool Presenter::make_ring() {
    MTLTextureDescriptor* d = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:W height:H mipmapped:NO]; d.storageMode = MTLStorageModePrivate; d.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    for (auto& t : ring) { t = [ctx->device newTextureWithDescriptor:d]; if (!t) { no_memory = true; say("no memory for the pictures of the on-screen copy, the normal way stays in use"); return false; } t.label = @"metalbutter screen picture"; [pictures addAllocation:t]; }
    [pictures commit]; [pictures requestResidency]; return true;
}
// The first copies after a start can end 0.5 ms late, because everything about them is still asleep. So 16 are made for nobody, with the same timing. The ring is not in use yet: no scene comes here before `ready`.
struct Presenter::Rehearsal {
    Presenter& p; double now() { return screen::now(); } void sleep(double until) { sleep_until(until); } bool finished(double) { return true; }
    void copy(bool lower, double) { p.copy(p.ring[2], p.ring[3], lower ? p.C : 0, lower ? p.H : p.C); }
};
bool Presenter::rehearse() {
    Facts f = facts(); f.ready = true; if (!on_screen(choose(f)) || (!ring[0] && !make_ring())) return false;
    double p = clock->period(); Rehearsal world{*this}; if (rehearsed < o.rehearsals) { deliver(world, o.vsync ? clock->after(now() + p) : now() + p, p); if (++rehearsed < o.rehearsals) return true; }
    ready = slot == 0 || [slots waitUntilSignaledValue:slot timeoutMS:1000]; return true;
}

// A normal present of our own. Either the first picture after the normal way, or a picture that was still in work when the on-screen copy had to stop.
void Presenter::take_over() {
    const Picture x = info[k % 16]; in_step = false; { Guard g(plan_lock); plan.valid = false; }
    if (live.empty() && x.normal) for (double until = now() + 2; now() < std::min(until, patience()) && !normal->wait_handed_over(x.normal, now_ns() + 20'000'000);) {}      // everything before this picture is out
    while (![rendered waitUntilSignaledValue:k + 1 timeoutMS:20]) if (now() > patience()) return;
    held = true; { Guard g(spare_lock); spare = nil; fetching = false; hold++; } if (live.size() > 1) live.erase(live.begin(), live.end() - 1);                            // the layer has three drawables, one must be free
    const bool synced = o.vsync || !on_top; if (layer.displaySyncEnabled != synced) layer.displaySyncEnabled = synced; if (layer.maximumDrawableCount != 3) layer.maximumDrawableCount = 3; CGSize size = CGSizeMake(W, H); if (!CGSizeEqualToSize(layer.drawableSize, size)) layer.drawableSize = size;
    id<CAMetalDrawable> d = ask(now() < starved + 1 ? .016 : .25); Way w = o.vsync ? Way::MacSync : Way::MacFree; bool good = d && d.texture.width == W && d.texture.height == H; if (!d) starved = now();    // hidden window or sleeping screen: let pictures go
    if (good) { present(d, k, synced, true); if (live.size() > 1) live.erase(live.begin(), live.end() - 1); } else { Guard g(state->lock); state->trust.unanswered(now()); }
    finish(w, 0, 0, good ? 0 : MF_FRAME_NO_PICTURE);
}

// One refresh in VSync mode
struct Presenter::Screen {
    Presenter& p; double now() { return screen::now(); } void sleep(double until) { sleep_until(until); }
    bool finished(double deadline) {
        while (p.given.load(std::memory_order_acquire) <= p.k) { uint32_t b = p.bell; if (p.given > p.k) break; if (now() >= deadline || p.closing || p.leaving) return false; p.wait_bell(b, deadline); }   // not even sent yet
        // With a frame limit pace says for which refresh a picture is. Shown earlier, it would make the distances between pictures uneven
        { const uint64_t frame = p.info[p.k % 16].frame; const mf_frame_times& r = row(frame); if (r.frame == frame && r.refresh * 1e-9 > p.V + p.clock->period() * .5) return false; }
        while (p.rendered.signaledValue < p.k + 1) { double left = deadline - now(); if (left <= 0) return false; if (left > .0012) [p.rendered waitUntilSignaledValue:p.k + 1 timeoutMS:1]; else sleep_until(now() + 2e-5); } return true;
    }
    void copy(bool lower, double deadline) {
        if (double late = p.late_on_purpose) sleep_until(now() + late); auto s = p.state; bool counts = p.since_start >= (uint64_t)p.o.probation;
        for (auto& x : p.live) p.copy(p.ring[p.k % RING], x.texture, lower ? p.C : 0, lower ? p.H : p.C, ^(double end) {
            double margin = deadline - end; Guard g(s->lock); double& least = lower ? s->counts.lower_margin : s->counts.upper_margin; if (counts) least = std::min(least, margin); if (margin < 0) { s->counts.late_copies++; s->trust.too_late(end, counts); } });
    }
};
void Presenter::show_synced() {
    double p = clock->period(), cost; int step; { Guard g(state->lock); step = state->load.step(); cost = state->load.cost; }
    if (step != last_step) { last_step = step; char t[120]; snprintf(t, sizeof t, "a new picture in every %s refresh now, scenes need %.2f ms of the graphics chip", step == 1 ? "single" : step == 2 ? "second" : "n-th", cost * 1e3); say(t); }
    if (!in_step) { V = clock->after(now() + .002); in_step = true; brought = false; }
    V = clock->next(V, brought ? step : 1); if (V - LATEST < now()) V = clock->after(now() + LATEST);                                                                     // this thread was held up: go on with the next refresh that can be reached
    if (tried != k) { tried = k; first_V = V; } { Guard g(plan_lock); plan = {k, V, step, true}; } retire();
    Screen world{*this}; brought = deliver(world, V, p); if (!brought) { { Guard g(state->lock); state->counts.repeated++; } if (restless && !leaving && !closing) keep_alive(true); return; }
    // Which refresh was it made for? The one pace was told. Without pace: the first one after the previous picture, or after its own start
    const uint64_t frame = info[k % 16].frame; mf_frame_times& r = row(frame); double made = first_V, started = r.frame == frame ? r.started * 1e-9 : 0; if (started > made) made = clock->after(started);
    { Guard g(plan_lock); if (asked_for[k % 16].picture == k) made = asked_for[k % 16].when; } if (started > 0 && r.lead > 0) made = std::max(made, clock->after(started + r.lead * 1e-9 - p * .5));
    if (r.frame == frame && r.refresh) made = r.refresh * 1e-9;                                                                            // a frame limit: pace has said it itself
    keep_alive(); bool late = V > made + p * .5; if (late) __atomic_fetch_add(&shared->late_frames, 1, __ATOMIC_RELAXED); finish(Way::BeamSync, late ? made : V, state->unsure ? 0 : V, late ? MF_FRAME_LATE : 0);
    { Guard g(plan_lock); plan = {k, clock->next(V, step), step, true}; }
}

// Without VSync: sent before the scene is finished, the graphics chip itself starts the copy at the right moment. Doing that from here would cost 6%
void Presenter::show_free() {
    const uint64_t frame = info[k % 16].frame; auto s = state; in_step = false; [copies waitForEvent:rendered value:k + 1]; retire();
    for (size_t i = 0; i < live.size(); i++) if (!i || now() >= live[i].due || *live[i].shown > 0) live[i].due = 0, copy(ring[k % RING], live[i].texture, 0, H, i ? (void (^)(double))nil : ^(double end) { mf_frame_times& r = row(frame); if (!s->unsure && __atomic_load_n(&r.frame, __ATOMIC_ACQUIRE) == frame) __atomic_store_n(&r.shown, to_ns(end), __ATOMIC_RELEASE); });
    if (double t = now(); t > last_look + clock->period() || (dense() && t >= next_present)) { last_look = t; keep_alive(); } finish(Way::BeamFree, 0, 0);
}

// ---------- normal presents ----------
// A normal macOS present that shows this picture: k, or the one before, whose ring place stays untouched until picture k + 2 is out. From now on this buffer gets every new picture too. alone: nobody else shows this picture
void Presenter::present(id<CAMetalDrawable> d, uint64_t picture, bool synced, bool alone) {
    Live x{d, d.texture, std::make_shared<std::atomic<double>>(o.blind ? now() : 0), now()}; if (dense() && synced && !alone && !o.vsync) x.due = unseen_until(x.sent); auto seen = x.shown; auto c = clock; auto s = state; uint64_t turn = c->present(synced), frame = info[picture % 16].frame;
    if (!o.blind) [d addPresentedHandler:^(id<MTLDrawable> y) {
        double t = y.presentedTime; if (t > 0 && synced) c->shown(t, turn); *seen = t > 0 ? t : -1; if (double u = s->unsure; t > 0 && u && x.sent > u) s->unsure.compare_exchange_strong(u, 0); { Guard g(s->lock); if (t > 0) s->way[s->ways++ % 64] = t - x.sent; else s->counts.unseen++; }
        if (t > 0 && alone) { mf_frame_times& r = row(frame); if (__atomic_load_n(&r.frame, __ATOMIC_ACQUIRE) == frame) __atomic_store_n(&r.shown, to_ns(t), __ATOMIC_RELEASE); } }];
    auto m = composition; id<MTLTexture> to = x.texture; if (m) m->buffer(to, 0);                  // the handler below may outlive the presenter
    live.push_back(x); lend(); [copies waitForDrawable:d]; copy(ring[picture % RING], to, 0, H, m ? ^(double end) { m->buffer(to, end); } : (void (^)(double))nil); [copies signalDrawable:d]; [d present]; last_present = now(); Guard g(state->lock); state->counts.presents++;
}
// The layer's own residency set drops the older buffers when displaySyncEnabled changes, but they still get copies. So the buffers in use are kept resident here. Nearly always they are the same three, then nothing happens
void Presenter::lend() {
    bool other = false; auto used = [&](id a) { for (auto& x : live) if (x.texture == a) return true; for (id t : before) if (t == a) return true; return false; };
    for (id<MTLAllocation> a in lent.allAllocations) if (!used(a)) { [lent removeAllocation:a]; other = true; }
    for (auto& x : live) if (![lent containsAllocation:x.texture]) { [lent addAllocation:x.texture]; other = true; }
    if (other) [lent commit]; before.clear(); for (auto& x : live) before.push_back(x.texture);
}
// Without VSync every copy into a second buffer costs the game time. The screen takes a new buffer only at the start of a refresh, and none of the last 64 presents was quicker than `way`. So we know the refresh before which
// nobody can see this buffer, and until shortly before it the buffer goes without the newer pictures. The first copy after that waits in the queue for up to two scenes, so that time is added: without it the screen went back to an
// older picture for a moment at almost every present. 0: not known, so no copy is left out
double Presenter::unseen_until(double sent) {
    double way, cost; { Guard g(state->lock); if (state->ways < 64) return 0; cost = state->load.cost; way = *std::min_element(state->way, state->way + 64); } double p = clock->period(); return clock->steady() ? clock->after(sent + way - .1 * p) - LEAD * p - 2.2 * cost : 0;
}
// Then it gets the newest picture, even if the game stands still just now. Returns when to look again
double Presenter::catch_up() {
    double next = NEVER; for (size_t i = 1; i < live.size(); i++) if (double t = live[i].due) { if (now() < t && !(*live[i].shown > 0)) next = std::min(next, t); else { live[i].due = 0; if (k) copy(ring[(k - 1) % RING], live[i].texture, 0, H); } } return next;
}
// Every 12 refreshes, and when something on top has changed at once and then every second refresh for 80 ms. macOS then decides anew how it shows our buffer. With sync on it hands the buffer to the display chips only if nothing
// lies on top, with sync off always. The drawable is fetched in advance on a helper thread, because asking for one can block for 4 ms. But not too early: macOS silently leaves out one that was fetched about 0.25 s before its present.
// old: there is no new picture, so the last one is presented again. When a menu opens, macOS holds the game's own thread for 25 ms and shows a snapshot until a present that was made after it has let the pointer appear. With presents
// only at once and 50 ms later the picture stood still for 54 to 71 ms, like this for 38 to 42 (macOS's normal way: 25 to 54). With sync off it would be 8 to 29 ms, but then refreshes tear and the clock loses its rhythm.
void Presenter::keep_alive(bool old) {
    double t = now(), p = clock->period(), r = restless; if (r && t > last_present + (o.restless - .5) * p) nudge = true; if (r && t > r) restless.compare_exchange_strong(r, 0); if (old && !nudge) return;
    bool stale = false; { Guard g(spare_lock); if (spare && t > spare_from + .1) { spare = nil; fetching = false; stale = true; } } fetch();
    double seen = *live.back().shown; bool open = seen == 0 && t < live.back().sent + .1; if (live.size() > 2 && seen <= 0 && !open) { Guard g(state->lock); state->trust.unanswered(t); return; }
    const bool even = dense() && !o.vsync;                  // without VSync pictures come at any time: keep to a fixed grid, or the distances would add up their errors
    if (!nudge && ((even ? t < next_present : t < last_present + (gap() - .5) * p) || open)) return;
    for (double until = t + .02; stale && now() < until; usleep(200)) { Guard g(spare_lock); if (spare) break; }                                                            // fewer than ten pictures per second: a drawable for the next one would always be too old
    id<CAMetalDrawable> d; { Guard g(spare_lock); if (!spare) return; d = spare; spare = nil; fetching = false; } if (d.texture.width != W || d.texture.height != H) return;
    if (even) { double at = next_on_grid(next_present, t, gap(), p); next_present = clock->steady() ? clock->after(at - (PHASE + .5) * p) + PHASE * p : at; }
    nudge = false; bool synced = !on_top; layer.displaySyncEnabled = synced; present(d, old ? k - 1 : k, synced, false);
}
// macOS can keep us waiting for a whole second, so the helper thread asks. If the answer comes too late, the drawable goes back at once
id<CAMetalDrawable> Presenter::ask(double seconds) {
    struct Answer { id<CAMetalDrawable> drawable; dispatch_semaphore_t here = dispatch_semaphore_create(0); }; auto a = std::make_shared<Answer>();
    dispatch_async(helper, ^{ @autoreleasepool { a->drawable = [layer nextDrawable]; dispatch_semaphore_signal(a->here); } }); return dispatch_semaphore_wait(a->here, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(seconds * 1e9))) ? nil : a->drawable;
}
void Presenter::fetch() {
    uint32_t mine; { Guard g(spare_lock); if (fetching || live.size() > 2) return; fetching = true; mine = hold; }
    dispatch_async(helper, ^{ @autoreleasepool { id<CAMetalDrawable> d = [layer nextDrawable]; Guard g(spare_lock); if (mine != hold) return; spare = d; spare_from = now(); if (!d) fetching = false; } });
}
void Presenter::retire() { double p = clock->period(); for (size_t i = live.size(); i-- > 1;) { double t = *live[i].shown; if (t > 0 && now() > t + (dense() && !o.vsync ? LAG : 1.6) * p) { live.erase(live.begin(), live.begin() + i); return; } } }   // buffers that a newer one has replaced on the screen
void Presenter::let_go() {
    { Guard g(spare_lock); spare = nil; fetching = false; hold++; } { Guard g(plan_lock); plan.valid = false; } live.clear(); in_step = false; since_start = 0;
    if (layer.displaySyncEnabled != o.vsync) layer.displaySyncEnabled = o.vsync; held = false;
}
void Presenter::finish(Way w, double made, double shown, uint32_t flags) {
    [copies signalEvent:copied value:k + 1]; uint64_t frame = info[k % 16].frame; mf_frame_times& r = row(frame); uint32_t mode = (uint32_t)w;
    if (__atomic_load_n(&r.frame, __ATOMIC_ACQUIRE) == frame) { if (made > 0) __atomic_store_n(&r.refresh, to_ns(made), __ATOMIC_RELAXED); if (shown > 0) __atomic_store_n(&r.shown, to_ns(shown), __ATOMIC_RELAXED); __atomic_store_n(&r.mode, mode, __ATOMIC_RELAXED); if (flags) __atomic_fetch_or(&r.flags, flags, __ATOMIC_RELAXED); }
    if (shared->mode != mode) __atomic_store_n(&shared->mode, mode, __ATOMIC_RELEASE); if (on_screen(w)) { since_start++; Guard g(state->lock); state->counts.pictures++; } k++; out = k;
}

// ---------- commands ----------
// Command buffers of one queue may overlap, so each copy waits for the ones before it. nil: the graphics chip does not finish anything any more
id<MTL4ComputeCommandEncoder> Presenter::begin() {
    if (slot >= SLOTS && ![slots waitUntilSignaledValue:slot + 1 - SLOTS timeoutMS:1000]) { Guard g(state->lock); state->trust.broken = true; return nil; }
    id<MTL4CommandAllocator> a = allocators[slot % SLOTS]; [a reset]; [commands beginCommandBufferWithAllocator:a]; id<MTL4ComputeCommandEncoder> e = [commands computeCommandEncoder];
    [e barrierAfterQueueStages:MTLStageBlit beforeStages:MTLStageBlit visibilityOptions:MTL4VisibilityOptionDevice]; return e;
}
void Presenter::commit(void (^ended)(double)) {
    [commands endCommandBuffer]; auto s = state; MTL4CommitOptions* c = [MTL4CommitOptions new];
    [c addFeedbackHandler:^(id<MTL4CommitFeedback> f) {
        NSError* e = f.error; if (int n = s->fail; n > 0 && s->fail.compare_exchange_strong(n, n - 1)) e = [NSError errorWithDomain:MTL4CommandQueueErrorDomain code:s->code userInfo:@{NSLocalizedDescriptionKey: @"made up by a test"}]; if (!e) { if (ended) ended(f.GPUEndTime); return; }
        bool over; { Guard g(s->lock); s->trust.failure(e.code == MTL4CommandQueueErrorTimeout); over = s->trust.broken; } log_line("screen: GPU error while copying a picture to the screen: %s. The normal way is used %s", e.localizedDescription.UTF8String, over ? "from now on" : "until all is well again"); }];
    id<MTL4CommandBuffer> x[1] = {commands}; [copies commit:x count:1 options:c]; [copies signalEvent:slots value:++slot];
}
void Presenter::copy(id<MTLTexture> from, id<MTLTexture> to, NSUInteger y0, NSUInteger y1, void (^ended)(double)) {
    id<MTL4ComputeCommandEncoder> e = begin(); if (!e) return;
    [e copyFromTexture:from sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, y0, 0) sourceSize:MTLSizeMake(W, y1 - y0, 1) toTexture:to destinationSlice:0 destinationLevel:0 destinationOrigin:MTLOriginMake(0, y0, 0)]; [e endEncoding]; commit(ended);
}
// The last picture as it lies in the buffer on the screen. If that is not ours any more: as it was copied there
void Presenter::answer() {
    std::shared_ptr<Question> q; { Guard g(question_lock); q = std::move(question); question = nullptr; } if (!q) return; id<MTLTexture> t = k && ring[0] ? ring[(k - 1) % RING] : nil;
    if (!live.empty()) { t = live.back().texture; for (size_t i = live.size(); i-- > 0;) if (*live[i].shown > 0) { t = live[i].texture; break; } }
    id<MTL4ComputeCommandEncoder> e = t ? begin() : nil; if (!e) { q->result = t ? -2 : -1; dispatch_semaphore_signal(q->done); return; }
    [commands useResidencySet:q->set]; [e copyFromTexture:t sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(W, H, 1) toBuffer:q->into destinationOffset:0 destinationBytesPerRow:4 * W destinationBytesPerImage:4 * W * H];
    [e endEncoding]; commit(^(double) { q->result = 1; dispatch_semaphore_signal(q->done); });
}

// ---------- what the log tells ----------
void Presenter::say(const std::string& text) { std::string t = text; dispatch_async(helper, ^{ log_line("screen: %s", t.c_str()); }); }     // not from this thread: writing a file can block
void Presenter::note(Way w, const char* why) {
    { Guard g(state->lock); state->counts.changes++; } last_way = w; double t = now(); if (t > noted_from + 60) { noted_from = t; noted = 0; } if (++noted > 20) { if (noted == 21) say("it changes too often, the next changes of this minute are not logged"); return; }
    char s[300]; if (w == Way::BeamSync) snprintf(s, sizeof s, "on-screen copy, one whole new picture per refresh at %.2f Hz", 1 / clock->period()); else if (w == Way::BeamFree) snprintf(s, sizeof s, "on-screen copy without VSync");
    else snprintf(s, sizeof s, "macOS shows the pictures, %s: %s", o.vsync ? "with VSync" : "without VSync", why); say(s);
    bool over; { Guard g(state->lock); over = state->trust.given_up; } if (over && !told && o.vsync) { told = true; say("the on-screen copy stays off now. Changing VSync or the window size tries it again"); }
}

} // namespace mf::screen
