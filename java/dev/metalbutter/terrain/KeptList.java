package dev.metalbutter.terrain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.NativeBuffer;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * The groups of vanilla's visible sections in vanilla's order: solid near to far, cutout near to far, translucent back to front. Render thread only.
 * It is written again only when something in it has changed, and then into other memory, because older frames may still read the old one.
 *
 * A new list: begin(), add() for each section near to far, end(). If only translucent faces were sorted anew: sorted(). After that use() in every frame.
 */
final class KeptList {
    /** The list lies in one of a few buffers. */
    private static final class Copy {
        final GpuBuffer buffer;
        final int capacity;
        final long cpu, gpu;
        long lastFrame;

        Copy(MemoryPart memory, int capacity) {
            this.capacity = capacity;
            buffer = memory.createBuffer("metalbutter terrain kept groups", RowTable.USAGE, capacity * 4L);
            cpu = ((NativeBuffer) buffer).contents();
            gpu = ((NativeBuffer) buffer).address();
        }
    }

    private final MemoryPart memory;
    private final ArrayList<Copy> copies = new ArrayList<>();
    private Copy now;

    // What the list names, near to far. `sections` are those behind `water`
    private Placed[] opaque = new Placed[1024], water = new Placed[256];
    private SectionGroups[] sections = new SectionGroups[256];
    private int opaqueCount, waterCount;
    // The same for the list that is being made
    private Placed[] nextOpaque = new Placed[1024], nextWater = new Placed[256];
    private SectionGroups[] nextSections = new SectionGroups[256];
    private int nextOpaqueCount, nextWaterCount;

    private long serial, opaqueSerial, waterSerial;         // lists are numbered, and each part remembers the number of the list for which it was written
    private int version;
    private int solidGroups, cutoutGroups, waterGroups, solidFaces, cutoutFaces, waterFaces;
    private Placed[] removed = new Placed[256];             // named by the list before this one, but not any more
    private int removedCount, removedGroups;

    KeptList(MemoryPart memory) { this.memory = memory; }

    // ---------- making a list ----------
    void begin() { nextOpaqueCount = nextWaterCount = 0; }

    /** The next section, seen from the camera. false = it has no groups although its mesh is open, so this list would lack something. */
    boolean add(SectionGroups s) {
        Placed o = s.opaque(), w = s.water();
        if (o == null || w == null) {
            if (!s.isClosed()) return false;
            if (o == null) o = Placed.NOTHING;              // closed by a builder while we look: the section is empty now
            if (w == null) w = Placed.NOTHING;
        }
        if (o.givenBack || w.givenBack) throw new IllegalStateException("a visible section names rows that were given back");
        if (o.groups > 0) {
            if (nextOpaqueCount == nextOpaque.length) nextOpaque = Arrays.copyOf(nextOpaque, nextOpaqueCount * 2);
            nextOpaque[nextOpaqueCount++] = o;
        }
        if (w.groups > 0) {                                 // the two arrays change places at different times, so their lengths can differ
            if (nextWaterCount == nextWater.length) nextWater = Arrays.copyOf(nextWater, nextWaterCount * 2);
            if (nextWaterCount == nextSections.length) nextSections = Arrays.copyOf(nextSections, nextWaterCount * 2);
            nextWater[nextWaterCount] = w;
            nextSections[nextWaterCount++] = s;
        }
        return true;
    }

    /** done: the last frame that the graphics chip has finished. Returns whether the list is another one than before. */
    boolean end(long done) {
        boolean newOpaque = differ(nextOpaque, nextOpaqueCount, opaque, opaqueCount), newWater = differ(nextWater, nextWaterCount, water, waterCount);
        if (newWater) {
            SectionGroups[] s = sections;
            sections = nextSections;
            nextSections = s;
        }
        boolean another = newOpaque || newWater || now == null;
        if (another) write(newOpaque, newWater, done);
        else removedCount = removedGroups = 0;
        return another;
    }

    /** Some translucent faces were sorted anew, nothing else has changed. */
    boolean sorted(long done) {
        if (nextWater.length < waterCount) nextWater = new Placed[water.length];
        boolean another = false;
        for (int i = 0; i < waterCount; i++) {
            Placed w = sections[i].water();
            if (w == null || w.groups == 0) w = water[i];   // closed: the next list will not have this section any more, until then its rows stay
            if (w.givenBack) throw new IllegalStateException("a visible section names translucent rows that were given back");
            nextWater[i] = w;
            another |= w != water[i];
        }
        nextWaterCount = waterCount;
        if (another) write(false, true, done);
        else removedCount = removedGroups = 0;
        return another;
    }

