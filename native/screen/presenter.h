// presenter.h: the parts of the on-screen copy. Only this package and its tests include this file.
//
//   Driver     (screen.mm)     what the game's frames talk to. Decides for every picture: on-screen copy or door's normal driver
//   Presenter  (presenter.mm)  the real-time thread that copies pictures into the buffer on the screen, and the few normal presents that keep macOS from taking over
//   Clock      (clock.mm)      knows when each refresh starts
//   Watch      (watch.mm)      windows on top, full screen, menu bar and title bar
//   Composition (composed.mm)  notices that macOS puts the picture together itself, as it does while the screen is recorded or shared
//   schedule.h                 all rules about time, as pure arithmetic
//
// The layer has only one user at a time. Normal way -> on-screen copy: the presenter waits until the normal driver has handed over its last picture. The other way round: the first normal frame waits, before it is sent, until
// the presenter has brought out its last picture and has let go of its drawables.
#pragma once
#include "mf_internal.h"
#include "schedule.h"
#import <AppKit/AppKit.h>
#import <IOSurface/IOSurfaceObjC.h>
#include <functional>
#include <memory>
#include <mutex>
#include <os/lock.h>
#include <thread>

namespace mf::screen {

// Only ever held for moments. While the real-time thread waits for it, the holder runs with the same priority.
struct Lock { os_unfair_lock raw = OS_UNFAIR_LOCK_INIT; void lock() { os_unfair_lock_lock(&raw); } void unlock() { os_unfair_lock_unlock(&raw); } };
using Guard = std::lock_guard<Lock>;

inline double now() { return now_ns() * 1e-9; }
void sleep_until(double t);
void real_time();                                       // this thread wakes a few microseconds late instead of up to 0.3 ms. Needs no special rights, is meant for threads that sleep nearly all the time

// ---------- when the refreshes start ----------
class Clock {
public:
    explicit Clock(NSScreen* screen);                   // main thread
    explicit Clock(double made_up) : fixed(true), nominal(made_up), display(0) {}                    // tests: this period, and somebody else calls tick()
    ~Clock();
    const bool fixed; const double nominal; const CGDirectDisplayID display;                       // has the screen one fixed rate, and which period does macOS name for it
    bool steady() { Guard g(lock); return rhythm.steady(now()); }
    bool waits() { Guard g(lock); return rhythm.trust == NEVER; }                                    // for the news that a synced present was shown
    double period() { Guard g(lock); return rhythm.period > 0 ? rhythm.period : nominal > 0 ? nominal : 1 / 60.; }
    double after(double t) { Guard g(lock); return rhythm.period > 0 ? rhythm.after(t) : t; }
    double next(double V, int step) { Guard g(lock); return rhythm.next(V, step); }
    double silent() { Guard g(lock); return now() - std::max(rhythm.last, born); }                   // seconds since the last tick
    uint64_t present(bool synced) { Guard g(lock); return rhythm.present(synced, now()); }          // before every present of this layer, whoever makes it
    void shown(double t, uint64_t which) { Guard g(lock); rhythm.shown(t, which); }                  // when a synced present was shown
    std::string state() { Guard g(lock); return rhythm.state(now()); }
    void tick(double t, double length);
    void publish();                                     // writes next_refresh and refresh_period of mf_shared
    void disturb(double seconds) { Guard g(lock); rhythm.ref += seconds; }                           // tests: the clock suddenly is wrong
    std::atomic<bool> deaf{false};                      // tests: ticks are lost, as if the screen slept
private:
    Lock lock; Rhythm rhythm; const double born = now(); std::thread thread; std::atomic<bool> stop{false}; std::atomic<CFRunLoopRef> loop{nullptr};
};

// ---------- what lies on top of the game ----------
class Watch {
public:
    // changed: something on top has appeared, gone or moved, or the game is back in front. Any thread. screens: perhaps another screen, resolution or rate (macOS also says so when only the menu bar has gone); surely = the screen
    // has slept. Main thread
    Watch(NSWindow* window, std::function<void()> changed, std::function<void(bool surely)> screens);    // main thread
    ~Watch();                                           // main thread
    std::atomic<bool> covered{true};                    // the game does not fill its screen or is not visible. True until the first look
    std::atomic<bool> on_top{false};                    // another window lies on the game. The pointer does not count
    std::atomic<bool> lazy{true};                       // macOS presents: a look every 100 ms is enough. Else every 20 ms
    std::atomic<uint32_t> looks{0}, changes{0};
    void aim();                                         // main thread: the window may be on another screen or have another size
    static void hide_bars(NSWindow* window);            // main thread: takes menu bar and title bar off a full-screen window
    void event(uint32_t event);                         // MF_EVENT_*, any thread
    std::string what() { Guard g(lock); return before; }
private:
    void look(); void hide() { covered = true; gone = now(); }
    NSWindow* const window; const std::function<void()> changed; const std::function<void(bool)> screens; NSArray* observers = nil; NSArray* workspace = nil; dispatch_queue_t queue; dispatch_source_t timer = nil;
    Lock lock; CGWindowID number = 0; CGRect area = CGRectNull; std::string before = "?"; std::atomic<double> gone{0}; std::atomic<bool> urgent{true}; double looked = 0;
};

// ---------- does macOS put the picture together itself? ----------
class Composition {
public:
    Composition(const std::atomic<bool>& covered, const std::atomic<bool>& on_top);                   // from Watch
    ~Composition();
    void close();                                       // ends the thread, before Watch goes. buffer() may still be called afterwards
    std::atomic<bool> on{false};                        // yes, and for a while already: every picture has to go the normal way. See Composed in schedule.h
    std::atomic<bool> needed{false};                    // the on-screen copy is in use, was a moment ago, or would be but for this: ask about 2000 times a second. Else 50 times
    std::atomic<uint64_t> looks{0}, reads{0}, own{0};   // laboratory: how often the buffers were asked, how often one was found in use well after its picture was in it, and how often from that moment on
    std::atomic<uint32_t> delays[32] = {};              // laboratory: how long after our copy into it had ended a buffer was found in use, in steps of 0.5 ms. The last one: not ended yet
    void buffer(id<MTLTexture> texture, double copied); // a buffer of the window's layer. copied 0: immediately before it is presented. Else: when our copy of the picture into it ended on the graphics chip. Any thread
    void changed() { Guard g(lock); rule.change(now()); }                                             // something on top has changed. Any thread
    void forget();                                      // the layer gets other buffers
private:
    struct Buffer { IOSurface* surface; bool used; double ready, free; };   // ready: when the picture of its last present was in it, NEVER = not yet. free: when it was last seen not in use
    void run(); const std::atomic<bool>& covered; const std::atomic<bool>& on_top; Lock lock; Composed rule; std::vector<Buffer> buffers; std::atomic<bool> stop{false}; std::thread thread;
};

// ---------- the copies ----------
struct Counts {                                         // since the presenter was made
    uint64_t pictures = 0, repeated = 0, presents = 0, unseen = 0; uint32_t late_copies = 0, changes = 0, gear_changes = 0; int step = 1; double cost = 0;   // repeated: refreshes in VSync mode that showed the old picture again. unseen: presents that macOS left out. cost: GPU seconds per scene
    double upper_margin = 1, lower_margin = 1;          // smallest time between the end of a copy and the moment the screen reads its rows, in seconds. Negative: late
};
struct Settings {
    uint32_t width = 0, height = 0; bool vsync = true;
    uint32_t every = 0;                                 // see Load in schedule.h
    int keep_alive = 12, rehearsals = 16, probation = 16;   // refreshes between two normal presents; copies into a private picture before the first real one; pictures after each start whose late copies do not count
    uint32_t enough = 600;                              // good pictures before the on-screen copy comes back after a failed copy, as FINE in core.mm
    uint32_t presents = 60;                             // see Presenter::set_presents
    int restless = 2; double calm = .08;                // after a change on top: refreshes between two normal presents, for so many seconds
    bool untested = false;                              // laboratory: also at refresh rates and with versions of macOS that nobody has checked
    bool blind = false;                                 // tests: a layer without a window says nothing about its presents until the next one comes, so take them as shown at once
    double made_up = 0;                                 // tests: there is no window. Behave as if there were a screen with this period; the test ticks its clock and sets `covered` and `on_top` of the driver
};

class Presenter {
public:
    static constexpr uint64_t RING = 4;                 // three frames can be in work, the fourth is being recorded
    // covered, on_top: from Watch. composed: from Composition. fits: the picture is exactly as big as the screen
    Presenter(CAMetalLayer* layer, std::shared_ptr<Clock> clock, const std::atomic<bool>& covered, const std::atomic<bool>& on_top, const std::atomic<bool>& composed, bool fits, SurfaceDriver* normal, const Settings& s, std::shared_ptr<Composition> composition = nullptr);
    ~Presenter();
    bool open();                                        // false: mf_last_error() says why
    void close();                                       // main thread. Brings out what was sent, lets go of the layer, ends the thread

