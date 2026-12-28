package dev.metalbutter.core;

import com.mojang.renderpearl.backend.api.CommandEncoderBackend;

/** Implemented by dev.metalbutter.encoder.MetalCommandEncoder, the one encoder of the device. */
public interface EncoderPart extends Part, CommandEncoderBackend {
    /**
     * The command stream of the frame being recorded. When this returns, everything that the game has asked for so far is in the stream, so a caller may add its own records right behind it.
     * Render thread only. Do not keep the object for the next frame.
     */
    Records records();
}
