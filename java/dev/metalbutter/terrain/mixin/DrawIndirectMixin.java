package dev.metalbutter.terrain.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.metalbutter.terrain.MetalTerrain;
import dev.metalbutter.terrain.TerrainCarrier;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkSectionsToRender.DrawIndirect.class)
abstract class DrawIndirectMixin implements TerrainCarrier {
    @Unique private long metalbutter$cpu;
    @Unique private long metalbutter$gpu;

    @Override public long metalbutter$frame() { return metalbutter$cpu; }
    @Override public long metalbutter$frameAddress() { return metalbutter$gpu; }
    @Override public void metalbutter$carry(long frame, long frameAddress) { metalbutter$cpu = frame; metalbutter$gpu = frameAddress; }

    /** Right after vanilla has set its own pipeline of this layer. All uniforms are set before that. */
    @Inject(method = "render", cancellable = true, at = @At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/renderpearl/api/commands/RenderPass;setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V"))
    private void metalbutter$draw(ChunkSectionLayer layer, RenderPass pass, GpuBuffer indexBuffer, IndexType indexType, boolean improvedFog, boolean cloudsInFog, boolean wireframe, OitStage stage, boolean checkWaterMask, CallbackInfo ci) {
        if (metalbutter$cpu != 0 && MetalTerrain.draw(this, layer)) ci.cancel();
    }
}
