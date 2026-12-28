// clock.mm: when each refresh of the screen starts. A CADisplayLink on a thread of its own feeds the rhythm of schedule.h.
// Its ticks are exact to about a microsecond while presents are synced, but presents with sync off move them, although the screen goes on as before. That is why everybody who presents tells the clock.
#include "presenter.h"
#include <mach/mach_init.h>
#include <mach/mach_time.h>
#include <mach/thread_act.h>
#include <mach/thread_policy.h>
#include <pthread.h>

@interface MFRefreshTicks : NSObject { @public mf::screen::Clock* clock; }
- (void)tick:(CADisplayLink*)link;
@end
@implementation MFRefreshTicks
- (void)tick:(CADisplayLink*)link { if (!clock->deaf) clock->tick(link.timestamp, link.duration); }
@end

namespace mf::screen {

static uint64_t mach_ticks(double seconds) { static const mach_timebase_info_data_t t = [] { mach_timebase_info_data_t x; mach_timebase_info(&x); return x; }(); return (uint64_t)(seconds * 1e9 * t.denom / t.numer); }
void sleep_until(double t) { if (t > now()) mach_wait_until(mach_ticks(t)); }
void real_time() {
    thread_time_constraint_policy_data_t p = {(uint32_t)mach_ticks(1 / 240.), (uint32_t)mach_ticks(.0005), (uint32_t)mach_ticks(.001), 1};
    kern_return_t r = thread_policy_set(pthread_mach_thread_np(pthread_self()), THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&p, THREAD_TIME_CONSTRAINT_POLICY_COUNT);
    if (r != KERN_SUCCESS) log_line("screen: macOS refuses the real-time priority (%d). Pictures may come late", r);
}

Clock::Clock(NSScreen* s) : fixed(s && s.minimumRefreshInterval > 0 && s.maximumRefreshInterval - s.minimumRefreshInterval < 1e-5), nominal(s ? s.minimumRefreshInterval : 0),
                            display(s ? [s.deviceDescription[@"NSScreenNumber"] unsignedIntValue] : 0) {
    if (!s || !(nominal > 0)) return;
    thread = std::thread([this, s] { @autoreleasepool {
        pthread_setname_np("metalbutter refresh clock"); pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0); loop = CFRunLoopGetCurrent();
        MFRefreshTicks* target = [MFRefreshTicks new]; target->clock = this; CADisplayLink* link = [s displayLinkWithTarget:target selector:@selector(tick:)];
        float hz = (float)(1 / nominal); link.preferredFrameRateRange = CAFrameRateRangeMake(hz, hz, hz); [link addToRunLoop:NSRunLoop.currentRunLoop forMode:NSDefaultRunLoopMode];
        while (!stop) @autoreleasepool { if (CFRunLoopRunInMode(kCFRunLoopDefaultMode, .25, false) == kCFRunLoopRunFinished) sleep_until(now() + .05); }     // "finished" means that the link is dead, for example with an unplugged screen
        [link invalidate];
    } });
}
Clock::~Clock() {
    stop = true; if (thread.joinable()) { if (CFRunLoopRef r = loop) CFRunLoopStop(r); thread.join(); }
    __atomic_store_n(&shared->next_refresh, 0, __ATOMIC_RELEASE);
}
void Clock::tick(double t, double length) { { Guard g(lock); rhythm.tick(t, length); } publish(); }
void Clock::publish() {
    int64_t next = 0, length = 0; { Guard g(lock); double t = now(); if (rhythm.steady(t)) { next = to_ns(rhythm.after(t)); length = to_ns(rhythm.period); } }
    if (length) __atomic_store_n(&shared->refresh_period, length, __ATOMIC_RELEASE); __atomic_store_n(&shared->next_refresh, next, __ATOMIC_RELEASE);
}

} // namespace mf::screen
