package dev.metalbutter.pace;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** Vanilla's finished mesh of a section, with what the work budget has to know about it. Our mixin adds this. */
public interface WaitingMesh {
    /** On the chunk builder's thread, before the mesh lies where the render thread can find it. late: so much later than in vanilla was the section copied. */
    void metalbutter$belongsTo(SectionRenderDispatcher.RenderSection section, long late);
    /** Render thread: may this mesh be sent to the graphics chip now? The answer is the same for all layers of the mesh in one frame, and once it was yes it stays yes. */
    boolean metalbutter$mayGo(long frame);
    /** It goes in this frame, whatever the budget says. false = it was told so before and is still here. */
    boolean metalbutter$hurry();
    /** It does not wait any more: vanilla sends it or throws it away. */
    void metalbutter$left();
}
