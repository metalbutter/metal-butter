// schedule.h: when things happen on the screen. Pure arithmetic: no Metal, no threads, no clock of its own. The presenter and tests/screen/schedule.mm run the same code, the test with a made-up clock.
// All times are seconds on the clock of mf::now_ns(). V is always the start of a refresh.
//
// The idea: one buffer stays on the screen and every finished picture is copied into it. The screen reads the buffer from top to bottom, so a picture is copied in two parts, each while the screen reads the other one:
//      upper part: 1.4 or 2.0 ms before V (the screen still reads lower rows of the old picture),  lower part: at V (the screen has just left the bottom and starts again at the top)
// Measured on the 4K 240 Hz screen: row 0 is read about 0.1 ms after V, row y at V + 0.34 ms + y * 1.715 us, the last row 0.15 ms before the next V.
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <string>

namespace mf::screen {

constexpr double CUT = .45;             // border between the upper and the lower part, as a share of the height
constexpr double LATEST = .00035;       // a picture must be finished this long before its refresh
constexpr double DOZE = .0014, ASLEEP = .0011;   // after so long without work the graphics chip may doze, and then a copy must be sent this long before its refresh
constexpr double ROOM = .00062;         // the copies need this much time without a scene for every picture
constexpr double NEVER = 1e300;
constexpr double VERIFIED_HZ[] = {240}; // refresh rates at which the display chips' own counters have confirmed one whole new picture per refresh. At 60 and 120 Hz they have not

constexpr int VERIFIED_MACOS[] = {27};  // main versions of macOS on which tests/screen/hand_on_screen.mm has passed. Apple tolerates writing into a presented buffer, but does not promise it

inline bool verified_system(int version) { for (int v : VERIFIED_MACOS) if (version == v) return true; return false; }
inline bool verified(double period) { for (double hz : VERIFIED_HZ) if (period > 0 && std::fabs(1 / period - hz) < hz * .005) return true; return false; }

// When the upper part is copied. The graphics chip dozes off after about 1.5 ms without work. An awake one starts a copy after 0.1 ms, a dozing one needs 0.5 to 0.9 ms, and 1.7 ms after a long rest. So 2.7 ms before V we look:
// has the scene ended already, the chip will doze, and the copy is sent 2.0 ms before V. Else 1.4 ms before V or as soon as the scene is finished: then it is still awake, also for the lower part, and the next scene can start early.
inline double look(double V, double period) { return V - std::min(.0027, .65 * period); }
inline double send(double V, double period, bool dozes) { return V - (dozes ? std::min(.0020, .48 * period) : std::min(.0014, .336 * period)); }
inline double upper_deadline(double V, double period) { return V + period * .02; }           // the copy must have ended by then, or the screen may have read old rows
inline double lower_deadline(double V, double period) { return V + period * .95 * CUT; }

// Brings one finished picture to the screen in the refresh that starts at V. false: it was not finished in time and nothing was copied, so the old picture stays whole for one more refresh.
// World is the machine: double now();  void sleep(double until);  bool finished(double deadline);  void copy(bool lower, double deadline);
template <class World> bool deliver(World& w, double V, double period) {
    w.sleep(look(V, period)); bool dozes = w.finished(0); double worked = dozes ? -NEVER : w.now();                    // worked: the last moment at which the chip certainly had work
    w.sleep(send(V, period, dozes)); if (!w.finished(0)) worked = w.now(); if (!w.finished(V - LATEST)) return false;
    double t = w.now(); if (t > V - (t - worked < DOZE ? LATEST : ASLEEP) + 1e-4) return false;                        // this thread itself was woken too late
    w.copy(false, upper_deadline(V, period)); w.sleep(V); w.copy(true, lower_deadline(V, period)); return true;
}

// The start times of the refreshes, learned from the ticks of a display link. The ticks are exact to about a microsecond while presents are synced. But every present with sync off moves all later ticks by up to half
// a refresh, although the screen itself goes on as before. So the rhythm is told about every present: it learns only from ticks well after a synced present was shown, and otherwise goes on by itself.
// It is exact, so that is good for 15 times as long as it could learn before.
struct Rhythm {
    double ref = 0, period = 0;                                               // start of a refresh, and their distance
    double duration = 0, first = 0, known = 0, last = 0, shift = 0, trust = NEVER, since = NEVER, count = 0; int n = 0, odd = 0, half = 0, fresh = 0; bool expired = false; uint64_t turn = 0;

