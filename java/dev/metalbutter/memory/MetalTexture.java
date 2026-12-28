package dev.metalbutter.memory;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuOutOfMemoryException;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Formats;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeTexture;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import org.lwjgl.system.MemoryStack;

/** A picture in the GPU's own memory. It lives until it is closed and all its views are, in any order. */
final class MetalTexture extends BaseGpuTexture implements NativeTexture {
    private final long handle;
    private boolean closed;

    MetalTexture(String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mips) {
        super(usage, label, format, width, height, depthOrLayers, mips);
        int pixel = Formats.pixel(format);
        if (pixel == 0) throw new IllegalArgumentException("Metal has no textures of format " + format + " (asked for by \"" + label + "\")");
        boolean cube = (usage & USAGE_CUBEMAP_COMPATIBLE) != 0;
        if (depthOrLayers != (cube ? 6 : 1)) throw new UnsupportedOperationException("a " + (cube ? "cube map" : "texture") + " with " + depthOrLayers + " layers (\"" + label + "\"): vanilla does not support this either");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long d = stack.ncalloc(8, 1, Abi.TextureDesc.SIZE), out = stack.ncalloc(8, 1, Abi.ObjectInfo.SIZE);
            Mem.putInt(d + Abi.TextureDesc.PIXEL_FORMAT, pixel);
            Mem.putInt(d + Abi.TextureDesc.WIDTH, width);
            Mem.putInt(d + Abi.TextureDesc.HEIGHT, height);
            Mem.putInt(d + Abi.TextureDesc.MIPS, mips);
            Mem.putInt(d + Abi.TextureDesc.CUBE, cube ? 1 : 0);
            Mem.putInt(d + Abi.TextureDesc.USAGE, usage);
            int status = Native.textureCreate(d, MetalMemory.text(stack, Switches.LABELS ? label : null), out);
            if (status == Abi.ERR_METAL) throw new GpuOutOfMemoryException(Status.error(status).getMessage());         // the game then tries a smaller main picture
            Status.check(status);
            handle = Mem.getLong(out + Abi.ObjectInfo.HANDLE);
        }
    }

    @Override public long handle() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return handle; }
    @Override public boolean isClosed() { return closed; }
    @Override public void close() {
        if (closed) return;
        closed = true;
        Native.release(handle);
    }

    @Override public String toString() { return "Metal texture \"" + getLabel() + "\", " + getWidth(0) + " x " + getHeight(0) + " " + getFormat(); }
}