    private static boolean differ(Placed[] a, int n, Placed[] b, int m) {
        if (n != m) return true;
        for (int i = 0; i < n; i++) if (a[i] != b[i]) return true;
        return false;
    }

    private void write(boolean newOpaque, boolean newWater, long done) {
        serial++;
        version++;
        removedCount = removedGroups = 0;
        int opaqueGroups = solidGroups + cutoutGroups;      // of the old list
        if (newOpaque) {
            solidGroups = cutoutGroups = solidFaces = cutoutFaces = 0;
            for (int i = 0; i < nextOpaqueCount; i++) {
                Placed p = nextOpaque[i];
                p.shown = serial;
                solidGroups += p.solidGroups;
                cutoutGroups += p.cutoutGroups;
                solidFaces += p.solidFaces;
                cutoutFaces += p.cutoutFaces;
            }
            findRemoved(opaque, opaqueCount);
            Placed[] old = opaque;
            opaque = nextOpaque;
            opaqueCount = nextOpaqueCount;
            nextOpaque = old;
            opaqueSerial = serial;
        }
        if (newWater) {
            waterGroups = waterFaces = 0;
            for (int i = 0; i < nextWaterCount; i++) {
                Placed p = nextWater[i];
                p.shown = serial;
                waterGroups += p.waterGroups;
                waterFaces += p.waterFaces;
            }
            findRemoved(water, waterCount);
            Placed[] old = water;
            water = nextWater;
            waterCount = nextWaterCount;
            nextWater = old;
            waterSerial = serial;
        }

        Copy to = copy(solidGroups + cutoutGroups + waterGroups, done);
        long at = to.cpu;
        if (newOpaque || now == null) {
            for (int i = 0; i < opaqueCount; i++) at = numbers(at, opaque[i].firstGroup, opaque[i].solidGroups);
            for (int i = 0; i < opaqueCount; i++) at = numbers(at, opaque[i].firstGroup + opaque[i].solidGroups, opaque[i].cutoutGroups);
        } else {
            Mem.copy(now.cpu, at, opaqueGroups * 4L);
            at += opaqueGroups * 4L;
        }
        for (int i = waterCount - 1; i >= 0; i--) at = numbers(at, water[i].firstGroup, water[i].waterGroups);
        now = to;
    }

    private void findRemoved(Placed[] old, int count) {
        for (int i = 0; i < count; i++) if (old[i].shown != serial) {
            if (removedCount == removed.length) removed = Arrays.copyOf(removed, removedCount * 2);
            removed[removedCount++] = old[i];
            removedGroups += old[i].groups;
        }
    }

    /** Writes first, first + 1, first + 2 ... Two numbers at a time. */
    private static long numbers(long at, int first, int count) {
        int i = 0;
        for (; i + 1 < count; i += 2, at += 8) Mem.putLong(at, first + i & 0xFFFFFFFFL | (long) (first + i + 1) << 32);
        if (i < count) {
            Mem.putInt(at, first + i);
            at += 4;
        }
        return at;
    }

    /** Memory that no frame reads any more. */
    private Copy copy(int numbers, long done) {
        for (int i = copies.size() - 1; i >= 0; i--) {
            Copy c = copies.get(i);
            if (c == now || c.lastFrame > done) continue;
            if (c.capacity >= numbers) return c;
            copies.remove(i);
            c.buffer.close();
        }
        Copy c = new Copy(memory, Math.max(1 << 14, numbers + numbers / 2 + 1023 & -1024));
        copies.add(c);
        return c;
    }

    // ---------- using it ----------
    /** The frame that is being recorded reads the list. */
    void use(long frame) { now.lastFrame = frame; }
    long address() { return now.gpu; }
    /** For tests. */
    long cpuAddress() { return now.cpu; }

    /** Does the last list name these rows? */
    boolean names(Placed p) { return p.shown != 0 && p.shown == (p.waterGroups > 0 ? waterSerial : opaqueSerial); }
    long serial() { return serial; }
    /** Another number after each change. */
    int version() { return version; }
    int solidGroups() { return solidGroups; }
    int cutoutGroups() { return cutoutGroups; }
    int waterGroups() { return waterGroups; }
    int solidFaces() { return solidFaces; }
    int cutoutFaces() { return cutoutFaces; }
    int waterFaces() { return waterFaces; }

    /** Groups that the list before the last end() or sorted() named and this one does not. */
    int removedGroups() { return removedGroups; }
    void writeRemoved(long at) { for (int i = 0; i < removedCount; i++) at = numbers(at, removed[i].firstGroup, removed[i].groups); }

    void close() {
        for (Copy c : copies) c.buffer.close();
        copies.clear();
        now = null;
    }
}
