package dev.metalbutter.pace.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.metalbutter.pace.Pacer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Timers around the chunk work on the render thread: grid, builders, uploads, visibility. Changes nothing. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererWorkMixin {
    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;repositionCamera(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void metalbutter$move(LevelRenderer self, CameraRenderState camera, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.MOVE);
        try { vanilla.call(self, camera); } finally { Pacer.workEnds(Pacer.MOVE); }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void metalbutter$compile(LevelRenderer self, CameraRenderState camera, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.COMPILE);
        try { vanilla.call(self, camera); } finally { Pacer.workEnds(Pacer.COMPILE); }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;lock()V"))
    private void metalbutter$lock(SectionRenderDispatcher dispatcher, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.LOCK);
        try { vanilla.call(dispatcher); } finally { Pacer.workEnds(Pacer.LOCK); }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;uploadTerrainBuffersToGpu()V"))
    private void metalbutter$upload(SectionRenderDispatcher dispatcher, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.UPLOAD);
        try { vanilla.call(dispatcher); } finally { Pacer.workEnds(Pacer.UPLOAD); }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/SectionOcclusionGraph;update(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILnet/minecraft/client/renderer/state/level/ChunkLoadingRenderState;)V"))
    private void metalbutter$visibility(SectionOcclusionGraph graph, CameraRenderState camera, int distance, ChunkLoadingRenderState loading, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.VISIBILITY);
        try { vanilla.call(graph, camera, distance, loading); } finally { Pacer.workEnds(Pacer.VISIBILITY); }
    }
}
