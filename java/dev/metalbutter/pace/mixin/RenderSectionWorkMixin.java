package dev.metalbutter.pace.mixin;

import dev.metalbutter.pace.PacedSection;
import dev.metalbutter.pace.Pacer;
import dev.metalbutter.pace.WaitingMesh;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The section knows its first mesh while that waits to be sent, and the mesh knows its section. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionWorkMixin implements PacedSection {
    @Shadow private void releaseSectionMesh(SectionMesh mesh) { throw new AssertionError(); }
    @Unique private volatile long metalbutter$late;
    @Unique private CompiledSectionMesh metalbutter$waiting;
    @Unique private long metalbutter$newest;

    @Override public long metalbutter$newest() { return metalbutter$newest; }
    @Override public void metalbutter$copied(long late) { metalbutter$late = late; }
    @Override public CompiledSectionMesh metalbutter$waiting() { return metalbutter$waiting; }
    @Override public void metalbutter$waiting(CompiledSectionMesh mesh) { metalbutter$waiting = mesh; }

    @Inject(method = "createCompileTask", at = @At("HEAD"))
    private void metalbutter$again(RenderSectionRegion region, CallbackInfoReturnable<SectionRenderDispatcher.RenderSection.SectionTask> cir) {
        if (Pacer.mayHoldMeshes()) metalbutter$newest = Util.getNanos();
    }

    @Inject(method = "addSectionBuffersToUberBuffer", at = @At("HEAD"))
    private void metalbutter$whose(ChunkSectionLayer layer, CompiledSectionMesh mesh, ByteBuffer vertices, ByteBuffer indices, CallbackInfoReturnable<Boolean> cir) {
        if (Pacer.budgeting()) ((WaitingMesh) mesh).metalbutter$belongsTo((SectionRenderDispatcher.RenderSection) (Object) this, metalbutter$late);
    }

    /** The section is used for another place now. In vanilla the mesh would already be the shown one and would go away here, so the waiting one must not appear at the new place either. Vanilla's lock is held. */
    @Inject(method = "reset", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;releaseSectionMesh(Lnet/minecraft/client/renderer/chunk/SectionMesh;)V"))
    private void metalbutter$forget(CallbackInfo ci) {
        if (metalbutter$waiting == null) return;
        releaseSectionMesh(metalbutter$waiting);
        metalbutter$waiting = null;
    }
}
