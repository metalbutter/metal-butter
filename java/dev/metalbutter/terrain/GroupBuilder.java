package dev.metalbutter.terrain;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Mem;
import java.lang.foreign.Arena;
import java.util.Arrays;

/**
 * Turns the faces of one section into groups of up to 64. One builder per thread, used again and again.
 *
 * Solid and cutout faces are sorted by the direction they look into and then along a curve through the blocks of the section, so that a group is a small patch that looks one way.
 * Faces of the same block and direction keep vanilla's order, because of two faces at the same place the later one is seen. Translucent faces keep the order of vanilla's sorted index buffer.
 *
 * Vanilla's mesh per layer: faces x 32 bytes, then shapes x 128 bytes. A face: bytes 0 to 2 position, 4 unused, 5 to 7 tint, 8 to 11 brightness, 12 to 19 light, 20 to 23 number of its shape.
 * Bytes 4 and 24 to 31 are garbage. They are never compared, and byte 4 becomes 0 here.
 */
final class GroupBuilder {
    static final int FACE = 32, SHAPE = 128;                // bytes in vanilla's mesh
    private static final int MIXED = 0;
    private static final float[] PLACE = new float[256];    // vanilla's bytes in blocks
    static final short[] CURVE = new short[4096];           // block of the section, x | y << 4 | z << 8 -> its place on the curve
    private static final int[] CELL = new int[256];         // byte of a position -> block, 0 to 15
    static {
        for (int b = 0; b < 256; b++) {
            PLACE[b] = (b - 7) / 15f;
            CELL[b] = Math.min(b / 15, 15);                 // block 0 starts at byte 7, and models may lie up to half a block beside their block
        }
        for (int c = 0; c < 4096; c++) for (int bit = 0; bit < 4; bit++) for (int a = 0; a < 3; a++) CURVE[c] |= (short) ((c >> a * 4 + bit & 1) << bit * 3 + a);
    }

    /**
     * Fabric API brings its own shader for the blocks. With it a mod can use more of a face than vanilla does: a colour for each corner (bytes 20 to 23 of the corner) and how much one can look through the face (byte 4).
     * All blocks of the game have white and 255 there. Without Fabric API these bytes are garbage.
     */
    static volatile boolean fabricColours;

    private static void onlyVanilla(long mesh, int faces, int shapes) {
        int all = -1;
        for (long at = mesh, end = mesh + (long) faces * FACE; at < end; at += FACE) all &= Mem.getInt(at + 4) | ~255;
        for (long at = mesh + (long) faces * FACE, end = at + (long) shapes * SHAPE; at < end; at += 32) all &= Mem.getInt(at + 20);
        if (all != -1) throw new IllegalStateException("a mod has coloured its blocks in a way of Fabric API that our tables have no room for");
    }

    // ---------- the result ----------
    int groups, faces;
    final int[] layerGroups = new int[3], layerFaces = new int[3];

    // Rows in the shape of the tables, outside the Java heap. Face numbers inside the groups count from the section's first face until finish()
    private Arena groupMemory, faceMemory;
    private long groupRows, boxRows, faceRows, lightRows;
    private int groupRoom, faceRoom;
    // Translucent faces before they are in order
    private Arena looseMemory;
    private long looseFaces, looseLights;
    private int looseRoom;

    private final int[] work = new int[ShapeTable.NUMBERS];
    private int[] shapeRow = new int[256], shapeKey = new int[256];
    private float[] shapeBox = new float[256 * 6];
    private int[] keys = new int[1024], order = new int[1024], other = new int[1024];
    private final int[] low = new int[256], high = new int[256];
    private final float[] box = new float[6], one = new float[6];

    void begin() {
        groups = faces = 0;
        Arrays.fill(layerGroups, 0);
        Arrays.fill(layerFaces, 0);
    }

