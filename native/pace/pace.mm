// pace.mm: waits at the end of present() until the next frame should start, and says which moment that frame shows. The arithmetic is in start_rule.h.
// Everything here runs on the render thread. This is the only place where it waits.
#include "mf_internal.h"
#include "start_rule.h"
#include <mach/mach_time.h>
#include <sys/event.h>

using namespace mf;
using namespace mf::pace;

namespace {

struct Pace {
    mf_pace_desc desc{};
    uint64_t next = 0, learned = 0;                                             // the frame that starts, and the newest frame whose row has been looked at
    StartRule rule; Aim aim; ThirdFrame third; Limiter limiter;
    Usual<64> cpu, wake, scene, interval, steps;
    ns gpu_end = 0, last_started = 0, last_when = 0;                            // of the frame before
    ns started = 0, spare = 0, usual_cpu = 0;                                   // of the frame in work, for mf_pace_left
    uint64_t clocked[8] = {};                                                   // frames that were started while the refresh clock was trusted
    ns waited[8] = {};                                                          // how long each of the last frames waited in the game's fences
    ns patience = ms(1000);                                                     // how long to wait for the screen driver
    bool told = false, told_clock = false;
};
Pace* P = new Pace;

uint32_t flags(const mf_frame_times& r) { return __atomic_load_n(&r.flags, __ATOMIC_ACQUIRE); }
bool had_clock(uint64_t frame) { return P->clocked[frame % 8] == frame; }
// The CPU's own work in a frame that was sent. Vanilla waits for a buffer of its clouds that only the end of the frame before the last one frees. If that counted as work, frames would start earlier because of it and wait even longer:
// up to version 0.7 the third frame stayed on all the time that way (0.9 ms more delay without VSync), and frames started a whole refresh too early with VSync while the player stood still.
ns work(const mf_frame_times& r) { return std::max<ns>(0, r.submitted - r.started - P->waited[r.frame % 8]); }

// When the picture of that frame had been copied to the screen, 0 = unknown.
ns copied(uint64_t frame) {
    const mf_frame_times& r = row(frame); if (r.frame != frame || !had_clock(frame) || flags(r) & MF_FRAME_NO_PICTURE) return 0;
    ns seen = __atomic_load_n(&r.shown, __ATOMIC_ACQUIRE); if (!seen) seen = __atomic_load_n(&r.refresh, __ATOMIC_ACQUIRE); return seen ? seen + COPIED : 0;
}

// Learns from every frame that the GPU has finished since the last call. The scene of a frame waits for the copy of the picture before, so that copy is certainly known by now. The frame's own copy is not.
void learn(ns distance) {
    for (uint64_t done = std::min(frame_done(), P->next - 1), k = P->learned + 1; k <= done; k++) {
        const mf_frame_times& r = row(k); P->learned = k;
        if (r.frame != k || !r.started || !r.submitted || r.gpu_end <= r.gpu_start || flags(r) & MF_FRAME_NO_PICTURE) { P->gpu_end = 0; continue; }     // loading, minimised, or pace was not asked
        ns cpu = work(r), scene = r.gpu_end - std::max(r.gpu_start, P->gpu_end), wake = woke(r.submitted, r.gpu_start, P->gpu_end, copied(k - 1));
        if (scene <= 0) scene = r.gpu_end - r.gpu_start;
        P->cpu.add(cpu); P->scene.add(scene); P->wake.add(wake); P->gpu_end = r.gpu_end;
        if (had_clock(k)) P->rule.finished(cpu, wake, scene, distance);
    }
}

// macOS groups the timers of ordinary threads to save power: after mach_wait_until this thread would wake late by a quarter of the time it slept, 1.5 ms after 6 ms.
// A queue timer marked as critical is 0.02 ms late, at worst 0.1. So it is set a little early, and the rest is spent watching the clock.
void sleep_until(ns t) {
    static const mach_timebase_info_data_t base = [] { mach_timebase_info_data_t b; mach_timebase_info(&b); return b; }(); static const int queue = kqueue();
    constexpr ns EARLY = ms(.06);
    for (ns left; (left = t - now_ns()) > EARLY;) {
        struct kevent64_s timer, fired; EV_SET64(&timer, 1, EVFILT_TIMER, EV_ADD | EV_ONESHOT, NOTE_ABSOLUTE | NOTE_MACHTIME | NOTE_CRITICAL, (int64_t)((__int128)(t - EARLY) * base.denom / base.numer), 0, 0, 0);
        if (kevent64(queue, &timer, 1, &fired, 1, 0, nullptr) != 1 || fired.flags & EV_ERROR) mach_wait_until((uint64_t)((__int128)(t - left / 2) * base.denom / base.numer));       // no such timer: in steps of half the time that is left, so that even the latest wake-up is not too late
    }
    while (now_ns() < t) __builtin_arm_isb(15);
}

// Until the picture of that frame has been handed to the screen. A frame without a picture only has to leave the GPU.
mf_status wait_for(uint64_t frame) {
    const mf_frame_times& r = row(frame);
    if (!ctx->surface || (r.frame == frame && flags(r) & MF_FRAME_NO_PICTURE)) return mf_wait_frame(frame, ms(6000));
    if (ctx->surface->wait_handed_over(frame, now_ns() + P->patience)) { P->patience = ms(1000); return MF_OK; }
    P->patience = ms(100);                                                      // until it works again, so that a broken driver slows the game down but does not stop it
    if (mf_status s = mf_wait_frame(frame, ms(5000))) return s;                 // the GPU itself stands still
    if (!P->told) { P->told = true; log_line("the picture of frame %llu was not handed to the screen within a second. The game goes on without waiting for it", frame); }     // once
    return MF_OK;
}

// Without VSync: how long the next frame may wait for the one two before it. After that it starts as the third one in work
ns third_start(uint64_t next, ns next_tick) {
    const ns now = now_ns(); const uint64_t known = std::min(frame_done(), next - 1); const mf_frame_times& r = row(known);
    return P->third.start(now, P->interval.part(.5), next_tick, free_at(next, known, r.frame == known ? r.gpu_end : 0, now, P->scene.part(.5), [](uint64_t k) { const mf_frame_times& r = row(k); return r.frame == k ? r.submitted : 0; }));
}

} // namespace

