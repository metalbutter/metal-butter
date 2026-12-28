package dev.metalbutter.core;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;

/** mf_shared, the memory that native code keeps up to date. No native call, any thread. Only valid after NativeLibrary.load(). */
public final class Shared {
    private static final MemorySegment ALL = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    private static final VarHandle LONG = ValueLayout.JAVA_LONG.varHandle(), INT = ValueLayout.JAVA_INT.varHandle();
    private static final long BASE = Native.sharedMemory();

    private Shared() {}

    /** Number of the frame that is being recorded now. Starts at 1. */
    public static long frameRecording() { return (long) LONG.getAcquire(ALL, BASE + Abi.Shared.FRAME_RECORDING); }
    public static long frameSubmitted() { return (long) LONG.getAcquire(ALL, BASE + Abi.Shared.FRAME_SUBMITTED); }
    /** The GPU has finished this frame and all before it. Memory that only they used may be written again. */
    public static long frameDone() { return (long) LONG.getAcquire(ALL, BASE + Abi.Shared.FRAME_DONE); }
    /** When the frame being recorded will be seen, on System.nanoTime()'s clock. 0 = unknown. */
    public static long nextVisible() { return (long) LONG.getAcquire(ALL, BASE + Abi.Shared.NEXT_VISIBLE); }
    public static long refreshPeriod() { return (long) LONG.getAcquire(ALL, BASE + Abi.Shared.REFRESH_PERIOD); }
    /** Abi.MODE_*. */
    public static int mode() { return (int) INT.getAcquire(ALL, BASE + Abi.Shared.MODE); }
    /** 0 = no GPU error so far. */
    public static int gpuError() { return (int) INT.getAcquire(ALL, BASE + Abi.Shared.GPU_ERROR); }
    /** The blocks of a frame could not be drawn. The log says why. */
    public static boolean terrainMissing() { return (int) INT.getAcquire(ALL, BASE + Abi.Shared.TERRAIN_MISSING) != 0; }
    /** Render thread, like the native code that raises it: the terrain begins anew. */
    public static void forgetTerrainMissing() { INT.setRelease(ALL, BASE + Abi.Shared.TERRAIN_MISSING, 0); }
    /** How many lines native code has written for the log, see Log.fetchNative. */
    public static int logLines() { return (int) INT.getAcquire(ALL, BASE + Abi.Shared.LOG_LINES); }
    public static int lateFrames() { return (int) INT.getAcquire(ALL, BASE + Abi.Shared.LATE_FRAMES); }
    /** Address of the mf_frame_times row of a frame. Rows are used again after Abi.LOG_FRAMES frames. */
    public static long row(long frame) { return BASE + Abi.Shared.LOG + frame % Abi.LOG_FRAMES * Abi.FrameTimes.SIZE; }
}
