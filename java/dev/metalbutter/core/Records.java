package dev.metalbutter.core;

import java.lang.foreign.Arena;

/**
 * Writes the command stream of one frame, the records of metalbutter.h, into memory outside the Java heap. Render thread only, creates no objects.
 * Handles and addresses are plain longs. The meaning of every argument is that of the struct with the same name in metalbutter.h.
 */
public final class Records {
    private long base, capacity, at;
    private boolean picture;

    public Records(long bytes) {
        capacity = bytes;
        base = at = Mem.block(Arena.global(), capacity);
    }

    /** Address of the first record, for mf_submit. */
    public long address() { return base; }
    public long bytes() { return at - base; }
    /** Starts the next frame. */
    public void reset() {
        at = base;
        picture = false;
    }
    /** This frame gives something to the screen, so the game will call present() for it. */
    public boolean hasPicture() { return picture; }

    /** Reserves one record and fills its head. Offsets inside it come from Abi.Rec*. */
    public long begin(int op, int size, int a) {
        if (at + size > base + capacity) grow(size);
        long r = at;
        at += size;
        Mem.putInt(r, op | size / 32 << 16);
        Mem.putInt(r + Abi.Head.A, a);
        return r;
    }

    /** A frame this big is rare, and the old block stays allocated: all of them together are smaller than the last one. */
    private void grow(long more) {
        long bigger = Math.max(capacity * 2, capacity + more), to = Mem.block(Arena.global(), bigger);
        Mem.copy(base, to, at - base);
        at += to - base;
        base = to;
        capacity = bigger;
    }

    // ---------- outside a pass ----------
    /** what: Abi.CLEAR_* bits. */
    public void clear(int what, long color, float r, float g, float b, float a, long depth, float depthValue, int stencilValue) {
        long p = begin(Abi.OP_CLEAR, Abi.RecClear.SIZE, what);
        Mem.putLong(p + Abi.RecClear.COLOR, color);
        Mem.putLong(p + Abi.RecClear.DEPTH, depth);
        rgba(p + Abi.RecClear.RGBA, r, g, b, a);
        Mem.putFloat(p + Abi.RecClear.DEPTH_VALUE, depthValue);
        Mem.putInt(p + Abi.RecClear.STENCIL_VALUE, stencilValue);
    }

    public void copyBuffer(long src, long srcOffset, long dst, long dstOffset, long bytes) {
        long p = begin(Abi.OP_COPY_BUFFER, Abi.RecCopy.SIZE, 0);
        Mem.putLong(p + Abi.RecCopy.SRC, src);
        Mem.putLong(p + Abi.RecCopy.SRC_OFFSET, srcOffset);
        Mem.putLong(p + Abi.RecCopy.DST, dst);
        Mem.putLong(p + Abi.RecCopy.DST_OFFSET, dstOffset);
        Mem.putLong(p + Abi.RecCopy.BYTES, bytes);
    }

    public void bufferToTexture(long buffer, long offset, int rowBytes, long texture, int mip, int layer, int x, int y, int width, int height) {
        image(Abi.OP_BUFFER_TO_TEXTURE, buffer, offset, rowBytes, texture, mip, layer, x, y, width, height);
    }

    public void textureToBuffer(long texture, int mip, int layer, int x, int y, int width, int height, long buffer, long offset, int rowBytes) {
        image(Abi.OP_TEXTURE_TO_BUFFER, buffer, offset, rowBytes, texture, mip, layer, x, y, width, height);
    }

    private void image(int op, long buffer, long offset, int rowBytes, long texture, int mip, int layer, int x, int y, int width, int height) {
        long p = begin(op, Abi.RecImage.SIZE, 0);
        Mem.putLong(p + Abi.RecImage.BUFFER, buffer);
        Mem.putLong(p + Abi.RecImage.OFFSET, offset);
        Mem.putLong(p + Abi.RecImage.TEXTURE, texture);
        Mem.putInt(p + Abi.RecImage.ROW_BYTES, rowBytes);
        Mem.putInt(p + Abi.RecImage.MIP, mip);
        Mem.putInt(p + Abi.RecImage.LAYER, layer);
        rect(p + Abi.RecImage.X, x, y, width, height);
    }

