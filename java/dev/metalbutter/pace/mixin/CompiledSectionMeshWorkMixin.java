package dev.metalbutter.pace.mixin;

import dev.metalbutter.pace.PacedSection;
import dev.metalbutter.pace.Pacer;
import dev.metalbutter.pace.WaitingMesh;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** A finished mesh remembers whose it is, since when it waits to be sent, and whether it has been allowed to go. */
@Mixin(CompiledSectionMesh.class)
abstract class CompiledSectionMeshWorkMixin implements WaitingMesh {
    @Shadow public abstract long getCompileTaskStartTime();
    @Unique private SectionRenderDispatcher.RenderSection metalbutter$section;
    @Unique private long metalbutter$place, metalbutter$late, metalbutter$since, metalbutter$askedIn;
    @Unique private boolean metalbutter$waits, metalbutter$hurry, metalbutter$gone;

    @Override public void metalbutter$belongsTo(SectionRenderDispatcher.RenderSection section, long late) {
        metalbutter$section = section;
        metalbutter$place = section.getSectionNode();
        metalbutter$late = late;
    }
    @Override public boolean metalbutter$hurry() {
        boolean first = !metalbutter$hurry;
        metalbutter$hurry = true;
        return first;
    }
    @Override public void metalbutter$left() {
        metalbutter$gone = true;
        if (metalbutter$section != null && ((PacedSection) metalbutter$section).metalbutter$waiting() == (Object) this) ((PacedSection) metalbutter$section).metalbutter$waiting(null);
        metalbutter$section = null;
    }

    @Override public boolean metalbutter$mayGo(long frame) {
        if (metalbutter$gone || metalbutter$askedIn == frame && !metalbutter$hurry) return metalbutter$gone;
        if (metalbutter$section == null) return metalbutter$gone = true;       // written before the budget was in force
        metalbutter$askedIn = frame;
        if (!metalbutter$waits) {
            metalbutter$waits = true;
            metalbutter$since = Pacer.frameStart() - metalbutter$late;
        }
        // A builder can finish its last step although its task has just been cancelled, because the section was moved or copied again. Vanilla sends such a mesh too, so it must go before the right one: it never waits.
        PacedSection paced = (PacedSection) metalbutter$section;
        boolean old = metalbutter$section.getSectionNode() != metalbutter$place || getCompileTaskStartTime() < paced.metalbutter$newest();
        if (Pacer.mesh(metalbutter$section, metalbutter$since, metalbutter$hurry || old)) metalbutter$left();
        else paced.metalbutter$waiting((CompiledSectionMesh) (Object) this);
        return metalbutter$gone;
    }
}