    /** Solid or cutout. mesh: address of the layer's bytes. */
    void opaque(ShapeTable shapes, int layer, long mesh, int count, int shapeCount) {
        if (count <= 0) return;
        if (fabricColours) onlyVanilla(mesh, count, shapeCount);
        lookUp(shapes, mesh + (long) count * FACE, shapeCount);
        roomForFaces(count);
        if (keys.length < count) {
            int n = Math.max(count, keys.length * 2);
            keys = new int[n];
            order = new int[n];
            other = new int[n];
        }
        // Sort by direction, then along the curve: 15 bits in two rounds
        Arrays.fill(low, 0);
        Arrays.fill(high, 0);
        for (int f = 0; f < count; f++) {
            long at = mesh + (long) f * FACE;
            int p = Mem.getInt(at), key = shapeKey[shape(at, shapeCount)] | CURVE[CELL[p & 255] | CELL[p >>> 8 & 255] << 4 | CELL[p >>> 16 & 255] << 8];
            keys[f] = key;
            low[key & 255]++;
            high[key >>> 8]++;
        }
        for (int i = 0, a = 0, b = 0; i < 256; i++) {
            int n = low[i], m = high[i];
            low[i] = a;
            high[i] = b;
            a += n;
            b += m;
        }
        for (int f = 0; f < count; f++) other[low[keys[f] & 255]++] = f;
        for (int k = 0; k < count; k++) {
            int f = other[k];
            order[high[keys[f] >>> 8]++] = f;
        }

        int before = groups;
        for (int from = 0; from < count; ) {
            int facing = keys[order[from]] >>> 12, to = Math.min(from + Abi.GROUP_FACES, count);
            if (keys[order[to - 1]] >>> 12 != facing) {
                to = from + 1;
                while (keys[order[to]] >>> 12 == facing) to++;
            }
            openBox();
            for (int k = from; k < to; k++) {
                long at = mesh + (long) order[k] * FACE;
                int p = Mem.getInt(at), s = Mem.getInt(at + 20);
                face(faces + k, p, shapeRow[s], Mem.getLong(at + 4) & ~255L, Mem.getLong(at + 12));
                around(p, shapeBox, s * 6);
            }
            group(layer, facing, faces + from, to - from);
            from = to;
        }
        faces += count;
        layerFaces[layer] += count;
        layerGroups[layer] += groups - before;
    }

    /** Translucent faces of a new mesh. indices: vanilla's sorted index buffer, indexBytes long, or 0 if it has none. Returns Placed.rowOf. */
    int[] translucent(ShapeTable shapes, long mesh, int count, int shapeCount, long indices, long indexBytes) {
        if (count <= 0) return null;
        if (fabricColours) onlyVanilla(mesh, count, shapeCount);
        lookUp(shapes, mesh + (long) count * FACE, shapeCount);
        roomForLoose(count);
        for (int f = 0; f < count; f++) {
            long at = mesh + (long) f * FACE;
            loose(f, Mem.getInt(at), shapeRow[shape(at, shapeCount)], Mem.getLong(at + 4) & ~255L, Mem.getLong(at + 12));
        }
        return inOrder(shapes, count, null, indices, indexBytes);
    }

    /** The same faces in a new order. They come out of the tables again, so nothing has to be kept in the Java heap. Returns Placed.rowOf. */
    int[] translucent(ShapeTable shapes, RowTable table, Placed old, long indices, long indexBytes) {
        roomForLoose(old.faces);
        table.read(old.firstFace, old.faces, looseFaces, looseLights);
        return inOrder(shapes, old.faces, old.rowOf, indices, indexBytes);
    }

    /** Everything as it is, for a section that vanilla has moved to another place. */
    void again(RowTable groupTable, RowTable faceTable, Placed old) {
        begin();
        roomForGroups(old.groups);
        roomForFaces(old.faces);
        groupTable.read(old.firstGroup, old.groups, groupRows, boxRows);
        faceTable.read(old.firstFace, old.faces, faceRows, lightRows);
        for (int g = 0; g < old.groups; g++) {
            long first = groupRows + (long) g * Abi.Group.SIZE + Abi.Group.FIRST;
            Mem.putInt(first, Mem.getInt(first) - old.firstFace);
        }
        groups = old.groups;
        faces = old.faces;
        layerGroups[0] = old.solidGroups;
        layerGroups[1] = old.cutoutGroups;
        layerGroups[2] = old.waterGroups;
        layerFaces[0] = old.solidFaces;
        layerFaces[1] = old.cutoutFaces;
        layerFaces[2] = old.waterFaces;
    }

