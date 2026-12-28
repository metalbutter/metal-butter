package dev.metalbutter.terrain.mixin;

import dev.metalbutter.terrain.MetalTerrain;
import dev.metalbutter.terrain.SectionGroups;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompiledSectionMesh.class)
abstract class CompiledSectionMeshMixin implements SectionGroups.Holder {
    @Unique private SectionGroups metalbutter$groups;

    @Override public SectionGroups metalbutter$groups() { return metalbutter$groups; }
    @Override public void metalbutter$groups(SectionGroups groups) { metalbutter$groups = groups; }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalbutter$built(TranslucencyPointOfView view, SectionCompiler.Results results, long time, CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.meshBuilt((CompiledSectionMesh) (Object) this, results);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void metalbutter$closed(CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.meshClosed((CompiledSectionMesh) (Object) this);
    }
}
