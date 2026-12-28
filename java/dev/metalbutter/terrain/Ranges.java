package dev.metalbutter.terrain;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Hands out ranges of rows of a table, any thread. Taking and giving back need the same short time no matter how many ranges there are, because free ranges hang in lists by size
 * (two-level segregated fit, Masmano and others, 2004), and free neighbours are joined at once.
 * It knows nothing about frames: only give back what no frame reads any more. Tables takes care of that.
 */
final class Ranges {
    static final long NO_ROOM = -1;
    private static final int STEPS = 4;                     // each power of two is split into 2^4 sizes
    private static final int NONE = -1, TAKEN = -2;

    private final ReentrantLock lock = new ReentrantLock();
    private final int shift;                                // the smallest piece has 2^shift rows. All numbers below count pieces
    // One record per range, taken or free. Record 0 always starts at row 0
    private int[] first = new int[1024], size = new int[1024];
    private int[] before = new int[1024], after = new int[1024];        // neighbours in the table
    private int[] previous = new int[1024], next = new int[1024];       // neighbours in the list of free ranges. previous = TAKEN: handed out
    private int records, unused = NONE;                     // unused records hang together by next
    private int last, pieces, takenPieces;
    private int powers;                                     // one bit per power of two that has free ranges
    private final int[] steps = new int[32];                // the same for the sizes in between
    private final int[] lists = new int[32 << STEPS];       // first free range of each size
    private volatile int end, taken;

    Ranges(int rows, int rowsPerPiece) {
        if (Integer.bitCount(rowsPerPiece) != 1 || rows <= 0 || (rows & rowsPerPiece - 1) != 0) throw new IllegalArgumentException(rows + " rows in pieces of " + rowsPerPiece);
        shift = Integer.numberOfTrailingZeros(rowsPerPiece);
        Arrays.fill(lists, NONE);
        pieces = rows >>> shift;
        last = record(0, pieces);
        before[last] = after[last] = NONE;
        hang(last);
        note();
    }

    /** Returns number of the range << 32 | its first row, or NO_ROOM. */
    long take(int rows) {
        if (rows <= 0) throw new IllegalArgumentException(rows + " rows");
        int want = (int) ((long) rows + (1L << shift) - 1 >>> shift);
        lock.lock();
        try {
            int r = search(want);
            if (r == NONE) return NO_ROOM;
            unhang(r);
            int rest = size[r] - want;
            if (rest > 0) {
                int n = record(first[r] + want, rest);
                size[r] = want;
                before[n] = r;
                after[n] = after[r];
                if (after[r] == NONE) last = n; else before[after[r]] = n;
                after[r] = n;
                hang(n);
            }
            previous[r] = TAKEN;
            takenPieces += want;
            note();
            return (long) r << 32 | (long) first[r] << shift;
        } finally {
            lock.unlock();
        }
    }

    void give(int range) {
        lock.lock();
        try {
            if (range < 0 || range >= records || previous[range] != TAKEN) throw new IllegalStateException("range " + range + " was given back twice");
            takenPieces -= size[range];
            int r = range, b = before[r], a = after[r];
            if (b != NONE && previous[b] != TAKEN) {
                unhang(b);
                join(b, r);
                r = b;
            }
            if (a != NONE && previous[a] != TAKEN) {
                unhang(a);
                join(r, a);
            }
            hang(r);
            note();
        } finally {
            lock.unlock();
        }
    }

    /** For the render thread, which never waits: false = a builder is inside right now, try again in the next frame. After true, call give() as often as you like, then leave(). */
    boolean tryEnter() { return lock.tryLock(); }
    void leave() { lock.unlock(); }

    /** The table has more rows from now on. */
    void grow(int rows) {
        lock.lock();
        try {
            int more = (rows >>> shift) - pieces;
            if (more <= 0) throw new IllegalArgumentException(rows + " rows are not more than before");
            if (previous[last] == TAKEN) {
                int n = record(pieces, more);
                before[n] = last;
                after[n] = NONE;
                after[last] = n;
                last = n;
            } else {
                unhang(last);
                size[last] += more;
            }
            hang(last);
            pieces += more;
            note();
        } finally {
            lock.unlock();
        }
    }

    /** Highest row in use + 1. */
    int end() { return end; }
    /** Rows in use. */
    int taken() { return taken; }

    private void note() {
        taken = takenPieces << shift;
        end = (previous[last] == TAKEN ? pieces : first[last]) << shift;
    }

