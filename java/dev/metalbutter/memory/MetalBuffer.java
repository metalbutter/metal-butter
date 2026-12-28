package dev.metalbutter.memory;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.device.GpuOutOfMemoryException;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import org.lwjgl.system.MemoryStack;

/** Memory that the game and the GPU both see, zero at first. Mapping is free: it only hands out a view, after vanilla's own checks and with vanilla's messages. */
final class MetalBuffer extends BaseGpuBuffer implements NativeBuffer {
    private final long handle, address, contents;
    private int maps, texelFormat;
    private boolean closed, gpuWrites;
    private long texelOffset, texelBytes = -1, texelId;                    // the last answer of texels(): the game binds the whole buffer again and again

    MetalBuffer(String label, int usage, long size) {
        super(usage, size);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long out = stack.ncalloc(8, 1, Abi.ObjectInfo.SIZE);
            int status = Native.bufferCreate(size, MetalMemory.text(stack, label), out);
            if (status == Abi.ERR_METAL) throw new GpuOutOfMemoryException(Status.error(status).getMessage());         // as for textures: nothing is wrong with Metal
            Status.check(status);
            handle = Mem.getLong(out + Abi.ObjectInfo.HANDLE);
            address = Mem.getLong(out + Abi.ObjectInfo.ADDRESS);
            contents = Mem.getLong(out + Abi.ObjectInfo.CONTENTS);
        }
    }

    @Override public long handle() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return handle; }
    @Override public long address() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return address; }
    @Override public long contents() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return contents; }
    @Override public void willBeWrittenByGpu() { gpuWrites = true; }
    @Override public boolean mayBeWrittenByGpu() { return gpuWrites; }

    @Override public long texels(long offset, long bytes, int pixelFormat) {
        if (Switches.CHECKS) MetalMemory.alive(closed, this);
        if (bytes == texelBytes && offset == texelOffset && pixelFormat == texelFormat) return texelId;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long out = stack.ncalloc(8, 1, 8);
            Status.check(Native.bufferTexels(handle, offset, bytes, pixelFormat, out));
            texelOffset = offset;
            texelBytes = bytes;
            texelFormat = pixelFormat;
            return texelId = Mem.getLong(out);
        }
    }

    @Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (closed) throw new IllegalStateException("Buffer already closed");
        if (!read && !write) throw new IllegalArgumentException("At least read or write must be true");
        if (read && (usage() & USAGE_MAP_READ) == 0) throw new IllegalStateException("Buffer is not readable");
        if (write && (usage() & USAGE_MAP_WRITE) == 0) throw new IllegalStateException("Buffer is not writable");
        if (offset + length > size()) throw outside(offset, length);
        if (length > Integer.MAX_VALUE) throw new IllegalArgumentException("Mapping buffer slice larger than 2GB is not supported");
        if (offset < 0 || length < 0) throw new IllegalArgumentException("Offset or length must be positive integer values");
        if (offset > size()) throw outside(offset, length);                // the sum above was too big for a long. Vanilla then hands out foreign memory
        maps++;
        return new GpuBufferSlice.MappedView(new GpuBufferSlice(this, offset, length), Mem.view(contents + offset, length), new Unmap());
    }

    private IllegalArgumentException outside(long offset, long length) { return new IllegalArgumentException("Cannot map more data than this buffer can hold (attempting to map " + length + " bytes at offset " + offset + " from " + size() + " size buffer)"); }

    /** Closing a view twice counts once. */
    private final class Unmap implements Runnable {
        private boolean done;

        @Override public void run() {
            if (done) return;
            done = true;
            if (--maps == 0 && closed) Native.release(handle);
        }
    }

    @Override public boolean isClosed() { return closed; }

    /** The GPU may still use it: the memory ends with the frame being recorded. Closing a mapped buffer throws as in vanilla. Vanilla never frees such a buffer, here it ends with its last view. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        if (maps > 0) throw new IllegalStateException("Attempt to close a mapped buffer");
        Native.release(handle);
    }

    @Override public String toString() { return "Metal buffer of " + size() + " bytes"; }
}
