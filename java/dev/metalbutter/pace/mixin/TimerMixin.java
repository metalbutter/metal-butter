package dev.metalbutter.pace.mixin;

import dev.metalbutter.pace.Pacer;
import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla moves the world in whole milliseconds. This does the same sum with nanoseconds, for the moment at which the picture will be seen. Everything else of the timer stays vanilla's: pausing, /tick, the interface's own time. */
@Mixin(DeltaTracker.Timer.class)
abstract class TimerMixin {
    @Shadow private float deltaTicks;
    @Shadow private float deltaTickResidual;
    @Shadow private long lastMs;
    @Shadow @Final private float msPerTick;
    @Shadow @Final private FloatUnaryOperator targetMsptProvider;
    @Unique private long metalbutter$last;

    @Inject(method = "advanceGameTime", at = @At("HEAD"), cancellable = true)
    private void metalbutter$exact(long millis, CallbackInfoReturnable<Integer> cir) {
        long now = Pacer.worldTime();
        if (now == 0) {
            metalbutter$last = 0;
            return;
        }
        double passed = metalbutter$last == 0 ? millis - lastMs : (now - metalbutter$last) * 1e-6;
        metalbutter$last = now;
        lastMs = millis;
        float target = targetMsptProvider.apply(msPerTick);
        deltaTicks = (float) (passed / target);
        deltaTickResidual += deltaTicks;
        int ticks = (int) deltaTickResidual;
        deltaTickResidual -= ticks;
        Pacer.clockMoved(ticks, (1.0 - deltaTickResidual) * target);
        cir.setReturnValue(ticks);
    }

    /** Vanilla's own sum was used. The start rule and the work budget still want to know about ticks. */
    @Inject(method = "advanceGameTime", at = @At("RETURN"))
    private void metalbutter$moved(long millis, CallbackInfoReturnable<Integer> cir) {
        if (metalbutter$last == 0) Pacer.clockMoved(cir.getReturnValueI(), (1.0 - deltaTickResidual) * targetMsptProvider.apply(msPerTick));
    }
}
