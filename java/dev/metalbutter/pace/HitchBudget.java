package dev.metalbutter.pace;

import java.util.Arrays;
import java.util.Locale;

/**
 * Switch hitchBudgetMs: how much work that can wait a frame may do. New chunks bring such work: their sections have to be copied for the chunk builders, and the finished meshes sent to the graphics chip. It is spread over
 * several frames in pieces, instead of making one frame slow.
 * The rules: every frame does at least one piece of each kind. Nothing appears more than 50 ms later than in vanilla, both steps together. Urgent pieces (block changes near the player) never wait. And what is unusual about
 * the frame itself counts too: when a game tick or new chunks from the server fall into it, less is left (0 instead of 1.7 late pictures in 30 s).
 * Packets never wait. Up to version 1.0 new chunks could stay in vanilla's queue for up to 30 ms, and because packets have to keep their order, so did everything behind them: the movement of other players, hits and knockback
 * could come a whole game tick later than in vanilla.
 * Pure arithmetic: all times come from outside, in nanoseconds, so that a test can make them up. Render thread only. No objects are created after the constructor.
 */
final class HitchBudget {
    static final int SECTIONS = 0, MESHES = 1;
    private static final int KINDS = 2;
    private static final long MS = 1_000_000;
    /**
     * The latest frame for a piece of each kind: it starts at most so long after the one in which vanilla would have copied the section. The first step leaves time for the second one. Less than 50 ms, because frames do not
     * come exactly on time.
     */
    private static final long[] LATEST = {39 * MS, 45 * MS};
    /**
     * Vanilla finds the visible sections by walking from one finished section to the next, and goes through each of them only once. If a far one is finished before a nearer one, whatever can only be seen through the nearer
     * one is never found: holes in the land that stay until the player has moved 8 blocks. In vanilla that hardly ever happens, because it sends everything at once. We send in another order, so vanilla has to walk again from
     * the beginning afterwards: when nothing has had to wait for CALM, because then the chunk builders are done too, and every PATIENCE while there is always something waiting.
     */
    static final long CALM = 250 * MS, PATIENCE = 2000 * MS;

    private final long most;
    private final Usual interval = new Usual(), handOver = new Usual(), handOverPiece = new Usual();
    private final Usual[] reach = {new Usual(), new Usual()}, cost = {new Usual(), new Usual()};
    private final Left[] rest = {new Left(), new Left()};

    // the frame in work
    private long started, spare, done, late, quota, mark;
    private int wentMarked;
    private final int[] went = new int[KINDS], held = new int[KINDS];

    // for the report
    private long frames, framesHeld, pieces, longest, longestWork, walks;

    // another order than vanilla's since then, 0 = no. And the last frame that left something for the next one
    private long mixedSince, heldLast;
    private boolean walk;

    /** most: the switch, in nanoseconds. */
    HitchBudget(long most) { this.most = most; }

    // ---- the frame

    /** spare: what the start rule leaves for such work in this frame. */
    void frameStarts(long now, long spare) {
        if (started != 0) interval.add(now - started);
        if (held[SECTIONS] + held[MESHES] > 0) {
            framesHeld++;
            heldLast = now;
            if (mixedSince == 0) mixedSince = now;
        }
        if (mixedSince != 0) {
            boolean calm = now - heldLast >= CALM;
            if (calm || now - mixedSince >= PATIENCE) { walk = true; mixedSince = calm ? 0 : now; }
        }
        longestWork = Math.max(longestWork, done);
        frames++;
        started = now;
        this.spare = Math.clamp(spare, 0, most);
        done = late = 0;
        for (int k = 0; k < KINDS; k++) {
            went[k] = held[k] = 0;
            rest[k].frameStarts(now);
        }
    }

    /** Asked once per frame. true: vanilla has to look for the visible sections from the beginning, see CALM. */
    boolean walkAgain() {
        if (!walk) return false;
        walk = false;
        walks++;
        return true;
    }

    /** Everything waiting is forgotten, for example because another world begins. */
    void reset() {
        for (int k = 0; k < KINDS; k++) {
            held[k] = 0;
            rest[k].reset();
        }
        started = 0;
        mixedSince = 0;
        walk = false;
    }

    private void begin(int kind, long now) {
        long own = now - started - done;
        late = Math.max(0, own - (reach[kind].known() ? reach[kind].middle() : own));
        reach[kind].add(own);
        // as many as it takes that every piece left over gets its turn in time, if all frames until then do the same number
        quota = wentMarked = 0;
        mark = Long.MIN_VALUE;
        long all = 0;
        for (int s = 0; s < Left.STEPS; s++) if (rest[kind].before[s] > 0) {
            long end = rest[kind].atBefore + s * MS, share = up(all += rest[kind].before[s], framesUntil(end));
            if (share >= quota) { quota = share; mark = end + MS; }
        }
    }

