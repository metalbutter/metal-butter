package dev.metalbutter.terrain.mixin;

import com.mojang.blaze3d.vertex.UberGpuBuffer;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.terrain.MetalTerrain;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Map;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The end of a world, or of its dimension: vanilla closes these buffers and frees the memory in front of them, and waits for no chunk builder.
 * Two things go wrong then. The meshes that were still in here are forgotten without being closed, so their rows in our tables would stay taken until the game ends.
 * And a builder that finishes only now copies its mesh into the freed memory, which can end the whole game. That happens with vanilla's own drawing too.
 */
@Mixin(UberGpuBuffer.class)
abstract class UberGpuBufferMixin {
    @Shadow @Final private Object2ObjectOpenHashMap<Object, Object> stagedAllocations;
    @Shadow @Final private Map<Object, Object> allocationMap;
    /** The builders and close() both come with vanilla's lock for copying. */
    @Unique private boolean metalbutter$closed;

    @Inject(method = "close", at = @At("HEAD"))
    private void metalbutter$forgotten(CallbackInfo ci) {
        if (!MetalButter.running()) return;
        metalbutter$closed = true;
        stagedAllocations.keySet().forEach(UberGpuBufferMixin::metalbutter$giveBack);
        allocationMap.keySet().forEach(UberGpuBufferMixin::metalbutter$giveBack);         // meshes that arrived after nobody wanted their section any more
    }

    /** true = the builder goes on as if its mesh had been copied. Then it finds out that nobody wants it any more. */
    @Inject(method = "addAllocation", at = @At("HEAD"), cancellable = true)
    private void metalbutter$tooLate(Object mesh, UberGpuBuffer.UploadCallback<?> callback, ByteBuffer bytes, CallbackInfoReturnable<Boolean> cir) {
        if (!metalbutter$closed) return;
        metalbutter$giveBack(mesh);
        cir.setReturnValue(true);
    }

    @Unique private static void metalbutter$giveBack(Object mesh) {
        if (MetalTerrain.on() && mesh instanceof CompiledSectionMesh m) MetalTerrain.meshClosed(m);
    }
}