    public void copyTexture(long src, long dst, int mip, int srcX, int srcY, int dstX, int dstY, int width, int height) {
        long p = begin(Abi.OP_COPY_TEXTURE, Abi.RecTextureCopy.SIZE, 0);
        Mem.putLong(p + Abi.RecTextureCopy.SRC, src);
        Mem.putLong(p + Abi.RecTextureCopy.DST, dst);
        Mem.putInt(p + Abi.RecTextureCopy.MIP, mip);
        Mem.putInt(p + Abi.RecTextureCopy.SRC_X, srcX);
        Mem.putInt(p + Abi.RecTextureCopy.SRC_Y, srcY);
        rect(p + Abi.RecTextureCopy.DST_X, dstX, dstY, width, height);
    }

    /** Must be followed by exactly `attachments` calls of attachment(). */
    public void passBegin(int attachments, int x, int y, int width, int height, int subpasses) {
        long p = begin(Abi.OP_PASS_BEGIN, Abi.RecPass.SIZE + attachments * Abi.Attachment.SIZE, attachments);
        at = p + Abi.RecPass.SIZE; // attachment() fills the reserved rest
        rect(p + Abi.RecPass.X, x, y, width, height);
        Mem.putInt(p + Abi.RecPass.SUBPASSES, subpasses);
    }

    /** slot: physical colour slot or Abi.SLOT_DEPTH. load: Abi.LOAD_*. */
    public void attachment(long view, int slot, int load, boolean store, float r, float g, float b, float a, float clearDepth, int clearStencil) {
        long p = at;
        at += Abi.Attachment.SIZE;
        Mem.putLong(p + Abi.Attachment.VIEW, view);
        Mem.putInt(p + Abi.Attachment.SLOT, slot);
        Mem.putInt(p + Abi.Attachment.LOAD, load);
        Mem.putInt(p + Abi.Attachment.STORE, store ? 1 : 0);
        Mem.putFloat(p + Abi.Attachment.CLEAR_DEPTH, clearDepth);
        Mem.putInt(p + Abi.Attachment.CLEAR_STENCIL, clearStencil);
        rgba(p + Abi.Attachment.CLEAR_COLOR, r, g, b, a);
    }

    public void surfaceBlit(long view) {
        Mem.putLong(begin(Abi.OP_SURFACE_BLIT, Abi.RecSurface.SIZE, 0) + Abi.RecSurface.VIEW, view);
        picture = true;
    }
    /** cpu and gpu: the same mf_terrain_frame in frame memory. */
    public void terrainUpdate(long cpu, long gpu) { terrain(Abi.OP_TERRAIN_UPDATE, 0, cpu, gpu); }

    // ---------- inside a pass ----------
    public void passEnd() { begin(Abi.OP_PASS_END, Abi.RecPlain.SIZE, 0); }
    public void nextSubpass() { begin(Abi.OP_NEXT_SUBPASS, Abi.RecPlain.SIZE, 0); }
    public void pipeline(long pipeline) { Mem.putLong(begin(Abi.OP_PIPELINE, Abi.RecPipeline.SIZE, 0) + Abi.RecPipeline.PIPELINE, pipeline); }
    public void uniformBuffer(int binding, long address, long bytes) { buffer(Abi.OP_UNIFORM_BUFFER, binding, address, bytes); }

    /** Resource ids. sampler 0 for texel buffers. */
    public void uniformTexture(int binding, long texture, long sampler) {
        long p = begin(Abi.OP_UNIFORM_TEXTURE, Abi.RecTexture.SIZE, binding);
        Mem.putLong(p + Abi.RecTexture.TEXTURE, texture);
        Mem.putLong(p + Abi.RecTexture.SAMPLER, sampler);
    }

