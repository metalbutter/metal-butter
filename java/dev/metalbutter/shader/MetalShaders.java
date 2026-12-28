package dev.metalbutter.shader;

import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.StencilTest;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Formats;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MetalException;
import dev.metalbutter.core.Mtl;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.Refused;
import dev.metalbutter.core.ShaderPart;
import dev.metalbutter.core.Slots;
import dev.metalbutter.core.Status;
import java.lang.foreign.Arena;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Vanilla's SPIR-V to Metal pipelines. All the work is done on the calling thread, like in vanilla's Vulkan backend: vanilla brings the pipelines on all its workers at once, and it calls finishCompile() on
 * the thread that draws the loading screen, so nothing may be left to wait for there. Native code compiles every different shader text only once.
 */
public final class MetalShaders implements ShaderPart {
    private static final long QUIET = 5_000_000_000L;                        // ns without a new pipeline: the game has finished loading

    private final ReentrantReadWriteLock end = new ReentrantReadWriteLock();     // read = a pipeline is being built, write = the device goes away
    private volatile long newest;                                            // System.nanoTime() of the newest pipeline
    private volatile Thread keeper;
    private volatile boolean closed;

    /** Vanilla closes the device before it stops its workers, so a worker can still come here afterwards. It gets no pipeline then. */
    @Override public BackendRenderPipeline.Pending compilePipeline(CreateInfo info) {
        end.readLock().lock();
        try {
            return closed ? BackendRenderPipeline.Pending.NULL : compile(info);
        } finally {
            end.readLock().unlock();
        }
    }

    private BackendRenderPipeline.Pending compile(CreateInfo info) {
        try {
            MetalPipeline p = build(info);
            return () -> p;
        } catch (RuntimeException e) {
            Log.LOGGER.error("pipeline {} cannot be built{}", info.name(), SpirvToMsl.usesDoubles(info) ? ", its shaders use double precision, which no Apple graphics chip has" : "", e);
            Refused.add(info.name(), e.getMessage());
            return BackendRenderPipeline.Pending.NULL;                       // vanilla then names the pipeline itself and drops the resource pack that broke it
        } finally {
            newest = System.nanoTime();
            if (keeper == null) startKeeper();
        }
    }

    private synchronized void startKeeper() {
        if (keeper != null || closed) return;
        Thread t = new Thread(this::keep, "Metal Butter pipeline archive");
        t.setDaemon(true);
        t.start();
        keeper = t;
    }

    /** Writes the pipelines of the first full load to disk for the next start, once, when the game has something better to do than loading. */
    private void keep() {
        try {
            for (long rest; (rest = newest + QUIET - System.nanoTime()) > 0; ) Thread.sleep(rest / 1_000_000 + 1);
        } catch (InterruptedException e) {
            return;                                                          // the game ends already, the next start tries again
        }
        if (closed) return;
        int status = Native.pipelineSave();
        if (status != Abi.OK && !closed) Log.LOGGER.warn("the pipelines cannot be kept for the next start: {}", Status.error(status).getMessage());
    }

    /** Waits for the pipelines that are being built right now, at most one per worker. A write to the archive is not waited for, native code stops it before the device goes away. */
    @Override public void close() {
        closed = true;
        end.writeLock().lock();                                              // not inside "synchronized": a worker may be on its way into startKeeper()
        end.writeLock().unlock();
        synchronized (this) {
            if (keeper != null) keeper.interrupt();
        }
    }

