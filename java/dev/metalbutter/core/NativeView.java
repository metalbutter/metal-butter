package dev.metalbutter.core;

/** Every GpuTextureView of our backend is one of these. */
public interface NativeView {
    long handle();
    long resourceId();
    /** What a shader reads for it: the view itself, or an empty picture once it is closed and the frame of its closing is sent. For attachments a closed view stays a mistake. */
    NativeView sampled();
}
