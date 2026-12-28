// start_rule.h: when the next frame starts, as pure arithmetic. No Metal, no threads, no clock of its own: pace.mm and tests/pace/start_rule.mm run the same code, the test with recorded frames.
// All times are nanoseconds on the clock of mf::now_ns().
#pragma once
#include <algorithm>
#include <cstdint>
#include <cstring>

namespace mf::pace {

typedef int64_t ns;
constexpr ns ms(double x) { return (ns)(x * 1e6 + .5); }

constexpr ns DEADLINE = ms(.5);        // a picture must be finished this long before its refresh, otherwise it comes one refresh later
constexpr ns HANDOVER = ms(.08);       // from the end of the CPU part to the start of the scene while the GPU is awake
constexpr ns ASLEEP = ms(1.5);         // the GPU never needs longer than this to wake up. More is waiting, not waking
constexpr ns COPIED = ms(.14);         // a picture has been copied to the screen this long after its refresh began
constexpr ns MARGIN = ms(.8);          // a frame starts this much earlier than the largest need of the last seconds asks for
constexpr ns EARLIEST = ms(.15);       // the copy of the picture three before is over this long after its refresh. No frame can start earlier
constexpr ns SOONEST = ms(.65);        // a frame that starts as early as possible starts this long after a refresh (0.63 ms standing still, 0.27 in flight, measured with version 0.3)
constexpr ns MEMORY = ms(1000);        // how long a slow frame counts. Calculated with the costs of 9 recorded runs (4.5 minutes): 5 s gives 16 late pictures, but one slow frame costs 3.9 ms of delay for 5 s. 1 s gives 22, half a second 38, the earliest start 32
constexpr uint64_t FIRST = 59;         // so many pictures must be known before the rule is trusted: a quarter of a second at 240 Hz
constexpr ns UNSURE = ms(.3);          // only a picture that misses its refresh by more than this in the forecast counts as late
constexpr ns BETWEEN = ms(.21);        // without VSync: from the end of a scene to the start of the next one. In between its picture is copied to the screen
constexpr ns EARLIER = ms(.2);         // without VSync: a third frame starts this much earlier than the last frames needed. Calculated with four recorded runs: without it the 1% low is 2 to 4% lower, with 0.4 the delay is 0.1 ms longer
constexpr uint64_t AFTER_SLOW = 60;    // without VSync: so many frames remember a slow one
constexpr ns EARLIER_TICK = ms(.4);    // the same as EARLIER for a frame with a game tick, whose length differs more. Calculated with five recorded runs: with 0.2 the 1% low is up to 0.7% lower, 0.6 makes no difference
constexpr uint64_t TICKS = 40;         // so many game ticks are remembered, two seconds

inline int64_t rounded(ns a, ns b) { return (a + b / 2) / b; }                                       // a / b to the nearest whole number, a >= 0
inline int64_t up(ns a, ns b) { return a <= 0 ? 0 : (a + b - 1) / b; }

// The largest of the last values, without looking through all of them each time. ROOM: more than the longest window.
template <uint32_t ROOM> class Largest {
    struct Entry { uint64_t number; ns value; } ring[ROOM]; uint64_t head = 0, tail = 0;
public:
    void add(uint64_t number, ns value) { while (tail > head && ring[(tail - 1) % ROOM].value <= value) tail--; if (tail - head == ROOM) head++; ring[tail++ % ROOM] = {number, value}; }
    void forget_before(uint64_t number) { while (head < tail && ring[head % ROOM].number < number) head++; }
    ns value() const { return head < tail ? ring[head % ROOM].value : 0; }
    void clear() { head = tail = 0; }
};

// What is usual: any rank among the last N values. part(.5) is the median.
template <int N> class Usual {
    ns recent[N] = {}, sorted[N] = {}; int count = 0, at = 0;
public:
    void add(ns v) {
        if (count == N) { int i = (int)(std::lower_bound(sorted, sorted + N, recent[at]) - sorted); memmove(sorted + i, sorted + i + 1, (size_t)(N - 1 - i) * sizeof(ns)); count--; }
        int i = (int)(std::upper_bound(sorted, sorted + count, v) - sorted); memmove(sorted + i + 1, sorted + i, (size_t)(count - i) * sizeof(ns)); sorted[i] = v; count++; recent[at] = v; at = (at + 1) % N;
    }
    ns part(double share) const { return count ? sorted[(int)((count - 1) * share + .5)] : 0; }
    int known() const { return count; }
};

// VSync: the start time is learned. For every finished picture we know how long before its refresh it would have had to start to be just in time:
//      backlog = CPU time + what was left over from the picture before,   need = backlog + time the GPU took to wake up + scene + 0.5 ms
// The next frame starts as early as the neediest picture of the last second would have wanted, plus 0.8 ms. distance: time from one picture to the next, one refresh or several.
class StartRule {
    Largest<8192> needs; uint64_t pictures = 0; ns backlog = 0;
public:
    static ns longest(ns distance) { return 3 * distance - EARLIEST; }
    // Each finished picture, in order.
    void finished(ns cpu, ns wake, ns scene, ns distance) {
        backlog = std::min(cpu + std::max<ns>(0, backlog - distance), 8 * distance);                 // the limit: after a stop of the whole game the schedule moves, nobody works off 300 ms
        needs.add(pictures, backlog + wake + scene + DEADLINE);
        uint64_t window = (uint64_t)rounded(MEMORY, distance); if (pictures > window) needs.forget_before(pictures - window);
        pictures++;
    }
    bool ready() const { return pictures >= FIRST; }
    ns lead(ns distance) const { return ready() ? std::min(needs.value() + MARGIN, longest(distance)) : longest(distance); }
    void clear() { needs.clear(); pictures = 0; backlog = 0; }
};

// How long the GPU took to wake up for a scene. If it was still busy, or waited for the copy of the picture before, it did not sleep, and nobody knows how long waking would have taken.
inline ns woke(ns sent, ns gpu_start, ns last_gpu_end, ns last_copied) {
    if (last_gpu_end > sent || last_copied > sent) return HANDOVER;
    return std::clamp<ns>(gpu_start - sent, 0, ASLEEP);
}

// VSync: which refresh the next frame is made for. This is also the moment that the world in the picture shows.
// The screen driver only knows pictures that are finished. The frame before was sent a moment ago, and if it comes too late, this one moves back as well.
class Aim {
    ns last = 0;
    static ns real(ns planned, ns ready, ns refresh) { return ready > planned + UNSURE ? planned + up(ready - planned, refresh) * refresh : planned; }
public:
    // earliest: the driver's answer. every: a picture every n-th refresh. sent: when the frame before was sent. scene: what a scene usually costs
    ns next(ns earliest, ns refresh, uint32_t every, ns sent, ns scene) {
        ns t = earliest;
        if (last && sent) { ns want = real(last, sent + HANDOVER + scene + DEADLINE, refresh) + every * refresh; if (want > t) t += rounded(want - t, refresh) * refresh; }
        return last = t;
    }
    // The frame starts now. If the usual work does not fit any more, it will be seen later than planned, and its world should know that. Not kept for the next frame: this one may still be quicker than usual, and next() will know when it was really sent.
    ns started(ns now, ns refresh, ns cpu, ns scene) const { return real(last, now + cpu + HANDOVER + scene + DEADLINE, refresh); }
    void clear() { last = 0; }
};

// No VSync: two frames in work hide the CPU's work behind the GPU's as long as it takes no longer than a picture. For more a third one is needed: the next frame starts before the one two before it is out.
// But only as early as the longest of the last 60 frames would have needed it. The game reads the mouse at the start of a frame, and in the middle it waits until the frame two before is finished (its clouds, see work() in pace.mm).
// So whatever a frame starts too early is spent waiting with an old mouse position: up to version 1.0 a whole scene in each of the 60 frames after a slow one.
// A frame with a game tick takes longer than the others. Up to version 1.1 every frame less than two pictures before a tick started at once, although most ticks are short enough to be hidden without that.
// Now the one that can take the tick waits until it is due, if the longest of the last ticks is still hidden then. Only otherwise it starts at once.
class ThirdFrame {
    Largest<64> longest, ticks; uint64_t ticked = 0;
    static bool near(ns now, ns interval, ns next_tick) { return next_tick > 0 && next_tick <= now + interval; }
public:
    void sent(uint64_t frame, ns cpu, bool tick) {
        if (!tick) longest.add(frame, cpu); else { ticks.add(++ticked, cpu); if (ticked > TICKS) ticks.forget_before(ticked + 1 - TICKS); }
        if (frame >= AFTER_SLOW) longest.forget_before(frame + 1 - AFTER_SLOW);
    }
    // false: the longest of the last frames would have been in time with two in work. scene: what a scene usually costs
    bool wanted(ns now, ns interval, ns next_tick, ns scene) const { return near(now, interval, next_tick) || HANDOVER + longest.value() + EARLIER > scene + 2 * BETWEEN; }
    // The latest moment for a third frame to start, 0 = at once. free: when the GPU will have finished the two in work
    ns start(ns now, ns interval, ns next_tick, ns free) const {
        const ns usual = free - HANDOVER - longest.value() - EARLIER; if (!near(now, interval, next_tick)) return usual;
        return ticked && next_tick <= free - HANDOVER - ticks.value() - EARLIER_TICK ? std::min(usual, next_tick) : 0;
    }
    void clear() { longest.clear(); ticks.clear(); ticked = 0; }
};
// When that will be. Metal reports the end of a scene only about 3 ms later, so everything after the last known end is calculated forward: a scene starts when the one before is over and copied, and not before the CPU has sent it.
// known, end: the last frame whose end is known, end 0 = none. sent(k): when the CPU was done with frame k. The picture three before the next frame is on the screen by now, so its scene is over.
template <class Sent> ns free_at(uint64_t next, uint64_t known, ns end, ns now, ns scene, Sent sent) {
    if (!end) { known = next - 3; end = now; }
    while (++known < next) { end = std::max(end + BETWEEN, sent(known) + HANDOVER) + scene; if (known == next - 3) end = std::min(end, now); }
    return end + BETWEEN;
}

// Frame limit. The next frame is due one period after the last one was due, not after it really started. So one late frame does not push all others back, and the limit is met exactly.
class Limiter {
    ns due = 0;
public:
    ns next(ns now, ns period) { ns t = due + period; if (due == 0 || t < now - period || t > now + period) t = now; return due = t; }   // more than one period late, or a new limit: start a new rhythm instead of hurrying
    void clear() { due = 0; }
};
// A limit that is a whole part of the refresh rate (120, 80, 60 at 240 Hz) means every 2nd, 3rd, 4th refresh. 1: the refresh rate itself is limit enough. 0: does not fit, use the limiter.
inline uint32_t every_from_limit(ns limit, ns refresh) {
    if (limit <= refresh) return 1;
    int64_t n = rounded(limit, refresh); ns off = limit - n * refresh; return n <= 8 && (off < 0 ? -off : off) * 50 <= refresh ? (uint32_t)n : 0;
}

// Time for work that can wait, for the whole frame. cpu, wake and scene: what a frame usually costs.
inline ns spare_sync(ns aim, ns started, ns cpu, ns wake, ns scene) { return std::max<ns>(0, aim - DEADLINE - scene - wake - cpu - started); }
inline ns spare_free(ns cpu, ns scene) { return std::max(ms(1), scene + ms(.1) - cpu); }              // 1 ms more than usual, or more where the frame would only wait for the GPU
// What is left of it in the middle of a frame. Time beyond the usual work (a tick, or the work that can wait itself) is taken off.
inline ns left_now(ns spare, ns cpu, ns elapsed) { return std::max<ns>(0, spare - std::max<ns>(0, elapsed - cpu)); }

} // namespace mf::pace
