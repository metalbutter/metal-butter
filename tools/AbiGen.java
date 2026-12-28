import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Writes the Java side of metalbutter.h, so that nobody copies an offset, a constant or a signature by hand. Run by build.sh.
 * Usage: java AbiGen.java HEADER_FOLDER OUTPUT_FOLDER
 * Step 1 reads the headers and writes abi_dump.mm. Step 2 compiles and runs it: the C++ compiler itself says where every field lies and what Metal's own constants are.
 * Step 3 writes java/dev/metalbutter/core/{Abi,Native,Mtl}.java and mf_abi_hash.h.
 */
public class AbiGen {
    record Field(String type, String name, boolean array) {}
    record Struct(String name, List<Field> fields) {}
    record Param(String type, String name) {}
    record Function(String returns, String name, List<Param> params, boolean quick, String text) {}

    static final String[] METAL = ("""
        MTLPixelFormat R8Unorm R8Snorm RG8Unorm RG8Snorm RGBA8Unorm RGBA8Snorm R16Unorm R16Snorm RG16Unorm RG16Snorm RGBA16Unorm RGBA16Snorm R8Uint R8Sint RG8Uint RG8Sint RGBA8Uint RGBA8Sint
         R16Uint R16Sint RG16Uint RG16Sint RGBA16Uint RGBA16Sint R32Uint R32Sint RG32Uint RG32Sint RGBA32Uint RGBA32Sint R16Float RG16Float RGBA16Float R32Float RG32Float RGBA32Float
         RGB10A2Unorm RGB10A2Uint RG11B10Float Depth32Float Depth32Float_Stencil8 Depth16Unorm Stencil8 BGRA8Unorm
        MTLVertexFormat UCharNormalized CharNormalized UChar2Normalized Char2Normalized UChar3Normalized Char3Normalized UChar4Normalized Char4Normalized UShortNormalized ShortNormalized
         UShort2Normalized Short2Normalized UShort3Normalized Short3Normalized UShort4Normalized Short4Normalized UChar Char UChar2 Char2 UChar3 Char3 UChar4 Char4 UShort Short UShort2 Short2 UShort3 Short3
         UShort4 Short4 UInt Int UInt2 Int2 UInt3 Int3 UInt4 Int4 Half Half2 Half3 Half4 Float Float2 Float3 Float4 UInt1010102Normalized FloatRG11B10
        MTLCompareFunction Never Less Equal LessEqual Greater NotEqual GreaterEqual Always
        MTLStencilOperation Keep Zero Replace IncrementClamp DecrementClamp Invert IncrementWrap DecrementWrap
        MTLBlendFactor Zero One SourceColor OneMinusSourceColor SourceAlpha OneMinusSourceAlpha DestinationColor OneMinusDestinationColor DestinationAlpha OneMinusDestinationAlpha SourceAlphaSaturated
         BlendColor OneMinusBlendColor BlendAlpha OneMinusBlendAlpha
        MTLBlendOperation Add Subtract ReverseSubtract Min Max
        MTLColorWriteMask None Red Green Blue Alpha All
        """).trim().split("\\s+");

    static String camel(String cName, boolean upperFirst) {      // mf_buffer_create -> bufferCreate or BufferCreate
        StringBuilder s = new StringBuilder(); boolean up = upperFirst;
        for (char c : cName.substring(3).toCharArray()) { if (c == '_') { up = true; continue; } s.append(up ? Character.toUpperCase(c) : c); up = false; }
        return s.toString();
    }
    static String javaType(String c) {
        c = c.replace("const ", "").trim();
        if (c.endsWith("*") || c.equals("mf_handle") || c.equals("uint64_t") || c.equals("int64_t")) return "long";
        return switch (c) { case "uint32_t", "int32_t", "mf_status" -> "int"; case "float", "double", "void" -> c; default -> throw new IllegalArgumentException("type not known to AbiGen: " + c); };
    }
    static String layout(String java) { return "JAVA_" + java.toUpperCase(Locale.ROOT); }

