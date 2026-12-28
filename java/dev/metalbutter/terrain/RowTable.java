package dev.metalbutter.terrain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.NativeBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;

/**
 * Two tables whose rows belong together: row n of the second one says more about row n of the first. Both lie in one buffer.
 * Rows are written once, by the processor, before any frame can know them. They never change afterwards, only their range is given back and handed out again.
 *
 * Growing: a helper thread makes the bigger buffer ahead of time and copies all rows while the builders go on writing into the old one. Rows that they write meanwhile are noted.
 * At the end everybody stops for a moment, the noted rows are copied and the new buffer takes over. The render thread is never part of this: it only asks for the addresses.
 */
final class RowTable {
    static final int USAGE = GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC;
    private static final long STEP = 1 << 20;               // copy in pieces: Java's garbage collector cannot start in the middle of one piece, and everybody would wait for it
    private static final int ROUND = 1024;                  // capacities are multiples of this
    private static final int BIG = 1 << 22;                 // from here on a table grows later and by a quarter instead of by all of itself. 26 million faces (render distance 32) take 750 MB that way and not 1100

    private static final class Rows {
        final GpuBuffer buffer;
        final int capacity;
        final long cpu, gpu, second;                        // second: where the second table starts

        Rows(MemoryPart memory, String name, int capacity, int bytesA, int bytesB) {
            this.capacity = capacity;
            second = (long) capacity * bytesA + 255 & -256;
            buffer = memory.createBuffer(name, USAGE, second + (long) capacity * bytesB);
            cpu = ((NativeBuffer) buffer).contents();
            gpu = ((NativeBuffer) buffer).address();
        }
    }

    private final MemoryPart memory;
    private final String name;
    private final int bytesA, bytesB, most;
    private final Ranges ranges;
    private volatile Rows rows;                             // null after close()
    private final ConcurrentLinkedQueue<Rows> replaced = new ConcurrentLinkedQueue<>();     // the render thread closes them, because old frames may still read them

    private final StampedLock writing = new StampedLock();  // readers: threads that write or read rows. Writer: the moment in which the buffer is exchanged
    private final AtomicBoolean helper = new AtomicBoolean();
    private volatile boolean copying;                       // changes only while `writing` is held by the writer
    private final Object noting = new Object();
    private long[] noted = new long[256];                   // first row << 32 | number of rows, written since `copying` began
    private int notes;
    private int growths;

    /** most: rows that the table can never exceed. */
    RowTable(MemoryPart memory, String name, int capacity, int most, int rowsPerPiece, int bytesA, int bytesB) {
        this.memory = memory;
        this.name = name;
        this.most = most;
        this.bytesA = bytesA;
        this.bytesB = bytesB;
        ranges = new Ranges(capacity, rowsPerPiece);
        rows = new Rows(memory, name, capacity, bytesA, bytesB);
    }

    // ---------- any thread ----------
    /** Returns number of the range << 32 | its first row. Makes the table bigger if there is no room, and throws if there is no memory for that. */
    long take(int n) {
        for (;;) {
            Rows now = rows;
            if (now == null) throw new IllegalStateException(name + " is closed");
            long range = ranges.take(n);
            if (range != Ranges.NO_ROOM) {
                if (nearlyFull(now) && !helper.get() && helper.compareAndSet(false, true)) growSoon();
                return range;
            }
            grow(now, n);
        }
    }

    /** For a range that nobody has seen. */
    void give(int range) { ranges.give(range); }

    /** Fills rows of a range that this thread has taken and that no frame knows yet. */
    void write(int first, int n, long fromA, long fromB) {
        long stamp = writing.readLock();
        try {
            Rows r = rows;
            if (r == null) throw new IllegalStateException(name + " is closed");
            Mem.copy(fromA, r.cpu + (long) first * bytesA, (long) n * bytesA);
            Mem.copy(fromB, r.cpu + r.second + (long) first * bytesB, (long) n * bytesB);
            if (copying) note(first, n);
        } finally {
            writing.unlockRead(stamp);
        }
    }

    /** Copies rows out. The caller makes sure that nobody gives the range back meanwhile. */
    void read(int first, int n, long toA, long toB) {
        long stamp = writing.readLock();
        try {
            Rows r = rows;
            if (r == null) throw new IllegalStateException(name + " is closed");
            Mem.copy(r.cpu + (long) first * bytesA, toA, (long) n * bytesA);
            Mem.copy(r.cpu + r.second + (long) first * bytesB, toB, (long) n * bytesB);
        } finally {
            writing.unlockRead(stamp);
        }
    }

