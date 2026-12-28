package dev.metalbutter.pace;

import dev.metalbutter.core.Abi;
import dev.metalbutter.core.Instance;
import dev.metalbutter.core.Log;
import dev.metalbutter.core.Mem;
import dev.metalbutter.core.MetalButter;
import dev.metalbutter.core.Native;
import dev.metalbutter.core.PacePart;
import dev.metalbutter.core.Shared;
import dev.metalbutter.core.Status;
import dev.metalbutter.core.Switches;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/**
 * When a frame starts, which moment its world shows, and how much work that can wait it may do.
 * The waiting itself is native (pace.mm). Every hook of this package arrives in one of the static methods below. With all switches off they change nothing.
 * Everything here runs on the render thread.
 */
public final class Pacer implements PacePart {
    /** Kinds of work for the hooks, see HitchTimers. */
    public static final int PACKETS = HitchTimers.PACKETS, COMPILE = HitchTimers.COMPILE, UPLOAD = HitchTimers.UPLOAD, VISIBILITY = HitchTimers.VISIBILITY, COPY = HitchTimers.COPY, MOVE = HitchTimers.MOVE, FRUSTUM = HitchTimers.FRUSTUM,
        TICK = HitchTimers.TICK, TASKS = HitchTimers.TASKS, LIGHT_TAKE = HitchTimers.LIGHT_TAKE, LIGHT_RUN = HitchTimers.LIGHT_RUN, LOCK = HitchTimers.LOCK, LIMITER = HitchTimers.LIMITER;

    private static final boolean BUDGET = Switches.HITCH_BUDGET_MS > 0, WATCH = BUDGET || Switches.HITCH_TIMERS, OWN_START = Switches.LEARNED_START || Switches.FIXED_LEAD_MS > 0;
    /** Block changes at most this many blocks from the player never wait. The player reaches 5 blocks far, and vanilla builds sections within 28 blocks at once if it is told to. */
    private static final int NEAR = 32;
    private static final MemorySegment ALL = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    private static final VarHandle INT = ValueLayout.JAVA_INT.varHandle();

    private static HitchTimers timers;
    private static HitchBudget budget;
    private static FrameLog log;
    private static WorldClock clock;
    private static Thread lastChance;
    private static final long[] since = new long[HitchTimers.KINDS];

    private static long frame, nextTick;
    /** When the frame in work started. 0 = not known yet. */
    static long frameStart;
    private static int limit, asked;
    private static boolean mayLimit, fromGame, playing, sending;
    private static int x, y, z;
    /** Is the player in a world that is on the screen? While one is loading, nothing is held back. Tests put their own answer here. */
    static BooleanSupplier world = Pacer::inWorld;
    /** The limit of the frame that is being made or was just made, as the game knows it. -1 = there is no game. Tests put their own answer here. */
    static IntSupplier gameLimit = () -> {
        Minecraft game = Minecraft.getInstance();
        return game == null || game.gameRenderer == null ? -1 : game.gameRenderer.gameRenderState().framerateLimit;
    };
    /** Makes vanilla look for the visible sections from the beginning, in the background, as it does whenever the player has moved 8 blocks. */
    static Runnable walk = () -> Minecraft.getInstance().levelRenderer.sectionOcclusionGraph().invalidate();

    private final Arena arena = Arena.ofShared();
    private final long settings = Mem.block(arena, Abi.PaceDesc.SIZE);

    public Pacer() {
        timers = Switches.HITCH_TIMERS ? new HitchTimers() : null;
        log = Switches.FRAME_LOG ? new FrameLog() : null;
        budget = BUDGET ? new HitchBudget((long) (Switches.HITCH_BUDGET_MS * 1e6)) : null;
        clock = Switches.REFRESH_CLOCK ? new WorldClock() : null;
        frame = frameStart = nextTick = 0;
        limit = asked = 0;
        mayLimit = fromGame = playing = sending = false;
        if (timers != null || log != null) Runtime.getRuntime().addShutdownHook(lastChance = new Thread(Pacer::writeLogs, "Metal Butter logs"));
        applySettings();
    }

