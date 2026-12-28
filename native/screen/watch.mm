// watch.mm: what lies on top of the game, whether the game fills its screen, and the menu bar and title bar.
// Why it is needed: when something on top changes, macOS puts the picture together itself and shows a snapshot of our buffer until the next normal present. No public call tells us about it, so the window list is asked 50 times
// a second on a background queue. That costs 0.2 to 0.8 ms per look and needs no permission. Names of other programs are neither read nor logged.
// SDL owns the window's delegate, so everything else comes through notifications. They arrive on the main thread while SDL asks for events, that is between two frames.
#include "presenter.h"

namespace mf::screen {

// "" = nothing, a list of sizes = windows on top, "!" = the game does not fill its screen or is not visible. The pointer is told apart: it needs a new present too, but not one with sync off.
static std::string on_top_of(CGWindowID game, CGRect area, bool& pointer) { @autoreleasepool {
    std::string found; bool mine = false; NSArray* list = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionOnScreenAboveWindow | kCGWindowListOptionIncludingWindow, game));
    const int cursor = CGWindowLevelForKey(kCGCursorWindowLevelKey);
    for (NSDictionary* w in list) {
        CGRect r = CGRectNull; if (NSDictionary* b = w[(id)kCGWindowBounds]) CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)b, &r);
        if ([w[(id)kCGWindowNumber] unsignedIntValue] == game) { mine = CGRectContainsRect(r, area); continue; }          // the game's own window is missing from the list when its Space is not shown
        if ([w[(id)kCGWindowAlpha] doubleValue] <= 0 || !CGRectIntersectsRect(r, area)) continue;
        int level = [w[(id)kCGWindowLayer] intValue]; if (level >= cursor) { pointer = true; continue; }
        char t[96]; snprintf(t, sizeof t, "level %d, %.0f x %.0f at %.0f, %.0f; ", level, r.size.width, r.size.height, r.origin.x, r.origin.y); found += t;
    } return mine ? found : "!";
} }

Watch::Watch(NSWindow* w, std::function<void()> c, std::function<void(bool)> s) : window(w), changed(std::move(c)), screens(std::move(s)), queue(dispatch_queue_create("metalbutter.watch", DISPATCH_QUEUE_SERIAL)) {
    aim(); hide_bars(window); NSNotificationCenter* center = NSNotificationCenter.defaultCenter; NSNotificationCenter* system = NSWorkspace.sharedWorkspace.notificationCenter;
    void (^back)(NSNotification*) = ^(NSNotification*) { aim(); hide_bars(window); urgent = true; changed(); };
    void (^away)(NSNotification*) = ^(NSNotification*) { hide(); changed(); };
    void (^windowed)(NSNotification*) = ^(NSNotification*) {                                                                // our setting would keep menu bar and Dock away from the whole desktop
        hide(); aim(); if (NSApp.presentationOptions & (NSApplicationPresentationHideDock | NSApplicationPresentationHideMenuBar)) @try { NSApp.presentationOptions = NSApplicationPresentationDefault; } @catch (NSException*) {} changed(); };
    void (^other)(NSNotification*) = ^(NSNotification*) { aim(); screens(false); }; void (^awake)(NSNotification*) = ^(NSNotification*) { hide(); aim(); screens(true); };
    observers = @[
        [center addObserverForName:NSApplicationDidBecomeActiveNotification object:nil queue:nil usingBlock:back], [center addObserverForName:NSWindowDidBecomeKeyNotification object:window queue:nil usingBlock:back],
        [center addObserverForName:NSWindowDidEnterFullScreenNotification object:window queue:nil usingBlock:back],
        [center addObserverForName:NSWindowWillEnterFullScreenNotification object:window queue:nil usingBlock:away], [center addObserverForName:NSWindowWillExitFullScreenNotification object:window queue:nil usingBlock:away],
        [center addObserverForName:NSWindowWillMiniaturizeNotification object:window queue:nil usingBlock:away], [center addObserverForName:NSApplicationDidHideNotification object:nil queue:nil usingBlock:away],
        [center addObserverForName:NSWindowDidExitFullScreenNotification object:window queue:nil usingBlock:windowed],
        [center addObserverForName:NSWindowDidChangeScreenNotification object:window queue:nil usingBlock:other], [center addObserverForName:NSApplicationDidChangeScreenParametersNotification object:nil queue:nil usingBlock:other]];
    workspace = @[[system addObserverForName:NSWorkspaceScreensDidWakeNotification object:nil queue:nil usingBlock:awake]];
    timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue); dispatch_source_set_timer(timer, DISPATCH_TIME_NOW, 20 * NSEC_PER_MSEC, NSEC_PER_MSEC);
    dispatch_source_set_event_handler(timer, ^{ look(); }); dispatch_resume(timer);
}
Watch::~Watch() {
    for (id x in observers) [NSNotificationCenter.defaultCenter removeObserver:x]; for (id x in workspace) [NSWorkspace.sharedWorkspace.notificationCenter removeObserver:x];
    dispatch_source_cancel(timer); dispatch_sync(queue, ^{});                                                              // the last look has ended
}
void Watch::aim() {
    NSScreen* s = window.screen; if (!s) { hide(); return; } CGRect r = CGDisplayBounds([s.deviceDescription[@"NSScreenNumber"] unsignedIntValue]); Guard g(lock); area = r; number = (CGWindowID)MAX((NSInteger)0, window.windowNumber);
}
// macOS leaves both bars on top of a new full-screen window in about every third launch, and puts its own choice back whenever another program was in front. SDL's own option is not enough.
void Watch::hide_bars(NSWindow* window) {
    const NSApplicationPresentationOptions wanted = NSApplicationPresentationFullScreen | NSApplicationPresentationHideDock | NSApplicationPresentationHideMenuBar;
    if ((window.styleMask & NSWindowStyleMaskFullScreen) && NSApp.active && NSApp.presentationOptions != wanted) @try { NSApp.presentationOptions = wanted; } @catch (NSException* e) { log_line("screen: the menu bar stays: %s", e.reason.UTF8String); }
}
void Watch::event(uint32_t e) {
    if (e == MF_EVENT_HIDDEN) hide(); if (e != MF_EVENT_ACTIVE && e != MF_EVENT_FULLSCREEN) return;
    urgent = true; if (NSThread.isMainThread) { aim(); hide_bars(window); }                        // the notifications above do the same. This is for a game that knows it earlier
}
void Watch::look() {
    double t = now(); if (!urgent.exchange(false) && lazy && t < looked + .1) return; looked = t;                           // less often while macOS presents: its window server is busy enough then
    CGWindowID game; CGRect screen; { Guard g(lock); game = number; screen = area; }
    bool pointer = false; std::string found = game && !CGRectIsNull(screen) ? on_top_of(game, screen, pointer) : "!"; double e = now(); looks++; bool away = found == "!";
    if (away) hide(); else if (covered && e > gone + .6) covered = false;                                                  // macOS needs a moment after the return
    if (!away) on_top = !found.empty(); if (pointer) found += "pointer"; bool news; { Guard g(lock); news = found != before; if (news) before = found; } if (!news) return;
    changes++; changed(); NSWindow* w = window; if (!away) dispatch_async(dispatch_get_main_queue(), ^{ hide_bars(w); });    // once more here, because macOS sets its own choice a moment after the program is back in front
}

} // namespace mf::screen
