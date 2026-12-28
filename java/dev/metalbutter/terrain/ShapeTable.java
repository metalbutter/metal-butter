package dev.metalbutter.terrain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.NativeBuffer;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every different block face of the world once: four corners and their place in the block atlas, bit for bit vanilla's floats. A big world has a few thousand of them. The table only grows.
 * Any thread. Finding a known shape takes no lock.
 */
final class ShapeTable {
    /** Numbers per shape, in the order of mf_shape: x, y, z of the corners 0 to 3, then u, v of the corners 0 to 3. */
    static final int NUMBERS = 20;
    private static final int PAGE_BITS = 8, PAGE = 1 << PAGE_BITS;
    private static final int CORNER = 32;                   // bytes per corner in vanilla's mesh: x, y, z, u, v, then 12 bytes of garbage
    private static final int CAPACITY = 4096;
    /** A face counts as flat if its corners differ by less than this part of its size. Then 1000 blocks away "you see its back side" is still right to 1/1000 block, the margin that cull uses. */
    private static final double FLAT = 1e-6;
    private static final VarHandle SLOT = MethodHandles.arrayElementVarHandle(int[].class);

    private static final class Rows {
        final GpuBuffer buffer;
        final int capacity;
        final long cpu, gpu;

        Rows(MemoryPart memory, int capacity) {
            this.capacity = capacity;
            buffer = memory.createBuffer("metalbutter terrain shapes", RowTable.USAGE, (long) capacity * Abi.Shape.SIZE);
            cpu = ((NativeBuffer) buffer).contents();
            gpu = ((NativeBuffer) buffer).address();
        }
    }

    private final MemoryPart memory;
    private volatile int[] slots = new int[1 << 14];        // hash table: row + 1, 0 = free. An entry is written last, after everything it points to
    private volatile int[][] numbers = {};                  // the same bits as in the buffer, in pages, so that looking up never touches a buffer that may be replaced
    private volatile float[][] boxes = {};                  // lowest x, y, z, highest x, y, z
    private volatile byte[][] facings = {};
    private volatile Rows rows;
    private volatile int count;
    private final ConcurrentLinkedQueue<Rows> replaced = new ConcurrentLinkedQueue<>();

    ShapeTable(MemoryPart memory) {
        this.memory = memory;
        rows = new Rows(memory, CAPACITY);
    }

    /** Row of the shape at this address of a vanilla mesh. work: room for NUMBERS ints of the calling thread. */
    int find(long quad, int[] work) {
        long hash = 0;
        for (int c = 0; c < 4; c++) {
            long p = quad + c * CORNER, xy = Mem.getLong(p), zu = Mem.getLong(p + 8);
            int v = Mem.getInt(p + 16);
            work[c * 3] = (int) xy;
            work[c * 3 + 1] = (int) (xy >>> 32);
            work[c * 3 + 2] = (int) zu;
            work[12 + c * 2] = (int) (zu >>> 32);
            work[13 + c * 2] = v;
            hash = mix(mix(mix(hash, xy), zu), v);
        }
        hash ^= hash >>> 29;
        int[] table = slots;
        for (int i = (int) hash & table.length - 1; ; i = i + 1 & table.length - 1) {
            int row = (int) SLOT.getAcquire(table, i) - 1;
            if (row < 0) return add(work, (int) hash);
            if (is(row, work)) return row;
        }
    }

    private static long mix(long hash, long bits) {
        hash = (hash ^ bits) * 0x9E3779B97F4A7C15L;
        return hash ^ hash >>> 32;
    }

    private boolean is(int row, int[] work) {
        int at = (row & PAGE - 1) * NUMBERS;
        return Arrays.equals(numbers[row >> PAGE_BITS], at, at + NUMBERS, work, 0, NUMBERS);
    }

    /** 0 = looks into none of the six main directions exactly, else 1 + vanilla's Direction number. */
    int facing(int row) { return facings[row >> PAGE_BITS][row & PAGE - 1]; }
    /** Lowest and highest corner of the shape, 6 floats. */
    void box(int row, float[] to, int at) { System.arraycopy(boxes[row >> PAGE_BITS], (row & PAGE - 1) * 6, to, at, 6); }
    int count() { return count; }
    /** Hash that was used for the row, for making the hash table bigger. */
    private int hash(int row) {
        int[] page = numbers[row >> PAGE_BITS];
        int at = (row & PAGE - 1) * NUMBERS;
        long hash = 0;
        for (int c = 0; c < 4; c++) hash = mix(mix(mix(hash, two(page[at + c * 3], page[at + c * 3 + 1])), two(page[at + c * 3 + 2], page[at + 12 + c * 2])), page[at + 13 + c * 2]);
        return (int) (hash ^ hash >>> 29);
    }
    private static long two(int low, int high) { return low & 0xFFFFFFFFL | (long) high << 32; }

