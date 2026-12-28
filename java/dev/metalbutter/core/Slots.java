package dev.metalbutter.core;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import java.util.List;

/**
 * Where each attachment of a render pass sits in Metal. A whole vanilla pass, with all its subpasses, is one Metal pass:
 * colour attachments get the slots 0, 1, 2 ... in the order of the layout, and the depth attachment gets Abi.SLOT_DEPTH.
 * shader uses this for pipelines and shader outputs, encoder for passes. Both must agree, so nobody writes his own version.
 */
public final class Slots {
    private Slots() {}

    /** Slot of one attachment of the layout. */
    public static int of(RenderPassLayout layout, int attachment) {
        List<GpuFormat> formats = layout.attachmentFormats();
        if (!formats.get(attachment).hasColorAspect()) return Abi.SLOT_DEPTH;
        int slot = 0;
        for (int i = 0; i < attachment; i++) if (formats.get(i).hasColorAspect()) slot++;
        return slot;
    }

    /** Number of colour slots of the whole pass. */
    public static int colors(RenderPassLayout layout) {
        int n = 0;
        for (GpuFormat f : layout.attachmentFormats()) if (f.hasColorAspect()) n++;
        return n;
    }

    /** Mtl.PixelFormat* of a colour slot. */
    public static int pixelFormat(RenderPassLayout layout, int slot) {
        for (GpuFormat f : layout.attachmentFormats()) if (f.hasColorAspect() && slot-- == 0) return Formats.pixel(f);
        return 0;
    }
}
