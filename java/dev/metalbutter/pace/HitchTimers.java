package dev.metalbutter.pace;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Shared;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Switch hitchTimers: measures the work that can make a frame slow, and says at the end of the game where the extra time of the slow frames went.
 * Writes hitches.csv (one line per frame) and hitches.txt (the ranking, in words) to {@code <game folder>/metalbutter/log}.
 * Everything but write() belongs to the render thread. After the constructor no objects are created until the game ends.
 */
public final class HitchTimers {
    /** The kinds of work. They never contain each other, so what is left of a frame is "everything else". */
    public static final int PACKETS = 0, COMPILE = 1, UPLOAD = 2, VISIBILITY = 3, COPY = 4, MOVE = 5, FRUSTUM = 6, TICK = 7, TASKS = 8, LIGHT_TAKE = 9, LIGHT_RUN = 10, LOCK = 11, LIMITER = 12;
    static final int KINDS = 13;
    private static final String[] NAME = {"packets", "compile", "upload", "visibility", "copy", "move", "frustum", "tick", "tasks", "light_take", "light_run", "lock", "limiter", "rest"};
    private static final String[] WORDS = {
        "packets from the server (new chunks and everything else)",
        "handing sections to the chunk builders",
        "sending finished meshes to the graphics chip",
        "working out which sections can be seen",
        "copying sections and their neighbours for the chunk builders",
        "moving the section grid when a chunk border is crossed",
        "sorting out sections beside the picture",
        "game ticks",
        "tasks other threads left for the render thread",
        "taking over the light of new chunks",
        "working out changed light",
        "waiting for a lock the chunk builders hold",
        "vanilla's frame limiter (waiting, not work)",
        "everything else in the frame"};

    /** Frames kept, about 7 minutes at 300 per second. After that the oldest are written over. */
    private static final int ROWS = 1 << 17;
    private static final int CPU = 0, OFF_CORE = 1, ALLOCATED = 2, CYCLES = 3, CYCLE_MS = 4, PAUSES = 5, PAUSE_MS = 6, TIMES = 7, COUNTS = TIMES + KINDS, WIDTH = COUNTS + KINDS;

    private final long[] frames = new long[ROWS], starts = new long[ROWS];
    private final int[] table = new int[ROWS * WIDTH];
    private final long[] spent = new long[KINDS];
    private final int[] counts = new int[KINDS];
    private final GarbageCollectorMXBean[] collectors;
    private final boolean[] isCycle;
    private final long[] seenCount, seenTime;
    private final ThreadMXBean threads;
    private final com.sun.management.ThreadMXBean bytes;
    private long rows, coreAtStart = -1, bytesAtStart = -1;
    private boolean written;

