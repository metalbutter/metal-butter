package dev.metalbutter.pace;

/** Vanilla's memory for finished meshes on their way to the graphics chip. Our mixin adds this. */
public interface StagingRoom {
    /** More than half of it is in use. Then no mesh may wait any longer, or the chunk builders would soon have to stop. */
    boolean metalbutter$crowded();
}