    /** Writes what is the same for all groups. After this the rows are ready to be copied into the tables. */
    void finish(int x, int y, int z, int section, int firstFace) {
        for (int g = 0; g < groups; g++) {
            long at = groupRows + (long) g * Abi.Group.SIZE;
            Mem.putInt(at + Abi.Group.ORIGIN, x);
            Mem.putInt(at + Abi.Group.ORIGIN + 4, y);
            Mem.putInt(at + Abi.Group.ORIGIN + 8, z);
            Mem.putInt(at + Abi.Group.FIRST, Mem.getInt(at + Abi.Group.FIRST) + firstFace);
            Mem.putInt(at + Abi.Group.SECTION, section);
        }
    }

    long groupRows() { return groupRows; }
    long boxRows() { return boxRows; }
    long faceRows() { return faceRows; }
    long lightRows() { return lightRows; }

    // ---------- parts ----------
    private int[] inOrder(ShapeTable shapes, int count, int[] oldRowOf, long indices, long indexBytes) {
        int stride = indices == 0 ? 0 : (int) (indexBytes / count);
        if (indices != 0 && (stride != 12 && stride != 24 || (long) stride * count != indexBytes)) throw new IllegalStateException(indexBytes + " bytes of indices for " + count + " translucent faces");
        roomForFaces(count);
        int[] rowOf = new int[count];
        Arrays.fill(rowOf, -1);
        int before = groups;
        for (int from = 0; from < count; from += Abi.GROUP_FACES) {
            int to = Math.min(from + Abi.GROUP_FACES, count), facing = -1;
            openBox();
            for (int k = from; k < to; k++) {
                int corner = stride == 0 ? k * 4 : stride == 12 ? Mem.getInt(indices + k * 12L) & 0xFFFF : Mem.getInt(indices + k * 24L), f = corner >>> 2;       // six indices per face: 4f, 4f + 1, 4f + 2, 4f + 2, 4f + 3, 4f
                if ((corner & 3) != 0 || f >= count || rowOf[f] >= 0) throw new IllegalStateException("translucent face " + k + " of " + count + " starts with corner " + corner);
                rowOf[f] = faces + k;
                int row = oldRowOf == null ? f : oldRowOf[f];
                long at = looseFaces + (long) row * Abi.Face.SIZE, light = looseLights + (long) row * Abi.FaceLight.SIZE;
                int p = Mem.getInt(at), s = Mem.getInt(at + 4), way = shapes.facing(s);
                face(faces + k, p, s, Mem.getLong(light), Mem.getLong(light + 8));
                shapes.box(s, one, 0);
                around(p, one, 0);
                facing = facing < 0 || facing == way ? way : MIXED;
            }
            group(Abi.LAYER_TRANSLUCENT, facing, faces + from, to - from);
        }
        faces += count;
        layerFaces[Abi.LAYER_TRANSLUCENT] += count;
        layerGroups[Abi.LAYER_TRANSLUCENT] += groups - before;
        return rowOf;
    }

    /** Finds the layer's shapes in the table of the whole world. */
    private void lookUp(ShapeTable shapes, long first, int count) {
        if (shapeRow.length < count) {
            int n = Math.max(count, shapeRow.length * 2);
            shapeRow = new int[n];
            shapeKey = new int[n];
            shapeBox = new float[n * 6];
        }
        for (int s = 0; s < count; s++) {
            int row = shapes.find(first + (long) s * SHAPE, work);
            shapeRow[s] = row;
            shapeKey[s] = shapes.facing(row) << 12;
            shapes.box(row, shapeBox, s * 6);
        }
    }

    private static int shape(long face, int count) {
        int s = Mem.getInt(face + 20);
        if (s < 0 || s >= count) throw new IllegalStateException("a face names shape " + s + " of " + count);
        return s;
    }

    private void face(int row, int position, int shape, long tintAndShade, long light) {
        Mem.putLong(faceRows + (long) row * Abi.Face.SIZE, position & 0xFFFFFFFFL | (long) shape << 32);
        long at = lightRows + (long) row * Abi.FaceLight.SIZE;
        Mem.putLong(at, tintAndShade);
        Mem.putLong(at + 8, light);
    }