    /** Highest row in use + 1. */
    int end() { return ranges.end(); }
    int taken() { return ranges.taken(); }
    int growths() { return growths; }
    long bytes() { Rows r = rows; return r == null ? 0 : r.buffer.size(); }

    // ---------- render thread ----------
    Ranges ranges() { return ranges; }
    /** Writes the GPU addresses of both tables into two longs. Ask only after the list of groups is complete: rows that are named there are in the buffer that this names. */
    void addresses(long toA, long toB) {
        Rows r = rows;
        Mem.putLong(toA, r.gpu);
        Mem.putLong(toB, r.gpu + r.second);
    }
    /** For tests: where the processor sees the first table. */
    long cpuAddress() { return rows.cpu; }
    /** Buffers that growing has replaced. They die when the frame being recorded is finished, and no later one can know them. */
    void closeReplaced() { for (Rows r = replaced.poll(); r != null; r = replaced.poll()) r.buffer.close(); }

    /** The GPU is idle. A builder that is still at work gets an exception from its next call. */
    void close() {
        synchronized (this) {                               // waits for a helper that is just making the table bigger
            long stamp = writing.writeLock();
            try {
                if (rows != null) rows.buffer.close();
                rows = null;
            } finally {
                writing.unlockWrite(stamp);
            }
        }
        closeReplaced();
    }

    // ---------- growing ----------
    /** Early enough: the last eighth of a big table is room for 900 sections, and growing takes 10 to 50 ms. */
    private boolean nearlyFull(Rows r) { return ranges.taken() > (r.capacity < BIG ? r.capacity / 4 * 3 : r.capacity / 8 * 7); }

    private void growSoon() {
        Thread.ofPlatform().daemon(true).name("Metal Butter, more room for " + name).start(() -> {
            try {
                Rows now = rows;
                if (now != null && nearlyFull(now)) grow(now, 0);       // else another helper has just done it
                helper.set(false);
            } catch (Throwable t) {                         // `helper` stays true: no second try before the table is really full
                Log.LOGGER.warn("Metal Butter: {} cannot get more room ahead of time ({} MB now)", name, bytes() >> 20, t);
            }
        });
    }

    /** seen: the buffer that was too small. Does nothing if somebody else has exchanged it meanwhile. */
    private synchronized void grow(Rows seen, int need) {
        Rows from = rows;
        if (from != seen || from == null) return;
        long wish = Math.max(from.capacity + (from.capacity < BIG ? (long) from.capacity : from.capacity / 4), (long) from.capacity + need);
        int capacity = (int) Math.min(most, wish + ROUND - 1 & -ROUND);
        if (capacity - from.capacity < need || capacity == from.capacity) throw new IllegalStateException(name + " is full: " + from.capacity + " rows");
        Rows to = new Rows(memory, name, capacity, bytesA, bytesB);

        long stamp = writing.writeLock();                   // from here on every write is noted
        copying = true;
        notes = 0;
        writing.unlockWrite(stamp);
        copy(from, to, 0, ranges.end());

        long[] list;
        int n;
        synchronized (noting) {                             // what was written during the long copy. Usually nothing is left for the moment in which everybody waits
            list = noted;
            n = notes;
            noted = new long[Math.max(256, n)];
            notes = 0;
        }
        for (int i = 0; i < n; i++) copy(from, to, (int) (list[i] >>> 32), (int) list[i]);

        stamp = writing.writeLock();
        try {
            for (int i = 0; i < notes; i++) copy(from, to, (int) (noted[i] >>> 32), (int) noted[i]);
            copying = false;
            ranges.grow(capacity);                          // before the exchange: take() asks for a buffer first and for rows second. Who saw the new buffer without its rows made a full table bigger twice
            rows = to;
            growths++;
        } finally {
            writing.unlockWrite(stamp);
        }
        replaced.add(from);
    }

    private void note(int first, int n) {
        synchronized (noting) {
            if (notes == noted.length) noted = java.util.Arrays.copyOf(noted, notes * 2);
            noted[notes++] = (long) first << 32 | n;
        }
    }

    private void copy(Rows from, Rows to, int first, int n) {
        copy(from.cpu + (long) first * bytesA, to.cpu + (long) first * bytesA, (long) n * bytesA);
        copy(from.cpu + from.second + (long) first * bytesB, to.cpu + to.second + (long) first * bytesB, (long) n * bytesB);
    }

    private static void copy(long from, long to, long bytes) {
        for (long at = 0; at < bytes; at += STEP) Mem.copy(from + at, to + at, Math.min(STEP, bytes - at));
    }
}
