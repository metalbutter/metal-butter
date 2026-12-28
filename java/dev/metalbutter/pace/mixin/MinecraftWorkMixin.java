package dev.metalbutter.pace.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.metalbutter.pace.Pacer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Timers around the work before a picture is drawn: packets, tasks of other threads, ticks. Changes nothing. */
@Mixin(Minecraft.class)
abstract class MinecraftWorkMixin {
    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void metalbutter$packets(PacketProcessor packets, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.PACKETS);
        try { vanilla.call(packets); } finally { Pacer.workEnds(Pacer.PACKETS); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V"))
    private void metalbutter$tasks(Minecraft self, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.TASKS);
        try { vanilla.call(self); } finally { Pacer.workEnds(Pacer.TASKS); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/resources/model/sprite/AtlasManager;tick()V"))
    private void metalbutter$atlas(AtlasManager atlas, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.TICK);
        try { vanilla.call(atlas); } finally { Pacer.workEnds(Pacer.TICK); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;tick()V"))
    private void metalbutter$tick(Minecraft self, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.TICK);
        try { vanilla.call(self); } finally { Pacer.workEnds(Pacer.TICK); Pacer.pieces(Pacer.TICK, 1); }
    }
}
