package dev.metalbutter.memory;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTextureView;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeTexture;
import dev.metalbutter.core.NativeView;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import org.lwjgl.system.MemoryStack;

/** Some mip levels of a texture. Keeps the texture alive. */
final class MetalView extends BaseGpuTextureView implements NativeView {
    private final long handle, resourceId;
    private long closedIn;                   // the frame that was being recorded then. It may still use the view
    private boolean closed;

    MetalView(GpuTexture texture, int baseMip, int mips) {
        super(texture, baseMip, mips);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long out = stack.ncalloc(8, 1, Abi.ObjectInfo.SIZE);
            Status.check(Native.viewCreate(((NativeTexture) texture).handle(), baseMip, mips, out));
            handle = Mem.getLong(out + Abi.ObjectInfo.HANDLE);
            resourceId = Mem.getLong(out + Abi.ObjectInfo.RESOURCE_ID);
        }
    }

    @Override public long handle() { if (Switches.CHECKS) MetalMemory.alive(ended(), this); return handle; }
    @Override public long resourceId() { if (Switches.CHECKS) MetalMemory.alive(ended(), this); return resourceId; }
    /**
     * Vanilla refuses closed views only in its strict mode, and the game does bind some. In the same frame: a menu with two pictures of different size closes the first one before it is drawn (PictureInPictureRenderer).
     * And for ever after: the head of a player inside a text keeps its view when the resource packs are loaded again (PlayerSkinRenderCache). With Vulkan only the head is missing, here the frame or the game was lost.
     */
    @Override public NativeView sampled() { return ended() ? MetalMemory.empty(texture()) : this; }
    private boolean ended() { return closed && Shared.frameRecording() != closedIn; }
    @Override public boolean isClosed() { return closed; }
    @Override public void close() {
        if (closed) return;
        closedIn = Shared.frameRecording();
        closed = true;
        Native.release(handle);
    }

    @Override public String toString() { return "view of " + texture() + ", mip levels " + baseMipLevel() + " to " + (baseMipLevel() + mipLevels() - 1); }
}
