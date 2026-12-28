package dev.metalbutter.pace.mixin;

import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import dev.metalbutter.pace.Pacer;
import dev.metalbutter.pace.StagingRoom;
import dev.metalbutter.pace.WaitingMesh;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla sends all finished meshes at once. With the work budget some stay where they are until one of the next frames: they are taken out before vanilla looks and put back afterwards.
 * Vanilla holds its lock for the chunk builders all the time, so nobody can see the gap. Until a mesh has gone, the section keeps showing its old one.
 */
@Mixin(UberGpuBuffer.class)
abstract class UberGpuBufferMixin {
    @Shadow @Final private StagingBuffer stagingBuffer;
    @Shadow @Final private Object2ObjectOpenHashMap<Object, Object> stagedAllocations;
    @Shadow @Final private ObjectOpenHashSet<Object> skippedStagedAllocations;
    @Unique private Object2ObjectOpenHashMap<Object, Object> metalbutter$later;

    @Inject(method = "uploadStagedAllocations", at = @At("HEAD"))
    private void metalbutter$keepSome(GpuDevice device, StagingBuffer.Uploader uploader, CallbackInfoReturnable<Boolean> cir) {
        if (Pacer.mayHoldMeshes() && !stagedAllocations.isEmpty()) {
            boolean choose = Pacer.choosesMeshes(), crowded = ((StagingRoom) stagingBuffer).metalbutter$crowded();
            ObjectIterator<Object2ObjectMap.Entry<Object, Object>> i = stagedAllocations.object2ObjectEntrySet().fastIterator();
            while (i.hasNext()) {
                Object2ObjectMap.Entry<Object, Object> e = i.next();
                if (!(e.getKey() instanceof WaitingMesh mesh)) continue;
                if (!choose || skippedStagedAllocations.contains(e.getKey())) { mesh.metalbutter$left(); continue; }     // the second: vanilla throws it away now, because its section or its task is gone
                if (crowded) mesh.metalbutter$hurry();
                if (mesh.metalbutter$mayGo(Pacer.frame())) continue;
                if (metalbutter$later == null) metalbutter$later = new Object2ObjectOpenHashMap<>();
                metalbutter$later.put(e.getKey(), e.getValue());
                i.remove();
            }
        }
        Pacer.pieces(Pacer.UPLOAD, stagedAllocations.size());
    }

    @Inject(method = "uploadStagedAllocations", at = @At("RETURN"))
    private void metalbutter$putBack(GpuDevice device, StagingBuffer.Uploader uploader, CallbackInfoReturnable<Boolean> cir) {
        if (metalbutter$later == null || metalbutter$later.isEmpty()) return;
        stagedAllocations.putAll(metalbutter$later);
        metalbutter$later.clear();
    }
}