    // ---------- render thread ----------
    id<MTLTexture> target() const { return ring[sent % RING]; }                                    // for the next picture. Only when way() allows it
    void before_commit();
    uint64_t after_commit(uint64_t frame, uint64_t normal);                                         // normal: the last frame that went the normal way. Returns the number of this picture, from 0
    void leave(double until);                           // the next frame goes the normal way: waits until the layer is free, a few refreshes at most
    void scene(double start, double end) { double p = clock->period(); Guard g(state->lock); state->load.add(start, end, p); if (state->trust.failed) state->trust.drawn(o.enough, !__atomic_load_n(&shared->gpu_error, __ATOMIC_RELAXED) && copied.signaledValue >= given); }    // GPU times of each picture, also of those that went the normal way. After a failed copy the queue "copies" must have come through, too

    // ---------- any thread ----------
    Way way(const char** why = nullptr);                // what the next picture may use right now
    void changed();                                     // something on top has changed: normal presents now and for the next 80 ms, because one change comes in several steps
    bool hopeless() { Guard g(state->lock); return state->trust.given_up || state->trust.broken; }   // the on-screen copy stays off until somebody makes a new presenter
    void set_every(uint32_t n) { Guard g(state->lock); state->load.every = n; }
    void set_presents(uint32_t per_second) { presents = per_second; }                               // normal presents per second. 60, the standard: programs that only see normal presents (recorders, the Metal HUD) get an even 60 pictures per second. 0: as few as macOS needs, one every keep_alive refreshes
    uint64_t copied_pictures() const { return copied.signaledValue; }                               // so many pictures are out
    bool wait_copied(uint64_t pictures, int64_t until_ns);
    bool refresh(uint64_t picture, int64_t* when, int64_t* period);
    mf_status read(void* out, uint64_t bytes);          // the buffer that is on the screen
    Counts counts();
    void spoil(double seconds) { late_on_purpose = seconds; }                                       // tests: copies are sent this much too late
    void fail_copies(int n, int code = MTL4CommandQueueErrorTimeout) { state->code = code; state->fail = n; }    // tests: the next n copies are reported as failed, although they are fine

private:
    static constexpr int SLOTS = 32;
    struct State { Lock lock; Load load; Trust trust; Counts counts; std::atomic<double> unsure{0}; double way[64] = {}; uint32_t ways = 0; std::atomic<int> fail{0}, code{0}; };          // Metal's handlers write here and may outlive the presenter. way: how long the last presents took to the screen. fail, code: see fail_copies
    struct Live { id<CAMetalDrawable> drawable; id<MTLTexture> texture; std::shared_ptr<std::atomic<double>> shown; double sent; double due = 0; };   // a buffer on the screen or on its way there. shown: 0 = no answer yet, -1 = macOS left it out. due: nobody can see it before, so until then it does without the newer pictures
    struct Picture { uint64_t frame = 0, normal = 0; };
    struct Plan { uint64_t picture = 0; double V = 0; int step = 1; bool valid = false; };
    struct Question { id<MTLBuffer> into; id<MTLResidencySet> set; dispatch_semaphore_t done; std::atomic<int> result{0}; };    // result: 1 = read, -1 = nothing there, -2 = the graphics chip stands still
    struct Screen; struct Rehearsal;                    // the two worlds of deliver() in schedule.h

