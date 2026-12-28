package dev.metalbutter.pace;

/**
 * Switch refreshClock: which moment the world in a picture shows. With a refresh clock that is the refresh at which the picture will be seen, so the world moves in steps of the refresh.
 * Without one it is the exact time at which the frame started. When one takes over from the other, both differ by a few milliseconds. The world does not jump then: the difference goes away slowly,
 * so slowly that nobody sees it (1/50 of the speed), and nothing is lost, so 20 ticks per second stay 20. Pure arithmetic in nanoseconds.
 */
final class WorldClock {
    private long world, ideal, start, offset;
    private boolean known, refreshes;

    /** seen: when the picture of this frame will be on the screen, 0 = unknown. started: when the frame started. Returns the world's time. Never goes back. */
    long next(long seen, long started) {
        long now = seen != 0 ? seen : started;
        if (!known) offset = 0;
        else if (refreshes != (seen != 0)) offset = world + (started - start) - now;
        else {
            long most = Math.max(0, now - ideal) / 50;
            offset -= Math.clamp(offset, -most, most);
        }
        long next = now + offset;
        world = known ? Math.max(world, next) : next;
        known = true;
        refreshes = seen != 0;
        ideal = now;
        start = started;
        return world;
    }
}
