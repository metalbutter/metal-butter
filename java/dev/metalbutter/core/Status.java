package dev.metalbutter.core;

public final class Status {
    private Status() {}

    /** Turns an error of a native call into an exception with Metal's own words. */
    public static void check(int status) {
        if (status != Abi.OK) throw error(status);
    }

    public static MetalException error(int status) {
        return new MetalException(status, Mem.string(Native.lastError()) + " (error " + status + ")");
    }
}