    private static MetalPipeline build(CreateInfo info) {
        RenderPassLayout.Subpass subpass = info.subpass();
        RenderPassLayout layout = subpass.renderPassLayout();
        room("vertex buffers", info.vertexBuffers().size(), Abi.MAX_VERTEX_BUFFERS);
        room("vertex attributes", info.attribBindings().size(), Abi.MAX_ATTRIBUTES);
        room("uniforms", info.uniforms().size(), Abi.MAX_UNIFORMS);
        room("colour targets", Slots.colors(layout), Abi.MAX_COLORS);
        try (Arena arena = Arena.ofConfined()) {
            long d = Mem.block(arena, Abi.PipelineDesc.SIZE), out = Mem.block(arena, 8);
            Mem.putLong(d + Abi.PipelineDesc.NAME, Mem.string(arena, info.name()));
            for (SpvModule s : info.shaders()) Mem.putLong(d + (s.type() == ShaderType.VERTEX ? Abi.PipelineDesc.VERTEX_MSL : Abi.PipelineDesc.FRAGMENT_MSL), Mem.string(arena, SpirvToMsl.translate(s, info)));
            Mem.putInt(d + Abi.PipelineDesc.TOPOLOGY, topology(info.primitiveTopology()));
            Mem.putInt(d + Abi.PipelineDesc.WIREFRAME, info.polygonMode() == PolygonMode.WIREFRAME ? 1 : 0);
            Mem.putInt(d + Abi.PipelineDesc.CULL_BACK, info.cull() ? 1 : 0);
            DepthStencilState depth = info.depthStencilState();
            Mem.putInt(d + Abi.PipelineDesc.DEPTH_COMPARE, depth == null ? Mtl.CompareFunctionAlways : compare(depth.depthTest()));
            if (depth != null) {
                Mem.putInt(d + Abi.PipelineDesc.DEPTH_WRITE, depth.writeDepth() ? 1 : 0);
                Mem.putFloat(d + Abi.PipelineDesc.BIAS_CONSTANT, depth.depthBiasConstant());
                Mem.putFloat(d + Abi.PipelineDesc.BIAS_SLOPE, depth.depthBiasScaleFactor());
                if (depth.stencilTest() != null) {
                    Mem.putInt(d + Abi.PipelineDesc.STENCIL, 1);
                    face(d + Abi.PipelineDesc.FRONT, depth.stencilTest().front());
                    face(d + Abi.PipelineDesc.BACK, depth.stencilTest().back());
                }
            }
            Mem.putInt(d + Abi.PipelineDesc.VERTEX_BUFFER_COUNT, info.vertexBuffers().size());
            for (int i = 0; i < info.vertexBuffers().size(); i++) {
                CreateInfo.VertexBuffer b = info.vertexBuffers().get(i);
                long p = d + Abi.PipelineDesc.VERTEX_BUFFERS + (long) i * Abi.VertexBuffer.SIZE;
                Mem.putInt(p + Abi.VertexBuffer.SLOT, b.bufferSlot());
                Mem.putInt(p + Abi.VertexBuffer.STRIDE, b.stride());
                Mem.putInt(p + Abi.VertexBuffer.STEP_RATE, b.stepRate());
            }
            Mem.putInt(d + Abi.PipelineDesc.ATTRIBUTE_COUNT, info.attribBindings().size());
            for (int i = 0; i < info.attribBindings().size(); i++) {
                CreateInfo.AttribBinding a = info.attribBindings().get(i);
                long p = d + Abi.PipelineDesc.ATTRIBUTES + (long) i * Abi.Attribute.SIZE;
                Mem.putInt(p + Abi.Attribute.SLOT, a.bufferSlot());
                Mem.putInt(p + Abi.Attribute.LOCATION, a.location());
                Mem.putInt(p + Abi.Attribute.OFFSET, a.offset());
                Mem.putInt(p + Abi.Attribute.VERTEX_FORMAT, known(Formats.vertex(a.format()), a.format(), "vertex attribute"));
            }
            Mem.putInt(d + Abi.PipelineDesc.UNIFORM_COUNT, info.uniforms().size());
            for (int i = 0; i < info.uniforms().size(); i++) {
                CreateInfo.Uniform u = info.uniforms().get(i);
                long p = d + Abi.PipelineDesc.UNIFORMS + (long) i * Abi.Uniform.SIZE;
                Mem.putLong(p + Abi.Uniform.NAME, Mem.string(arena, u.name()));
                Mem.putInt(p + Abi.Uniform.BINDING, u.binding());
                Mem.putInt(p + Abi.Uniform.TYPE, MetalPipeline.type(u));
                if (u.type() == UniformType.TEXEL_BUFFER) known(Formats.pixel(u.gpuFormat()), u.gpuFormat(), "texel buffer");
            }
            int slots = Slots.colors(layout);
            Mem.putInt(d + Abi.PipelineDesc.COLOR_COUNT, slots);
            for (int i = 0; i < slots; i++) Mem.putInt(d + Abi.PipelineDesc.COLORS + (long) i * Abi.ColorTarget.SIZE + Abi.ColorTarget.PIXEL_FORMAT, known(Slots.pixelFormat(layout, i), layout.attachmentFormats(), "colour target"));   // slots of other subpasses: write mask 0
            List<ColorTargetState> targets = info.colorTargetStates();
            for (int i = 0; i < targets.size(); i++) {
                int attachment = i < subpass.colorAttachments().size() ? subpass.colorAttachments().getByte(i) : -1;
                if (attachment >= 0 && targets.get(i) != null) color(d + Abi.PipelineDesc.COLORS + (long) Slots.of(layout, attachment) * Abi.ColorTarget.SIZE, targets.get(i));
            }
            Status.check(Native.pipelineCreate(d, out));
            return new MetalPipeline(Mem.getLong(out), info);
        }
    }

