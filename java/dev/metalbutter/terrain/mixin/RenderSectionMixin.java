package dev.metalbutter.terrain.mixin;

import dev.metalbutter.terrain.MetalTerrain;
import dev.metalbutter.terrain.SectionTimes;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionMixin implements SectionTimes.Clock {
    @Shadow private long uploadedTime;

    @Override public long metalbutter$uploadedTime() { return uploadedTime; }

    /** Render thread. Empty meshes also on chunk builder threads. */
    @Inject(method = "setSectionMesh", at = @At("RETURN"))
    private void metalbutter$meshSet(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) {
        if (MetalTerrain.on()) MetalTerrain.somethingChanged();
    }

    @Inject(method = "reset", at = @At("RETURN"))
    private void metalbutter$reset(CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.somethingChanged();
    }

    @Inject(method = "addSectionBuffersToUberBuffer", at = @At("HEAD"))
    private void metalbutter$written(ChunkSectionLayer layer, CompiledSectionMesh mesh, ByteBuffer vertices, ByteBuffer indices, CallbackInfoReturnable<Boolean> cir) {
        if (MetalTerrain.on()) MetalTerrain.meshWritten((SectionRenderDispatcher.RenderSection) (Object) this, mesh);
    }

    /** Without vertices this is a new order of the translucent faces. Vanilla repeats the call until it returns true, and that happens once per order. */
    @Inject(method = "addSectionBuffersToUberBuffer", at = @At("RETURN"))
    private void metalbutter$sorted(ChunkSectionLayer layer, CompiledSectionMesh mesh, ByteBuffer vertices, ByteBuffer indices, CallbackInfoReturnable<Boolean> cir) {
        if (vertices == null && indices != null && cir.getReturnValueZ() && MetalTerrain.on()) MetalTerrain.meshSorted(mesh, indices);
    }
}
