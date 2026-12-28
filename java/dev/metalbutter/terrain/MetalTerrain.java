package dev.metalbutter.terrain;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.FrameMemory;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MemoryPart;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.NativeBuffer;
import dev.metalbutter.core.Part;
import dev.metalbutter.core.Records;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Switches;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

/**
 * Keeps the GPU's tables of block faces up to date with vanilla's chunk sections, and hands them to the shaders once per frame.
 *
 * Vanilla stays the master: it decides which sections exist, which mesh each one shows and which ones are visible. The hooks only turn finished meshes into groups and note that something has changed.
 * The list for the frame is always made from what vanilla itself says at that moment, never from what the hooks have told us, so a missed hook cannot leave a wrong picture behind.
 *
 * If anything goes wrong, that is logged once and vanilla draws the terrain until it builds all sections anew: in another world or dimension, after a reload, with another render distance.
 * Then a new object with empty tables takes over, see allSectionsNew(). MetalButter keeps the first one and does not need to know.
 */
public final class MetalTerrain implements Part {
    private static volatile MetalTerrain running;           // null = switched off or closed
    private static final ThreadLocal<GroupBuilder> BUILDER = ThreadLocal.withInitial(GroupBuilder::new);

    /** Everything that needs vanilla's classes, so that they are loaded with the first world and not with the window. */
    private static final class Vanilla {
        static final EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> NO_DRAWS = new EnumMap<>(ChunkSectionLayer.class);
        static {
            for (ChunkSectionLayer l : ChunkSectionLayer.values()) NO_DRAWS.put(l, List.of());
            if (NO_DRAWS.size() != 3 || ChunkSectionLayer.SOLID.ordinal() != Abi.LAYER_SOLID || ChunkSectionLayer.CUTOUT.ordinal() != Abi.LAYER_CUTOUT || ChunkSectionLayer.TRANSLUCENT.ordinal() != Abi.LAYER_TRANSLUCENT)
                throw new IllegalStateException("this Minecraft has other terrain layers: " + NO_DRAWS.keySet());
        }
    }

    private final MemoryPart memory;
    private final Tables tables;
    private final KeptList kept;
    private final SectionTimes times;

    // Raised by any thread after it has changed something, taken back by the render thread before it looks
    private volatile boolean changed = true, sorted;
    private volatile boolean broken;
    // Render thread only
    private boolean released, incompleteTold, otherShader;
    private long preparedFrame;
    private int textures;                                   // counts the changes of the block textures

    private final LongAdder built, builtNanos, resorted;

    public MetalTerrain() { this(null); }

    /** before: the one that has given up, or null at the start of the game. */
    private MetalTerrain(MetalTerrain before) {
        boolean on = Switches.TERRAIN > 0;
        memory = on ? MetalButter.memory() : null;
        tables = on ? new Tables(memory) : null;
        kept = on ? new KeptList(memory) : null;
        times = on ? new SectionTimes(memory, Util.getMillis()) : null;
        built = before == null ? new LongAdder() : before.built;
        builtNanos = before == null ? new LongAdder() : before.builtNanos;
        resorted = before == null ? new LongAdder() : before.resorted;
        if (before != null) {
            otherShader = before.otherShader;
            incompleteTold = before.incompleteTold;
            preparedFrame = before.preparedFrame;
            textures = before.textures + before.kept.version() + 1;        // the version in the frame's struct goes on, so that the graphics chip never takes a new list for an old one
        }
        running = on ? this : null;
    }

    public static boolean on() { return Switches.TERRAIN > 0 && MetalButter.running(); }
    private static MetalTerrain working() {
        MetalTerrain t = running;
        return t == null || t.broken ? null : t;
    }

    private void giveUp(String what, Throwable why) {
        if (broken || running != this) return;              // told already, or the game is ending
        broken = true;
        Log.LOGGER.error("Metal Butter: {}. Minecraft draws the terrain itself until another world or a reload (F3 + A).", what, why);
    }

    /** Render thread. Vanilla has thrown away all sections and builds every one of them anew. If we had given up, we try again: what went wrong may have been one block of the old world, or memory that was full. */
    public static void allSectionsNew() {
        MetalTerrain t = running;
        if (t == null || !t.broken) return;
        if (!t.released) t.release();
        Shared.forgetTerrainMissing();
        try {
            new MetalTerrain(t);
            Log.LOGGER.info("Metal Butter: draws the terrain again");
        } catch (RuntimeException | Error e) {
            Log.LOGGER.warn("Metal Butter: cannot draw the terrain again yet", e);
        }
    }