    private static void room(String what, int count, int most) {
        if (count > most) throw new MetalException(Abi.ERR_ARGUMENT, count + " " + what + ", but there is room for only " + most);
    }

    private static int known(int metal, Object vanilla, String what) {
        if (metal == 0) throw new MetalException(Abi.ERR_ARGUMENT, "Metal has no format for a " + what + " like " + vanilla);
        return metal;
    }

    private static void color(long p, ColorTargetState c) {
        Mem.putInt(p + Abi.ColorTarget.WRITE_MASK, Integer.reverse(c.writeMask()) >>> 28);   // vanilla counts red, green, blue, alpha from the lowest bit up, Metal down
        if (c.blendFunction().isEmpty()) return;
        BlendFunction b = c.blendFunction().get();
        Mem.putInt(p + Abi.ColorTarget.BLEND, 1);
        Mem.putInt(p + Abi.ColorTarget.RGB_OP, op(b.color().op()));
        Mem.putInt(p + Abi.ColorTarget.RGB_SRC, factor(b.color().sourceFactor()));
        Mem.putInt(p + Abi.ColorTarget.RGB_DST, factor(b.color().destFactor()));
        Mem.putInt(p + Abi.ColorTarget.ALPHA_OP, op(b.alpha().op()));
        Mem.putInt(p + Abi.ColorTarget.ALPHA_SRC, factor(b.alpha().sourceFactor()));
        Mem.putInt(p + Abi.ColorTarget.ALPHA_DST, factor(b.alpha().destFactor()));
    }

    private static void face(long p, StencilTest.PerFace f) {
        Mem.putInt(p + Abi.StencilFace.COMPARE, compare(f.compare()));
        Mem.putInt(p + Abi.StencilFace.FAIL, stencil(f.fail()));
        Mem.putInt(p + Abi.StencilFace.DEPTH_FAIL, stencil(f.depthFail()));
        Mem.putInt(p + Abi.StencilFace.PASS, stencil(f.pass()));
        Mem.putInt(p + Abi.StencilFace.READ_MASK, f.compareMask() & 255);
        Mem.putInt(p + Abi.StencilFace.WRITE_MASK, f.writeMask() & 255);
        Mem.putInt(p + Abi.StencilFace.REFERENCE, f.reference() & 255);
    }

