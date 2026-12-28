package dev.metalbutter.screen.mixin;

import dev.metalbutter.core.Abi;
import dev.metalbutter.screen.ScreenEvents;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Grabbing, releasing, showing, hiding or moving the pointer makes macOS put the picture together itself, and then it shows an old one until the next present. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    /** TAIL, never RETURN: these methods end early when nothing has changed, and vanilla calls onInputTypeChanged for every single mouse movement. */
    @Inject(method = {"grabMouse", "releaseMouse", "refreshMouseState", "onInputTypeChanged"}, at = @At("TAIL"))
    private void metalbutter$pointer(CallbackInfo ci) { ScreenEvents.send(Abi.EVENT_POINTER); }
}