    void run(); void rest(uint32_t bell); void idle(uint32_t bell); bool rehearse(); bool make_ring(); void take_over(); void show_synced(); void show_free();
    void present(id<CAMetalDrawable> d, uint64_t picture, bool synced, bool alone); void keep_alive(bool old = false); void fetch(); id<CAMetalDrawable> ask(double seconds); void retire(); void finish(Way w, double made, double shown, uint32_t flags = 0); void let_go(); void answer();
    id<MTL4ComputeCommandEncoder> begin(); void commit(void (^ended)(double end)); void copy(id<MTLTexture> from, id<MTLTexture> to, NSUInteger y0, NSUInteger y1, void (^ended)(double end) = nil);
    int gap() const { return presents ? std::max(1, (int)std::lround(1 / (presents * clock->period()))) : o.keep_alive; } bool dense() const { return presents && gap() < o.keep_alive; } double unseen_until(double sent); double catch_up();
    void lend(); void ring_bell(); void wait_bell(uint32_t seen, double until); void note(Way w, const char* why); void say(const std::string& text); Facts facts(); double patience() const { return closing ? closing_since + 3 : NEVER; }

    CAMetalLayer* const layer; const std::shared_ptr<Clock> clock; const std::atomic<bool>& covered; const std::atomic<bool>& on_top; const std::atomic<bool>& composed; const std::shared_ptr<Composition> composition; const bool fits; SurfaceDriver* const normal; const Settings o; const NSUInteger W, H, C;
    const std::shared_ptr<State> state = std::make_shared<State>();
    id<MTL4CommandQueue> copies; id<MTL4CommandBuffer> commands; id<MTL4CommandAllocator> allocators[SLOTS]; id<MTLSharedEvent> rendered, copied, slots; id<MTLResidencySet> pictures, lent; id<MTLTexture> ring[RING];
    uint64_t slot = 0; dispatch_queue_t helper; std::thread thread;
    // render thread
    uint64_t sent = 0; bool attached = false;
    // both sides
    std::atomic<uint64_t> given{0}, out{0}; Picture info[16]; std::atomic<uint32_t> bell{0}; std::atomic<bool> held{false}, ready{false}, leaving{false}, closing{false}, nudge{false}; std::atomic<double> restless{0}, late_on_purpose{0}; std::atomic<uint32_t> presents{0}; double closing_since = 0;
    Lock plan_lock; Plan plan; struct Asked { uint64_t picture = ~0ull; double when = 0; } asked_for[16]; Lock question_lock; std::shared_ptr<Question> question;
    Lock spare_lock; id<CAMetalDrawable> spare; double spare_from = 0; bool fetching = false; uint32_t hold = 0;
    // presenter thread. k: the picture it is working on, V: the refresh it is made for, first_V: the first one that was tried for picture k
    std::vector<id<MTLTexture>> before;                 // the textures of `live` at the present before the last one: copies into them may still be on their way
    std::vector<Live> live; uint64_t k = 0, tried = ~0ull, since_start = 0; double V = 0, first_V = 0, last_present = 0, next_present = 0, last_look = 0, noted_from = 0, starved = 0; bool in_step = false, brought = false, no_memory = false, told = false; Way last_way = Way::None; int rehearsed = 0, last_step = 1; uint32_t noted = 0;
};

// ---------- what the frames talk to ----------
class Driver final : public SurfaceDriver {
public:
    Driver(CAMetalLayer* layer, NSWindow* window, SurfaceDriver* normal, const Settings& s = {});    // takes over `normal`
    ~Driver() override;
    mf_status configure(uint32_t width, uint32_t height, uint32_t present) override;
    id<MTLTexture> target(uint64_t frame) override; void before_commit(uint64_t frame) override; void after_commit(uint64_t frame) override; mf_status present(uint64_t frame) override;
    void event(uint32_t event) override; uint64_t handed_over() override; bool wait_handed_over(uint64_t frame, int64_t until_ns) override; bool wait_taken(uint64_t frame, int64_t until_ns) override; bool refresh(uint64_t frame, int64_t* when, int64_t* period) override;
    mf_status read(void* out, uint64_t bytes, uint32_t* width, uint32_t* height) override;
    void watch_capture(bool on) override { if (!on && composition) { composition->close(); composition->on = false; } }
    void set_presents(uint32_t per_second) override;             // see Presenter. Any time, it needs no new presenter
    void set_every(uint32_t n);                         // 0 = by load, 1 = all, n = a new picture every n-th refresh. Meant for mf_pace_desc.every, which has no way to get here yet
    std::shared_ptr<Presenter> presenter() { Guard g(lock); return beam; }                          // tests and laboratory
    std::shared_ptr<Clock> refresh_clock() { Guard g(lock); return clock; }
    Watch* watcher() { return watch.get(); }
    Composition* composing() { return composition.get(); }
    std::atomic<bool> covered{false}, on_top{false}, composed{false};    // only used without a window, see made_up
private:
    struct Entry { uint64_t frame = 0, picture = 0, turn = 0; uint32_t generation = 0; bool beam = false; };   // turn: what the clock said to a normal present. generation: which presenter had the picture
    struct Place { CGDirectDisplayID id = 0; NSSize size = NSZeroSize; double shortest = 0, longest = 0; bool operator==(const Place& p) const { return id == p.id && NSEqualSizes(size, p.size) && shortest == p.shortest && longest == p.longest; } } place;
    Place look() const; void gently(); void build(bool new_clock); void dismiss(); void screens_changed(bool surely); void feed(); void record(const Entry& e); Entry newest(uint64_t frame);
    CAMetalLayer* const layer; NSWindow* const window; const std::unique_ptr<SurfaceDriver> normal; Settings settings; std::unique_ptr<Watch> watch; std::shared_ptr<Composition> composition;    // shared with the normal driver's thread, which outlives the rest
    Lock lock; std::shared_ptr<Presenter> beam; std::shared_ptr<Clock> clock; Entry entries[64]; uint64_t pictures = 0;    // guarded, because pace may ask from any thread
    std::atomic<uint32_t> generation{0}; uint64_t current = 0, normal_frame = 0, fed = 0; bool current_beam = false, last_beam = false; id<MTLTexture> current_texture; double restarted = 0, hoped = 0; uint32_t asked = MF_PRESENT_SYNC;   // render thread, `generation` for everybody
};

} // namespace mf::screen
