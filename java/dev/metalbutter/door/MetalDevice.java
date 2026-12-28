package dev.metalbutter.door;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Instance;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeLibrary;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Vanilla's view of the device. Holds nothing itself: every call goes to the package that does the work. */
public final class MetalDevice implements GpuDeviceBackend {
    /** Far above every real frame, so after this long the graphics chip hangs. */
    private static final long PATIENCE = 6_000_000_000L;
    private final DeviceInfo info;
    private boolean closed;

    private MetalDevice(DeviceInfo info) { this.info = info; }

    /** Opens the native device and starts all packages. NativeLibrary.load() must have been called. If anything fails, everything that was open is closed again. */
    public static MetalDevice open() throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            long desc = Mem.block(arena, Abi.OpenDesc.SIZE), out = Mem.block(arena, Abi.DeviceInfo.SIZE);
            Mem.putLong(desc + Abi.OpenDesc.METALLIB_PATH, Mem.string(arena, NativeLibrary.shaders().toString()));
            Mem.putLong(desc + Abi.OpenDesc.CACHE_FOLDER, Mem.string(arena, Instance.folder("cache").toString()));
            Mem.putInt(desc + Abi.OpenDesc.FLAGS, (Switches.LABELS ? Abi.OPEN_LABELS : 0) | (Switches.STRICT_BARRIERS ? Abi.OPEN_STRICT_BARRIERS : 0) | (Switches.CHECKS ? Abi.OPEN_CHECKS : 0) | (Switches.JOIN_PASSES ? Abi.OPEN_JOIN_PASSES : 0));
            Status.check(Native.open(desc, out));
            try {
                MetalButter.start();
                return new MetalDevice(describe(out));
            } catch (Throwable t) {
                try {
                    MetalButter.stop();
                } catch (Throwable second) {
                    t.addSuppressed(second);
                }
                Native.close();
                throw t;
            }
        } finally {
            Log.fetchNative();
        }
    }

    /** Same limits and features as vanilla's Vulkan backend on this machine, so that the game chooses the same paths and the picture can be compared. */
    private static DeviceInfo describe(long out) {
        DeviceLimits limits = new DeviceLimits(16, 16, Mem.getInt(out + Abi.DeviceInfo.MAX_TEXTURE_SIZE), Mem.getLong(out + Abi.DeviceInfo.MAX_BUFFER_BYTES), 0, 1 << 30, 1 << 27);
        DeviceFeatures features = new DeviceFeatures(false, true, true, false, false, true, true, true, true);
        return new DeviceInfo(Mem.string(out + Abi.DeviceInfo.NAME), "Apple", "4, " + Mem.string(out + Abi.DeviceInfo.SYSTEM), true, "Metal", 1f, limits, features, Set.of(), new HintsAndWorkarounds(false, false, true, false), DeviceType.INTEGRATED);
    }

    @Override public DeviceInfo getDeviceInfo() { return info; }

    /** If this fails the game ends, it cannot try Vulkan any more. The next start can. */
    @Override public GpuSurfaceBackend createSurface(long window, BooleanSupplier isIconified, boolean preferDXGI) {
        try {
            return new MetalSurface(window, isIconified);
        } catch (Throwable t) {
            LastFailure.record("the window does not work with Metal: " + MetalBackend.describe(t));
            throw t;
        }
    }

    @Override public CommandEncoderBackend createCommandEncoder() { return MetalButter.encoder(); }
    @Override public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int maxAnisotropy, OptionalDouble maxLod) { return MetalButter.memory().createSampler(u, v, min, mag, maxAnisotropy, maxLod); }
    @Override public GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mips) { return MetalButter.memory().createTexture(label, usage, format, width, height, depthOrLayers, mips); }
    @Override public GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mips) { return MetalButter.memory().createTextureView(texture, baseMip, mips); }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) { return MetalButter.memory().createBuffer(name(label), usage, size); }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer data) { return MetalButter.memory().createBuffer(name(label), usage, data); }
    @Override public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo info) { return MetalButter.shaders().compilePipeline(info); }
    @Override public GpuQueryPool createTimestampQueryPool(int size) { return MetalButter.memory().createTimestampQueryPool(size); }
    /** Our timestamps already are nanoseconds on System.nanoTime()'s clock. */
    @Override public long getTimestampCalibrationOffset() { return 0; }
    @Override public List<String> getLastDebugMessages() { return Shared.gpuError() == 0 ? List.of() : List.of(LastFailure.gpuError()); }
    @Override public boolean isDebuggingEnabled() { return Switches.LABELS; }

    private static String name(Supplier<String> label) { return Switches.LABELS && label != null ? label.get() : null; }

    /** Waits for the graphics chip, then ends the packages and the native device. A second call does nothing. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        try {
            long last = Shared.frameSubmitted();
            int status = last > 0 ? Native.waitFrame(last, PATIENCE) : Abi.OK;
            if (Shared.gpuError() != 0) LastFailure.record(LastFailure.gpuError());
            else if (status != Abi.OK) LastFailure.record("the graphics chip did not finish its work when the game ended: " + Status.error(status).getMessage());
            MetalButter.stop();
        } finally {
            Native.close();
            Log.fetchNative();
        }
    }
}