    // ---------- chunk builder threads, sometimes the render thread ----------
    /** A section has been built. Its bytes are still in vanilla's memory. */
    public static void meshBuilt(CompiledSectionMesh mesh, SectionCompiler.Results results) {
        if (working() == null || results.renderedLayers.isEmpty()) return;
        SectionGroups g = new SectionGroups();
        g.results = results;
        ((SectionGroups.Holder) mesh).metalbutter$groups(g);
    }

    /** Vanilla is about to copy a mesh into its big buffers. The first call for a new mesh comes before the render thread can see it, while the bytes of all layers are still there: now the groups are made. */
    public static void meshWritten(RenderSection section, CompiledSectionMesh mesh) {
        MetalTerrain t = working();
        SectionGroups g = t == null ? null : ((SectionGroups.Holder) mesh).metalbutter$groups();
        if (g == null || g.results == null) return;
        SectionCompiler.Results results = g.results;
        g.results = null;
        try {
            long start = System.nanoTime();
            BlockPos o = section.getRenderOrigin();
            t.build(g, results, o.getX(), o.getY(), o.getZ(), section.index);
            t.builtNanos.add(System.nanoTime() - start);
            t.built.increment();
        } catch (RuntimeException | Error e) {
            t.giveUp("a section could not be turned into groups", e);
        }
    }

    private void build(SectionGroups g, SectionCompiler.Results results, int x, int y, int z, int section) {
        GroupBuilder b = BUILDER.get();
        b.begin();
        layer(b, results, ChunkSectionLayer.SOLID, Abi.LAYER_SOLID);
        layer(b, results, ChunkSectionLayer.CUTOUT, Abi.LAYER_CUTOUT);
        Placed opaque = tables.place(b, x, y, z, section, null);
        b.begin();
        int[] rowOf = layer(b, results, ChunkSectionLayer.TRANSLUCENT, Abi.LAYER_TRANSLUCENT);
        g.place(tables, opaque, tables.place(b, x, y, z, section, rowOf), x, y, z, section);
    }

    private int[] layer(GroupBuilder b, SectionCompiler.Results results, ChunkSectionLayer layer, int number) {
        MeshData mesh = results.renderedLayers.get(layer);
        if (mesh == null) return null;
        ByteBuffer bytes = mesh.vertexBuffer(), indices = mesh.indexBuffer();
        int faces = mesh.drawState().indexCount() / 6, shapes = (bytes.remaining() - faces * GroupBuilder.FACE) / GroupBuilder.SHAPE;
        if (shapes < 0 || faces * GroupBuilder.FACE + shapes * GroupBuilder.SHAPE != bytes.remaining()) throw new IllegalStateException(bytes.remaining() + " bytes for " + faces + " faces in layer " + layer);
        long at = MemoryUtil.memAddress(bytes);
        if (number == Abi.LAYER_TRANSLUCENT) return b.translucent(tables.shapes, at, faces, shapes, indices == null ? 0 : MemoryUtil.memAddress(indices), indices == null ? 0 : indices.remaining());
        if (indices != null) throw new IllegalStateException("layer " + layer + " has an order of its own");
        b.opaque(tables.shapes, number, at, faces, shapes);
        return null;
    }

    /** Vanilla has copied a new order of the translucent faces of an open mesh into its buffers. indices: 6 per face. */
    public static void meshSorted(CompiledSectionMesh mesh, ByteBuffer indices) {
        MetalTerrain t = working();
        SectionGroups g = t == null ? null : ((SectionGroups.Holder) mesh).metalbutter$groups();
        if (g == null || !g.isIn(t.tables)) return;
        try {
            if (g.sort(t.tables, BUILDER.get(), MemoryUtil.memAddress(indices), indices.remaining())) {
                t.sorted = true;
                t.resorted.increment();
            }
        } catch (RuntimeException | Error e) {
            t.giveUp("translucent faces could not be sorted", e);
        }
    }

    /** Nobody shows this mesh any more. Its rows are given back when no frame reads them any more. */
    public static void meshClosed(CompiledSectionMesh mesh) {
        MetalTerrain t = working();
        SectionGroups g = t == null ? null : ((SectionGroups.Holder) mesh).metalbutter$groups();
        if (g == null) return;
        g.results = null;
        if (g.close(t.tables)) t.changed = true;
    }

    /**
     * Render thread. The block textures have got new pictures: water, lava, seagrass, fire. Some of them have holes, and through a new hole other faces can be seen.
     * So the lists of a still camera must not live longer than these pictures. Vanilla changes them once per tick, all frames in between still share one list.
     */
    public static void texturesChanged() {
        MetalTerrain t = running;
        if (t != null) t.textures++;
    }

