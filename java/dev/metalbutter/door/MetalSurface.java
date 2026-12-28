package dev.metalbutter.door;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.NativeView;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLHints;
import org.lwjgl.sdl.SDLMetal;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;

/** The window. Main thread only, like all windows of macOS. What happens to a picture after submit() is in native/door/normal_driver.mm. */
public final class MetalSurface implements GpuSurfaceBackend {
    private static final Collection<GpuSurface.PresentMode> MODES = List.of(GpuSurface.PresentMode.FIFO, GpuSurface.PresentMode.IMMEDIATE);
    private final BooleanSupplier isIconified;
    private long view;
    private int lost;
    private boolean noted;

    MetalSurface(long window, BooleanSupplier isIconified) {
        this.isIconified = isIconified;
        // SDL would change the size of the layer's buffers at once, while pictures of the old size are still on their way. The presenter does it, with the first picture of the new size
        SDLHints.SDL_SetHint(SDLHints.SDL_HINT_VIDEO_METAL_AUTO_RESIZE_DRAWABLE, "0");
        view = SDLMetal.SDL_Metal_CreateView(window);
        SDLHints.SDL_ResetHint(SDLHints.SDL_HINT_VIDEO_METAL_AUTO_RESIZE_DRAWABLE);
        if (view == 0) throw new IllegalStateException("SDL gives no Metal view: " + SDLError.SDL_GetError());
        try {
            long nsWindow = SDLProperties.SDL_GetPointerProperty(SDLVideo.SDL_GetWindowProperties(window), SDLVideo.SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, 0);
            if (nsWindow == 0) throw new IllegalStateException("SDL does not tell which window of macOS this is");
            Status.check(Native.surfaceCreate(SDLMetal.SDL_Metal_GetLayer(view), nsWindow, Switches.ON_SCREEN_COPY ? 1 : 0));
            Native.surfacePresents(Switches.NORMAL_PRESENTS);
            Native.surfaceWatchCapture(Switches.WATCH_CAPTURE ? 1 : 0);
        } catch (Throwable t) {
            SDLMetal.SDL_Metal_DestroyView(view);
            throw t;
        }
    }

    /** The game makes its window after the device, when it can no longer go back to Vulkan. So everything about it that can be known earlier is asked before. */
    static void checkWindowSystem() {
        String driver = SDLVideo.SDL_GetCurrentVideoDriver();
        if (!"cocoa".equals(driver)) throw new IllegalStateException("Metal needs a window of macOS itself, but SDL uses " + (driver == null ? "no window system" : driver));
        if (SDLMetal.Functions.Metal_CreateView == 0 || SDLMetal.Functions.Metal_GetLayer == 0 || SDLMetal.Functions.Metal_DestroyView == 0) throw new IllegalStateException("this SDL cannot make windows for Metal");
    }

    @Override public boolean isDXGI() { return false; }

    @Override public void configure(GpuSurface.Configuration c) throws SurfaceException {
        boolean sync = c.presentMode() == GpuSurface.PresentMode.FIFO || c.presentMode() == GpuSurface.PresentMode.FIFO_RELAXED;
        int status = Native.surfaceConfigure(c.width(), c.height(), sync ? Abi.PRESENT_SYNC : Abi.PRESENT_FREE);
        if (status != Abi.OK) throw new SurfaceException(Status.error(status));
    }

    /** Never asks for a new configuration: the game itself does that when the window's size has changed. */
    @Override public boolean isSuboptimal() { return false; }

    /** Costs nothing: the presenter takes the real buffer as late as possible. Whatever has to be waited for was waited for in present(). */
    @Override public void acquireNextTexture() throws SurfaceException {
        if (isIconified.getAsBoolean()) throw new SurfaceException("the window is minimised");
    }

    @Override public void blitFromTexture(CommandEncoderBackend encoder, GpuTextureView picture) { MetalButter.encoder().records().surfaceBlit(((NativeView) picture).handle()); }

    /** The picture is on its way since submit(). This asks whether something went wrong and then waits until the next frame should start. */
    @Override public void present() {
        int status = Native.surfacePresent(Shared.frameSubmitted());
        if (status != Abi.OK) lost(status);
        if (Shared.gpuError() != 0) note(LastFailure.gpuError());
        else if (noted) {
            noted = false;
            LastFailure.takeBack();
        }
        MetalButter.pace().afterPresent();
    }

    /** The game goes on, the next picture may be fine again. */
    private void lost(int status) {
        String why = Status.error(status).getMessage();
        if (status == Abi.ERR_GPU) note(why);
        if (++lost <= 3) Log.LOGGER.error("A picture did not reach the window: {}{}", why, lost == 3 ? ". Further ones are not reported" : "");
    }

    private void note(String error) {
        if (noted) return;
        noted = true;
        LastFailure.suspect(error);
    }

    @Override public Collection<GpuSurface.PresentMode> supportedPresentModes() { return MODES; }

    /** Waits until the pictures that are still in work have left. */
    @Override public void close() {
        if (view == 0) return;
        Native.surfaceDestroy();
        SDLMetal.SDL_Metal_DestroyView(view);
        view = 0;
    }
}
