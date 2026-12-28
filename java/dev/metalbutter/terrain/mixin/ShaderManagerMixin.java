package dev.metalbutter.terrain.mixin;

import dev.metalbutter.terrain.MetalTerrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShaderManager.class)
abstract class ShaderManagerMixin {
    /** From here on the game draws with the new shaders. At the start and after every change of the resource packs. */
    @Inject(method = "apply", at = @At("RETURN"))
    private void metalbutter$loaded(CallbackInfo ci) {
        Minecraft game = Minecraft.getInstance();
        if (MetalTerrain.on()) MetalTerrain.shadersLoaded(game.getResourceManager(), game.getVanillaPackResources().asResourceManager());
    }
}