    /** A section shows another mesh, or vanilla has a new list of visible sections. Any thread, after the change. */
    public static void somethingChanged() {
        MetalTerrain t = running;
        if (t != null) t.changed = true;
    }

    // ---------- render thread ----------
    private static final Pattern INCLUDE = Pattern.compile("#include <minecraft:([^>]+)>"), COMMENT = Pattern.compile("//.*|/\\*(?s:.*?)\\*/"), FUNCTION = Pattern.compile("(?m)^ ?\\w+ (\\w+) ?\\([^)]*\\)\\s*\\{");

    /**
     * The game has loaded its shaders. Our own vertex function does exactly what vanilla's core/terrain.vsh does, so it may only take the place of that one.
     * If a resource pack or a mod brings another one, or changes something that it includes, only vanilla's way of drawing shows what is wanted. The pixel shader may be another one, we use it as it is.
     * Fabric API always brings its own copy. It draws vanilla's blocks like vanilla, so it counts as vanilla's. The one thing it can do more is in GroupBuilder.fabricColours.
     */
    public static void shadersLoaded(ResourceProvider files, ResourceProvider vanilla) {
        MetalTerrain t = running;
        if (t == null) return;
        boolean other;
        try {
            GroupBuilder.fabricColours = files.getResource(Identifier.withDefaultNamespace("shaders/core/terrain.vsh")).filter(MetalTerrain::fromFabric).isPresent();
            other = !vertexShader(files).equals(vertexShader(id -> files.getResource(id).filter(MetalTerrain::fromFabric).or(() -> vanilla.getResource(id))));
        } catch (IOException | RuntimeException e) {
            other = true;
        }
        if (other && !t.otherShader) Log.LOGGER.warn("Metal Butter: a resource pack or a mod has changed the shader of the terrain. Minecraft draws the terrain itself as long as it is there. That is slower.");
        t.otherShader = other;
    }

    private static boolean fromFabric(Resource r) { return r.source() != null && r.sourcePackId().equals("fabric-renderer-api-v1"); }

    /** The text of the vertex shader with everything it includes, but without comments and without the functions that it never calls. Packs like to change those of the fog, and only the pixel shader needs them. */
    private static String vertexShader(ResourceProvider files) throws IOException {
        String text = file(files, "core/terrain.vsh");
        int includes = 0;
        for (Matcher m = INCLUDE.matcher(text); m.find(); m = INCLUDE.matcher(text)) {
            if (++includes > 100) throw new IllegalStateException("files that include each other");
            text = text.substring(0, m.start()) + file(files, "include/" + m.group(1)) + text.substring(m.end());
        }
        text = COMMENT.matcher(text).replaceAll("").replaceAll("[ \t\r]+", " ").replaceAll(" ?\n[ \n]*", "\n");
        for (Matcher m = FUNCTION.matcher(text); m.find(); ) {
            if (m.group(1).equals("main") || Pattern.compile("\\b" + m.group(1) + "\\b").matcher(text).results().count() > 1) continue;
            int end = m.end();
            for (int open = 1; open > 0; end++) open += text.charAt(end) == '{' ? 1 : text.charAt(end) == '}' ? -1 : 0;
            text = text.substring(0, m.start()) + text.substring(end);
            m = FUNCTION.matcher(text);
        }
        return text.replaceAll("\n+", "\n");
    }
    private static String file(ResourceProvider files, String name) throws IOException { return files.getResourceOrThrow(Identifier.withDefaultNamespace("shaders/" + name)).readAllAsString(); }

