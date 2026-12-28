package dev.metalbutter.pace.mixin;

import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Switches;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla keeps the sections around the camera in a grid, and a second grid says which of them have to be built again. When the camera enters another section, vanilla goes through both from beginning to end, 101,400 entries each
 * at distance 32, although only the columns at the edge get another place, and none if only the height is another one. Here only those columns are visited: the same calls in the same order. GridTest compares them with vanilla's.
 */
@Mixin(RotatingSectionStorage.class)
abstract class RotatingSectionStorageMixin<T extends RotatingSectionStorage.Value> {
    @Shadow @Final private int radius, minY, sectionGridSizeY, sectionGridSizeXZ;
    @Shadow private SectionPos centerSectionPos;
    @Shadow public abstract T getValue(int x, int y, int z);

    /** Vanilla has just found out that the section is another one. Not at the start of the method: it is called twice per frame, and nearly always nothing has changed. */
    @Inject(method = "repositionCenter", at = @At(value = "INVOKE", ordinal = 0, target = "Lnet/minecraft/core/SectionPos;x()I"), cancellable = true)
    private void metalbutter$onlyTheEdge(SectionPos to, CallbackInfoReturnable<Boolean> cir) {
        SectionPos from = centerSectionPos;
        if (!Switches.GRID_EDGE || !MetalButter.running() || from.x() == Integer.MIN_VALUE) return;       // the last one: a new grid, all entries get their first place
        int n = sectionGridSizeXZ, fromX = from.x() - radius, fromZ = from.z() - radius, toX = to.x() - radius, toZ = to.z() - radius;
        for (int i = 0; i < n; i++) {
            int oldX = fromX + Math.floorMod(i - fromX, n), x = toX + Math.floorMod(i - toX, n);
            if (x == oldX && toZ == fromZ) continue;
            for (int j = 0; j < n; j++) {
                int oldZ = fromZ + Math.floorMod(j - fromZ, n), z = toZ + Math.floorMod(j - toZ, n);
                if (x == oldX && z == oldZ) continue;
                for (int y = minY; y < minY + sectionGridSizeY; y++) {
                    T entry = getValue(oldX, y, oldZ);      // asks with the old centre, so that one changes last, as in vanilla
                    long node = SectionPos.asLong(x, y, z);
                    if (entry.getSectionNode() != node) entry.setSectionNode(node);
                }
            }
        }
        centerSectionPos = to;
        cir.setReturnValue(true);
    }
}