    // ---------- records ----------
    private int record(int from, int many) {
        int r = unused;
        if (r != NONE) unused = next[r];
        else {
            if (records == first.length) {
                int n = records * 2;
                first = Arrays.copyOf(first, n);
                size = Arrays.copyOf(size, n);
                before = Arrays.copyOf(before, n);
                after = Arrays.copyOf(after, n);
                previous = Arrays.copyOf(previous, n);
                next = Arrays.copyOf(next, n);
            }
            r = records++;
        }
        first[r] = from;
        size[r] = many;
        previous[r] = NONE;
        return r;
    }

    /** b comes right after a and becomes part of it. */
    private void join(int a, int b) {
        size[a] += size[b];
        after[a] = after[b];
        if (after[b] == NONE) last = a; else before[after[b]] = a;
        previous[b] = NONE;
        next[b] = unused;
        unused = b;
    }

    // ---------- lists of free ranges ----------
    /** Number of the list for free ranges of this size. The sizes in it differ by less than 1/16. */
    private static int list(int size) {
        if (size < 1 << STEPS) return size;
        int power = 31 - Integer.numberOfLeadingZeros(size);
        return power - STEPS + 1 << STEPS | size >>> power - STEPS & (1 << STEPS) - 1;
    }

    private void hang(int r) {
        int l = list(size[r]), head = lists[l];
        previous[r] = NONE;
        next[r] = head;
        if (head != NONE) previous[head] = r;
        lists[l] = r;
        steps[l >> STEPS] |= 1 << (l & (1 << STEPS) - 1);
        powers |= 1 << (l >> STEPS);
    }

    private void unhang(int r) {
        int l = list(size[r]), p = previous[r], n = next[r];
        if (n != NONE) previous[n] = p;
        if (p != NONE) next[p] = n;
        else {
            lists[l] = n;
            if (n == NONE && (steps[l >> STEPS] &= ~(1 << (l & (1 << STEPS) - 1))) == 0) powers &= ~(1 << (l >> STEPS));
        }
    }

    private int search(int want) {
        long wide = want < 1 << STEPS ? want : (long) want + (1 << 31 - Integer.numberOfLeadingZeros(want) - STEPS) - 1;       // every range in the list of this size is big enough
        if (wide <= Integer.MAX_VALUE) {
            int l = list((int) wide), power = l >> STEPS, fits = steps[power] & -1 << (l & (1 << STEPS) - 1);
            if (fits == 0) {
                int bigger = powers & -2 << power;
                if (bigger != 0) fits = steps[power = Integer.numberOfTrailingZeros(bigger)];
            }
            if (fits != 0) return lists[power << STEPS | Integer.numberOfTrailingZeros(fits)];
        }
        int tries = 64;                                     // the table is nearly full: perhaps a range of almost this size fits
        for (int r = lists[list(want)]; r != NONE && tries-- > 0; r = next[r]) if (size[r] >= want) return r;
        return NONE;
    }

    /** For tests: throws if anything contradicts anything. */
    void check() {
        lock.lock();
        try {
            int at = 0, sum = 0, free = 0, hanging = 0;
            for (int r = 0, b = NONE; r != NONE; b = r, r = after[r]) {
                boolean t = previous[r] == TAKEN;
                if (first[r] != at || size[r] <= 0 || before[r] != b) throw new IllegalStateException("range " + r + " does not follow range " + b);
                if (!t && b != NONE && previous[b] != TAKEN) throw new IllegalStateException("ranges " + b + " and " + r + " are free but not joined");
                if (after[r] == NONE && r != last) throw new IllegalStateException("range " + r + " is the last one, not " + last);
                at += size[r];
                if (t) sum += size[r]; else free++;
            }
            for (int l = 0; l < lists.length; l++) {
                boolean some = lists[l] != NONE;
                if (some != ((steps[l >> STEPS] >> (l & (1 << STEPS) - 1) & 1) != 0) || some && (powers >> (l >> STEPS) & 1) == 0) throw new IllegalStateException("the bits of list " + l + " are wrong");
                for (int r = lists[l], p = NONE; r != NONE; p = r, r = next[r], hanging++) if (list(size[r]) != l || previous[r] != p) throw new IllegalStateException("range " + r + " hangs in the wrong place");
            }
            if (at != pieces || sum != takenPieces || free != hanging) throw new IllegalStateException(at + " of " + pieces + " pieces, " + sum + " of " + takenPieces + " taken, " + hanging + " of " + free + " free ranges hang in lists");
        } finally {
            lock.unlock();
        }
    }
}
