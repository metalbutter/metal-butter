package dev.metalbutter.core;

import java.nio.ByteBuffer;

/**
 * Memory that belongs to the frame being recorded: uniforms, small uploads, copies of draw arguments, terrain lists. It is reused when the GPU has finished that frame.
 * Render thread only. No objects are created per call: the last block is described by cpu(), gpu(), buffer() and offset() until the next call.
 * Made by the package memory, used by encoder and terrain.
 */
public interface FrameMemory {
    /** Reserves a block. align is a power of two, at least 16 is always given. Any size works. */
    void reserve(long bytes, long align);
    /** CPU address of the last block. */
    long cpu();
    /** GPU address of the last block. */
    long gpu();
    /** mf_handle of the buffer that holds the last block, for copies. */
    long buffer();
    /** Where the last block starts in that buffer. */
    long offset();

    /** reserve, then copy the remaining bytes of data. Returns the GPU address. */
    default long put(ByteBuffer data, long align) {
        reserve(Math.max(1, data.remaining()), align);
        Mem.copy(data, cpu());
        return gpu();
    }
}