    private synchronized int add(int[] work, int hash) {
        int[] table = slots;
        int i = hash & table.length - 1;
        for (int row; (row = table[i] - 1) >= 0; i = i + 1 & table.length - 1) if (is(row, work)) return row;     // another thread was faster

        int row = count, page = row >> PAGE_BITS, in = row & PAGE - 1;
        if (page == numbers.length) {
            numbers = plus(numbers, new int[PAGE * NUMBERS]);
            boxes = plus(boxes, new float[PAGE * 6]);
            facings = plus(facings, new byte[PAGE]);
        }
        System.arraycopy(work, 0, numbers[page], in * NUMBERS, NUMBERS);
        float[] box = boxes[page];
        for (int a = 0; a < 3; a++) {
            float low = Float.POSITIVE_INFINITY, high = Float.NEGATIVE_INFINITY;
            for (int c = 0; c < 4; c++) {
                float x = Float.intBitsToFloat(work[c * 3 + a]);
                low = Math.min(low, x);
                high = Math.max(high, x);
            }
            box[in * 6 + a] = low;
            box[in * 6 + 3 + a] = high;
        }
        facings[page][in] = (byte) facing(work);

        Rows r = rows;
        if (r == null) throw new IllegalStateException("the table of shapes is closed");
        if (row == r.capacity) {
            Rows bigger = new Rows(memory, r.capacity * 2);
            Mem.copy(r.cpu, bigger.cpu, (long) row * Abi.Shape.SIZE);
            rows = bigger;
            replaced.add(r);
            r = bigger;
        }
        long to = r.cpu + (long) row * Abi.Shape.SIZE;      // no frame knows this row yet
        for (int k = 0; k < 12; k++) Mem.putInt(to + Abi.Shape.POSITION + k * 4, work[k]);
        for (int k = 0; k < 8; k++) Mem.putInt(to + Abi.Shape.UV + k * 4, work[12 + k]);
        count = row + 1;
        if (count * 2 > table.length) {
            int[] wider = new int[table.length * 2];
            for (int k = 0; k < count; k++) {
                int s = hash(k) & wider.length - 1;
                while (wider[s] != 0) s = s + 1 & wider.length - 1;
                wider[s] = k + 1;
            }
            slots = wider;
        } else SLOT.setRelease(table, i, row + 1);
        return row;
    }

    private static <T> T[] plus(T[] pages, T page) {
        T[] more = Arrays.copyOf(pages, pages.length + 1);
        more[pages.length] = page;
        return more;
    }

    /** Which way the front side looks. Corners 0, 1, 2 and 2, 3, 0 are its two triangles; seen from the front they run counter-clockwise. */
    static int facing(int[] bits) {
        double[] p = new double[12];
        for (int k = 0; k < 12; k++) p[k] = Float.intBitsToFloat(bits[k]);
        for (int a = 0; a < 3; a++) {
            int b = (a + 1) % 3, c = (a + 2) % 3;
            double thick = extent(p, a), size = Math.min(extent(p, b), extent(p, c));
            if (!(size > 0) || !(thick <= size * FLAT)) continue;
            double one = normal(p, 0, 1, 2, b, c), two = normal(p, 2, 3, 0, b, c);
            if (one >= 0 && two >= 0 && one + two > 0) return a == 0 ? 6 : a == 1 ? 2 : 4;     // east, up, south
            if (one <= 0 && two <= 0 && one + two < 0) return a == 0 ? 5 : a == 1 ? 1 : 3;     // west, down, north
        }
        return 0;
    }
    private static double extent(double[] p, int a) { return Math.max(Math.max(p[a], p[3 + a]), Math.max(p[6 + a], p[9 + a])) - Math.min(Math.min(p[a], p[3 + a]), Math.min(p[6 + a], p[9 + a])); }
    /** Component a of (j - i) x (k - i), where b and c are the axes that follow a. */
    private static double normal(double[] p, int i, int j, int k, int b, int c) {
        return (p[j * 3 + b] - p[i * 3 + b]) * (p[k * 3 + c] - p[i * 3 + c]) - (p[j * 3 + c] - p[i * 3 + c]) * (p[k * 3 + b] - p[i * 3 + b]);
    }

    // ---------- render thread ----------
    /** Ask only after the list of groups is complete, see RowTable.addresses. */
    long address() { return rows.gpu; }
    /** For tests: the row as the GPU sees it. */
    long cpuAddress() { return rows.cpu; }
    long bytes() { Rows r = rows; return r == null ? 0 : r.buffer.size(); }
    void closeReplaced() { for (Rows r = replaced.poll(); r != null; r = replaced.poll()) r.buffer.close(); }
    synchronized void close() {
        if (rows != null) rows.buffer.close();
        rows = null;
        closeReplaced();
    }
}