    HitchTimers() {
        List<GarbageCollectorMXBean> all = ManagementFactory.getGarbageCollectorMXBeans();
        collectors = all.toArray(new GarbageCollectorMXBean[0]);
        isCycle = new boolean[collectors.length];
        seenCount = new long[collectors.length];
        seenTime = new long[collectors.length];
        for (int i = 0; i < collectors.length; i++) {
            String name = collectors[i].getName();
            isCycle[i] = name.contains("Cycles") || name.contains("Concurrent");
            seenCount[i] = collectors[i].getCollectionCount();
            seenTime[i] = collectors[i].getCollectionTime();
        }
        ThreadMXBean t = null;
        com.sun.management.ThreadMXBean b = null;
        try {
            t = ManagementFactory.getThreadMXBean();
            if (!t.isCurrentThreadCpuTimeSupported()) t = null;
            else if (!t.isThreadCpuTimeEnabled()) t.setThreadCpuTimeEnabled(true);
            if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean x && x.isThreadAllocatedMemorySupported()) {
                if (!x.isThreadAllocatedMemoryEnabled()) x.setThreadAllocatedMemoryEnabled(true);
                b = x;
            }
        } catch (UnsupportedOperationException | SecurityException | LinkageError e) {
            // This Java cannot tell. The two columns stay -1 and the report says so.
        }
        threads = t;
        bytes = b;
    }

    /** The next frame starts now: call right after the wait at the end of present(). */
    void frameStarts() {
        coreAtStart = threads == null ? -1 : threads.getCurrentThreadCpuTime();
        bytesAtStart = bytes == null ? -1 : bytes.getCurrentThreadAllocatedBytes();
    }

    void took(int kind, long ns) { spent[kind] += ns; }
    void count(int kind, int n) { counts[kind] += n; }

    /** Everything measured since the last call belongs to this frame. Call right after it was sent to the graphics chip. */
    void frameSubmitted(long frame) {
        long now = System.nanoTime(), started = Mem.getLong(Shared.row(frame) + Abi.FrameTimes.STARTED);
        if (started != 0 && Mem.getLong(Shared.row(frame) + Abi.FrameTimes.FRAME) == frame) {
            int i = (int) (rows++ & ROWS - 1), at = i * WIDTH;
            frames[i] = frame;
            starts[i] = started;
            table[at + CPU] = whole(now - started);
            table[at + OFF_CORE] = coreAtStart < 0 ? -1 : whole(now - started - (threads.getCurrentThreadCpuTime() - coreAtStart));
            table[at + ALLOCATED] = bytesAtStart < 0 ? -1 : whole(bytes.getCurrentThreadAllocatedBytes() - bytesAtStart);
            collections(at);
            for (int k = 0; k < KINDS; k++) {
                table[at + TIMES + k] = whole(spent[k]);
                table[at + COUNTS + k] = counts[k];
            }
        }
        Arrays.fill(spent, 0);
        Arrays.fill(counts, 0);
        coreAtStart = bytesAtStart = -1;
    }

    /** Collections that ended during this frame. ZGC works beside the game ("cycle") and stops it only for a moment ("pause"). */
    private void collections(int at) {
        int cycles = 0, cycleMs = 0, pauses = 0, pauseMs = 0;
        for (int i = 0; i < collectors.length; i++) {
            long n = collectors[i].getCollectionCount(), d = n - seenCount[i];
            if (d <= 0) continue;
            long t = collectors[i].getCollectionTime(), ms = t - seenTime[i];
            seenCount[i] = n;
            seenTime[i] = t;
            if (isCycle[i]) { cycles += (int) d; cycleMs += (int) ms; }
            else { pauses += (int) d; pauseMs += (int) ms; }
        }
        table[at + CYCLES] = cycles;
        table[at + CYCLE_MS] = cycleMs;
        table[at + PAUSES] = pauses;
        table[at + PAUSE_MS] = pauseMs;
    }

    private static int whole(long v) { return (int) Math.clamp(v, 0, Integer.MAX_VALUE); }

    // ---- when the game ends

    /** Writes both files once. Does nothing if no frame was measured. budget: one more line for the report, or null. */
    synchronized void write(Path folder, String budget) throws IOException {
        int n = (int) Math.min(rows, ROWS);
        if (written || n == 0) return;
        written = true;
        long first = rows - n;
        try (PrintWriter out = new PrintWriter(new BufferedWriter(Files.newBufferedWriter(folder.resolve("hitches.csv")), 1 << 16))) {
            out.print("frame,started_ns,cpu_us,off_core_us,allocated_bytes,gc_cycles,gc_cycle_ms,gc_pauses,gc_pause_ms");
            for (int k = 0; k < KINDS; k++) out.print("," + NAME[k] + "_us");
            for (int k = 0; k < KINDS; k++) out.print("," + NAME[k] + "_n");
            out.println();
            StringBuilder line = new StringBuilder(400);
            for (long r = first; r < rows; r++) {
                int i = (int) (r & ROWS - 1), at = i * WIDTH;
                line.setLength(0);
                line.append(frames[i]).append(',').append(starts[i]);
                micros(line, table[at + CPU]);
                if (table[at + OFF_CORE] < 0) line.append(",-1"); else micros(line, table[at + OFF_CORE]);
                for (int c = ALLOCATED; c < TIMES; c++) line.append(',').append(table[at + c]);
                for (int k = 0; k < KINDS; k++) micros(line, table[at + TIMES + k]);
                for (int k = 0; k < KINDS; k++) line.append(',').append(table[at + COUNTS + k]);
                out.println(line);
            }
            if (out.checkError()) throw new IOException("hitches.csv could not be written completely");
        }
        Files.writeString(folder.resolve("hitches.txt"), report(first, n) + (budget == null ? "" : "\nWork budget: " + budget + "\n"));
    }

    private static void micros(StringBuilder line, int ns) {
        int tenths = (ns + 50) / 100;
        line.append(',').append(tenths / 10).append('.').append(tenths % 10);
    }

    /** Frames are compared with the usual frame of their own 256 neighbours, because standing, turning and flying cost different amounts. */
    private static final int AROUND = 256;
    /** A frame counts as slow when it took this much longer than the usual frame around it. */
    private static final int SLOW = 1_000_000;

    String report(long first, int n) {
        int[] cpu = new int[n], usualCpu = new int[n];
        int[][] time = new int[KINDS + 1][n], usual = new int[KINDS + 1][n];
        for (int j = 0; j < n; j++) {
            int at = (int) (first + j & ROWS - 1) * WIDTH;
            long rest = cpu[j] = table[at + CPU];
            for (int k = 0; k < KINDS; k++) rest -= time[k][j] = table[at + TIMES + k];
            time[KINDS][j] = (int) Math.max(0, rest);
        }
        usual(cpu, usualCpu);
        for (int k = 0; k <= KINDS; k++) usual(time[k], usual[k]);

        int[] sorted = cpu.clone();
        Arrays.sort(sorted);
        int worst = sorted[(int) Math.min(n - 1L, n * 99L / 100)];
        double[] extra = new double[KINDS + 1], extraWorst = new double[KINDS + 1], most = new double[KINDS + 1], all = new double[KINDS + 1];
        int[] led = new int[KINDS + 1];
        double sum = 0, sumWorst = 0, offCore = 0;
        int slow = 0, withPause = 0;
        for (int j = 0; j < n; j++) {
            for (int k = 0; k <= KINDS; k++) all[k] += time[k][j];
            boolean isSlow = cpu[j] - usualCpu[j] > SLOW, isWorst = cpu[j] >= worst;
            if (!isSlow && !isWorst) continue;
            int leader = KINDS;
            double lead = -1;
            for (int k = 0; k <= KINDS; k++) {
                double x = Math.max(0, time[k][j] - usual[k][j]);
                if (x > lead) { lead = x; leader = k; }
                if (isWorst) { extraWorst[k] += x; sumWorst += x; }
                if (isSlow) { extra[k] += x; sum += x; most[k] = Math.max(most[k], x); }
            }
            if (isSlow) {
                slow++;
                led[leader]++;
                int at = (int) (first + j & ROWS - 1) * WIDTH;
                if (table[at + PAUSES] > 0) withPause++;
                offCore += Math.max(0, table[at + OFF_CORE]);
            }
        }

        StringBuilder t = new StringBuilder();
        int a = (int) (first & ROWS - 1), b = (int) (rows - 1 & ROWS - 1);
        double seconds = Math.max(1e-9, (starts[b] - starts[a]) * 1e-9);
        line(t, "Metal Butter, where the time of slow frames went. The numbers of every frame are in hitches.csv.");
        line(t, "");
        line(t, "%,d frames in %.1f s, %.1f per second.", n, seconds, (n - 1) / seconds);
        line(t, "Time on the processor per frame, from its start until it was sent: half of them %.2f ms or less, 1 in 100 more than %.2f ms, longest %.2f ms.", sorted[n / 2] * 1e-6, worst * 1e-6, sorted[n - 1] * 1e-6);
        line(t, "Slow frames, more than %.1f ms above the usual frame around them: %,d.", SLOW * 1e-6, slow);
        line(t, "");
        line(t, "\"extra\" is the time a kind of work took above what it usually takes. The kinds never contain each other.");
        line(t, "");
        line(t, "    share of the extra time    biggest part of   most in    share in the         average of   kind of work");
        line(t, "    of all slow frames         so many frames    one frame  slowest 1 in 100     all frames");
        Integer[] order = new Integer[KINDS + 1];
        for (int k = 0; k <= KINDS; k++) order[k] = k;
        Arrays.sort(order, (x, y) -> Double.compare(extra[y] + extraWorst[y] * 1e-3, extra[x] + extraWorst[x] * 1e-3));
        for (int k : order) {
            line(t, "    %5.1f%%, %8.1f ms %22d %9.2f ms %15.1f%% %14.3f ms   %s: %s", percent(extra[k], sum), extra[k] * 1e-6, led[k], most[k] * 1e-6, percent(extraWorst[k], sumWorst), all[k] / n * 1e-6, NAME[k], WORDS[k]);
        }
        line(t, "");
        if (table[a * WIDTH + OFF_CORE] >= 0) line(t, "In the slow frames the render thread was not running for %.1f ms altogether (waiting for a lock, for the collector, or for a free core). That time is contained in the kinds above.", offCore * 1e-6);
        else line(t, "This Java does not tell how long a thread really ran.");
        collectorsReport(t, first, n, slow, withPause);
        worstFrames(t, first, n, cpu, usualCpu, time, usual);
        return t.toString();
    }

    private void collectorsReport(StringBuilder t, long first, int n, int slow, int withPause) {
        long cycles = 0, cycleMs = 0, pauses = 0, pauseMs = 0, allocated = 0;
        for (int j = 0; j < n; j++) {
            int at = (int) (first + j & ROWS - 1) * WIDTH;
            cycles += table[at + CYCLES];
            cycleMs += table[at + CYCLE_MS];
            pauses += table[at + PAUSES];
            pauseMs += table[at + PAUSE_MS];
            allocated += Math.max(0, table[at + ALLOCATED]);
        }
        line(t, "Garbage collection: %,d collections beside the game (%,d ms of work on other cores), %,d stops of the game (%,d ms, counted in whole milliseconds). %d of %d slow frames had such a stop.", cycles, cycleMs, pauses, pauseMs, withPause, slow);
        if (bytes != null) line(t, "The render thread created %.1f KB of new objects per frame.", allocated / 1024.0 / n);
    }

    private void worstFrames(StringBuilder t, long first, int n, int[] cpu, int[] usualCpu, int[][] time, int[][] usual) {
        boolean[] taken = new boolean[n];
        line(t, "");
        line(t, "The slowest frames and what was unusual in them:");
        for (int i = 0; i < Math.min(12, n); i++) {
            int best = -1;
            for (int j = 0; j < n; j++) if (!taken[j] && (best < 0 || cpu[j] - usualCpu[j] > cpu[best] - usualCpu[best])) best = j;
            taken[best] = true;
            StringBuilder parts = new StringBuilder();
            for (int k = 0; k <= KINDS; k++) {
                double x = (time[k][best] - usual[k][best]) * 1e-6;
                if (x < 0.2) continue;
                parts.append(parts.isEmpty() ? "" : ", ").append(NAME[k]).append(String.format(Locale.ROOT, " +%.2f", x));
                if (k < KINDS && table[(int) (first + best & ROWS - 1) * WIDTH + COUNTS + k] > 0) parts.append(" (").append(table[(int) (first + best & ROWS - 1) * WIDTH + COUNTS + k]).append(')');
            }
            line(t, "  frame %d, %.2f s after the first: %.2f ms, usually %.2f. %s", frames[(int) (first + best & ROWS - 1)], (starts[(int) (first + best & ROWS - 1)] - starts[(int) (first & ROWS - 1)]) * 1e-9, cpu[best] * 1e-6, usualCpu[best] * 1e-6, parts.isEmpty() ? "nothing single" : parts);
        }
        line(t, "  (numbers in brackets: sections copied or handed over, meshes sent, ticks)");
    }

    private static double percent(double part, double whole) { return whole <= 0 ? 0 : 100 * part / whole; }
    private static void line(StringBuilder t, String format, Object... values) { t.append(values.length == 0 ? format : String.format(Locale.ROOT, format, values)).append('\n'); }

    /** The median of each block of neighbours. */
    private static void usual(int[] values, int[] result) {
        for (int from = 0; from < values.length; from += AROUND) {
            int to = Math.min(values.length, from + AROUND), start = Math.max(0, Math.min(from, values.length - AROUND));
            int[] block = Arrays.copyOfRange(values, start, to);
            Arrays.sort(block);
            Arrays.fill(result, from, to, block[block.length / 2]);
        }
    }
}
