package dev.metalbutter.screen;

import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.Switches;

/**
 * Tells native code what only the game knows: that it has just grabbed, released, shown, hidden or changed the pointer.
 * Native code answers with normal presents for the next 80 ms, because macOS keeps showing an old picture until one of them comes.
 * Everything else about the window (full screen, menu bar, other windows on top, another screen) is watched by native/screen/watch.mm. Nothing here runs per frame.
 */
public final class ScreenEvents {
    private ScreenEvents() {}

    /** event: Abi.EVENT_*. Any thread. */
    public static void send(int event) {
        if (Switches.ON_SCREEN_COPY && MetalButter.running()) Native.surfaceEvent(event);
    }
}
