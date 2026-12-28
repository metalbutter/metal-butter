package dev.metalbutter.terrain;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Rows of the tables that are written, shown and given back together: the solid and cutout groups of a section, or its translucent ones.
 * Neither the rows nor the first part of this object ever change.
 */
final class Placed {
    /** For meshes that have nothing of this kind. */
    static final Placed NOTHING = new Placed(-1, -1, 0, 0, new int[3], new int[3], null);

    final int groupRange, faceRange;                        // numbers in Ranges
    final int firstGroup, firstFace;
    final int solidGroups, cutoutGroups, waterGroups, groups;       // in this order in the table
    final int solidFaces, cutoutFaces, waterFaces, faces;
    /** Only for translucent faces: where the face with this number in vanilla's mesh lies, counted from firstFace. */
    final int[] rowOf;

    // ---------- render thread, except where noted ----------
    long shown;                                             // number of the last kept list that names it
    long lastFrame;                                         // after this frame nobody reads the rows any more
    Placed next;                                            // it is in one list at a time: thrown away, still shown, or waiting for its last frame. The thread that throws it away writes this first
    boolean givenBack;

    /** Builder threads that are copying these rows right now, to bring translucent faces into a new order. Until they are done nobody gives the rows back. */
    private volatile int readers;
    private static final VarHandle READERS;
    static {
        try { READERS = MethodHandles.lookup().findVarHandle(Placed.class, "readers", int.class); } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    Placed(int groupRange, int faceRange, int firstGroup, int firstFace, int[] groupsPerLayer, int[] facesPerLayer, int[] rowOf) {
        this.groupRange = groupRange;
        this.faceRange = faceRange;
        this.firstGroup = firstGroup;
        this.firstFace = firstFace;
        solidGroups = groupsPerLayer[0];
        cutoutGroups = groupsPerLayer[1];
        waterGroups = groupsPerLayer[2];
        groups = solidGroups + cutoutGroups + waterGroups;
        solidFaces = facesPerLayer[0];
        cutoutFaces = facesPerLayer[1];
        waterFaces = facesPerLayer[2];
        faces = solidFaces + cutoutFaces + waterFaces;
        this.rowOf = rowOf;
    }

    void startReading() { READERS.getAndAdd(this, 1); }
    void stopReading() { READERS.getAndAdd(this, -1); }
    boolean isBeingRead() { return readers != 0; }
}
