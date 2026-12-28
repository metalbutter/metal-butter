package dev.metalbutter.door.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.api.device.GpuBackend;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Switches;
import dev.metalbutter.door.MetalBackend;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Puts Metal in front of Vulkan in the list of backends that the game tries. The others stay as the way out, unless the switch fallback is off. */
@Mixin(PreferredGraphicsApi.class)
abstract class PreferredGraphicsApiMixin {
    @ModifyReturnValue(method = "getBackendsToTry", at = @At("RETURN"))
    private GpuBackend[] metalbutter$tryMetalFirst(GpuBackend[] vanilla) {
        try {
            if (!Switches.ENABLED) {
                Log.LOGGER.info("Metal Butter does nothing, because its switch enabled is false");
                return vanilla;
            }
        } catch (LinkageError e) {
            Log.LOGGER.error("The switches of Metal Butter cannot be read, so the game starts without it", e);
            return vanilla;
        }
        return Switches.FALLBACK ? MetalBackend.among(vanilla) : new GpuBackend[] {new MetalBackend()};
    }
}
