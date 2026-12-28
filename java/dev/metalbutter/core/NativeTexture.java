package dev.metalbutter.core;

/** Every GpuTexture of our backend is one of these. */
public interface NativeTexture {
    long handle();
}