    private void loose(int row, int position, int shape, long tintAndShade, long light) {
        Mem.putLong(looseFaces + (long) row * Abi.Face.SIZE, position & 0xFFFFFFFFL | (long) shape << 32);
        long at = looseLights + (long) row * Abi.FaceLight.SIZE;
        Mem.putLong(at, tintAndShade);
        Mem.putLong(at + 8, light);
    }

    private void openBox() {
        box[0] = box[1] = box[2] = Float.POSITIVE_INFINITY;
        box[3] = box[4] = box[5] = Float.NEGATIVE_INFINITY;
    }

    /** Makes the box as big as the face needs. Adding rounds the same way for all numbers, so lowest corner + place is the lowest of all corners + place. */
    private void around(int position, float[] shape, int at) {
        float x = PLACE[position & 255], y = PLACE[position >>> 8 & 255], z = PLACE[position >>> 16 & 255];
        float[] b = box;
        b[0] = Math.min(b[0], x + shape[at]);
        b[1] = Math.min(b[1], y + shape[at + 1]);
        b[2] = Math.min(b[2], z + shape[at + 2]);
        b[3] = Math.max(b[3], x + shape[at + 3]);
        b[4] = Math.max(b[4], y + shape[at + 4]);
        b[5] = Math.max(b[5], z + shape[at + 5]);
    }

    private void group(int layer, int facing, int first, int count) {
        roomForGroups(groups + 1);
        long at = groupRows + (long) groups * Abi.Group.SIZE;
        Mem.putInt(at + Abi.Group.FIRST, first);
        Mem.putInt(at + Abi.Group.INFO, count | layer << Abi.GROUP_LAYER_SHIFT | facing << Abi.GROUP_FACING_SHIFT);
        Mem.putLong(at + Abi.Group.SPARE, 0);
        at = boxRows + (long) groups * Abi.GroupBox.SIZE;
        for (int a = 0; a < 3; a++) {
            Mem.putFloat(at + Abi.GroupBox.LOW + a * 4, box[a]);
            Mem.putFloat(at + Abi.GroupBox.HIGH + a * 4, box[3 + a]);
        }
        Mem.putLong(at + Abi.GroupBox.SPARE, 0);
        groups++;
    }

    // ---------- room ----------
    private void roomForGroups(int n) {
        if (n <= groupRoom) return;
        int room = Math.max(n, Math.max(256, groupRoom * 2));
        Arena arena = Arena.ofAuto();                       // freed by the garbage collector, together with this builder's thread
        long to = arena.allocate((long) room * (Abi.Group.SIZE + Abi.GroupBox.SIZE), 128).address(), second = to + (long) room * Abi.Group.SIZE;
        if (groups > 0) {
            Mem.copy(groupRows, to, (long) groups * Abi.Group.SIZE);
            Mem.copy(boxRows, second, (long) groups * Abi.GroupBox.SIZE);
        }
        groupMemory = arena;
        groupRows = to;
        boxRows = second;
        groupRoom = room;
    }

    /** For this many more faces. */
    private void roomForFaces(int more) {
        int n = faces + more;
        if (n <= faceRoom) return;
        int room = Math.max(n, Math.max(4096, faceRoom * 2));
        Arena arena = Arena.ofAuto();
        long to = arena.allocate((long) room * (Abi.Face.SIZE + Abi.FaceLight.SIZE), 128).address(), second = to + (long) room * Abi.Face.SIZE;
        if (faces > 0) {
            Mem.copy(faceRows, to, (long) faces * Abi.Face.SIZE);
            Mem.copy(lightRows, second, (long) faces * Abi.FaceLight.SIZE);
        }
        faceMemory = arena;
        faceRows = to;
        lightRows = second;
        faceRoom = room;
    }

    private void roomForLoose(int n) {
        if (n <= looseRoom) return;
        int room = Math.max(n, Math.max(1024, looseRoom * 2));
        looseMemory = Arena.ofAuto();
        looseFaces = looseMemory.allocate((long) room * (Abi.Face.SIZE + Abi.FaceLight.SIZE), 128).address();
        looseLights = looseFaces + (long) room * Abi.Face.SIZE;
        looseRoom = room;
    }
}
