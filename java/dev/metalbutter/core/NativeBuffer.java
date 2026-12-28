package dev.metalbutter.core;

/** Every GpuBuffer of our backend is one of these. Made by the package memory, read by encoder and terrain. */
public interface NativeBuffer {
    long handle();
    /** GPU address of byte 0. A slice starts at {@code address() + slice.offset()}. */
    long address();
    /** CPU address of byte 0. All buffers are shared memory. */
    long contents();
    /** Resource id of a texel buffer over this range. Asking again for the same range is cheap. */
    long texels(long offset, long bytes, int pixelFormat);
    /** The encoder calls this for every buffer that a recorded command writes. From then on the CPU side may be older than what the GPU will see. */
    void willBeWrittenByGpu();
    boolean mayBeWrittenByGpu();
}
