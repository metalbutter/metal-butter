package dev.metalbutter.core;

/** Every GpuQueryPool of our backend is one of these. Made by the package memory, written by encoder. */
public interface NativeQueries {
    long handle();
}
