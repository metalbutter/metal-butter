package dev.metalbutter.terrain;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.MemoryPart;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * All tables of the world's block faces, and the rule that keeps them safe: rows are given out again only after the graphics chip has finished the last frame that could name them.
 *
 * Any thread places rows and throws them away. Only the render thread decides when they are really free, because only it knows which frames name them:
 * rows that the last kept list names wait until a newer list has replaced it. The frame of that newer list still tells cull that they are gone, so it is the last one that may touch them.
 */
final class Tables {
    /** Most ranges that one frame looks at, and most that it gives back, so that no frame gets long when thousands of sections go away at once. At a chunk border with render distance 32 it is about 1500. */
    private static final int PER_FRAME = 1000;

    final ShapeTable shapes;
    final RowTable groups, faces;

    // Thrown away by any thread, not looked at yet
    private volatile Placed thrown;
    private static final VarHandle THROWN;
    static {
        try { THROWN = MethodHandles.lookup().findVarHandle(Tables.class, "thrown", Placed.class); } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    // Render thread only
    private Placed taken;                                   // taken over from `thrown`
    private Placed shown;                                   // thrown away, but the last kept list names them
    private long listSeen;                                  // the last list for which `shown` was looked through
    private Placed oldest, newest;                          // free as soon as their last frame is finished, in this order

    Tables(MemoryPart memory) { this(memory, 1 << 21, 1 << 16); }

    /** Tests start with small tables. */
    Tables(MemoryPart memory, int faceRows, int groupRows) {
        shapes = new ShapeTable(memory);
        // Pieces of 16 faces and 4 groups: rows of two sections never share 128 bytes, the unit in which processor and graphics chip exchange memory
        faces = new RowTable(memory, "metalbutter terrain faces", faceRows, 1 << 30, 16, Abi.Face.SIZE, Abi.FaceLight.SIZE);
        groups = new RowTable(memory, "metalbutter terrain groups", groupRows, 1 << 32 - Abi.FACE_BITS, 4, Abi.Group.SIZE, Abi.GroupBox.SIZE);
    }

    // ---------- any thread ----------
    /** Copies the builder's groups into free rows. rowOf: what GroupBuilder.translucent returned, else null. */
    Placed place(GroupBuilder b, int x, int y, int z, int section, int[] rowOf) {
        if (b.groups == 0) return Placed.NOTHING;
        long f = faces.take(b.faces), g;
        try {
            g = groups.take(b.groups);
        } catch (RuntimeException | Error e) {
            faces.give((int) (f >>> 32));
            throw e;
        }
        int firstFace = (int) f, firstGroup = (int) g;
        b.finish(x, y, z, section, firstFace);
        faces.write(firstFace, b.faces, b.faceRows(), b.lightRows());
        groups.write(firstGroup, b.groups, b.groupRows(), b.boxRows());
        return new Placed((int) (g >>> 32), (int) (f >>> 32), firstGroup, firstFace, b.layerGroups, b.layerFaces, rowOf);
    }

    /** No kept list that is made from now on will name these rows. Call it only once, and only after everybody who asks for them gets something else. */
    void throwAway(Placed p) {
        if (p == null || p == Placed.NOTHING) return;
        Placed top;
        do p.next = top = thrown; while (!THROWN.compareAndSet(this, top, p));
    }

    // ---------- render thread ----------
    /** After each frame. submitted: the frame that has just been sent. done: the last one that the graphics chip has finished. */
    void collect(long submitted, long done, KeptList list) {
        faces.closeReplaced();
        groups.closeReplaced();
        shapes.closeReplaced();

        boolean another = listSeen != list.serial();
        listSeen = list.serial();                           // lookAt may set it back
        if (another && shown != null) {
            Placed p = shown;
            shown = null;
            while (p != null) p = lookAt(p, submitted, list);
        }
        for (int n = PER_FRAME; n > 0; n--) {
            if (taken == null && (thrown == null || (taken = (Placed) THROWN.getAndSet(this, null)) == null)) break;
            taken = lookAt(taken, submitted, list);
        }

        if (oldest == null || oldest.lastFrame > done || !groups.ranges().tryEnter()) return;
        try {
            if (!faces.ranges().tryEnter()) return;
            try {
                for (int n = PER_FRAME; n > 0 && oldest != null && oldest.lastFrame <= done; n--) {
                    Placed p = oldest;
                    oldest = p.next;
                    if (oldest == null) newest = null;
                    p.next = null;
                    p.givenBack = true;
                    groups.ranges().give(p.groupRange);
                    faces.ranges().give(p.faceRange);
                }
            } finally {
                faces.ranges().leave();
            }
        } finally {
            groups.ranges().leave();
        }
    }

    /** Puts p into the right one of the two lists and returns the one that followed it. */
    private Placed lookAt(Placed p, long submitted, KeptList list) {
        Placed following = p.next;
        if (list.names(p) || p.isBeingRead()) {
            p.next = shown;
            shown = p;
            if (!list.names(p)) listSeen = -1;              // only a builder is still reading it: look again in the next frame
            return following;
        }
        p.next = null;
        p.lastFrame = submitted;
        if (newest == null) oldest = p; else newest.next = p;
        newest = p;
        return following;
    }

    /** Memory of all tables. */
    long bytes() { return shapes.bytes() + groups.bytes() + faces.bytes(); }

    /** The GPU is idle. */
    void close() {
        groups.close();
        faces.close();
        shapes.close();
    }
}