    public void pushConstants(long address, long bytes) { buffer(Abi.OP_PUSH_CONSTANTS, 0, address, bytes); }
    public void vertexBuffer(int slot, long address, long bytes) { buffer(Abi.OP_VERTEX_BUFFER, slot, address, bytes); }
    public void indexBuffer(int bytesPerIndex, long address, long bytes) { buffer(Abi.OP_INDEX_BUFFER, bytesPerIndex, address, bytes); }
    public void viewport(int x, int y, int width, int height) { rect(begin(Abi.OP_VIEWPORT, Abi.RecRect.SIZE, 0) + Abi.RecRect.X, x, y, width, height); }
    public void scissor(int x, int y, int width, int height) { rect(begin(Abi.OP_SCISSOR, Abi.RecRect.SIZE, 0) + Abi.RecRect.X, x, y, width, height); }
    public void draw(int vertices, int instances, int firstVertex, int firstInstance) { draw(Abi.OP_DRAW, vertices, instances, firstVertex, 0, firstInstance); }
    public void drawIndexed(int indices, int instances, int firstIndex, int vertexOffset, int firstInstance) { draw(Abi.OP_DRAW_INDEXED, indices, instances, firstIndex, vertexOffset, firstInstance); }

    /** cpuCopy: the arguments in frame memory, or 0 if the GPU writes them. */
    public void drawIndirect(boolean indexed, int draws, long address, long cpuCopy, int stride) {
        long p = begin(indexed ? Abi.OP_DRAW_INDEXED_INDIRECT : Abi.OP_DRAW_INDIRECT, Abi.RecDrawIndirect.SIZE, draws);
        Mem.putLong(p + Abi.RecDrawIndirect.ADDRESS, address);
        Mem.putLong(p + Abi.RecDrawIndirect.ARGUMENTS, cpuCopy);
        Mem.putInt(p + Abi.RecDrawIndirect.STRIDE, stride);
    }

    /** layer: Abi.LAYER_*. Vanilla's own terrain pipeline and all its uniforms must have been recorded before. */
    public void terrainDraw(int layer, long cpu, long gpu) { terrain(Abi.OP_TERRAIN_DRAW, layer, cpu, gpu); }

    // ---------- everywhere ----------
    public void timestamp(long queries, int index) { Mem.putLong(begin(Abi.OP_TIMESTAMP, Abi.RecStamp.SIZE, index) + Abi.RecStamp.QUERIES, queries); }
    /** text: address of UTF-8 bytes in frame memory. */
    public void debugPush(long text, int bytes) { Mem.putLong(begin(Abi.OP_DEBUG_PUSH, Abi.RecText.SIZE, bytes) + Abi.RecText.TEXT, text); }
    public void debugPop() { begin(Abi.OP_DEBUG_POP, Abi.RecPlain.SIZE, 0); }

    private void buffer(int op, int a, long address, long bytes) {
        long p = begin(op, Abi.RecBuffer.SIZE, a);
        Mem.putLong(p + Abi.RecBuffer.ADDRESS, address);
        Mem.putLong(p + Abi.RecBuffer.BYTES, bytes);
    }

    private void terrain(int op, int a, long cpu, long gpu) {
        long p = begin(op, Abi.RecTerrain.SIZE, a);
        Mem.putLong(p + Abi.RecTerrain.FRAME, cpu);
        Mem.putLong(p + Abi.RecTerrain.FRAME_ADDRESS, gpu);
    }

    private void draw(int op, int count, int instances, int first, int vertexOffset, int firstInstance) {
        long p = begin(op, Abi.RecDraw.SIZE, count);
        Mem.putInt(p + Abi.RecDraw.INSTANCES, instances);
        Mem.putInt(p + Abi.RecDraw.FIRST, first);
        Mem.putInt(p + Abi.RecDraw.VERTEX_OFFSET, vertexOffset);
        Mem.putInt(p + Abi.RecDraw.FIRST_INSTANCE, firstInstance);
    }

    /** x, y, width and height follow each other in every struct that has them. */
    private static void rect(long p, int x, int y, int width, int height) {
        Mem.putInt(p, x);
        Mem.putInt(p + 4, y);
        Mem.putInt(p + 8, width);
        Mem.putInt(p + 12, height);
    }

    private static void rgba(long p, float r, float g, float b, float a) {
        Mem.putFloat(p, r);
        Mem.putFloat(p + 4, g);
        Mem.putFloat(p + 8, b);
        Mem.putFloat(p + 12, a);
    }
}
