package dev.metalbutter.encoder;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import com.mojang.renderpearl.api.device.GpuOutOfMemoryException;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.EncoderPart;
import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.MetalException;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.NativeQueries;
import dev.metalbutter.core.NativeTexture;
import dev.metalbutter.core.NativeView;
import dev.metalbutter.core.Records;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Slots;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.nio.ByteBuffer;
import java.util.List;
import org.joml.Vector4fc;

/** Turns vanilla's calls into records, one to one and in the same order. What becomes of them (which passes are joined, who waits for whom) is decided in native code, in mf_submit, when the whole frame is known. */
public final class MetalCommandEncoder implements EncoderPart {
    private final Records records = new Records(4 << 20);
    private final MetalRenderPass pass = new MetalRenderPass(records);
    private int complaints;

    @Override public Records records() { return records; }

    @Override public void submit() {
        long frame = Shared.frameRecording();
        boolean picture = records.hasPicture();
        int status = Native.submit(records.address(), records.bytes());
        records.reset();
        MetalException wrong = status == Abi.OK ? null : Status.error(status);
        if (Shared.frameRecording() == frame && status == Abi.ERR_METAL) throw new GpuOutOfMemoryException(wrong.getMessage());     // the game saves the world and writes a crash report. Nothing is wrong with Metal, so the next start uses it again
        if (Shared.frameRecording() == frame && status == Abi.ERR_GPU) throw new GpuDeviceLossException(wrong.getMessage());     // macOS lets no frame through any more. As with vanilla's Vulkan: crash report, world saved. The next start uses Vulkan, see LastFailure
        if (Shared.frameRecording() == frame) throw wrong != null ? wrong : new IllegalStateException("frame " + frame + " was not sent");     // the GPU does not answer any more. Nothing can go on
        MetalButter.frameSubmitted(frame);
        if (!picture) MetalButter.pace().afterSubmitWithoutPicture();          // present() will not be called for this frame
        if (wrong != null) complain(wrong);
    }

    /** The frame was sent, but not everything in it could be drawn. The game goes on, tests do not. */
    private void complain(MetalException wrong) {
        if (Switches.CHECKS) throw wrong;
        if (++complaints <= 10) Log.LOGGER.error("Something is missing in a picture. {}{}", wrong.getMessage(), complaints == 10 ? " (more of these will not be logged)" : "");
    }

    @Override public TransientMemory transientMemory() { return MetalButter.memory().transientMemory(); }
    @Override public GpuFence createFence() { return MetalButter.memory().createFence(); }

    @Override public RenderPassBackend createRenderPass(RenderPassDescriptor d) {
        RenderPass.RenderArea area = d.renderArea();
        List<RenderPassDescriptor.Attachment> all = d.attachments();
        records.passBegin(all.size(), area.x(), area.y(), area.width(), area.height(), d.layout().subpasses().size());
        for (int i = 0; i < all.size(); i++) {
            RenderPassDescriptor.Attachment a = all.get(i);
            RenderPassDescriptor.Attachment.ClearValue v = a.clearValue();
            Vector4fc c = v == null ? null : v.color();
            records.attachment(((NativeView) a.textureView()).handle(), Slots.of(d.layout(), i), v != null ? Abi.LOAD_CLEAR : a.load() ? Abi.LOAD_KEEP : Abi.LOAD_DISCARD, a.store(),
                c == null ? 0 : c.x(), c == null ? 0 : c.y(), c == null ? 0 : c.z(), c == null ? 0 : c.w(), v == null ? 0 : v.depth(), v == null ? 0 : v.stencil() & 255);
        }
        return pass.begin(area);
    }

    @Override public void submitRenderPass() { records.passEnd(); }

    @Override public void clearColorTexture(GpuTexture t, Vector4fc c) { records.clear(Abi.CLEAR_COLOR, texture(t), c.x(), c.y(), c.z(), c.w(), 0, 0, 0); }
    @Override public void clearColorAndDepthTextures(GpuTexture t, Vector4fc c, GpuTexture depth, double value) { records.clear(Abi.CLEAR_COLOR | Abi.CLEAR_DEPTH, texture(t), c.x(), c.y(), c.z(), c.w(), texture(depth), (float) value, 0); }
    @Override public void clearDepthTexture(GpuTexture t, double value) { records.clear(Abi.CLEAR_DEPTH, 0, 0, 0, 0, 0, texture(t), (float) value, 0); }
    @Override public void clearStencilTexture(GpuTexture t, byte value) { records.clear(Abi.CLEAR_STENCIL, 0, 0, 0, 0, 0, texture(t), 0, value & 255); }

    /** The new bytes travel through the frame's memory, so that earlier commands still see the old ones. */
    @Override public void writeToBuffer(GpuBufferSlice target, ByteBuffer data) {
        FrameMemory m = MetalButter.memory().frameMemory();
        NativeBuffer b = (NativeBuffer) target.buffer();
        int bytes = data.remaining();
        if (bytes == 0) return;
        m.put(data, 16);
        records.copyBuffer(m.buffer(), m.offset(), b.handle(), target.offset(), bytes);
        b.willBeWrittenByGpu();
    }

    @Override public void copyToBuffer(GpuBufferSlice from, GpuBufferSlice to) {
        NativeBuffer b = (NativeBuffer) to.buffer();
        records.copyBuffer(((NativeBuffer) from.buffer()).handle(), from.offset(), b.handle(), to.offset(), from.length());
        b.willBeWrittenByGpu();
    }

    @Override public void writeToTexture(GpuTexture target, ByteBuffer data, int mip, int layer, int x, int y, int width, int height) {
        FrameMemory m = MetalButter.memory().frameMemory();
        m.put(data, 16);
        records.bufferToTexture(m.buffer(), m.offset(), width * target.getFormat().blockSize(), texture(target), mip, layer, x, y, width, height);
    }

    @Override public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY, int rowLength, int imageHeight, GpuTexture target, int x, int y, int width, int height, int mip, int layer) {
        int pixel = target.getFormat().blockSize();
        records.bufferToTexture(((NativeBuffer) source.buffer()).handle(), source.offset() + ((long) sourceY * rowLength + sourceX) * pixel, rowLength * pixel, texture(target), mip, layer, x, y, width, height);
    }

    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, int mip, int x, int y, int width, int height) {
        records.textureToBuffer(texture(source), mip, 0, x, y, width, height, ((NativeBuffer) target).handle(), offset, width * source.getFormat().blockSize());
        ((NativeBuffer) target).willBeWrittenByGpu();
    }

    @Override public void copyTextureToTexture(GpuTexture source, GpuTexture target, int mip, int targetX, int targetY, int sourceX, int sourceY, int width, int height) {
        records.copyTexture(texture(source), texture(target), mip, sourceX, sourceY, targetX, targetY, width, height);
    }

    @Override public void writeTimestamp(GpuQueryPool pool, int index) { records.timestamp(((NativeQueries) pool).handle(), index); }

    private static long texture(GpuTexture t) { return ((NativeTexture) t).handle(); }
}
