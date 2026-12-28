package dev.metalbutter.door.mixin;

import dev.metalbutter.door.Notice;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Room for the message that Metal did not start. */
@Mixin(TitleScreen.class)
abstract class TitleScreenMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void metalbutter$sayWhyMetalIsOff(GuiGraphicsExtractor g, CallbackInfo ci) { Notice.draw(g); }
}
