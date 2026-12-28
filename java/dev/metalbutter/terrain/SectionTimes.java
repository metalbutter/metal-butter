package dev.metalbutter.terrain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.Records;
import java.util.Arrays;

/**
 * The table of mf_section: when did each section become visible first? New sections fade in. Render thread only.
 * Rows change in place while older frames may still read them. So the new values travel through frame memory and the graphics chip copies them itself, between two frames.
 */
public final class SectionTimes {
    /** Added to RenderSection by our mixin. */
    public interface Clock {
        /** Vanilla's Util.getMillis() at the moment when the section got its first mesh, 0 = it has none. */
        long metalbutter$uploadedTime();
    }

    private static final int BLOCK_BITS = 6;                // rows are copied in blocks of 64, 512 bytes
    private static final int MOST_COPIES = 32;

    private final MemoryPart memory;
    private final long base;                                // milliseconds on vanilla's clock that count as 0 here. 32 bits are enough for 24 days, and after that the shader still subtracts correctly
    private int[] shown = {};                               // what the table holds after the copies
    private long[] changed = {};                            // one bit per block
    private boolean anyChanged;
    private GpuBuffer buffer;

    SectionTimes(MemoryPart memory, long base) {
        this.memory = memory;
        this.base = base;
    }

    /** Vanilla's clock as the shader sees it. */
    int time(long millis) { return (int) (millis - base); }

    /** RenderSection.index and RenderSection.uploadedTime. */
    void set(int section, long millis) {
        int t = time(millis);
        if (section >= shown.length) grow(section);
        if (shown[section] == t) return;
        shown[section] = t;
        int block = section >> BLOCK_BITS;
        changed[block >> 6] |= 1L << block;
        anyChanged = true;
    }

    private void grow(int section) {
        int rows = Math.max(section + 1, shown.length * 2) + 4095 & -4096;
        shown = Arrays.copyOf(shown, rows);
        changed = new long[(rows >> BLOCK_BITS) + 63 >> 6];
        anyChanged = false;
        if (buffer != null) buffer.close();                 // dies after the frames that read it
        buffer = memory.createBuffer("metalbutter terrain sections", RowTable.USAGE, (long) rows * Abi.Section.SIZE);
        write(((NativeBuffer) buffer).contents(), 0, rows); // nobody reads the new one yet
    }

    private void write(long to, int from, int rows) {
        for (int i = 0; i < rows; i++) Mem.putLong(to + (long) i * Abi.Section.SIZE, shown[from + i] & 0xFFFFFFFFL);       // spare = 0
    }

    /** Records the copies of everything that has changed. Before terrainUpdate. */
    void copyChanges(Records records, FrameMemory frame) {
        if (!anyChanged) return;
        anyChanged = false;
        int blocks = shown.length >> BLOCK_BITS, copies = 0, last = -1, first = -1;
        for (int b = next(0, blocks); b < blocks; b = next(b + 1, blocks)) {
            if (first < 0) first = b;
            else if (b - last > 4 && copies < MOST_COPIES - 1) {        // a small gap is cheaper to copy than to leave out
                copy(records, frame, first, last);
                copies++;
                first = b;
            }
            last = b;
        }
        if (first >= 0) copy(records, frame, first, last);
        Arrays.fill(changed, 0);
    }

    private int next(int block, int blocks) {
        for (int w = block >> 6; w < changed.length; w++) {
            long bits = changed[w] & (w == block >> 6 ? -1L << block : -1L);
            if (bits != 0) return (w << 6) + Long.numberOfTrailingZeros(bits);
        }
        return blocks;
    }

    private void copy(Records records, FrameMemory frame, int first, int last) {
        int from = first << BLOCK_BITS, rows = last - first + 1 << BLOCK_BITS;
        long bytes = (long) rows * Abi.Section.SIZE;
        frame.reserve(bytes, 16);
        write(frame.cpu(), from, rows);
        records.copyBuffer(frame.buffer(), frame.offset(), ((NativeBuffer) buffer).handle(), (long) from * Abi.Section.SIZE, bytes);
        ((NativeBuffer) buffer).willBeWrittenByGpu();
    }

    /** 0 = no section has ever been visible. */
    long address() { return buffer == null ? 0 : ((NativeBuffer) buffer).address(); }
    /** For tests. */
    long cpuAddress() { return ((NativeBuffer) buffer).contents(); }

    void close() {
        if (buffer != null) buffer.close();
        buffer = null;
        shown = new int[0];
        changed = new long[0];
        anyChanged = false;
    }
}
