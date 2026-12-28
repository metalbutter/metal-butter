package dev.metalbutter.pace;

import net.minecraft.client.renderer.chunk.CompiledSectionMesh;

/** Vanilla's section, with what the work budget has to know about it. Our mixin adds this. */
public interface PacedSection {
    /** Copied now, so much later than in vanilla. */
    void metalbutter$copied(long late);
    /** When the task for the newest copy was made, on the clock of CompiledSectionMesh.getCompileTaskStartTime(). A mesh whose task is older is out of date. */
    long metalbutter$newest();
    /** Its first mesh, while that waits to be sent. null = none waits. When the section is moved or reset, this one goes away too. */
    CompiledSectionMesh metalbutter$waiting();
    void metalbutter$waiting(CompiledSectionMesh mesh);
}
