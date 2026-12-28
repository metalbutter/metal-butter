package dev.metalbutter.core;

/** Implemented by dev.metalbutter.pace.Pacer. */
public interface PacePart extends Part {
    /** Last thing in GpuSurfaceBackend.present(): returns when the next frame should start. The only place where the render thread waits. */
    void afterPresent();
    /** Same for a frame that never reached the screen (loading, minimised), called from the encoder's submit. Keeps the number of frames in work small. */
    void afterSubmitWithoutPicture();
}
