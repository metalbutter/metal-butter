package dev.metalbutter.door;

import dev.metalbutter.core.Log;
import dev.metalbutter.core.MetalButter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Metal could not start, or the player has chosen OpenGL, and the game goes on with vanilla's graphics. Nobody shall find that out by accident: it stands in the log and, as long as the title screen is open, in red on the screen. */
public final class Notice {
    private static volatile String problem;

    private Notice() {}

    static void problem(String text) {
        problem = text;
        Log.LOGGER.error("METAL BUTTER IS NOT RUNNING. {}", text);
    }

    public static void draw(GuiGraphicsExtractor g) {
        String text = problem;
        if (text == null || MetalButter.running()) return;                    // running after all: OpenGL was chosen, but could not start
        int width = Math.max(80, g.guiWidth() / 2 - 120);
        g.textWithWordWrap(Minecraft.getInstance().font, Component.literal("Metal Butter is not running, the game uses Minecraft's own graphics instead. " + text), 4, 4, width, 0xFFFF5555, true);
    }
}
