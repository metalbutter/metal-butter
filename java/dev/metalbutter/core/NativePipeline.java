package dev.metalbutter.core;

/** Every BackendRenderPipeline of our backend is one of these. Made by the package shader, read by encoder. */
public interface NativePipeline {
    long handle();
    /** Abi.UNIFORM_* of a binding, -1 if the pipeline has no such binding. A GpuBufferSlice can be a uniform buffer or a texel buffer, only the pipeline knows. */
    int uniformType(int binding);
    /** Mtl.PixelFormat* of a texel buffer binding. */
    int texelFormat(int binding);
}
