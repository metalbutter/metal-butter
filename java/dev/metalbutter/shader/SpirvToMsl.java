package dev.metalbutter.shader;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.UniformType;
import dev.metalbutter.core.Abi;
import dev.metalbutter.core.MetalException;
import dev.metalbutter.core.Slots;
import java.nio.IntBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import org.lwjgl.util.spvc.SpvcReflectedResource;

import static org.lwjgl.util.spvc.Spvc.*;

/**
 * One vanilla shader stage, SPIR-V to Metal source, with the SPIRV-Cross that the game ships. Vanilla's binding number is the buffer, texture and sampler index.
 * The same SPIR-V must always give the same text, letter by letter: macOS recognises a text of an earlier start only then, and that is the difference between 7 and 750 ms for all shaders.
 */
final class SpirvToMsl {
    private static final int LOCATION = 30, TYPE_FLOAT = 22, VERTEX_STAGE = 0, FRAGMENT_STAGE = 4, NOWHERE = 24;      // NOWHERE: from here on numbers for outputs that have no colour slot
    /** Vanilla never binds such things, so a shader that wants one would read whatever lies there. */
    private static final int[] FOREIGN = {SPVC_RESOURCE_TYPE_STORAGE_BUFFER, SPVC_RESOURCE_TYPE_STORAGE_IMAGE, SPVC_RESOURCE_TYPE_ATOMIC_COUNTER, SPVC_RESOURCE_TYPE_SEPARATE_IMAGE, SPVC_RESOURCE_TYPE_SEPARATE_SAMPLERS, SPVC_RESOURCE_TYPE_ACCELERATION_STRUCTURE};

    private SpirvToMsl() {}

