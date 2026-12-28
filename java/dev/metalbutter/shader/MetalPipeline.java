package dev.metalbutter.shader;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Formats;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativePipeline;
import java.util.Arrays;

final class MetalPipeline implements BackendRenderPipeline, NativePipeline {
    private final long handle;
    private final int[] types = new int[Abi.MAX_UNIFORMS], texels = new int[Abi.MAX_UNIFORMS];
    private boolean closed;

    MetalPipeline(long handle, CreateInfo info) {
        this.handle = handle;
        Arrays.fill(types, -1);
        for (CreateInfo.Uniform u : info.uniforms()) {
            types[u.binding()] = type(u);
            if (types[u.binding()] == Abi.UNIFORM_TEXELS) texels[u.binding()] = Formats.pixel(u.gpuFormat());
        }
    }

    static int type(CreateInfo.Uniform u) {
        return switch (u.type()) {
            case UNIFORM_BUFFER -> Abi.UNIFORM_BUFFER;
            case COMBINED_IMAGE_SAMPLER -> Abi.UNIFORM_TEXTURE;
            case TEXEL_BUFFER -> Abi.UNIFORM_TEXELS;
            case INPUT_ATTACHMENT -> Abi.UNIFORM_INPUT;
        };
    }

    @Override public long handle() { return handle; }
    @Override public int uniformType(int binding) { return types[binding]; }
    @Override public int texelFormat(int binding) { return texels[binding]; }
    @Override public boolean isClosed() { return closed; }
    @Override public void close() {
        if (closed) return;
        closed = true;
        Native.release(handle);
    }
}
