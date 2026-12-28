package dev.metalbutter.core;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Unpacks libmetalbutter.dylib and metalbutter.metallib from the mod jar into {@code <game folder>/metalbutter/native/<hash>/} and loads the library from exactly there.
 * No search path is used, so macOS cannot pick up another file with the same name.
 */
public final class NativeLibrary {
    public static final String LIBRARY = "libmetalbutter.dylib", SHADERS = "metalbutter.metallib";
    private static final String INSIDE_JAR = "/metalbutter/native/";
    private static Path folder;
    private static SymbolLookup lookup;

    private NativeLibrary() {}

    /** Safe to call again. Throws if a file is missing, cannot be written, or if library and Java classes were not built together. */
    public static synchronized void load() throws IOException {
        if (lookup != null) return;
        byte[] library = read(LIBRARY), shaders = read(SHADERS);
        Path target = Instance.folder("native").resolve(hash(library, shaders).substring(0, 16));
        Files.createDirectories(target);
        if (!target.toRealPath().startsWith(Instance.gameDir().toRealPath())) throw new IOException("the native library would leave the game folder: " + target.toRealPath());
        put(target.resolve(LIBRARY), library);
        put(target.resolve(SHADERS), shaders);
        Path real = target.resolve(LIBRARY).toRealPath();
        SymbolLookup found = SymbolLookup.libraryLookup(real, Arena.global());
        long hash = abiHash(found);
        if (hash != Abi.HASH) throw new IOException("library and Java classes do not belong together: " + Long.toHexString(hash) + " and " + Long.toHexString(Abi.HASH));
        folder = target;
        lookup = found;
    }

    static synchronized SymbolLookup lookup() {
        if (lookup == null) throw new IllegalStateException("NativeLibrary.load() has not been called");
        return lookup;
    }

    /** The shader library next to the loaded dylib. */
    public static synchronized Path shaders() {
        lookup();
        return folder.resolve(SHADERS);
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = NativeLibrary.class.getResourceAsStream(INSIDE_JAR + name)) {
            if (in == null) throw new IOException(INSIDE_JAR + name + " is missing in the mod jar");
            return in.readAllBytes();
        }
    }

    /** Leaves a good file alone. Otherwise writes next to it and moves, so that a second game never sees half a file. */
    private static void put(Path file, byte[] data) throws IOException {
        if (Files.isRegularFile(file) && Files.size(file) == data.length && Arrays.equals(Files.readAllBytes(file), data)) return;
        Path part = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".part");
        try {
            Files.write(part, data);
            try {
                Files.move(part, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static String hash(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p);
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static long abiHash(SymbolLookup l) throws IOException {
        MemorySegment f = l.find("mf_abi_hash").orElseThrow(() -> new IOException("mf_abi_hash is missing in " + LIBRARY));
        try {
            return (long) Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.of(ValueLayout.JAVA_LONG)).invokeExact();
        } catch (Throwable t) {
            throw new IOException("mf_abi_hash cannot be called", t);
        }
    }
}
