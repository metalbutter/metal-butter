package dev.metalbutter.terrain;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.renderer.chunk.SectionCompiler;

/**
 * What belongs to one of vanilla's section meshes: its rows in the tables. The solid and cutout groups stay as they are until the mesh is closed.
 * The translucent ones are replaced whenever vanilla has sorted them anew. Filled by chunk builder threads, read by the render thread, closed by both. No locks.
 */
public final class SectionGroups {
    /** Added to CompiledSectionMesh by our mixin. */
    public interface Holder {
        SectionGroups metalbutter$groups();
        void metalbutter$groups(SectionGroups groups);
    }

    private static final VarHandle OPAQUE, WATER;
    static {
        try {
            OPAQUE = MethodHandles.lookup().findVarHandle(SectionGroups.class, "opaque", Placed.class);
            WATER = MethodHandles.lookup().findVarHandle(SectionGroups.class, "water", Placed.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private volatile Placed opaque, water;                  // null = not placed yet, or closed
    private volatile boolean closed;
    private volatile int x, y, z, section;                  // where the groups say that they are
    private Tables tables;                                  // where the rows are. Set before the first ones can be seen, and never changed
    /** The finished mesh until its groups are made. Only the thread that builds the section uses this. */
    SectionCompiler.Results results;

    SectionGroups() {}

    /** null = not there yet, or closed. */
    Placed opaque() { return opaque; }
    Placed water() { return water; }
    boolean isClosed() { return closed; }
    boolean isPlaced() { return opaque != null && water != null; }
    /** false = nothing is placed yet, or the rows went away together with older tables. */
    boolean isIn(Tables tables) { return this.tables == tables; }
    boolean isAt(int x, int y, int z, int section) { return this.x == x && this.y == y && this.z == z && this.section == section; }

    /** Once per mesh, before the render thread can see it. */
    void place(Tables tables, Placed opaque, Placed water, int x, int y, int z, int section) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.section = section;
        this.tables = tables;
        put(tables, OPAQUE, null, opaque);
        put(tables, WATER, null, water);
    }

    /** Vanilla has sorted the translucent faces anew. Returns whether that changed anything. */
    boolean sort(Tables tables, GroupBuilder b, long indices, long indexBytes) {
        for (;;) {
            Placed old = water;
            if (old == null || old.groups == 0) return false;
            int[] rowOf;
            old.startReading();                             // from here on nobody gives the old rows back ...
            try {
                if (water != old) continue;                 // ... unless that had been decided before
                b.begin();
                rowOf = b.translucent(tables.shapes, tables.faces, old, indices, indexBytes);
            } finally {
                old.stopReading();
            }
            Placed sorted = tables.place(b, x, y, z, section, rowOf);
            if (put(tables, WATER, old, sorted)) return true;
            if (water == null) return false;                // closed meanwhile
        }                                                   // a second sorting was faster. Ours is the newer one if we are the last to finish, as in vanilla
    }

    /** Render thread: vanilla shows this mesh in another place than the one it was built for. That happens when a section moves while its mesh is on the way. */
    void move(Tables tables, GroupBuilder b, int x, int y, int z, int section) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.section = section;
        again(tables, b, OPAQUE);
        again(tables, b, WATER);
    }

    private void again(Tables tables, GroupBuilder b, VarHandle which) {
        for (;;) {
            Placed old = (Placed) which.getVolatile(this);
            if (old == null || old.groups == 0) return;
            old.startReading();
            try {
                if (which.getVolatile(this) != old) continue;
                b.again(tables.groups, tables.faces, old);
            } finally {
                old.stopReading();
            }
            if (put(tables, which, old, tables.place(b, x, y, z, section, old.rowOf))) return;
        }
    }

    /** Vanilla has closed the mesh. No kept list that is made from now on finds these rows. Returns whether there were any. */
    boolean close(Tables tables) {
        closed = true;
        Placed o = (Placed) OPAQUE.getAndSet(this, null), w = (Placed) WATER.getAndSet(this, null);
        if (!isIn(tables)) return false;                    // none were there, or their tables are gone
        tables.throwAway(o);
        tables.throwAway(w);
        return o != null || w != null;
    }

    /** Exchanges the rows. false = somebody else was faster, then the new ones are thrown away. */
    private boolean put(Tables tables, VarHandle which, Placed old, Placed now) {
        if (!which.compareAndSet(this, old, now)) {
            tables.throwAway(now);
            return false;
        }
        tables.throwAway(old);
        if (closed && which.compareAndSet(this, now, null)) tables.throwAway(now);       // closed in between: whoever takes the rows out throws them away
        return true;
    }
}
