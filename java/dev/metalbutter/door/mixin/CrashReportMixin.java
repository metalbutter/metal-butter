package dev.metalbutter.door.mixin;

import dev.metalbutter.core.MetalButter;
import dev.metalbutter.door.LastFailure;
import net.minecraft.CrashReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every crash of the game makes one of these. If a graphics error of ours is behind it, the next start uses Vulkan, else the player could be caught in a circle of crashes. */
@Mixin(CrashReport.class)
abstract class CrashReportMixin {
    @Inject(method = "<init>(Ljava/lang/String;Ljava/lang/Throwable;)V", at = @At("RETURN"))
    private void metalbutter$noteGraphicsError(String title, Throwable cause, CallbackInfo info) {
        if (MetalButter.running()) LastFailure.crashed(cause);
    }
}
