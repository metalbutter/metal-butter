package dev.metalbutter.memory;

import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeSampler;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.util.OptionalDouble;
import org.lwjgl.system.MemoryStack;

final class MetalSampler implements GpuSampler, NativeSampler {
    private final AddressMode u, v;
    private final FilterMode min, mag;
    private final int maxAnisotropy;
    private final OptionalDouble maxLod;
    private final long handle, resourceId;
    private boolean closed;

    MetalSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int maxAnisotropy, OptionalDouble maxLod) {
        this.u = u;
        this.v = v;
        this.min = min;
        this.mag = mag;
        this.maxAnisotropy = maxAnisotropy;
        this.maxLod = maxLod;
        double lod = maxLod.orElse(1000);                                  // vanilla's rules for mip levels: no limit means 1000, never less than 0.25, and up to 0.25 the nearest level
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long d = stack.ncalloc(8, 1, Abi.SamplerDesc.SIZE), out = stack.ncalloc(8, 1, Abi.ObjectInfo.SIZE);
            Mem.putInt(d + Abi.SamplerDesc.MIN_LINEAR, min == FilterMode.LINEAR ? 1 : 0);
            Mem.putInt(d + Abi.SamplerDesc.MAG_LINEAR, mag == FilterMode.LINEAR ? 1 : 0);
            Mem.putInt(d + Abi.SamplerDesc.MIP_LINEAR, lod > 0.25 ? 1 : 0);
            Mem.putInt(d + Abi.SamplerDesc.CLAMP_U, u == AddressMode.CLAMP_TO_EDGE ? 1 : 0);
            Mem.putInt(d + Abi.SamplerDesc.CLAMP_V, v == AddressMode.CLAMP_TO_EDGE ? 1 : 0);
            Mem.putInt(d + Abi.SamplerDesc.MAX_ANISOTROPY, maxAnisotropy);
            Mem.putFloat(d + Abi.SamplerDesc.MAX_LOD, (float) Math.max(0.25, lod));
            Status.check(Native.samplerCreate(d, out));
            handle = Mem.getLong(out + Abi.ObjectInfo.HANDLE);
            resourceId = Mem.getLong(out + Abi.ObjectInfo.RESOURCE_ID);
        }
    }

    @Override public long resourceId() { if (Switches.CHECKS) MetalMemory.alive(closed, this); return resourceId; }
    @Override public AddressMode getAddressModeU() { return u; }
    @Override public AddressMode getAddressModeV() { return v; }
    @Override public FilterMode getMinFilter() { return min; }
    @Override public FilterMode getMagFilter() { return mag; }
    @Override public int getMaxAnisotropy() { return maxAnisotropy; }
    @Override public OptionalDouble getMaxLod() { return maxLod; }
    @Override public boolean isClosed() { return closed; }
    @Override public void close() {
        if (closed) return;
        closed = true;
        Native.release(handle);
    }

    @Override public String toString() { return "Metal sampler " + min + "/" + mag + ", " + u + "/" + v; }
}
