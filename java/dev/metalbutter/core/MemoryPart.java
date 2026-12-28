package dev.metalbutter.core;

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
import java.nio.ByteBuffer;
import java.util.OptionalDouble;

/** Implemented by dev.metalbutter.memory.MetalMemory. The contract of each method is that of GpuDeviceBackend. */
public interface MemoryPart extends Part {
    GpuBuffer createBuffer(String label, int usage, long size);
    GpuBuffer createBuffer(String label, int usage, ByteBuffer data);
    GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mips);
    GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mips);
    GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int maxAnisotropy, OptionalDouble maxLod);
    GpuQueryPool createTimestampQueryPool(int size);
    /** Done when the frame being recorded now is finished. */
    GpuFence createFence();
    TransientMemory transientMemory();
    FrameMemory frameMemory();
}
