package dev.metalbutter.core;

/** The running backend. While the game runs on Vulkan or OpenGL, running() is false and nothing else may be asked. Every mixin asks running() first. */
public final class MetalButter {
    private static volatile boolean running;
    private static boolean open;                           // there are parts that have not been closed
    private static MemoryPart memory;
    private static ShaderPart shaders;
    private static EncoderPart encoder;
    private static PacePart pace;
    private static Part terrain;

    private MetalButter() {}

    /** door calls this after mf_open has succeeded. */
    public static void start() {
        pace = null;
        terrain = null;
        encoder = null;
        shaders = null;
        memory = null;
        open = true;
        memory = new dev.metalbutter.memory.MetalMemory();
        shaders = new dev.metalbutter.shader.MetalShaders();
        encoder = new dev.metalbutter.encoder.MetalCommandEncoder();
        terrain = new dev.metalbutter.terrain.MetalTerrain();
        pace = new dev.metalbutter.pace.Pacer();
        running = true;
        if (!Switches.set().isEmpty()) Log.LOGGER.info("Metal Butter: these switches are set: {}", Switches.set());
    }

    /** door calls this before mf_close, when the GPU is idle. After a start that broke off halfway it ends the parts that exist. */
    public static void stop() {
        running = false;
        if (!open) return;
        open = false;
        for (Part p : new Part[] {pace, terrain, encoder, shaders, memory}) if (p != null) p.close();
    }

    public static boolean running() { return running; }
    public static MemoryPart memory() { return memory; }
    public static ShaderPart shaders() { return shaders; }
    public static EncoderPart encoder() { return encoder; }
    public static PacePart pace() { return pace; }

    /** encoder calls this right after mf_submit. */
    public static void frameSubmitted(long frame) {
        Log.fetchNative();
        memory.frameSubmitted(frame);
        terrain.frameSubmitted(frame);
        pace.frameSubmitted(frame);
    }
}
