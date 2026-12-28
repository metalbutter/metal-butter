package dev.metalbutter.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/** Where this copy of the game lives. Metal Butter writes only below {@code <game folder>/metalbutter}, never to the home folder and never to a temporary folder. */
public final class Instance {
    private Instance() {}

    /** The game folder of this instance. Tests that run without Fabric Loader set {@code -Dmetalbutter.gameDir=...}. */
    public static Path gameDir() {
        String test = System.getProperty("metalbutter.gameDir");
        Path game = null;
        try {
            game = FabricLoader.getInstance().getGameDir();
        } catch (IllegalStateException | LinkageError e) {
            if (test == null) throw e;                                       // a test program without Fabric Loader
        }
        return (game != null ? game : Path.of(test)).toAbsolutePath().normalize();
    }

    /** Logs and crash reports are shown around, so no message may tell where the player's files are or what the account is called. */
    public static String withoutFolders(String text) {
        try {
            text = text.replace(gameDir().toRealPath().toString(), "<game folder>").replace(gameDir().toString(), "<game folder>");
        } catch (IOException | RuntimeException | LinkageError e) {
            // the home folder below still goes
        }
        String home = System.getProperty("user.home", "");
        return home.length() > 1 ? text.replace(home, "~") : text;
    }

    /** {@code <game folder>/metalbutter/<name>}, created if it is missing. */
    public static Path folder(String name) throws IOException {
        return Files.createDirectories(gameDir().resolve("metalbutter").resolve(name));
    }
}
