package dev.metalbutter.door;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Instance;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.MetalException;
import dev.metalbutter.core.Refused;
import dev.metalbutter.core.Shared;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.TreeSet;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Keeps a graphics error from spoiling every start: it leaves a note, and the next start uses Vulkan.
 * The note is one text file, {@code <game folder>/metalbutter/last-failure.txt}. Deleting it turns Metal on again, and so does another build of the mod or another setting of its switches.
 */
public final class LastFailure {
    private static final String VERSION = "version: ", REASON = "reason: ";
    private static boolean open;                             // the note in the file may still be taken back
    private static int suspicions;                           // in this run

    private LastFailure() {}

    public static Path file() { return Instance.gameDir().resolve("metalbutter").resolve("last-failure.txt"); }

    /** Why Metal stays off, or null if it may be tried. A note of another build or other switches is deleted: the mistake may be gone. */
    public static synchronized String reason() {
        Path file = file();
        try {
            if (!Files.exists(file)) return null;
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8), version = line(text, VERSION), reason = line(text, REASON);
            if (build().equals(version)) return reason;
            Files.delete(file);
            Log.LOGGER.info("Metal Butter had a graphics error in another build or with other switches ({}), so it tries Metal again. The error was: {}", version, reason);
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.warn("The note about the last graphics error cannot be read or deleted, trying Metal", e);
        }
        return null;
    }

    /**
     * The graphics chip has lost a picture. The note is there at once, in case the game does not get any further. But another program can be the cause: when one crashes the chip, macOS starts it again for everybody, and the pictures of that moment are lost.
     * So the note can be taken back. Not at the third time in one run: then the mistake may well be ours, although there are good pictures in between.
     */
    static synchronized void suspect(String what) {
        open = write(what) && ++suspicions < 3;
    }

    /** All pictures for a while were fine, see gpu_result in core.mm. */
    static synchronized void takeBack() {
        if (!open) return;
        open = false;
        try {
            Files.delete(file());
            Log.LOGGER.info("All pictures since the graphics error were fine, so another program has most likely crashed the graphics chip. The next start uses Metal again");
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.warn("The note about the graphics error cannot be deleted, so the next start uses Vulkan", e);
        }
    }

    /** Leaves the note for good. Of several errors the first one counts, because the others usually follow from it. Never throws, the game is in trouble already. */
    public static synchronized void record(String what) {
        open = false;
        write(what);
    }

    /** true = there was no note of this build, and now there is one. */
    private static boolean write(String what) {
        String reason = what == null ? "unknown" : what.replaceAll("\\s+", " ").trim();
        try {
            Path file = file();
            String earlier = Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
            if (build().equals(line(earlier, VERSION))) {
                if (!reason.equals(line(earlier, REASON))) Log.LOGGER.error("Another graphics error: {}", reason);
                return false;
            }
            Log.LOGGER.error("Graphics error: {}. The next start uses Vulkan. To use Metal again, delete metalbutter/last-failure.txt in the game folder or install another version of Metal Butter", reason);
            Files.createDirectories(file.getParent());
            Files.writeString(file, """
                Metal Butter had a graphics error. Until this is solved the game starts with Vulkan.
                To use Metal again, delete this file or install another version of Metal Butter.

                %s%s
                time: %s
                %s%s
                """.formatted(VERSION, build(), LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS), REASON, reason));
            return true;
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.error("Graphics error: {}. The note about it cannot be written, so the next start tries Metal again", reason, e);
            return false;
        }
    }

    /** The game writes a crash report. If a graphics error is behind it, the next start would most likely end in the same way. Never throws, the report is more important. */
    public static void crashed(Throwable cause) {
        try {
            Log.fetchNative();                               // the game ends without another frame and without closing the device
            if (Shared.gpuError() != 0) {
                record(gpuError());
                return;
            }
            for (int depth = 0; cause != null && depth < 20; depth++, cause = cause.getCause()) {
                if (cause instanceof MetalException e) {
                    record("the game crashed: " + e.getMessage());
                    return;
                }
                String refused = Refused.namedIn(cause.getMessage());
                if (refused != null) {
                    record("the game crashed: " + refused);
                    return;
                }
            }
        } catch (Throwable t) {
            Log.LOGGER.error("No note about this crash", t);
        }
    }

    /** What the graphics chip has reported, in words. See MTL4CommandQueueError. */
    static String gpuError() {
        int code = Shared.gpuError() - 1;
        return "the graphics chip reported " + switch (code) {
            case 1 -> "that a frame took too long";
            case 2 -> "that it may no longer work for the game";
            case 3 -> "that its memory is full";
            case 5 -> "that the game has lost access to it";
            case 6 -> "an internal error";
            default -> "an error";
        } + " (code " + code + ")";
    }

    private static String line(String text, String start) {
        return text.lines().filter(l -> l.startsWith(start)).map(l -> l.substring(start.length()).trim()).findFirst().orElse("unknown");
    }

    /** Version number, then a fingerprint of the mod's jar and of its switches: two builds with the same number are still two builds. */
    private static String build() {
        String version = "test"; // without Fabric Loader, which only our own tests are
        try {
            version = FabricLoader.getInstance().getModContainer("metalbutter").map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse(version);
        } catch (RuntimeException | LinkageError e) {
            // a test
        }
        MessageDigest d;
        try {
            d = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        try {
            d.update(Files.readAllBytes(Path.of(LastFailure.class.getProtectionDomain().getCodeSource().getLocation().toURI())));
        } catch (Exception e) {
            d.update(Long.toHexString(Abi.HASH).getBytes(StandardCharsets.UTF_8)); // not in a jar of its own
        }
        for (String name : new TreeSet<>(System.getProperties().stringPropertyNames())) {
            if (name.startsWith("metalbutter.") && !name.equals("metalbutter.gameDir")) d.update((name + "=" + System.getProperty(name) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        try {
            Path switches = Instance.gameDir().resolve("metalbutter").resolve("switches.properties");
            if (Files.exists(switches)) d.update(Files.readAllBytes(switches));
        } catch (IOException e) {
            // Switches has already complained about it
        }
        return version + " " + HexFormat.of().formatHex(d.digest(), 0, 8);
    }
}
