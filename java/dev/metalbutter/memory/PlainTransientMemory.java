package dev.metalbutter.memory;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Switches;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Vanilla's scratch memory, valid until the next submit. Every piece comes out of the frame's memory.
 * All of it is shared memory, so staging, mapped and GPU memory are the same thing. A piece is never shorter than asked: vanilla may cut one down to `least` when its block of 512 KB is nearly full.
 */
final class PlainTransientMemory implements TransientMemory {
    private static final long MOST_CPU_ALIGNMENT = 16;
    private final PlainFrameMemory frame;
    private long offset;                                                   // of the last piece in frame.block()

    PlainTransientMemory(PlainFrameMemory frame) { this.frame = frame; }

    private static long up(long value, long step) { return (value + step - 1) / step * step; }

    /** Vanilla accepts every alignment, also 12 for example. Frame memory only knows powers of two. */
    private void place(long size, long align) {
        if (align < 1) throw new IllegalArgumentException("Alignment must be positive, was " + align);
        if (Long.bitCount(align) == 1) {
            frame.reserve(size, align);
            offset = frame.offset();
        } else {
            frame.reserve(size + align, 16);
            offset = up(frame.offset(), align);
        }
    }

    private long cpu() { return frame.cpu() - frame.offset() + offset; }

    private GpuBufferSlice slice(long size, long align, int usage) {
        place(size, align);
        return new GpuBufferSlice(new Piece(frame.block(), usage), offset, size);
    }

    private GpuBufferSlice.MappedView mapped(long size, long align, int usage) {
        GpuBufferSlice s = slice(size, align, usage);
        return new GpuBufferSlice.MappedView(s, Mem.view(cpu(), size), () -> {});
    }

    /** All in one piece. Each buffer starts at a multiple of the alignment, and the length is rounded up too, exactly as vanilla lays it out. */
    private GpuBufferSlice joined(List<ByteBuffer> data, long align, int usage) {
        if (align < 1) throw new IllegalArgumentException("Alignment must be positive, was " + align);
        long size = 0;
        for (ByteBuffer d : data) size = up(size + d.remaining(), align);
        GpuBufferSlice s = slice(size, align, usage);
        long to = cpu(), at = 0;
        for (ByteBuffer d : data) {
            Mem.copy(d, to + at);
            at = up(at + d.remaining(), align);
        }
        return s;
    }

    private List<GpuBufferSlice> single(List<ByteBuffer> data, long align, int usage) {
        List<GpuBufferSlice> out = new ArrayList<>(data.size());
        for (ByteBuffer d : data) {
            GpuBufferSlice s = slice(d.remaining(), align, usage);
            Mem.copy(d, cpu());
            out.add(s);
        }
        return out;
    }

    @Override public ByteBuffer allocateCpu(long size, long align, long least, long step) {
        if (align > MOST_CPU_ALIGNMENT) throw new IllegalArgumentException("Alignment requirement over maximum supported alignment");
        place(size, align);
        return Mem.view(cpu(), size);
    }

    @Override public GpuBufferSlice.MappedView allocateStaging(long size, long align, int usage, long least, long step) { return mapped(size, align, usage); }
    @Override public GpuBufferSlice.MappedView allocateGpuMapped(long size, long align, int usage, long least, long step) { return mapped(size, align, usage); }
    @Override public GpuBufferSlice allocateGpu(long size, long align, int usage, long least, long step) { return slice(size, align, usage); }
    @Override public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long align, int usage, long least, long step) { return joined(data, align, usage); }
    @Override public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long align, int usage, long least, long step) { return joined(data, align, usage); }
    @Override public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data, long align, int usage) { return single(data, align, usage); }
    @Override public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data, long align, int usage) { return single(data, align, usage); }

    /** The buffer object of one piece. As in vanilla it can be neither mapped nor sliced, only the slice that came with it is of use, and after the next submit it counts as closed. */
    private static final class Piece extends BaseGpuBuffer implements NativeBuffer {
        private final MetalBuffer block;
        private final long frame = Shared.frameRecording();
        private boolean closed, gpuWrites;

        Piece(MetalBuffer block, int usage) {
            super(usage, block.size());
            this.block = block;
        }

        @Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) { throw new IllegalStateException("Cannot map transient buffer"); }
        @Override public GpuBufferSlice slice(long offset, long length) { throw new IllegalStateException("Cannot slice transient buffer"); }
        @Override public GpuBufferSlice slice() { throw new IllegalStateException("Cannot slice transient buffer"); }
        @Override public boolean isClosed() { return closed |= frame < Shared.frameRecording(); }
        @Override public void close() { closed = true; }

        @Override public long handle() { if (Switches.CHECKS) MetalMemory.alive(isClosed(), this); return block.handle(); }
        @Override public long address() { if (Switches.CHECKS) MetalMemory.alive(isClosed(), this); return block.address(); }
        @Override public long contents() { if (Switches.CHECKS) MetalMemory.alive(isClosed(), this); return block.contents(); }
        @Override public long texels(long offset, long bytes, int pixelFormat) { if (Switches.CHECKS) MetalMemory.alive(isClosed(), this); return block.texels(offset, bytes, pixelFormat); }
        @Override public void willBeWrittenByGpu() { gpuWrites = true; }
        @Override public boolean mayBeWrittenByGpu() { return gpuWrites; }
        @Override public String toString() { return "scratch memory of frame " + frame; }
    }
}
