package dev.metalbutter.memory;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.NativeView;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Everything the game can own on the graphics card, with vanilla's rules. The work is done in native/memory: when the GPU may touch an object, when its memory ends, and which memory is used again.
 * Closing an object that the GPU still uses is always allowed.
 */
public final class MetalMemory implements MemoryPart {
    private final PlainFrameMemory frame = new PlainFrameMemory();
    private final PlainTransientMemory scratch = new PlainTransientMemory(frame);
    private static final MetalView[] EMPTY = new MetalView[2];             // flat and cube, one transparent pixel: what shaders read for a closed view

    @Override public GpuBuffer createBuffer(String label, int usage, long size) { return new MetalBuffer(label, usage, size); }
    @Override public GpuBuffer createBuffer(String label, int usage, ByteBuffer data) {
        MetalBuffer b = new MetalBuffer(label, usage, data.remaining());
        Mem.copy(data, b.contents());
        return b;
    }
    @Override public GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mips) { return new MetalTexture(label, usage, format, width, height, depthOrLayers, mips); }
    @Override public GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mips) { return new MetalView(texture, baseMip, mips); }
    @Override public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int maxAnisotropy, OptionalDouble maxLod) { return new MetalSampler(u, v, min, mag, maxAnisotropy, maxLod); }
    @Override public GpuQueryPool createTimestampQueryPool(int size) { return new MetalQueryPool(size); }
    @Override public GpuFence createFence() { return new MetalFence(); }
    @Override public TransientMemory transientMemory() { return scratch; }
    @Override public FrameMemory frameMemory() { return frame; }

    static NativeView empty(GpuTexture like) { return EMPTY[(like.usage() & GpuTexture.USAGE_CUBEMAP_COMPATIBLE) == 0 ? 0 : 1]; }
    /** After the first frame, because the encoder starts later than this package. Nothing needs them earlier: the frame in which a view is closed still uses the view itself. */
    @Override public void frameSubmitted(long frame) {
        if (EMPTY[0] == null) try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer nothing = stack.calloc(4);
            for (int i = 0; i < 2; i++) {
                int layers = i == 0 ? 1 : 6;
                GpuTexture t = createTexture("metalbutter empty", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | i * GpuTexture.USAGE_CUBEMAP_COMPATIBLE, GpuFormat.RGBA8_UNORM, 1, 1, layers, 1);
                for (int layer = 0; layer < layers; layer++) MetalButter.encoder().writeToTexture(t, nothing, 0, layer, 0, 0, 1, 1);
                EMPTY[i] = new MetalView(t, 0, 1);
            }
        }
    }
    @Override public void close() {
        for (int i = 0; i < 2; i++) if (EMPTY[i] != null) {
            EMPTY[i].texture().close();
            EMPTY[i].close();
            EMPTY[i] = null;
        }
        frame.close();
    }

    /** A label for native code, 0 = none. Valid until the stack frame ends. */
    static long text(MemoryStack stack, String label) { return label == null ? 0 : MemoryUtil.memAddress(stack.UTF8(label)); }

    /** Only with Switches.CHECKS. Vanilla's front end refuses most closed objects, so this finds mistakes of our own. What it lets through: see MetalView.sampled. */
    static void alive(boolean closed, Object what) { if (closed) throw new IllegalStateException(what + " is used after it was closed"); }
}