    // false while the rhythm is unknown: at the start, after the screen slept or changed its rate, and after a long time without a synced present
    bool steady(double t) { if (t > since + 15 * (known - first)) expired = true; return n > 60 && !expired && odd < (trust == NEVER ? 12 : 3) && half < 4 && t < last + .05; }
    double after(double t) const { return ref + std::ceil((t - ref) / period) * period; }                                                    // the first refresh at or after t
    double next(double V, int step = 1) const { return after(V + period * (step - .5)); }                                                    // `step` refreshes after V, even if the rhythm has been corrected a little since
    uint64_t present(bool synced, double t) { if (!synced) { if (since == NEVER) since = t; turn++; trust = NEVER; } return turn; }          // before every present
    void shown(double t, uint64_t which) { if (which == turn && trust == NEVER) { trust = t + 8 * duration; since = NEVER; } }                // when a synced present was shown; which: what present() returned for it
    std::string state(double t) const { char s[200]; snprintf(s, sizeof s, "%d ticks, %d odd, %d half, last %.0f ms ago, %s%s", n, odd, half, 1e3 * (t - last), expired ? "too long without a synced present, " : "",
        trust == NEVER ? "waits for a synced present" : "trusted"); return s; }

    void tick(double t, double length) {                                      // t: when the display link says that a refresh started, length: its idea of the period
        bool good = t > trust; duration = length; if (n && (t > last + .05 || odd > 30 || half > 30)) n = 0; last = t;                       // no tick for a while, or a new rhythm: start over
        if (n == 0) { if (good) { first = ref = known = t; period = length; count = shift = 0; odd = half = 0; n = 1; } return; }
        double k = std::round((t - ref) / period); if (k < 1) return; if (!good) fresh = 0; half = k > 1 ? half + 1 : 0; double e = t - ref - k * period; ref += k * period; count += k;
        if (n <= 60) { if (!good || std::fabs(e) > 1e-4) { n = 0; return; } }
        else if (!good) { if (std::fabs(e - shift) > 4e-5) { shift = e; odd++; } else odd = 0; return; }                                       // moved ticks: only watch whether the screen still ticks evenly
        else if (std::fabs(e) > 4e-4 && !expired) { odd++; return; }
        odd = 0; n++; fresh++; ref += (n <= 60 ? 1 : std::max(.02, 1. / fresh)) * e; period = (t - first) / count; known = t; if (fresh > 8) expired = false;
    }
};

// GPU time per picture, and how many refreshes a picture gets because of it. A scene that does not fit never tears, its picture only comes one refresh later. So there is no hurry: nothing changes before 0.1 s.
struct Load {
    uint32_t every = 0;                                                       // 1: every refresh gets a picture, heavier scenes go to macOS. 0: heavier scenes get every second refresh. n: always every n-th refresh
    double cost = 0, ended = 0, over = 0, light = 0, changed = 0, trial = 3, heavy_until = 0; int gear = 1; bool trying = false; uint32_t changes = 0;