    public static void main(String[] a) throws Exception {
        Path in = Path.of(a[0]), out = Path.of(a[1]), java = out.resolve("java/dev/metalbutter/core");
        Files.createDirectories(java);
        String text = Files.readString(in.resolve("mf_terrain.h")) + Files.readString(in.resolve("metalbutter.h"));
        long hash = 0xcbf29ce484222325L; for (byte b : text.getBytes("UTF-8")) { hash ^= b & 255; hash *= 0x100000001b3L; }

        Map<String, String> constants = new LinkedHashMap<>(); List<Struct> structs = new ArrayList<>(); List<Function> functions = new ArrayList<>(); Struct open = null;
        Pattern define = Pattern.compile("#define MF_(\\w+) (-?\\d+)"), begin = Pattern.compile("typedef struct (mf_\\w+) \\{"),
            address = Pattern.compile("MF_ADDRESS\\(\\w+\\) (\\w+);"), field = Pattern.compile("((?:const )?\\w+\\*?) (\\w+)(\\[\\w+\\])?;"), call = Pattern.compile("MF_API (MF_QUICK )?((?:const )?\\w+\\*?) (mf_\\w+)\\((.*)\\);");
        for (String raw : text.split("\n")) {
            String l = raw.replaceFirst("//.*", "").trim(); Matcher m;
            if (l.isEmpty()) continue;
            if ((m = define.matcher(l)).matches()) constants.put(m.group(1), m.group(2));
            else if ((m = begin.matcher(l)).matches()) open = new Struct(m.group(1), new ArrayList<>());
            else if (l.startsWith("}") && open != null) { structs.add(open); open = null; }
            else if (open != null) {
                if ((m = address.matcher(l)).matches()) open.fields.add(new Field("uint64_t", m.group(1), false));
                else if ((m = field.matcher(l)).matches()) open.fields.add(new Field(m.group(1), m.group(2), m.group(3) != null));
                else throw new IllegalStateException("AbiGen cannot read this field of " + open.name + ": " + raw);
            } else if (l.startsWith("MF_API")) {
                if (!(m = call.matcher(l)).matches()) throw new IllegalStateException("AbiGen cannot read this function: " + raw);
                List<Param> p = new ArrayList<>();
                if (!m.group(4).equals("void")) for (String s : m.group(4).split(", ")) { int i = s.lastIndexOf(' '); p.add(new Param(s.substring(0, i), s.substring(i + 1))); }
                functions.add(new Function(m.group(2), m.group(3), p, m.group(1) != null, l.replaceFirst("MF_API (MF_QUICK )?", "")));
            }
        }

        StringBuilder c = new StringBuilder("#include <Metal/Metal.h>\n#include <cstddef>\n#include <cstdio>\n#include \"metalbutter.h\"\nint main() {\n");
        for (Struct s : structs) { c.append("  printf(\"S " + s.name + " %zu\\n\", sizeof(" + s.name + "));\n"); for (Field f : s.fields) c.append("  printf(\"F " + s.name + " " + f.name + " %zu\\n\", offsetof(" + s.name + ", " + f.name + "));\n"); }
        String group = ""; List<String> metal = new ArrayList<>();
        for (String w : METAL) if (w.startsWith("MTL")) group = w; else { metal.add(group.substring(3) + w); c.append("  printf(\"M " + group.substring(3) + w + " %llu\\n\", (unsigned long long)" + group + w + ");\n"); }
        c.append("}\n");
        Path mm = out.resolve("abi_dump.mm"), exe = out.resolve("abi_dump"); Files.writeString(mm, c);
        run(List.of("xcrun", "clang++", "-std=c++20", "-w", "-I" + in, mm.toString(), "-o", exe.toString()));
        Map<String, String> value = new HashMap<>();
        for (String l : run(List.of(exe.toString())).split("\n")) { int i = l.lastIndexOf(' '); value.put(l.substring(0, i), l.substring(i + 1)); }

        String head = "// Generated by tools/AbiGen.java from metalbutter.h and mf_terrain.h. Do not edit.\npackage dev.metalbutter.core;\n\n";
        StringBuilder abi = new StringBuilder(head + "/** Constants, struct sizes and field offsets of metalbutter.h. Names are the C names without \"mf_\". */\npublic final class Abi {\n    private Abi() {}\n    /** Changes with every change of the headers. Must equal mf_abi_hash() of the loaded library. */\n    public static final long HASH = 0x" + Long.toHexString(hash) + "L;\n");
        constants.forEach((n, v) -> abi.append("    public static final int " + n + " = " + v + ";\n"));
        for (Struct s : structs) {
            abi.append("\n    public static final class " + camel(s.name, true) + " {\n        private " + camel(s.name, true) + "() {}\n        public static final int SIZE = " + value.get("S " + s.name) + ";\n");
            for (Field f : s.fields) abi.append("        public static final int " + f.name.toUpperCase(Locale.ROOT) + " = " + value.get("F " + s.name + " " + f.name) + ";   // " + f.type + (f.array ? "[]" : "") + "\n");
            abi.append("    }\n");
        }
        Files.writeString(java.resolve("Abi.java"), abi.append("}\n"));

        StringBuilder mtl = new StringBuilder(head + "/** Numbers of Metal's own enums, printed by the C++ compiler from the SDK headers. Names are Metal's without \"MTL\". */\npublic final class Mtl {\n    private Mtl() {}\n");
        for (String n : metal) mtl.append("    public static final int " + n + " = " + value.get("M " + n) + ";\n");
        Files.writeString(java.resolve("Mtl.java"), mtl.append("}\n"));

        StringBuilder nat = new StringBuilder(head + """
            import java.lang.foreign.*;
            import java.lang.invoke.MethodHandle;
            import static java.lang.foreign.ValueLayout.*;

            /**
             * One static method per function of metalbutter.h. Pointers and handles are plain longs.
             * The class may only be touched after NativeLibrary.load(). Methods that return int return MF_OK or an error: wrap them in Status.check(...).
             */
            public final class Native {
                private Native() {}
                private static MethodHandle handle(String name, FunctionDescriptor f, boolean quick) {
                    MemorySegment s = NativeLibrary.lookup().find(name).orElseThrow(() -> new UnsatisfiedLinkError(name + " is missing in libmetalbutter.dylib"));
                    return quick ? Linker.nativeLinker().downcallHandle(s, f, Linker.Option.critical(false)) : Linker.nativeLinker().downcallHandle(s, f);
                }
                private static RuntimeException unexpected(Throwable t) {
                    if (t instanceof Error e) throw e;
                    return t instanceof RuntimeException r ? r : new RuntimeException(t);
                }
            """);
        for (Function f : functions) {
            String r = javaType(f.returns), n = camel(f.name, false); List<String> layouts = new ArrayList<>(), args = new ArrayList<>(), names = new ArrayList<>();
            for (Param p : f.params) { layouts.add(layout(javaType(p.type))); args.add(javaType(p.type) + " " + p.name); names.add(p.name); }
            String fd = r.equals("void") ? "FunctionDescriptor.ofVoid(" + String.join(", ", layouts) + ")" : "FunctionDescriptor.of(" + String.join(", ", prepend(layout(r), layouts)) + ")";
            nat.append("\n    private static final MethodHandle " + f.name + " = handle(\"" + f.name + "\", " + fd + ", " + f.quick + ");\n    /** {@code " + f.text.replace(";", "") + "} */\n    public static " + r + " " + n + "(" + String.join(", ", args) + ") {\n        try { "
                + (r.equals("void") ? "" : "return (" + r + ") ") + f.name + ".invokeExact(" + String.join(", ", names) + "); } catch (Throwable t) { throw unexpected(t); }\n    }\n");
        }
        Files.writeString(java.resolve("Native.java"), nat.append("}\n"));
        Files.writeString(out.resolve("mf_abi_hash.h"), "// Generated by tools/AbiGen.java\n#define MF_ABI_HASH 0x" + Long.toHexString(hash) + "ull\n");
        System.out.println("  interface: " + functions.size() + " functions, " + structs.size() + " structs, " + constants.size() + " constants, " + metal.size() + " Metal numbers");
    }
    static List<String> prepend(String x, List<String> l) { List<String> r = new ArrayList<>(List.of(x)); r.addAll(l); return r; }
    static String run(List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start(); String s = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) { System.err.println(s); throw new IllegalStateException("failed: " + command.get(0) + " " + command.get(1)); }
        return s;
    }
}
