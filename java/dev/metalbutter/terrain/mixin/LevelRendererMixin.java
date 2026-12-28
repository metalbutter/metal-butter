package dev.metalbutter.terrain.mixin;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.metalbutter.terrain.MetalTerrain;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Shadow @Final private TextureManager textureManager;
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    /** The world's fog. Vanilla makes it the current one only inside its passes. While the terrain is prepared, RenderSystem.getShaderFog() still is the fog of the last frame's hand: none. */
    @Unique private GpuBufferSlice metalbutter$fog;

    @Inject(method = "render", at = @At("HEAD"))
    private void metalbutter$begin(GraphicsResourceAllocator resources, boolean outline, CameraRenderState camera, GpuBufferSlice fog, boolean sky, CallbackInfo ci) { metalbutter$fog = fog; }

    @Inject(method = {"prepareChunkRendersIndirect", "prepareChunkRenders"}, at = @At("HEAD"), cancellable = true)
    private void metalbutter$prepare(Matrix4fc modelView, boolean translucentInOrder, CallbackInfoReturnable<ChunkSectionsToRender> cir) {
        if (!MetalTerrain.on()) return;
        ChunkSectionsToRender ours = MetalTerrain.prepare(modelView, translucentInOrder, levelRenderState, optionsRenderState, textureManager, visibleSections, metalbutter$fog);
        if (ours != null) cir.setReturnValue(ours);
    }

    /** Another world or dimension, a reload, F3 + A, another render distance: all sections are new, and none of them has been built yet. */
    @Inject(method = "invalidateCompiledGeometry", at = @At("RETURN"))
    private void metalbutter$allNew(CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.allSectionsNew();
    }

    @Inject(method = "clearVisibleSections", at = @At("RETURN"))
    private void metalbutter$cleared(CallbackInfo ci) {
        if (MetalTerrain.on()) MetalTerrain.somethingChanged();
    }
}