    int step() const { return every ? (int)every : gear; }
    bool heavy(double t) const { return t < heavy_until; }                    // too heavy for the on-screen copy: macOS VSync
    void shift(int to, double t) { gear = to; changed = t; over = light = 0; changes++; }
    void add(double start, double end, double period) {                       // of every picture, in order: when the graphics chip started and finished its scene
        double x = end - std::max(start, ended); ended = end; if (x <= 0) return;
        cost += (std::min(x, 2 * step() * period) - cost) * .1;               // one single long scene (an upload) must not change the mode
        double most = step() * period - ROOM; bool was = heavy(end);
        if (cost > (was ? most - .0003 : most)) { if (!over) over = end; } else over = 0;
        if (every || gear > 1) { if (over && (was || end >= over + .1)) heavy_until = end + 1; }
        else if (over && end >= over + (trying ? .4 : .1)) { trial = trying && end < changed + 2 ? std::min(60., 2 * trial) : 3; trying = false; shift(2, end); return; }
        if (every || gear == 1 || was) return;
        // Back to every refresh: when the scenes have been short for 2 s. But a chip with little to do lowers its clock, and the same scene then takes up to 1.6 times as long. So now and then it is simply tried: if the scenes
        // are still too long, every picture comes one refresh late, which looks exactly like before.
        double fits = period - ROOM - .00035; if (cost < fits) { if (!light) light = end; } else light = 0;
        if (light && end >= light + 2) { trying = false; shift(1, end); } else if (cost < 1.6 * fits && end >= changed + trial) { trying = true; shift(1, end); }
    }
};

// Copies that ended when the screen may already have been there, and presents that macOS never showed. The second late copy within a second stops the on-screen copy for 0.5 s, and for longer if that happens again and again.
// After the third such pause within five minutes it stays off.
// And copies that failed. When another program crashes the graphics chip, macOS starts the chip again for everybody: what was on it fails as if it had taken too long, and a moment later all is well (see gpu_result in core.mm). So after such an error the
// on-screen copy comes back when `enough` pictures in a row were fine on macOS's way. The third time it stays off, because then the mistake may be our own, and each one stops all programs for a moment. So it does after any other error.
struct Trust {
    double until = 0, last = 0, pause = 0, unseen = 0, first = 0; uint32_t late = 0, pauses = 0, failures = 0, fine = 0; bool given_up = false, failed = false, broken = false;     // failed: for now, broken: for good
    bool doubt(double t) const { return t < until || failed || broken; }
    void failure(bool passing) { fine = 0; if (!failed) failures++; failed = true; if (!passing || failures > 2) broken = true; }     // several copies that fail together are one failure
    void drawn(uint32_t enough, bool clean) { if (failed && ++fine >= enough && clean) failed = false; }                             // clean: no other error of the chip is remembered
    void too_late(double t, bool counts = true) {                             // counts: false for the first pictures after the start, because the chip may still sleep
        late++; if (!counts) return;
        if (t > last + .003 && t < last + 1 && !doubt(t)) {                   // less than 3 ms apart: the same refresh. In a pause already: the same trouble
            pause = t < until + 10 ? std::min(8., std::max(.5, 2 * pause)) : .5; until = t + pause; if (t > first + 300) { first = t; pauses = 0; } if (++pauses >= 3) given_up = true;
        }
        last = t;
    }
    void unanswered(double t) { unseen = t < until + 10 ? std::min(8., std::max(.5, 2 * unseen)) : .5; until = std::max(until, t + unseen); }   // three buffers on their way and macOS says of none that it was shown, or there is no buffer at all
};

// Does macOS put the screen's picture together itself? It does for as long as any program records or shares the screen or the game's window, and then the screen shows only our normal presents: the on-screen copy cannot be seen.
// macOS marks a buffer of ours as in use only for the 0.2 to 0.4 ms in which it reads it for that, once per present and some milliseconds after it. A buffer that the display chips show directly is never marked. composed.mm asks the buffers about 2000 times a second
// and tells here each time it finds one in use that was free before. Yes: 6 such finds in a row, none more than 0.25 s after the one before, the last at least 0.15 s after the first. No again: none for `hold` seconds.
// When something on top changes, macOS reads the buffers for a moment too (the on-screen copy answers with normal presents for 80 ms). That says nothing, so the 0.15 s after a change do not count. A recording begins with such
// a change, because macOS puts its sign that the screen is recorded into the corner, and ends with one a second after the recorder has stopped.
struct Composed {
    double first = 0, last = 0, blind = 0, hold = .5, released = -NEVER; int n = 0; bool on = false;
    void change(double t) { blind = t + .15; }                                // something on top has changed, or the game is not alone on its screen
    void read(double t) {                                                     // a buffer was found in use
        if (t < blind) return; if (!n || t > last + .25) { first = t; n = 0; } n++; last = t;
        if (!on && n >= 6 && t >= first + .15) { on = true; hold = t < released + 1.5 ? std::min(8., 2 * hold) : .5; }   // back again at once: the way back was a mistake, so wait longer the next time
    }
    bool look(double t) { if (on && t > std::max(last, blind) + hold) { on = false; released = t; n = 0; } return on; }
};

// Without VSync the normal presents keep to a grid of `gap` refreshes. The next one after a present at t: a step after the planned one, unless that was missed. Never more than a step after t: the extra presents after a change on
// top come before their turn, and when each of them moved the plan on by a whole step, no normal present came for 0.1 to 0.2 s afterwards. A recorder got no picture in that time.
inline double next_on_grid(double planned, double t, int gap, double period) { double at = planned + gap * period; return at < t + .5 * period || at > t + gap * period ? t + gap * period : at; }

// Which way the next picture takes, and why. The numbers are those of MF_MODE_*
enum class Way : uint32_t { None = 0, MacSync = 1, MacFree = 2, BeamSync = 3, BeamFree = 4 };
inline bool on_screen(Way w) { return w >= Way::BeamSync; }
struct Facts { bool vsync = true, fills = true, fixed = true, verified = true, steady = true, ready = true, heavy = false, doubt = false, given_up = false, system = true, composed = false; };
inline Way choose(const Facts& f, const char** why = nullptr) {
    const char* no = !f.system ? "nobody has tested the on-screen copy with this version of macOS yet" : !f.fills ? "the game does not fill the screen or is not visible" : !f.fixed ? "the screen has no fixed refresh rate" : f.composed ? "macOS puts the picture together itself, as it does while the screen is recorded or shared" : f.vsync && !f.verified ? "nobody has tested this refresh rate"
        : f.vsync && f.given_up ? "copies came too late three times" : f.doubt ? "copies came too late or failed, or macOS did not show a buffer" : f.vsync && f.heavy ? "the scenes need the graphics chip for too long"
        : f.vsync && !f.steady ? "the rhythm of the screen is not known yet" : !f.ready ? "warming up" : nullptr;
    if (why) *why = no ? no : "everything fits"; return no ? (f.vsync ? Way::MacSync : Way::MacFree) : f.vsync ? Way::BeamSync : Way::BeamFree;
}

} // namespace mf::screen
