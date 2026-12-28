package dev.metalbutter.pace.mixin;

import com.mojang.blaze3d.vertex.StagingBuffer;
import dev.metalbutter.pace.StagingRoom;
import java.nio.ByteBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Vanilla starts again at the beginning of this memory only when nothing in it waits any more. So meshes that wait must not fill it up. */
@Mixin(StagingBuffer.class)
abstract class StagingBufferMixin implements StagingRoom {
    @Shadow private int nextWriteOffset;
    @Shadow protected abstract ByteBuffer getWriteBuffer();

    @Override public boolean metalbutter$crowded() { return nextWriteOffset > getWriteBuffer().capacity() / 2; }
}
