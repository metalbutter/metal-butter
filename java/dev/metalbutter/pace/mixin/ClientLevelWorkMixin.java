package dev.metalbutter.pace.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.metalbutter.pace.Pacer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Timers around the light work of each frame: every new chunk brings light that is taken over on the render thread. Changes nothing. */
@Mixin(ClientLevel.class)
abstract class ClientLevelWorkMixin {
    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;pollLightUpdates()V"))
    private void metalbutter$takeLight(ClientLevel self, Operation<Void> vanilla) {
        Pacer.workStarts(Pacer.LIGHT_TAKE);
        try { vanilla.call(self); } finally { Pacer.workEnds(Pacer.LIGHT_TAKE); }
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;runLightUpdates()I"))
    private int metalbutter$runLight(LevelLightEngine light, Operation<Integer> vanilla) {
        Pacer.workStarts(Pacer.LIGHT_RUN);
        try { return vanilla.call(light); } finally { Pacer.workEnds(Pacer.LIGHT_RUN); }
    }
}