    /**
     * The frame's terrain. null = vanilla shall prepare its own draws. visible: vanilla's list, near to far. fog: the uniform block that vanilla will use for the terrain.
     * translucentInOrder: false with improved transparency, which draws translucent faces several times in its own way.
     */
    public static ChunkSectionsToRender prepare(Matrix4fc modelView, boolean translucentInOrder, LevelRenderState level, OptionsRenderState options, TextureManager textures, ObjectArrayList<RenderSection> visible, GpuBufferSlice fog) {
        MetalTerrain t = working();
        if (t == null) return null;
        CameraRenderState camera = level.cameraRenderState;
        if (t.otherShader || !translucentInOrder || level.renderWireframeTerrain || camera.isPanoramicMode || camera.isFrustumCaptured) return null;
        long frame = Shared.frameRecording();
        if (frame == t.preparedFrame) return null;          // a second world in the same frame: the lists on the graphics chip exist only once
        try {
            if (Shared.terrainMissing()) throw new IllegalStateException("the last frame had no blocks, see the line above");
            if (fog == null) throw new IllegalStateException("the hook at the start of LevelRenderer.render has not run");
            if (!t.update(visible)) return null;
            GpuTextureView atlas = textures.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView();
            GpuBufferSlice transform = RenderSystem.getDynamicUniforms().writeTerrainTransform(modelView, atlas.getWidth(0), atlas.getHeight(0));
            FogData f = camera.fogData;
            ChunkSectionsToRender.DrawIndirect draws = new ChunkSectionsToRender.DrawIndirect(transform, Vanilla.NO_DRAWS, 0, null);
            TerrainCarrier carrier = (TerrainCarrier) (Object) draws;
            FrameMemory m = t.memory.frameMemory();
            long at = t.record(m, MetalButter.encoder().records(), RenderSystem.getProjectionMatrixBuffer(), RenderSystem.getGlobalSettingsUniform(), transform, fog,
                Util.getMillis(), Util.toMillis(options.chunkSectionFadeInTime), Math.min(f.environmentalStart, f.renderDistanceStart));
            carrier.metalbutter$carry(at, m.gpu());
            t.kept.use(frame);
            t.preparedFrame = frame;
            return draws;
        } catch (RuntimeException | Error e) {
            t.giveUp("the terrain of a frame could not be prepared", e);
            return null;
        }
    }

    private boolean another;                                // the list of this frame is not the one of the last frame

    /** Brings the kept list up to date. false = a visible section has no groups. */
    private boolean update(ObjectArrayList<RenderSection> visible) {
        long done = Shared.frameDone();
        another = false;
        if (changed) {
            changed = sorted = false;                       // first take the flags back, then look: what changes meanwhile raises them again
            if (!look(visible)) {
                changed = true;
                if (!incompleteTold) Log.LOGGER.warn("Metal Butter: a visible section has no groups. Minecraft draws the terrain itself until all have some.");
                incompleteTold = true;
                return false;
            }
            another = kept.end(done);
        } else if (sorted) {
            sorted = false;
            another = kept.sorted(done);
        }
        return true;
    }

    private boolean look(ObjectArrayList<RenderSection> visible) {
        kept.begin();
        Object[] sections = visible.elements();
        for (int i = 0, n = visible.size(); i < n; i++) {
            RenderSection s = (RenderSection) sections[i];
            SectionMesh mesh = s.getSectionMesh();
            if (!(mesh instanceof SectionGroups.Holder holder)) continue;               // not built yet, or empty
            SectionGroups g = holder.metalbutter$groups();
            if (g == null || !g.isIn(tables)) {
                if (mesh.hasRenderableLayers()) return false;
                continue;                                   // only block entities
            }
            BlockPos o = s.getRenderOrigin();
            if (!g.isAt(o.getX(), o.getY(), o.getZ(), s.index) && g.isPlaced()) g.move(tables, BUILDER.get(), o.getX(), o.getY(), o.getZ(), s.index);
            if (!kept.add(g)) return false;
            times.set(s.index, ((SectionTimes.Clock) s).metalbutter$uploadedTime());
        }
        return true;
    }

