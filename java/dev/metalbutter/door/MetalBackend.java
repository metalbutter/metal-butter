package dev.metalbutter.door;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.metalbutter.core.Instance;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.NativeLibrary;
import dev.metalbutter.core.Switches;
import org.lwjgl.sdl.SDLVideo;

/**
 * The entry before Vulkan in the list of graphics backends that the game tries. Until createDevice returns, every problem becomes a BackendCreationException, because only after that one the game goes on with Vulkan.
 * After that there is no way back in the same run, only a note for the next start, see LastFailure.
 */
public final class MetalBackend implements GpuBackend {
    private MetalDevice device;

    /** The backends that the game tries, with ours in the place of Vulkan and Vulkan as the way out right behind it. Whoever has chosen OpenGL in the video settings gets OpenGL. */
    public static GpuBackend[] among(GpuBackend[] vanilla) {
        int place = 0;
        while (place < vanilla.length && !(vanilla[place] instanceof VulkanBackend)) place++;
        if (place == vanilla.length) place = 0;
        if (place > 0) Notice.problem("OpenGL is chosen. To use Metal, set Graphics API in the video settings to Default and start the game again");
        GpuBackend[] all = new GpuBackend[vanilla.length + 1];
        System.arraycopy(vanilla, 0, all, 0, place);
        all[place] = new MetalBackend();
        System.arraycopy(vanilla, place, all, place + 1, vanilla.length - place);
        return all;
    }

    @Override public String getName() { return "Metal 4"; }

    @Override public void loadLibrary() throws BackendCreationException {
        String before = LastFailure.reason();
        if (before != null) {
            String text = "Metal Butter is switched off, because an earlier run had a graphics error: " + Instance.withoutFolders(before) + ". To use Metal again, delete metalbutter/last-failure.txt in the game folder or install another version of Metal Butter";
            Notice.problem(text);
            throw new BackendCreationException(text, BackendCreationException.Reason.PLATFORM_ERROR);
        }
        try {
            NativeLibrary.load();
        } catch (Throwable t) {
            throw failure("the native library cannot be loaded", t);
        }
    }

    /** Vanilla's window, with SDL's flag for Metal in addition. */
    @Override public long createWindow(String title, int width, int height, long flags) {
        return SDLVideo.SDL_CreateWindow(title, width, height, flags | SDLVideo.SDL_WINDOW_METAL);
    }

    @Override public GpuDevice createDevice(String application, int version, GpuDebugOptions options) throws BackendCreationException {
        MetalDevice opened = null;
        try {
            MetalSurface.checkWindowSystem();
            opened = MetalDevice.open();
            GpuDevice ready = new FrontendGpuDevice(opened, options);
            if (Switches.FORCE_FAILURE) throw new IllegalStateException("everything works, but the switch forceFailure is on");
            device = opened;
            return ready;
        } catch (Throwable t) {
            if (opened != null) try {
                opened.close();
            } catch (Throwable second) {
                t.addSuppressed(second);
            }
            throw failure("no Metal 4 device", t);
        }
    }

    /**
     * The last call, after the window is gone. Normally the device has been closed long before. Only a game that fails while it starts leaves it open.
     * The library itself stays: macOS never unloads one with Objective-C classes, and loading it again finds the same one.
     */
    @Override public void unloadLibrary() {
        MetalDevice open = device;
        device = null;
        if (open != null) try {
            open.close();
        } catch (RuntimeException | Error e) {
            Log.LOGGER.error("Closing Metal failed", e);
        }
    }

    /** The game puts the message into its log, its error window and its crash reports. */
    private static BackendCreationException failure(String what, Throwable cause) {
        BackendCreationException e = new BackendCreationException("Metal Butter: " + what + ": " + Instance.withoutFolders(describe(cause)), BackendCreationException.Reason.PLATFORM_ERROR);
        e.initCause(cause);
        Notice.problem(e.getMessage());
        return e;
    }

    /** Errors of the Java machine often carry their meaning only in the cause. */
    static String describe(Throwable t) {
        while (t.getMessage() == null && t.getCause() != null) t = t.getCause();
        return t instanceof RuntimeException && t.getMessage() != null ? t.getMessage() : t.getMessage() == null ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
