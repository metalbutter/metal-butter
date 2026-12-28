package dev.metalbutter.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Log {
    public static final Logger LOGGER = LoggerFactory.getLogger("Metal Butter");
    private static final int MOST = 1000;                    // native lines in one run. A mistake that comes back in every frame must not fill the player's disk
    private static volatile int fetched;                     // so many native lines are done with

    private Log() {}

    /**
     * Native code writes to stderr, which launchers do not keep. This brings its lines into the game's log as well, once per frame, before a crash report and after the device was closed.
     * Any thread, only after NativeLibrary.load(). Without news it is one look into memory. Errors get a line of their own from Java, so these are only information.
     */
    public static void fetchNative() { if (Shared.logLines() != fetched) fetch(); }

    private static synchronized void fetch() {
        int written = Shared.logLines();
        long text;
        if (fetched < MOST) {
            for (int i = written - fetched; i > 0 && (text = Native.logNext()) != 0; i--) LOGGER.info("Metal Butter: {}", Instance.withoutFolders(Mem.string(text)));     // no more than there were at the beginning, so that it always ends
            if (written >= MOST) LOGGER.warn("Metal Butter: {} lines of native code are enough, the others are not written down", MOST);
        }
        fetched = written;
    }
}
