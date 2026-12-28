package dev.metalbutter.terrain.mixin;

import dev.metalbutter.terrain.MetalTerrain;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
abstract class LevelExtractorMixin {
    /** Vanilla has a new list of visible sections. */
    @Inject(method = "applyFrustum", at = @At("RETURN"))
    private void metalbutter$visible(Frustum frustum, CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.somethingChanged();
    }
}