    private static int topology(PrimitiveTopology t) {
        return switch (t) {
            case TRIANGLES, QUADS, LINES -> Abi.TOPOLOGY_TRIANGLES;
            case TRIANGLE_STRIP -> Abi.TOPOLOGY_STRIP;
            case TRIANGLE_FAN -> Abi.TOPOLOGY_FAN;
            case DEBUG_LINES -> Abi.TOPOLOGY_LINES;
            case DEBUG_LINE_STRIP -> Abi.TOPOLOGY_LINE_STRIP;
            case POINTS -> Abi.TOPOLOGY_POINTS;
        };
    }

    private static int compare(CompareOp c) {
        return switch (c) {
            case ALWAYS_PASS -> Mtl.CompareFunctionAlways;
            case LESS_THAN -> Mtl.CompareFunctionLess;
            case LESS_THAN_OR_EQUAL -> Mtl.CompareFunctionLessEqual;
            case EQUAL -> Mtl.CompareFunctionEqual;
            case NOT_EQUAL -> Mtl.CompareFunctionNotEqual;
            case GREATER_THAN_OR_EQUAL -> Mtl.CompareFunctionGreaterEqual;
            case GREATER_THAN -> Mtl.CompareFunctionGreater;
            case NEVER_PASS -> Mtl.CompareFunctionNever;
        };
    }

    private static int op(BlendOp o) {
        return switch (o) {
            case ADD -> Mtl.BlendOperationAdd;
            case SUBTRACT -> Mtl.BlendOperationSubtract;
            case REVERSE_SUBTRACT -> Mtl.BlendOperationReverseSubtract;
            case MIN -> Mtl.BlendOperationMin;
            case MAX -> Mtl.BlendOperationMax;
        };
    }

    private static int factor(BlendFactor f) {
        return switch (f) {
            case CONSTANT_ALPHA -> Mtl.BlendFactorBlendAlpha;
            case CONSTANT_COLOR -> Mtl.BlendFactorBlendColor;
            case DST_ALPHA -> Mtl.BlendFactorDestinationAlpha;
            case DST_COLOR -> Mtl.BlendFactorDestinationColor;
            case ONE -> Mtl.BlendFactorOne;
            case ONE_MINUS_CONSTANT_ALPHA -> Mtl.BlendFactorOneMinusBlendAlpha;
            case ONE_MINUS_CONSTANT_COLOR -> Mtl.BlendFactorOneMinusBlendColor;
            case ONE_MINUS_DST_ALPHA -> Mtl.BlendFactorOneMinusDestinationAlpha;
            case ONE_MINUS_DST_COLOR -> Mtl.BlendFactorOneMinusDestinationColor;
            case ONE_MINUS_SRC_ALPHA -> Mtl.BlendFactorOneMinusSourceAlpha;
            case ONE_MINUS_SRC_COLOR -> Mtl.BlendFactorOneMinusSourceColor;
            case SRC_ALPHA -> Mtl.BlendFactorSourceAlpha;
            case SRC_ALPHA_SATURATE -> Mtl.BlendFactorSourceAlphaSaturated;
            case SRC_COLOR -> Mtl.BlendFactorSourceColor;
            case ZERO -> Mtl.BlendFactorZero;
        };
    }

    private static int stencil(StencilTest.Op o) {
        return switch (o) {
            case KEEP -> Mtl.StencilOperationKeep;
            case ZERO -> Mtl.StencilOperationZero;
            case REPLACE -> Mtl.StencilOperationReplace;
            case INCREMENT_CLAMP -> Mtl.StencilOperationIncrementClamp;
            case DECREEMENT_CLAMP -> Mtl.StencilOperationDecrementClamp;
            case INVERT -> Mtl.StencilOperationInvert;
            case INCREMENT_WRAP -> Mtl.StencilOperationIncrementWrap;
            case DECREMENT_WRAP -> Mtl.StencilOperationDecrementWrap;
        };
    }
}
