package dev.metalbutter.core;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/** Raw memory by address, as fast as the JIT allows. No bounds are checked: a wrong address crashes the game, so compute addresses only from Abi offsets. */
public final class Mem {
    private static final MemorySegment ALL = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);

    private Mem() {}

    public static void putByte(long address, byte v) { ALL.set(ValueLayout.JAVA_BYTE, address, v); }
    public static void putShort(long address, short v) { ALL.set(ValueLayout.JAVA_SHORT_UNALIGNED, address, v); }
    public static void putInt(long address, int v) { ALL.set(ValueLayout.JAVA_INT_UNALIGNED, address, v); }
    public static void putLong(long address, long v) { ALL.set(ValueLayout.JAVA_LONG_UNALIGNED, address, v); }
    public static void putFloat(long address, float v) { ALL.set(ValueLayout.JAVA_FLOAT_UNALIGNED, address, v); }
    public static byte getByte(long address) { return ALL.get(ValueLayout.JAVA_BYTE, address); }
    public static int getInt(long address) { return ALL.get(ValueLayout.JAVA_INT_UNALIGNED, address); }
    public static long getLong(long address) { return ALL.get(ValueLayout.JAVA_LONG_UNALIGNED, address); }
    public static float getFloat(long address) { return ALL.get(ValueLayout.JAVA_FLOAT_UNALIGNED, address); }

    public static void copy(long from, long to, long bytes) { MemoryUtil.memCopy(from, to, bytes); }
    public static void zero(long address, long bytes) { MemoryUtil.memSet(address, 0, bytes); }
    /** Copies the remaining bytes of a direct or heap buffer and leaves its position alone. */
    public static void copy(ByteBuffer from, long to) {
        if (from.isDirect()) MemoryUtil.memCopy(MemoryUtil.memAddress(from), to, from.remaining());
        else ALL.asSlice(to, from.remaining()).copyFrom(MemorySegment.ofBuffer(from));
    }
    /** A direct ByteBuffer over foreign memory, in native byte order. At most 2 GB. */
    public static ByteBuffer view(long address, long bytes) { return MemoryUtil.memByteBuffer(address, Math.toIntExact(bytes)); }

    /** Zero-ended UTF-8. The address is valid as long as the arena. */
    public static long string(Arena arena, String s) { return arena.allocateFrom(s).address(); }
    /** Zero-filled, aligned to 16 bytes. */
    public static long block(Arena arena, long bytes) { return arena.allocate(bytes, 16).address(); }
    public static String string(long address) { return address == 0 ? "" : ALL.asSlice(address).getString(0); }
}
