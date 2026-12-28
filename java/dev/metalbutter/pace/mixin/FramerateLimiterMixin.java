package dev.metalbutter.pace.mixin;

import dev.metalbutter.pace.Pacer;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla waits after the frame and counts from the moment it woke up, so every late frame pushes all others back. While our start rule is on, it keeps the limit instead. */
@Mixin(FramerateLimiter.class)
abstract class FramerateLimiterMixin {
    @Inject(method = "limitDisplayFPS", at = @At("HEAD"), cancellable = true)
    private static void metalbutter$limit(int limit, CallbackInfo ci) {
        if (Pacer.ownsLimiter(limit)) ci.cancel();
        else Pacer.workStarts(Pacer.LIMITER);
    }

    @Inject(method = "limitDisplayFPS", at = @At("RETURN"))
    private static void metalbutter$limited(int limit, CallbackInfo ci) { Pacer.workEnds(Pacer.LIMITER); }
}