    private void applySettings() {
        Mem.putInt(settings + Abi.PaceDesc.START, Switches.FIXED_LEAD_MS > 0 ? Abi.START_FIXED : Switches.LEARNED_START ? Abi.START_LEARNED : Abi.START_EARLY);
        Mem.putInt(settings + Abi.PaceDesc.EVERY, 0);
        Mem.putInt(settings + Abi.PaceDesc.THIRD_FRAME, Switches.THIRD_FRAME ? 1 : 0);
        Mem.putLong(settings + Abi.PaceDesc.FIXED_LEAD_NS, Math.round(Switches.FIXED_LEAD_MS * 1e6));
        Mem.putLong(settings + Abi.PaceDesc.LIMIT_PERIOD_NS, limit == 0 ? 0 : 1_000_000_000L / limit);
        Status.check(Native.paceSet(settings));
    }

    // ---- called by the other packages

    @Override public void frameSubmitted(long submitted) {
        if (timers != null) timers.frameSubmitted(submitted);
        if (log != null) log.frameSubmitted(submitted);
    }

    @Override public void afterPresent() { nextFrame(); }

    @Override public void afterSubmitWithoutPicture() {
        flag(Shared.frameSubmitted(), Abi.FRAME_NO_PICTURE);
        nextFrame();
    }

    private void nextFrame() {
        // Vanilla looks at the limit only after present(), so `asked` is from the frame before. If the frame just made has none any more, because the player is back, vanilla goes on at once. A limit that a mod has set by itself stays
        if (asked != 0 && fromGame) {
            int now = gameLimit.getAsInt();
            asked = now >= Options.UNLIMITED_FRAMERATE_CUTOFF ? 0 : Math.max(0, now);
        }
        if (asked != limit) {
            limit = asked;
            applySettings();
        }
        asked = 0;
        Status.check(Native.paceWait(nextTick));
        nextTick = 0;
        mayLimit = true;
        frame = Shared.frameRecording();
        frameStart = Mem.getLong(Shared.row(frame) + Abi.FrameTimes.STARTED);
        if (timers != null) timers.frameStarts();
        if (BUDGET) {
            boolean before = playing;
            playing = world.getAsBoolean();
            sending = false;
            if (playing && !before) budget.reset();
            if (playing) {
                budget.frameStarts(frameStart, Native.paceLeft());
                if (budget.walkAgain()) walk.run();
            }
        }
    }

    @Override public void close() {
        writeLogs();
        if (budget != null) Log.LOGGER.info("Metal Butter: {}", budget.report());
        if (log != null) log.free();
        timers = null;
        log = null;
        budget = null;
        clock = null;
        playing = false;
        if (lastChance != null) try { Runtime.getRuntime().removeShutdownHook(lastChance); } catch (IllegalStateException e) { /* the game is already ending */ }
        lastChance = null;
        arena.close();
    }

    private static void writeLogs() {
        if (log == null && timers == null) return;
        try {
            Path folder = Instance.folder("log");
            if (log != null) log.write(folder);
            if (timers != null) timers.write(folder, budget == null ? null : budget.report());
            Log.LOGGER.info("Metal Butter: the times of the frames are in {}", Instance.gameDir().relativize(folder));
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.error("Metal Butter: the times of the frames could not be written", e);
        }
    }

    private static void flag(long frame, int bit) { int before = (int) INT.getAndBitwiseOr(ALL, Shared.row(frame) + Abi.FrameTimes.FLAGS, bit); }

    // ---- timers

    /** true = the timers want to know about work. */
    public static boolean timing() { return Switches.HITCH_TIMERS && MetalButter.running(); }

    public static void workStarts(int kind) {
        if (!WATCH || !MetalButter.running()) return;
        long now = System.nanoTime();
        since[kind] = now;
        if (!budgeting()) return;
        if (kind == UPLOAD) { sending = true; budget.meshesBegin(now); }
    }

    public static void workEnds(int kind) {
        if (!WATCH || !MetalButter.running()) return;
        long now = System.nanoTime(), ns = now - since[kind];
        if (timing()) timers.took(kind, ns);
        if (!budgeting()) return;
        if (kind == COPY) budget.sectionTook(ns);
        else if (kind == COMPILE) budget.handOverTook(ns);
        else if (kind == UPLOAD) { sending = false; budget.meshesTook(ns); }
    }

    /** How many packets, sections, buffers or ticks that was. Only for the timers. */
    public static void pieces(int kind, int n) { if (timing()) timers.count(kind, n); }

