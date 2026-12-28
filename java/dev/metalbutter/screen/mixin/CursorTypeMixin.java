package dev.metalbutter.screen.mixin;

import com.mojang.blaze3d.platform.cursor.CursorType;
import dev.metalbutter.core.Abi;
import dev.metalbutter.screen.ScreenEvents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Another shape of the pointer, for example the hand over a button. Vanilla calls this only when the shape changes. */
@Mixin(CursorType.class)
abstract class CursorTypeMixin {
    @Inject(method = "select", at = @At("RETURN"))
    private void metalbutter$selected(CallbackInfo ci) { ScreenEvents.send(Abi.EVENT_POINTER); }
}
