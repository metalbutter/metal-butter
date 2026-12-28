package dev.metalbutter.pace.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.metalbutter.pace.Pacer;
import dev.metalbutter.pace.Waits;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The game goes through all visible sections, nearest first, and copies every changed one with its neighbours for the chunk builders. This is where the expensive copying happens.
 * With the work budget a section may stay marked until one of the next frames. The rest are timers.
 */
@Mixin(LevelExtractor.class)
abstract class LevelExtractorWorkMixin {
    @WrapOperation(method = "extract", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;applyFrustum(Lnet/minecraft/client/renderer/culling/Frustum;)V"))
    private void metalbutter$frustum(LevelExtractor self, Frustum frustum, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.FRUSTUM);
        try { vanilla.call(self, frustum); } finally { Pacer.workEnds(Pacer.FRUSTUM); }
    }

    @Inject(method = "extract", at = @At(value = "NEW", target = "net/minecraft/client/renderer/chunk/RenderRegionCache"))
    private void metalbutter$sections(DeltaTracker time, Camera camera, float partialTick, CallbackInfo ci) { Pacer.sectionsBegin(); }

    /** A section that already has a mesh is copied right after this question. */
    @ModifyExpressionValue(method = "extract", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/SectionUpdateTracker$SectionDirtyState;isDirty()Z"))
    private boolean metalbutter$changed(boolean dirty, @Local SectionRenderDispatcher.RenderSection section, @Local SectionUpdateTracker.SectionDirtyState state) {
        if (!dirty || !Pacer.budgeting() || section.getSectionMesh() == CompiledSectionMesh.UNCOMPILED) return dirty;
        return Pacer.section(section, state.isDirtyFromPlayer(), (Waits) state);
    }

    /** A new section is copied only if its neighbours are there. Before that vanilla would not touch it either, so it does not wait for us. */
    @ModifyExpressionValue(method = "extract", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/SectionUpdateTracker;hasAllNeighbors(Lnet/minecraft/client/multiplayer/ClientLevel;J)Z"))
    private boolean metalbutter$complete(boolean complete, @Local SectionRenderDispatcher.RenderSection section, @Local SectionUpdateTracker.SectionDirtyState state) {
        if (!complete || !Pacer.budgeting()) return complete;
        return Pacer.section(section, state.isDirtyFromPlayer(), (Waits) state);
    }

    @WrapOperation(method = "extract", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/RenderRegionCache;createRegion(Lnet/minecraft/client/multiplayer/ClientLevel;J)Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"))
    private RenderSectionRegion metalbutter$copy(RenderRegionCache cache, ClientLevel level, long section, Operation<RenderSectionRegion> vanilla) {
        Pacer.workStarts(Pacer.COPY);
        try { return vanilla.call(cache, level, section); } finally { Pacer.workEnds(Pacer.COPY); Pacer.pieces(Pacer.COPY, 1); }
    }
}
