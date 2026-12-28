package dev.metalbutter.core;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Every switch of the mod. Read once at the start, first from {@code -Dmetalbutter.NAME=VALUE}, then from {@code <game folder>/metalbutter/switches.properties}.
 * They can also be given to Java as {@code -Dmetalbutter.NAME=VALUE}.
 * A default is on only if its stage has passed its checks in the game. All of them off again gives version 0.1, the plain way.
 */
public final class Switches {
    private static final StringBuilder SET = new StringBuilder();
    private static final Set<String> KNOWN = new HashSet<>();
    private static final Properties FILE = file();

    /** false: the mod does nothing at all, the game starts on vanilla's backends. */
    public static final boolean ENABLED = on("enabled", true);
    /** Loads the library and builds the device, but then gives up on purpose. Tests the way back to Vulkan. */
    public static final boolean FORCE_FAILURE = on("forceFailure", false);
    /** true: if Metal cannot start, the game goes on with Vulkan, and the log and the title screen say so. false: it stops with an error window instead. For measurements, which must never run on something else unnoticed. */
    public static final boolean FALLBACK = on("fallback", true);
    /** Names on Metal objects, for Instruments. */
    public static final boolean LABELS = on("labels", false);
    /** Extra checks in native code and in Java. */
    public static final boolean CHECKS = on("checks", false);
    /** Everything waits for everything after each pass, copy and clear, as in vanilla. false = only for what it really needs. */
    public static final boolean STRICT_BARRIERS = on("strictBarriers", false);
    /** Clears become load actions, passes on the same attachments become one, nothing is stored that nobody reads. false = every pass and clear stands alone, as in vanilla. */
    public static final boolean JOIN_PASSES = on("joinPasses", true);

    /** Stage B. 0 = vanilla's own draws, 1 = groups in one pass (G1), 2 = two passes (G2). */
    public static final int TERRAIN = number("terrain", 2);
    /** Draw all kept faces again after the terrain and count pixels that lacked one. Slow. */
    public static final boolean TERRAIN_PROOF = on("terrainProof", false);
    /** Translucent faces go through the tests too (G3). */
    public static final boolean TERRAIN_WATER = on("terrainWater", true);
    /** Reuse the lists while nothing moves (G5). */
    public static final boolean TERRAIN_STILL = on("terrainStill", true);

    /** Stage C. The on-screen copy. false = always macOS's normal hand-over. */
    public static final boolean ON_SCREEN_COPY = on("onScreenCopy", true);
    /** Normal presents per second beside the on-screen copy. 60 = programs that only see normal presents, like recorders, get an even 60 pictures per second; costs 1 to 3% fps without VSync. 0 = as few as macOS needs (20), only for comparing. */
    public static final int NORMAL_PRESENTS = number("normalPresents", 60);
    /** Notice when macOS records or shares the screen, and show every picture the normal way then. false = never look, for a later macOS on which the sign for it could be wrong. */
    public static final boolean WATCH_CAPTURE = on("watchCapture", true);
    /** Learned start time of each frame. false = start as early as vanilla would. */
    public static final boolean LEARNED_START = on("learnedStart", true);
    /** Fixed start this many milliseconds before the refresh, 0 = not fixed. */
    public static final double FIXED_LEAD_MS = decimal("fixedLeadMs", 0);
    /** The world moves in steps of the refresh. */
    public static final boolean REFRESH_CLOCK = on("refreshClock", true);
    /** Most milliseconds of postponable work per frame. Without VSync the pacing part itself allows about 1 more than a usual frame takes. 0 = vanilla's way, everything at once. */
    public static final double HITCH_BUDGET_MS = decimal("hitchBudgetMs", 2);
    /** Without VSync: a third frame in work around ticks and slow frames. */
    public static final boolean THIRD_FRAME = on("thirdFrame", true);
    /** When the camera enters another section, only the columns at the edge of the grid of sections are visited. false = the whole grid, twice, as in vanilla. */
    public static final boolean GRID_EDGE = on("gridEdge", true);
    /** Write one line per frame to {@code <game folder>/metalbutter/log/frames.csv} when the game ends. */
    public static final boolean FRAME_LOG = on("frameLog", false);
    /** Measure the four suspects for hitches (packets, compile scheduling, uploads, visibility) and write them next to the frame log. */
    public static final boolean HITCH_TIMERS = on("hitchTimers", false);

    /** Stays below the last switch. */
    static { for (String name : FILE.stringPropertyNames()) if (!KNOWN.contains(name)) Log.LOGGER.warn("switches.properties: there is no switch called \"{}\", this line does nothing", name); }

    private Switches() {}

    private static boolean on(String name, boolean standard) {
        String v = text(name);
        if (v == null) return standard;
        return switch (v.toLowerCase(Locale.ROOT)) {
            case "true", "1", "on", "yes" -> true;
            case "false", "0", "off", "no" -> false;
            default -> wrong(name, v, standard);
        };
    }
    private static int number(String name, int standard) { String v = text(name); if (v == null) return standard; try { return Integer.parseInt(v); } catch (NumberFormatException e) { return wrong(name, v, standard); } }
    private static double decimal(String name, double standard) { String v = text(name); if (v == null) return standard; try { return Double.parseDouble(v); } catch (NumberFormatException e) { return wrong(name, v, standard); } }
    /** A typo must not stop the game. */
    private static <T> T wrong(String name, String value, T standard) { Log.LOGGER.warn("the switch {} cannot be \"{}\", it stays at {}", name, value, standard); return standard; }
    private static String text(String name) {
        KNOWN.add(name);
        String v = System.getProperty("metalbutter." + name, FILE.getProperty(name));
        if (v == null) return null;
        v = clean(v);
        SET.append(SET.isEmpty() ? "" : ", ").append(name).append('=').append(v);
        return v;
    }
    /** Without spaces and invisible characters at both ends. Properties keeps the spaces behind a value, and text copied from a web page can bring some that nobody sees and trim() does not know. */
    private static String clean(String s) { return s.replaceAll("^[\\p{Z}\\p{C}]+|[\\p{Z}\\p{C}]+$", ""); }
    /** The switches that somebody has set, for the log. Empty: everything is as delivered. */
    public static String set() { return SET.toString(); }

    private static Properties file() {
        Properties p = new Properties();
        try {
            Path f = Instance.gameDir().resolve("metalbutter").resolve("switches.properties");
            if (Files.isRegularFile(f)) try (Reader r = Files.newBufferedReader(f)) { p.load(r); }
            for (String name : p.stringPropertyNames()) if (!clean(name).equals(name)) p.setProperty(clean(name), (String) p.remove(name));
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.warn("switches.properties cannot be read, using the standard settings", e);
        }
        return p;
    }
}