    private long left() { return spare - late - done; }
    /** Frames that start until then, the one in work included. */
    private long framesUntil(long end) { return interval.known() && end > started ? (end - started) / Math.max(1, interval.middle()) + 1 : 1; }
    private static long up(long a, long b) { return (a + b - 1) / b; }

    // ---- sections to copy and hand to the chunk builders: any order. since: start of the frame in which vanilla would have copied this one

    void sectionsBegin(long now) { begin(SECTIONS, now); }

    boolean section(long since, boolean urgent) {
        boolean go = next(SECTIONS, since, urgent, cost[SECTIONS].middle() + handOverPiece.middle());
        if (go) done += handOverPiece.middle();                  // comes later in the frame
        return go;
    }
    void sectionTook(long ns) { cost[SECTIONS].add(ns); done += ns; }
    /** The game has handed this frame's sections to the builders. Without any section this takes a little time too, that is the frame's own work. */
    void handOverTook(long ns) {
        if (went[SECTIONS] == 0) { handOver.add(ns); return; }
        long more = Math.max(0, ns - handOver.middle());
        done += more - went[SECTIONS] * handOverPiece.middle();
        handOverPiece.add(more / went[SECTIONS]);
    }

    // ---- finished meshes to send to the graphics chip: any order. since: start of the frame in which vanilla would have sent this one

    void meshesBegin(long now) { begin(MESHES, now); }
    boolean mesh(long since, boolean urgent) {
        boolean go = next(MESHES, since, urgent, cost[MESHES].middle());
        if (go) done += cost[MESHES].middle();                   // all of them are chosen before the first one is sent
        return go;
    }
    /** All chosen meshes are on their way. */
    void meshesTook(long ns) {
        if (went[MESHES] == 0) return;
        done += ns - went[MESHES] * cost[MESHES].middle();
        cost[MESHES].add(ns / went[MESHES]);
    }

    private boolean next(int k, long since, boolean urgent, long price) {
        long end = since + LATEST[k];
        boolean marked = end < mark, go = urgent || went[k] == 0 || marked && wentMarked < quota || end - started < interval.middle() || left() >= price;
        if (go) {
            went[k]++;
            if (marked) wentMarked++;
            pieces++;
            longest = Math.max(longest, started - since);
        } else {
            held[k]++;
            rest[k].add(end);
        }
        return go;
    }

    /** For the log at the end. */
    String report() {
        return String.format(Locale.ROOT, "%,d pieces of work that can wait. In %,d of %,d frames something was left for the next one, the latest piece came %.1f ms after vanilla. Most such work in one frame: %.2f ms. Vanilla had to look again for the visible sections %,d times.", pieces, framesHeld, frames, longest * 1e-6, longestWork * 1e-6, walks);
    }
    long latest() { return longest; }

    // ---- helpers

    /** The pieces that were left for the next frame, counted by the time they still have. */
    private static final class Left {
        static final int STEPS = 50;                             // of 1 ms
        int[] now = new int[STEPS], before = new int[STEPS];
        long at, atBefore;

        void frameStarts(long time) {
            int[] t = before;
            before = now;
            now = t;
            Arrays.fill(now, 0);
            atBefore = at;
            at = time;
        }
        void add(long end) { now[Math.clamp((end - at) / MS, 0, STEPS - 1)]++; }
        void reset() { Arrays.fill(now, 0); Arrays.fill(before, 0); }
    }

    /** What is usual: the middle of the last 64 values. */
    static final class Usual {
        private static final int N = 64;
        private final long[] recent = new long[N], sorted = new long[N];
        private int count, at;

        void add(long v) {
            int i = count;
            if (count == N) {
                i = find(recent[at], N);
                System.arraycopy(sorted, i + 1, sorted, i, N - 1 - i);
                count--;
            }
            i = find(v, count);
            System.arraycopy(sorted, i, sorted, i + 1, count - i);
            sorted[i] = v;
            count++;
            recent[at] = v;
            at = (at + 1) % N;
        }
        /** The first place whose value is not smaller. */
        private int find(long v, int n) {
            int low = 0;
            while (low < n) { int m = low + n >>> 1; if (sorted[m] < v) low = m + 1; else n = m; }
            return low;
        }
        boolean known() { return count > 0; }
        long middle() { return count == 0 ? 0 : sorted[count / 2]; }
    }
}
