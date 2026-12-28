package dev.metalbutter.pace;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Shared;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.lwjgl.system.MemoryUtil;

/**
 * Switch frameLog: keeps the times of every frame and writes them to {@code <game folder>/metalbutter/log/frames.csv} when the game ends.
 * Native code keeps only the last {@link Abi#LOG_FRAMES} rows. Each frame saves one older row, old enough that the screen has reported everything about it.
 * All times are nanoseconds on System.nanoTime()'s clock, 0 = unknown.
 */
final class FrameLog {
    /** About 14 minutes at 300 frames per second. After that the oldest are written over. */
    private static final int ROWS = 1 << 18;
    private static final int LATER = 1024;
    private static final int SIZE = (int) Abi.FrameTimes.SIZE;

    private long memory = MemoryUtil.nmemAllocChecked((long) ROWS * SIZE);
    private long first, next;
    private boolean written;

    /** Call after each submitted frame. */
    void frameSubmitted(long frame) {
        if (first == 0) first = next = frame;
        while (next + LATER <= frame) save(next++);
    }

    private void save(long frame) { Mem.copy(Shared.row(frame), memory + (frame % ROWS) * SIZE, SIZE); }

    /** Writes the file once. Does nothing if there was no frame. */
    synchronized void write(Path folder) throws IOException {
        if (written || first == 0 || memory == 0) return;
        written = true;
        long last = Shared.frameSubmitted();
        while (next <= last) save(next++);
        try (PrintWriter out = new PrintWriter(new BufferedWriter(Files.newBufferedWriter(folder.resolve("frames.csv")), 1 << 16))) {
            out.println("frame,started,submitted,gpu_start,gpu_end,refresh,shown,lead,mode,flags");
            StringBuilder line = new StringBuilder(200);
            for (long f = Math.max(first, last - ROWS + 1); f <= last; f++) {
                long row = memory + (f % ROWS) * SIZE;
                if (Mem.getLong(row + Abi.FrameTimes.FRAME) != f) continue;
                line.setLength(0);
                line.append(f);
                number(line, row + Abi.FrameTimes.STARTED);
                number(line, row + Abi.FrameTimes.SUBMITTED);
                number(line, row + Abi.FrameTimes.GPU_START);
                number(line, row + Abi.FrameTimes.GPU_END);
                number(line, row + Abi.FrameTimes.REFRESH);
                number(line, row + Abi.FrameTimes.SHOWN);
                number(line, row + Abi.FrameTimes.LEAD);
                line.append(',').append(Mem.getInt(row + Abi.FrameTimes.MODE)).append(',').append(Mem.getInt(row + Abi.FrameTimes.FLAGS));
                out.println(line);
            }
            if (out.checkError()) throw new IOException("frames.csv could not be written completely");
        }
    }

    private static void number(StringBuilder line, long address) { line.append(',').append(Mem.getLong(address)); }

    synchronized void free() {
        MemoryUtil.nmemFree(memory);
        memory = 0;
    }
}
