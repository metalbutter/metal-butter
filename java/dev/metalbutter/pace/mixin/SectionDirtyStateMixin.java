package dev.metalbutter.pace.mixin;

import dev.metalbutter.pace.Waits;
import net.minecraft.client.SectionUpdateTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** A section that has to be built again remembers since when it waits. Time out of sight does not count, vanilla would not build it then either. The game uses these objects again for other sections when the player moves. */
@Mixin(SectionUpdateTracker.SectionDirtyState.class)
abstract class SectionDirtyStateMixin implements Waits {
    @Unique private long metalbutter$waits, metalbutter$section, metalbutter$askedIn;
    @Unique private boolean metalbutter$waiting;

    @Override public long metalbutter$since(long section, long frame, long first) {
        if (!metalbutter$waiting || metalbutter$section != section || metalbutter$askedIn < frame - 1) {
            metalbutter$waiting = true;
            metalbutter$section = section;
            metalbutter$waits = first;
        }
        metalbutter$askedIn = frame;
        return metalbutter$waits;
    }
    @Override public void metalbutter$went() { metalbutter$waiting = false; }
}
