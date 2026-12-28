package dev.metalbutter.memory;

import com.mojang.renderpearl.api.commands.GpuQueryPool;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeQueries;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.util.OptionalLong;
import org.lwjgl.system.MemoryStack;

/** GPU times in nanoseconds on System.nanoTime()'s clock. The encoder reaches the pool through handle(). Reading never waits: empty = the frame that writes it is not finished. */
final class MetalQueryPool implements GpuQueryPool, NativeQueries {
    private final int size;
    private final long handle;
    private boolean closed;

    MetalQueryPool(int size) {
        if (size < 1) throw new IllegalArgumentException("a query pool of " + size + " queries");
        this.size = size;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long out = stack.ncalloc(8, 1, 8);
            Status.check(Native.queriesCreate(size, out));
            handle = Mem.getLong(out);
        }
    }

    @Override public long handle() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return handle; }
    @Override public int size() { return size; }
    @Override public OptionalLong getValue(int index) { return getValues(index, 1)[0]; }

    @Override public OptionalLong[] getValues(int first, int count) {
        if (first < 0 || count < 0 || first + count > size) throw new IndexOutOfBoundsException("getValues would read out-of-bounds for an array of " + count + " starting at " + first + ", when total size is " + size);
        if (closed) throw new IllegalStateException("the query pool is closed");
        OptionalLong[] values = new OptionalLong[count];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long out = stack.nmalloc(8, 8 * count);
            Status.check(Native.queriesRead(handle, first, count, out));
            for (int i = 0; i < count; i++) {
                long v = Mem.getLong(out + 8L * i);
                values[i] = v < 0 ? OptionalLong.empty() : OptionalLong.of(v);
            }
        }
        return values;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        Native.release(handle);
    }

    @Override public String toString() { return "Metal query pool of " + size; }
}
