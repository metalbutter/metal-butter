package dev.metalbutter.pace;

/** Vanilla's note that a section has to be built again. Our mixin adds since when it waits for its turn. */
public interface Waits {
    /** Since when it waits. first: the answer if it was not waiting for this section in the last frame. */
    long metalbutter$since(long section, long frame, long first);
    /** It has had its turn. */
    void metalbutter$went();
}
