package dev.metalbutter.memory;

import com.mojang.renderpearl.api.commands.GpuFence;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Status;

/** Done when the frame that was being recorded at its creation is finished on the GPU. Only a number, no native object. */
final class MetalFence implements GpuFence {
    private final long frame = Shared.frameRecording();
    private boolean done;

    /** timeout in nanoseconds, 0 = only look, NO_TIMEOUT = wait as long as it takes. */
    @Override public boolean awaitCompletion(long timeout) {
        if (done || Shared.frameDone() >= frame) return done = true;
        if (timeout == 0) return false;
        if (Shared.frameSubmitted() < frame) throw new IllegalStateException("Cannot wait on a fence for the current submit");
        int status = Native.waitCommands(frame, timeout);
        if (status == Abi.ERR_TIMEOUT) return false;
        Status.check(status);
        return done = true;
    }

    /** As in vanilla, a closed fence counts as done. */
    @Override public void close() { done = true; }
}