    /** Writes the frame's struct and records everything that has to happen before the main pass. Returns the struct's address, FrameMemory.gpu() is its other address. */
    long record(FrameMemory m, Records records, GpuBufferSlice projection, GpuBuffer globals, GpuBufferSlice transform, GpuBufferSlice fog, long now, long fade, float fogStart) {
        times.copyChanges(records, m);
        long projectionAt = uniform(m, projection.buffer(), projection.offset(), projection.length()), globalsAt = uniform(m, globals, 0, globals.size());
        long transformAt = uniform(m, transform.buffer(), transform.offset(), transform.length()), fogAt = uniform(m, fog.buffer(), fog.offset(), fog.length()), removedAt = kept.address();
        int removed = another ? kept.removedGroups() : 0;
        if (removed > 0) {
            m.reserve(removed * 4L, 16);
            kept.writeRemoved(m.cpu());
            removedAt = m.gpu();
        }
        m.reserve(Abi.TerrainFrame.SIZE, 256);
        long f = m.cpu();
        Mem.zero(f, Abi.TerrainFrame.SIZE);
        Mem.putLong(f + Abi.TerrainFrame.PROJECTION, projectionAt);
        Mem.putLong(f + Abi.TerrainFrame.GLOBALS, globalsAt);
        Mem.putLong(f + Abi.TerrainFrame.TRANSFORM, transformAt);
        Mem.putLong(f + Abi.TerrainFrame.FOG, fogAt);
        tables.groups.addresses(f + Abi.TerrainFrame.GROUPS, f + Abi.TerrainFrame.BOXES);
        tables.faces.addresses(f + Abi.TerrainFrame.FACES, f + Abi.TerrainFrame.LIGHTS);
        Mem.putLong(f + Abi.TerrainFrame.SHAPES, tables.shapes.address());
        Mem.putLong(f + Abi.TerrainFrame.SECTIONS, times.address());
        Mem.putLong(f + Abi.TerrainFrame.KEPT, kept.address());
        Mem.putLong(f + Abi.TerrainFrame.REMOVED, removedAt);
        Mem.putInt(f + Abi.TerrainFrame.KEPT_SOLID, kept.solidGroups());
        Mem.putInt(f + Abi.TerrainFrame.KEPT_CUTOUT, kept.cutoutGroups());
        Mem.putInt(f + Abi.TerrainFrame.KEPT_TRANSLUCENT, kept.waterGroups());
        Mem.putInt(f + Abi.TerrainFrame.REMOVED_COUNT, removed);
        Mem.putInt(f + Abi.TerrainFrame.FACES_SOLID, kept.solidFaces());
        Mem.putInt(f + Abi.TerrainFrame.FACES_CUTOUT, kept.cutoutFaces());
        Mem.putInt(f + Abi.TerrainFrame.FACES_TRANSLUCENT, kept.waterFaces());
        Mem.putInt(f + Abi.TerrainFrame.GROUP_CAPACITY, tables.groups.end());
        Mem.putInt(f + Abi.TerrainFrame.VERSION, kept.version() + textures);       // both only grow, so the sum stays the same only if both do
        Mem.putInt(f + Abi.TerrainFrame.FLAGS, FLAGS);
        Mem.putInt(f + Abi.TerrainFrame.NOW_MS, times.time(now));
        Mem.putFloat(f + Abi.TerrainFrame.FADE_MS, Math.max(0, fade));
        Mem.putFloat(f + Abi.TerrainFrame.FOG_NEAR, fogStart > 2 ? fogStart - 2 : 0);
        records.terrainUpdate(f, m.gpu());
        return f;
    }

    private static final int FLAGS = (Switches.TERRAIN >= 2 ? Abi.TERRAIN_TWO_PASSES : 0) | (Switches.TERRAIN_PROOF ? Abi.TERRAIN_PROOF : 0) | (Switches.TERRAIN_WATER ? Abi.TERRAIN_TEST_WATER : 0) | (Switches.TERRAIN_STILL ? Abi.TERRAIN_KEEP_STILL : 0);

    /** Address of a uniform block for this frame. What the processor has written is copied, because the game may change its buffer right after this. What the graphics chip writes stays where it is: it is right when our commands run. */
    private static long uniform(FrameMemory m, GpuBuffer buffer, long offset, long bytes) {
        NativeBuffer b = (NativeBuffer) buffer;
        if (b.mayBeWrittenByGpu()) return b.address() + offset;
        m.reserve(bytes, 256);
        Mem.copy(b.contents() + offset, m.cpu(), bytes);
        return m.gpu();
    }

    /** Vanilla has set its terrain pipeline and all uniforms of this layer. true = we have drawn it, vanilla shall not. */
    public static boolean draw(Object carrier, ChunkSectionLayer layer) {
        TerrainCarrier c = (TerrainCarrier) carrier;
        if (c.metalbutter$frame() == 0) return false;         // vanilla's own draws
        MetalButter.encoder().records().terrainDraw(layer.ordinal(), c.metalbutter$frame(), c.metalbutter$frameAddress());
        return true;
    }

    @Override public void frameSubmitted(long frame) {
        MetalTerrain t = running;                           // perhaps a younger one than this
        if (t == null || t.released) return;
        if (t.broken) t.release(); else t.tables.collect(frame, Shared.frameDone(), t.kept);
    }

    /** Vanilla draws, so all this memory is free again. */
    private void release() {
        released = true;
        tables.close();
        kept.close();
        times.close();
    }

    @Override public void close() {
        MetalTerrain t = running;
        running = null;
        if (t == null || t.released) return;
        long n = built.sum();
        if (n > 0) Log.LOGGER.info("Metal Butter terrain: {} sections turned into groups, {} microseconds each, {} orders of translucent faces, {} different shapes, tables {} MB",
            n, builtNanos.sum() / n / 1000, resorted.sum(), t.tables.shapes.count(), t.tables.bytes() >> 20);
        t.release();
    }
}
