package dev.metalbutter.terrain.mixin;

import dev.metalbutter.terrain.MetalTerrain;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
abstract class TextureAtlasMixin {
    @Shadow @Final private Identifier location;

    /** The next picture of every moving texture. */
    @Inject(method = "uploadAnimationFrames", at = @At("HEAD"))
    private void metalbutter$animated(CallbackInfo ci) {
        if (location.equals(TextureAtlas.LOCATION_BLOCKS)) MetalTerrain.texturesChanged();
    }
}