namespace mf { void frame_finished(uint64_t) {} }                               // nothing to do on Metal's thread: learn() reads the row when the next frame starts, on the thread that needs it

mf_status mf_pace_set(const mf_pace_desc* d) {
    if (!d) return fail(MF_ERR_ARGUMENT, "no pace settings");
    if (d->start > MF_START_FIXED || d->every > 16 || d->fixed_lead_ns < 0 || d->limit_period_ns < 0 || (d->start == MF_START_FIXED && !d->fixed_lead_ns))
        return fail(MF_ERR_ARGUMENT, "impossible pace settings: start %u, every %u, lead %lld ns, limit %lld ns", d->start, d->every, d->fixed_lead_ns, d->limit_period_ns);
    if (d->limit_period_ns != P->desc.limit_period_ns) P->limiter.clear();
    P->desc = *d; return MF_OK;
}

mf_status mf_pace_wait(int64_t next_tick_ns) {
    if (!ctx) return fail(MF_ERR_STATE, "there is no device");
    const uint64_t next = frame_recording();
    const bool again = next == P->next; P->next = next; const ns waits = fence_waits.exchange(0); if (next > 1 && !again) P->waited[(next - 1) % 8] = waits;
    mf_frame_times& r = row(next); r = {};
    SurfaceDriver* s = ctx->surface; const uint32_t mode = __atomic_load_n(&shared->mode, __ATOMIC_ACQUIRE); const bool free = mode == MF_MODE_BEAM_FREE || mode == MF_MODE_MAC_FREE;

    // 1. the refresh clock, if there is one that can be trusted
    ns when = 0, refresh = 0; bool clock = s && !free && s->refresh(next, &when, &refresh) && refresh > 0;
    const ns distance = clock ? (P->steps.known() < 16 ? 1 : std::max<int64_t>(1, rounded(P->steps.part(0), refresh))) * refresh : 0;      // the driver may give each picture several refreshes: the shortest of the last steps. The first pictures are often late, so they say nothing

    // 2. what the frame before was like
    ns sent = 0; if (next > 1 && !again) { const mf_frame_times& b = row(next - 1); if (b.frame == next - 1 && b.started && b.submitted) { sent = b.submitted; P->third.sent(next - 1, work(b), flags(b) & MF_FRAME_TICK); } }

    // 3. wait until few enough frames are in work. The frame that starts counts as one
    const bool timed = clock && P->desc.start != MF_START_EARLY, third = s && free && P->desc.third_frame && next > 3 && P->third.wanted(now_ns(), P->interval.part(.5), next_tick_ns, P->scene.part(.5)); const uint64_t depth = timed || third ? 3 : 2;
    const bool later = mode == MF_MODE_BEAM_FREE && s && sent && next > 3 && P->desc.start == MF_START_LEARNED && P->scene.known() == 64 && !((flags(row(next - 1)) | flags(row(next - 2))) & MF_FRAME_NO_PICTURE), out = later && s->wait_handed_over(next - 2, 0); bool two = !third;
    if (next > depth) if (mf_status e = wait_for(next - depth)) return e;
    if (third && (two = s->wait_handed_over(next - 2, std::min<ns>(third_start(next, next_tick_ns), now_ns() + P->patience)))) if (mf_status e = wait_for(next - 2)) return e;      // out before that: two are enough. The time until then is spent here, before the game reads the mouse, and not in the middle of the frame
    const ns begun = out ? sent : now_ns();                                     // the scene of the frame before begins as soon as the picture before it is out, so now. If that was out already, when it was sent
    if (s && !clock && next > 1) s->wait_taken(next - 1, now_ns() + P->patience);        // macOS's own way: the newest picture first gets its buffer of the window, as in vanilla. The on-screen copy returns at once
    learn(distance ? distance : ms(1000. / 240));                               // not earlier: now the frame that was waited for is known as well

    // 4. wait for the right moment
    ns lead = 0, target = 0; bool planned = false; uint32_t every = P->desc.every ? P->desc.every : 1; const ns limit = P->desc.limit_period_ns;
    // Two frames in work without VSync: a frame that is sent long before the scene of the one before it is over waits for the graphics chip, with an old mouse position. So it starts only as early as the longest of the last frames would have needed it, like a third one
    if (later && two) target = P->third.start(now_ns(), P->interval.part(.5), next_tick_ns, begun + HANDOVER + P->scene.part(.5) + BETWEEN);
    if (clock) clock = s->refresh(next, &when, &refresh) && refresh > 0;                                                             // again, because pictures may have arrived in the meantime
    if (clock && when > now_ns() + ms(1000)) { clock = false; if (!P->told_clock) { P->told_clock = true; log_line("the refresh clock says that the next picture is seen in %.0f ms, which cannot be. Frames start as early as possible", (when - now_ns()) * 1e-6); } }
    if (clock) {
        if (limit) { uint32_t n = every_from_limit(limit, refresh); if (n) every = std::max(every, n); else target = P->limiter.next(now_ns(), limit); }
        when = P->aim.next(when, refresh, every, sent, P->scene.part(.5));
        // Never less than the delay that starting as early as possible has, two refreshes without the copy: a rule that starts later than that brought more late pictures (46 instead of 31 in 4.5 recorded minutes)
        if (P->desc.start == MF_START_LEARNED) lead = std::max(P->rule.lead(std::max(distance, every * refresh)), 2 * refresh - SOONEST); else if (P->desc.start == MF_START_FIXED) lead = std::min(P->desc.fixed_lead_ns, StartRule::longest(std::max(distance, every * refresh)));
        const ns work = std::max(lead, P->scene.part(.5) + P->cpu.part(.5) + HANDOVER + DEADLINE); if (target) while (when - work < target) when = P->aim.next(when + refresh, refresh, every, 0, 0);     // a limit that does not fit the refresh rate: the first refresh that this frame can reach
        if (P->last_when && when > P->last_when) P->steps.add(when - P->last_when); P->last_when = when;
        planned = every > 1 || target;                                          // with a frame limit there are more refreshes than pictures. Each picture then has to wait for its own, or the distances between them become uneven
        if (lead) target = std::max(target, when - lead);
        P->clocked[next % 8] = next;
    } else { P->aim.clear(); P->last_when = 0; if (limit) target = P->limiter.next(now_ns(), limit); }
    if (target) sleep_until(target);

    // 5. the frame starts
    const ns now = now_ns(); P->usual_cpu = P->cpu.part(.5);
    if (clock) { when = P->aim.started(now, refresh, P->usual_cpu, P->scene.part(.5)); P->spare = spare_sync(when, now, P->usual_cpu, P->wake.part(.9), P->scene.part(.9)); } else P->spare = spare_free(P->usual_cpu, P->scene.part(.5));
    if (P->cpu.known() < 16) P->spare = INT64_MAX / 2;                          // nothing known yet, probably still loading: no limit
    if (P->last_started && !again) P->interval.add(now - P->last_started);
    P->started = P->last_started = now; r.started = now; r.lead = lead; r.refresh = clock && planned ? when : 0; __atomic_store_n(&r.frame, next, __ATOMIC_RELEASE);
    __atomic_store_n(&shared->next_visible, clock ? when : 0, __ATOMIC_RELEASE);
    return MF_OK;
}

int64_t mf_pace_left(void) { return P->started ? left_now(P->spare, P->usual_cpu, now_ns() - P->started - fence_waits.load(std::memory_order_relaxed)) : INT64_MAX; }