    // ---- the world's clock

    /** Which game time the frame shall show, in nanoseconds. Only differences count. 0 = vanilla's way, whole milliseconds. */
    public static long worldTime() {
        if (!Switches.REFRESH_CLOCK || !MetalButter.running() || frameStart == 0) return 0;
        return clock.next(Shared.nextVisible(), frameStart);
    }

    /** The game clock has moved. ticks: so many game ticks belong to this frame. untilNext: milliseconds until the next one is due. */
    public static void clockMoved(int ticks, double untilNext) {
        if (!MetalButter.running() || frameStart == 0) return;
        nextTick = System.nanoTime() + (long) (Math.clamp(untilNext, 0, 1000) * 1e6);
        if (ticks > 0) flag(frame, Abi.FRAME_TICK);
    }

    // ---- the frame limit

    /** Vanilla's limiter is about to wait. true = we wait instead, at the start of the frame and without losing the rhythm. Only true while our start rule is on and really waits before each frame. */
    public static boolean ownsLimiter(int framesPerSecond) {
        if (!OWN_START || !mayLimit || !MetalButter.running()) return false;
        mayLimit = false;
        asked = framesPerSecond;
        fromGame = framesPerSecond == gameLimit.getAsInt();
        return true;
    }

    // ---- work that can wait

    /** true = the switch is on and the player is in a world. */
    public static boolean budgeting() { return BUDGET && playing && MetalButter.running(); }

    private static boolean inWorld() {
        Minecraft game = Minecraft.getInstance();
        if (game == null || game.level == null || game.player == null || game.gui.overlay() != null || game.gui.screen() instanceof LevelLoadingScreen) return false;
        BlockPos p = game.player.blockPosition();
        playerAt(p.getX(), p.getY(), p.getZ());
        return true;
    }
    static void playerAt(int blockX, int blockY, int blockZ) { x = blockX; y = blockY; z = blockZ; }

    private static boolean near(long section) {
        return near(SectionPos.sectionToBlockCoord(SectionPos.x(section)) + 8, SectionPos.sectionToBlockCoord(SectionPos.y(section)) + 8, SectionPos.sectionToBlockCoord(SectionPos.z(section)) + 8, NEAR + 8);
    }
    private static boolean near(int bx, int by, int bz, int most) { return Math.abs(bx - x) <= most && Math.abs(by - y) <= most && Math.abs(bz - z) <= most; }

    /** Before vanilla goes through the sections that have to be built again. */
    public static void sectionsBegin() { if (budgeting()) budget.sectionsBegin(System.nanoTime()); }

    /** Before a section is copied for the chunk builders. false: it stays marked and is asked for again in the next frame. */
    public static boolean section(RenderSection section, boolean fromPlayer, Waits state) {
        PacedSection paced = (PacedSection) section;
        CompiledSectionMesh waiting = paced.metalbutter$waiting();
        // Something in it has changed again before its first mesh was sent. That one goes in this frame, the new copy in the next. So the newer mesh always comes later, as in vanilla.
        if (waiting != null && ((WaitingMesh) waiting).metalbutter$hurry()) return false;
        long node = section.getSectionNode(), since = state.metalbutter$since(node, frame, frameStart);
        boolean built = section.getSectionMesh() != CompiledSectionMesh.UNCOMPILED;
        if (!budget.section(since, fromPlayer || built && near(node))) return false;
        state.metalbutter$went();
        paced.metalbutter$copied(frameStart - since);
        return true;
    }

    /** true = some finished meshes may have been held back, now or in the last frames. */
    public static boolean mayHoldMeshes() { return BUDGET && MetalButter.running(); }
    /** true while the finished meshes of a frame are being sent, and some may stay for the next one. */
    public static boolean choosesMeshes() { return sending && budgeting(); }
    public static long frame() { return frame; }
    public static long frameStart() { return frameStart; }
    /** May this mesh go now? Asked once per mesh and frame. since: start of the frame in which vanilla would have sent it. Only the first mesh of a section that shows nothing yet may wait, so that a newer one never has to overtake it. */
    public static boolean mesh(RenderSection section, long since, boolean hurry) {
        return budget.mesh(since, hurry || section.getSectionMesh() != CompiledSectionMesh.UNCOMPILED || near(section.getSectionNode()));
    }
}
