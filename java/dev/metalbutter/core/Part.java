package dev.metalbutter.core;

/** What every package's main class can do for the others. */
public interface Part {
    /** Frame number `frame` has just been sent. Called once per frame on the render thread. */
    default void frameSubmitted(long frame) {}
    /** The game ends or the device is closed. The GPU is idle, native code is still there. */
    default void close() {}
}
