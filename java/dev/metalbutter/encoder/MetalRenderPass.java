package dev.metalbutter.encoder;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.NativePipeline;
import dev.metalbutter.core.NativeQueries;
import dev.metalbutter.core.NativeSampler;
import dev.metalbutter.core.NativeView;
import dev.metalbutter.core.Records;
import dev.metalbutter.core.Switches;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.lwjgl.PointerBuffer;

/**
 * One object for all passes: vanilla never has two open.
 * After every setPipeline vanilla's frontend sends all uniforms again, although most are still bound. What this pass has already bound is therefore remembered here and not written twice.
 */
final class MetalRenderPass implements RenderPassBackend {
    /** Bit of a texture record's binding that says: spare holds the handle of the view, or of the buffer behind a texel buffer. Native code needs it to know who reads what. The same number is in decoder.h. */
    private static final int HANDLE_IN_SPARE = 0x80000000;
    private static final long NOTHING_YET = -1;

    private final Records r;
    private final long[] address = new long[Abi.MAX_UNIFORMS], bytes = new long[Abi.MAX_UNIFORMS], texture = new long[Abi.MAX_UNIFORMS], sampler = new long[Abi.MAX_UNIFORMS];
    private NativePipeline pipeline;
    private RenderPass.RenderArea area;

    MetalRenderPass(Records records) { r = records; }

    MetalRenderPass begin(RenderPass.RenderArea a) {
        area = a;
        pipeline = null;
        for (int i = 0; i < Abi.MAX_UNIFORMS; i++) address[i] = texture[i] = NOTHING_YET;
        return this;
    }

    @Override public void nextSubpass() {
        pipeline = null;
        r.nextSubpass();
    }

    @Override public void setPipeline(BackendRenderPipeline p) {
        pipeline = (NativePipeline) p;
        r.pipeline(pipeline.handle());
    }

    @Override public void setUniform(int binding, Object value) {
        if (value instanceof GpuBufferSlice s) {
            NativeBuffer b = (NativeBuffer) s.buffer();
            if (pipeline.uniformType(binding) == Abi.UNIFORM_TEXELS) texture(binding, b.texels(s.offset(), s.length(), pipeline.texelFormat(binding)), 0, b.handle());
            else buffer(binding, b.address() + s.offset(), s.length());
        } else if (value instanceof TextureViewAndSampler t) {
            NativeView v = ((NativeView) t.view()).sampled();
            texture(binding, v.resourceId(), ((NativeSampler) t.sampler()).resourceId(), v.handle());
        } else if (value == null) {
            buffer(binding, 0, 0);                                           // vanilla takes a uniform away. Before the next draw that needs it another one has to come
            texture[binding] = NOTHING_YET;
        } else if (!(value instanceof GpuTextureView)) throw new IllegalArgumentException("binding " + binding + ": " + value);     // a view alone is an input attachment: the shader reads the picture itself
    }

    private void buffer(int binding, long gpuAddress, long length) {
        if (address[binding] == gpuAddress && bytes[binding] == length) return;
        address[binding] = gpuAddress;
        bytes[binding] = length;
        r.uniformBuffer(binding, gpuAddress, length);
    }

    private void texture(int binding, long resource, long samplerResource, long handle) {
        if (texture[binding] == resource && sampler[binding] == samplerResource) return;
        texture[binding] = resource;
        sampler[binding] = samplerResource;
        long p = r.begin(Abi.OP_UNIFORM_TEXTURE, Abi.RecTexture.SIZE, binding | HANDLE_IN_SPARE);
        Mem.putLong(p + Abi.RecTexture.TEXTURE, resource);
        Mem.putLong(p + Abi.RecTexture.SAMPLER, samplerResource);
        Mem.putLong(p + Abi.RecTexture.SPARE, handle);
    }

    @Override public void pushConstants(ByteBuffer data) {
        int bytes = data.remaining();
        r.pushConstants(MetalButter.memory().frameMemory().put(data, 16), bytes);
    }

    @Override public void setViewport(int x, int y, int width, int height) { r.viewport(x, y, width, height); }
    @Override public void enableScissor(int x, int y, int width, int height) { r.scissor(x, y, width, height); }
    @Override public void disableScissor() { r.scissor(area.x(), area.y(), area.width(), area.height()); }

    @Override public void setVertexBuffer(int slot, GpuBufferSlice s) {
        if (s == null) r.vertexBuffer(slot, 0, 0);
        else r.vertexBuffer(slot, ((NativeBuffer) s.buffer()).address() + s.offset(), s.length());
    }

    @Override public void setIndexBuffer(GpuBuffer b, IndexType type) { r.indexBuffer(type.bytes, ((NativeBuffer) b).address(), b.size()); }

    @Override public void draw(int vertices, int instances, int firstVertex, int firstInstance) { r.draw(vertices, instances, firstVertex, firstInstance); }
    @Override public void drawIndexed(int indices, int instances, int firstIndex, int vertexOffset, int firstInstance) { r.drawIndexed(indices, instances, firstIndex, vertexOffset, firstInstance); }
    @Override public void drawIndirect(GpuBufferSlice s, int draws) { indirect(false, s, draws, 16); }
    @Override public void drawIndexedIndirect(GpuBufferSlice s, int draws) { indirect(true, s, draws, 20); }

    /** Arguments that the CPU knows are copied now, because the game may change its buffer before the frame is sent. The decoder turns them into plain draws. */
    private void indirect(boolean indexed, GpuBufferSlice s, int draws, int stride) {
        if (draws == 0) return;
        NativeBuffer b = (NativeBuffer) s.buffer();
        long copy = 0;
        if (!b.mayBeWrittenByGpu()) {
            FrameMemory m = MetalButter.memory().frameMemory();
            m.reserve((long) draws * stride, 16);
            copy = m.cpu();
            Mem.copy(b.contents() + s.offset(), copy, (long) draws * stride);
        }
        r.drawIndirect(indexed, draws, b.address() + s.offset(), copy, stride);
    }

    @Override public void multiDraw(IntBuffer d, int instances, int firstInstance, int draws) { for (int i = 0, p = d.position(); i < draws; i++, p += 2) r.draw(d.get(p + 1), instances, d.get(p), firstInstance); }
    @Override public void multiDraw(IntBuffer first, IntBuffer count, int draws) { for (int i = 0; i < draws; i++) r.draw(count.get(count.position() + i), 1, first.get(first.position() + i), 0); }
    @Override public void multiDrawIndexed(IntBuffer d, int instances, int firstInstance, int draws) { for (int i = 0, p = d.position(); i < draws; i++, p += 3) r.drawIndexed(d.get(p + 1), instances, d.get(p), d.get(p + 2), firstInstance); }
    @Override public void multiDrawIndexed(PointerBuffer firstIndexBytes, IntBuffer count, IntBuffer vertexOffset, int draws) { throw new UnsupportedOperationException("multiDrawDirectSeparate is not reported"); }

    @Override public void pushDebugGroup(Supplier<String> name) {
        if (!Switches.LABELS) return;
        ByteBuffer text = ByteBuffer.wrap(name.get().getBytes(StandardCharsets.UTF_8));
        FrameMemory m = MetalButter.memory().frameMemory();
        m.put(text, 16);
        r.debugPush(m.cpu(), text.remaining());
    }

    @Override public void popDebugGroup() { if (Switches.LABELS) r.debugPop(); }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) { r.timestamp(((NativeQueries) pool).handle(), index); }
}