    static String translate(SpvModule module, CreateInfo info) {
        boolean vertex = module.type() == ShaderType.VERTEX;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer p = stack.mallocPointer(1), n = stack.mallocPointer(1);
            check(spvc_context_create(p), 0);
            long context = p.get(0);
            try {
                int words = module.spv().remaining() / 4;
                check(spvc_context_parse_spirv(context, MemoryUtil.memIntBuffer(MemoryUtil.memAddress(module.spv()), words), words, p), context);
                check(spvc_context_create_compiler(context, SPVC_BACKEND_MSL, p.get(0), SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, p), context);
                long compiler = p.get(0);
                check(spvc_compiler_create_compiler_options(compiler, p), context);
                long options = p.get(0);
                check(spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_VERSION, 20400), context);                      // compiled as 2.4 by shader.mm, which is three times faster than 4.0
                check(spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_PLATFORM, SPVC_MSL_PLATFORM_MACOS), context);
                check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, vertex), context);
                check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true), context);
                check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_FRAMEBUFFER_FETCH_SUBPASS, true), context);
                boolean points = info.primitiveTopology() == PrimitiveTopology.POINTS;
                check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, points), context);
                check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_DEFAULT, points), context);        // size 1 if the shader sets none

                RenderPassLayout.Subpass subpass = info.subpass();
                RenderPassLayout layout = subpass.renderPassLayout();
                SpvcMslResourceBinding b = SpvcMslResourceBinding.calloc(stack).stage(vertex ? VERTEX_STAGE : FRAGMENT_STAGE);
                for (CreateInfo.Uniform u : info.uniforms()) {
                    int texture = u.type() == UniformType.INPUT_ATTACHMENT ? Slots.of(layout, subpass.inputAttachments().getByte(u.inputAttachmentIndex())) : u.binding();     // an input attachment is read from its colour slot
                    check(spvc_compiler_msl_add_resource_binding(compiler, b.desc_set(0).binding(u.binding()).msl_buffer(u.binding()).msl_texture(texture).msl_sampler(u.binding())), context);
                }
                check(spvc_compiler_msl_add_resource_binding(compiler, b.desc_set(SPVC_MSL_PUSH_CONSTANT_DESC_SET).binding(SPVC_MSL_PUSH_CONSTANT_BINDING).msl_buffer(Abi.BIND_PUSH)), context);

                check(spvc_compiler_create_shader_resources(compiler, p), context);
                long resources = p.get(0);
                // Positions are NOT marked invariant: vanilla's Vulkan does not do it either. With the mark 125 of the 855 pictures of TwinScenesTest differ in the last bits, without it 6
                for (int kind : FOREIGN) {
                    check(spvc_resources_get_resource_list_for_type(resources, kind, p, n), context);
                    if (n.get(0) > 0) throw new MetalException(Abi.ERR_SHADER, module.name() + " uses " + SpvcReflectedResource.create(p.get(0)).nameString() + ", a kind of resource that Minecraft cannot bind");
                }
                if (!vertex) {
                    check(spvc_resources_get_resource_list_for_type(resources, SPVC_RESOURCE_TYPE_STAGE_OUTPUT, p, n), context);
                    outputs(compiler, options, context, SpvcReflectedResource.createSafe(p.get(0), (int) n.get(0)), subpass);
                }
                check(spvc_compiler_install_compiler_options(compiler, options), context);
                check(spvc_compiler_compile(compiler, p), context);
                String text = MemoryUtil.memUTF8(p.get(0));
                // SPIRV-Cross writes such a shader without complaint, but it expects a hidden buffer from us
                if (spvc_compiler_msl_needs_swizzle_buffer(compiler) || spvc_compiler_msl_needs_buffer_size_buffer(compiler) || spvc_compiler_msl_needs_output_buffer(compiler)
                    || spvc_compiler_msl_needs_patch_output_buffer(compiler) || spvc_compiler_msl_needs_input_threadgroup_mem(compiler)) throw new MetalException(Abi.ERR_SHADER, module.name() + " needs a helper buffer that Metal Butter does not have");
                return text;
            } finally {
                spvc_context_destroy(context);
            }
        }
    }

    /**
     * Moves every colour output to the slot of its attachment. Two things that Vulkan allows and Metal does not: an output without an attachment is left out of the text,
     * and a colour with fewer parts than its attachment is filled up. For vanilla's own shaders neither changes anything.
     */
    private static void outputs(long compiler, long options, long context, SpvcReflectedResource.Buffer list, RenderPassLayout.Subpass subpass) {
        RenderPassLayout layout = subpass.renderPassLayout();
        int count = list == null ? 0 : list.capacity(), used = 0;
        int[] slots = new int[count];
        for (int i = 0; i < count; i++) {
            int location = spvc_compiler_get_decoration(compiler, list.get(i).id(), LOCATION);
            long type = spvc_compiler_get_type_handle(compiler, list.get(i).type_id());
            int parts = spvc_type_get_num_array_dimensions(type) > 0 ? spvc_type_get_array_dimension(type, 0) : 1;            // an array has one attachment for each part, one after the other
            slots[i] = NOWHERE + i;
            for (int k = 0; k < parts; k++) {
                int attachment = location + k < subpass.colorAttachments().size() ? subpass.colorAttachments().getByte(location + k) : -1;
                int slot = attachment < 0 ? -1 : Slots.of(layout, attachment);
                if (k == 0 && slot >= 0) slots[i] = slot;
                if (slot != (slots[i] < NOWHERE ? slots[i] + k : -1)) throw new MetalException(Abi.ERR_SHADER, "the attachments of the colour output " + list.get(i).nameString() + " do not follow each other");
                if (slot < 0) continue;
                used |= 1 << slot;
                check(spvc_compiler_msl_set_fragment_output_components(compiler, slot, layout.attachmentFormats().get(attachment).componentCount()), context);
            }
        }
        for (int i = 0; i < count; i++) spvc_compiler_set_decoration(compiler, list.get(i).id(), LOCATION, slots[i]);
        check(spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_ENABLE_FRAG_OUTPUT_MASK, used), context);
        check(spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_PAD_FRAGMENT_OUTPUT_COMPONENTS, true), context);
    }

    /** Whether a shader has numbers of double precision. No Apple graphics chip can calculate with them, and what Metal's compiler says about it does not always help: "reference to 'double3' is ambiguous". */
    static boolean usesDoubles(CreateInfo info) {
        for (SpvModule m : info.shaders()) {
            IntBuffer w = MemoryUtil.memIntBuffer(MemoryUtil.memAddress(m.spv()), m.spv().remaining() / 4);
            for (int at = 5; at < w.limit(); at += Math.max(1, w.get(at) >>> 16)) if ((w.get(at) & 0xffff) == TYPE_FLOAT && w.get(at + 2) == 64) return true;      // five words of header, then the length and the kind of each instruction
        }
        return false;
    }

    private static void check(int result, long context) {
        if (result != SPVC_SUCCESS) throw new MetalException(Abi.ERR_SHADER, "SPIRV-Cross: " + (context == 0 ? "no context" : spvc_context_get_last_error_string(context)));
    }
}
