package dev.metalbutter.memory;

import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Switches;
import java.util.ArrayList;
import org.lwjgl.system.MemoryUtil;

/** Blocks of 4 MB that are used again when the GPU has finished their frame. In a normal frame one block is enough, so three or four of them take turns. */
final class PlainFrameMemory implements FrameMemory {
    private static final long SIZE = 4 << 20;
    private static final int EVERY_USAGE = 1023, UNUSED_FRAMES = 1000;

    private static final class Block {
        final MetalBuffer buffer;
        final long cpu, gpu, handle, size;
        long used, frame;

        Block(long size, long frame) {
            buffer = new MetalBuffer(Switches.LABELS ? "metalbutter frame memory" : null, EVERY_USAGE, size);
            cpu = buffer.contents();
            gpu = buffer.address();
            handle = buffer.handle();
            this.size = size;
            this.frame = frame;
        }
    }

    private final ArrayList<Block> blocks = new ArrayList<>();
    private Block now;
    private long offset;

    @Override public void reserve(long bytes, long align) {
        if (bytes < 0 || Long.bitCount(align) > 1 || align < 0) throw new IllegalArgumentException("frame memory of " + bytes + " bytes, aligned to " + align);
        long a = Math.max(16, align), frame = Shared.frameRecording();
        if (now == null || now.frame != frame || (now.used + a - 1 & -a) + bytes > now.size) now = next(bytes, frame);
        offset = now.used + a - 1 & -a;
        now.used = offset + bytes;
    }

    /** The first free block in the list, so that the last ones stay unused in quiet times and can go. A request above 4 MB gets a block of its own size. */
    private Block next(long bytes, long frame) {
        long done = Shared.frameDone();
        Block free = null;
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            if (b.frame > done) continue;
            if (free == null && (bytes <= SIZE ? b.size == SIZE : b.size >= bytes)) free = b;
            else if (b.frame + UNUSED_FRAMES < frame) {
                b.buffer.close();
                blocks.remove(i--);
            }
        }
        if (free == null) {
            free = new Block(Math.max(SIZE, bytes), frame);
            blocks.add(free);
        } else if (Switches.CHECKS) MemoryUtil.memSet(free.cpu, 0xDD, free.used);          // whoever still counts on the old contents shall notice
        free.used = 0;
        free.frame = frame;
        return free;
    }

    MetalBuffer block() { return now.buffer; }
    @Override public long cpu() { return now.cpu + offset; }
    @Override public long gpu() { return now.gpu + offset; }
    @Override public long buffer() { return now.handle; }
    @Override public long offset() { return offset; }

    void close() {
        for (Block b : blocks) b.buffer.close();
        blocks.clear();
        now = null;
    }
}
