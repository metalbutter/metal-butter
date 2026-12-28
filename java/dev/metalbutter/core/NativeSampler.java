package dev.metalbutter.core;

/** Every GpuSampler of our backend is one of these. */
public interface NativeSampler {
    long resourceId();
}
