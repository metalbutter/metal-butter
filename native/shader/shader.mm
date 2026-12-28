// shader.mm: pipelines. Every different shader text is compiled once, on as many threads as vanilla sends, and nothing here holds a lock while it compiles.
//
// Where the time goes (M5 Max, vanilla's 220 pipelines with 440 texts, 169 of them different): nearly all of it is Metal's own standard library, which the compiler loads again for each text that uses a matrix
// or a texture. How much there is to load depends on the language version: all 169 texts on 16 threads take 755 ms as Metal 4.0, 334 as 3.0 and 270 as 2.4. The 855 pictures of the exam are the same to the
// last bit in all versions, and so is the GPU time (4.0 and 2.4 in turns, 4400 frames each: 0.1% apart). So vanilla's shaders are compiled as 2.4. The 220 pipelines take another 130 ms.
//
// Several shaders in one text would load the library only once. It is not done, because macOS remembers finished texts from one start to the next (all 169 in 7 ms), but only if they are exactly the same, and
// vanilla's threads never bring them in the same order.
#include "archive.h"
#include <future>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace mf {
struct Compiled { id<MTLLibrary> library; NSError* error; };
using Text = std::shared_future<Compiled>;
struct Shaders {
    std::mutex lock;                                                              // for the members below, never held while something is compiled
    std::unordered_map<std::string, Text> texts;
    uint32_t at_work = 0, pipelines = 0, different = 0; int64_t since = 0, busy = 0;   // busy: ns in which at least one pipeline was being built
};
static Shaders* shaders;
static constexpr size_t MAX_TEXTS = 2000;                                         // vanilla has 169. Only somebody who changes a resource pack all day gets here

mf_status shader_open() { shaders = new Shaders; archive_open(); return MF_OK; }
void shader_close() { archive_close(); delete shaders; shaders = nullptr; }

// Starts the compiler for a text that is new and does not wait. Everybody who brings the same text gets the same result.
static Text compile(const char* source) {
    auto promise = std::make_shared<std::promise<Compiled>>(); Text mine = promise->get_future().share();
    {
        std::lock_guard g(shaders->lock); if (shaders->texts.size() >= MAX_TEXTS) shaders->texts.clear();   // each pipeline keeps its own libraries alive
        auto [at, first] = shaders->texts.try_emplace(source, mine); if (!first) return at->second;
        shaders->different++;
    }
    MTL4LibraryDescriptor* d = [MTL4LibraryDescriptor new]; d.source = @(source);   // no name: the first pipeline that needs the text would give it, and that is another one in every start
    // Like vanilla's driver, or the depth differs in the last digits. Only the clouds need it: without it 4 of their depth pictures are not vanilla's
    MTLCompileOptions* o = [MTLCompileOptions new]; o.languageVersion = MTLLanguageVersion2_4; o.preserveInvariance = strstr(source, "CloudFaces") != nullptr; d.options = o;   // the version that SpirvToMsl.java writes, see above
    [ctx->compiler newLibraryWithDescriptor:d completionHandler:^(id<MTLLibrary> l, NSError* e) { promise->set_value({l, e}); }]; return mine;
}
static id<MTLLibrary> finished(const Text& text, const char* source, const char* name) {
    const Compiled& c = text.get(); if (c.library) return c.library;
    { std::lock_guard g(shaders->lock); shaders->texts.erase(source); } fail(MF_ERR_SHADER, c.error, name); return nil;    // forgotten, so that a later try is a real one
}
struct AtWork {                                                                   // measures how long the pipelines keep the game waiting
    AtWork() { std::lock_guard g(shaders->lock); if (!shaders->at_work++) shaders->since = now_ns(); }
    ~AtWork() { std::lock_guard g(shaders->lock); shaders->pipelines++; if (!--shaders->at_work) shaders->busy += now_ns() - shaders->since; }
};
void shader_report() { std::lock_guard g(shaders->lock); log_line("%u pipelines with %u different shader texts, ready in %.0f ms", shaders->pipelines, shaders->different, shaders->busy * 1e-6); }

static MTL4FunctionDescriptor* function(id<MTLLibrary> library, const char* name, MTLFunctionConstantValues* constants) {
    MTL4LibraryFunctionDescriptor* f = [MTL4LibraryFunctionDescriptor new]; f.library = library; f.name = @(name); if (!constants) return f;
    MTL4SpecializedFunctionDescriptor* s = [MTL4SpecializedFunctionDescriptor new]; s.functionDescriptor = f; s.constantValues = constants; return s;
}
MTL4FunctionDescriptor* own_function(const char* name, MTLFunctionConstantValues* constants) { return function(ctx->library, name, constants); }
id<MTLRenderPipelineState> own_pipeline(MTL4RenderPipelineDescriptor* d) {
    NSError* e = nil; id<MTLRenderPipelineState> p = [ctx->compiler newRenderPipelineStateWithDescriptor:d compilerTaskOptions:archive_options() error:&e];
    if (p) archive_remember(d); else fail(MF_ERR_SHADER, e, d.label.UTF8String ?: "pipeline"); return p;
}
id<MTLComputePipelineState> own_kernel(const char* name, MTLFunctionConstantValues* constants) {
    NSError* e = nil; MTL4ComputePipelineDescriptor* d = [MTL4ComputePipelineDescriptor new]; d.label = @(name); d.computeFunctionDescriptor = own_function(name, constants);
    id<MTLComputePipelineState> p = [ctx->compiler newComputePipelineStateWithDescriptor:d compilerTaskOptions:archive_options() error:&e];
    if (p) archive_remember(d); else fail(MF_ERR_SHADER, e, name); return p;
}
id<MTLRenderPipelineState> pipeline_with_vertex(const Pipeline* base, const char* vertex_function, MTLFunctionConstantValues* constants) {
    MTL4RenderPipelineDescriptor* d = [base->descriptor copy]; d.vertexFunctionDescriptor = own_function(vertex_function, constants); d.vertexDescriptor = nil; return own_pipeline(d);
}
static MTLStencilDescriptor* stencil(const mf_stencil_face& f) {
    MTLStencilDescriptor* s = [MTLStencilDescriptor new]; s.stencilCompareFunction = (MTLCompareFunction)f.compare; s.stencilFailureOperation = (MTLStencilOperation)f.fail; s.depthFailureOperation = (MTLStencilOperation)f.depth_fail;
    s.depthStencilPassOperation = (MTLStencilOperation)f.pass; s.readMask = f.read_mask; s.writeMask = f.write_mask; return s;
}
}
using namespace mf;

mf_status mf_pipeline_create(const mf_pipeline_desc* desc, mf_handle* out) { @autoreleasepool {
    if (!ctx) return fail(MF_ERR_STATE, "mf_open has not been called");
    const mf_pipeline_desc& p = *desc; if (p.vertex_buffer_count > MF_MAX_VERTEX_BUFFERS || p.attribute_count > MF_MAX_ATTRIBUTES || p.uniform_count > MF_MAX_UNIFORMS || p.color_count > MF_MAX_COLORS) return fail(MF_ERR_ARGUMENT, "%s: too many parts", p.name);
    for (uint32_t i = 0; i < p.attribute_count; i++) if (!p.attributes[i].vertex_format || p.attributes[i].slot >= MF_MAX_VERTEX_BUFFERS || p.attributes[i].location >= 31) return fail(MF_ERR_ARGUMENT, "%s: vertex attribute %u is out of range", p.name, i);
    for (uint32_t i = 0; i < p.vertex_buffer_count; i++) if (p.vertex_buffers[i].slot >= MF_MAX_VERTEX_BUFFERS) return fail(MF_ERR_ARGUMENT, "%s: vertex buffer %u is out of range", p.name, i);
    for (uint32_t i = 0; i < p.uniform_count; i++) if (p.uniforms[i].binding >= MF_MAX_UNIFORMS) return fail(MF_ERR_ARGUMENT, "%s: uniform %s has binding %u", p.name, p.uniforms[i].name, p.uniforms[i].binding);
    AtWork at_work; Text vt = compile(p.vertex_msl), ft; if (p.fragment_msl) ft = compile(p.fragment_msl);                 // both at the same time
    id<MTLLibrary> vl = finished(vt, p.vertex_msl, p.name), fl = p.fragment_msl ? finished(ft, p.fragment_msl, p.name) : nil; if (!vl || (p.fragment_msl && !fl)) return MF_ERR_SHADER;
    MTL4RenderPipelineDescriptor* d = [MTL4RenderPipelineDescriptor new]; d.label = @(p.name); d.vertexFunctionDescriptor = function(vl, "main0", nil); if (fl) d.fragmentFunctionDescriptor = function(fl, "main0", nil);
    d.inputPrimitiveTopology = p.topology == MF_TOPOLOGY_POINTS ? MTLPrimitiveTopologyClassPoint : p.topology == MF_TOPOLOGY_LINES || p.topology == MF_TOPOLOGY_LINE_STRIP ? MTLPrimitiveTopologyClassLine : MTLPrimitiveTopologyClassTriangle;
    if (p.attribute_count) {
        MTLVertexDescriptor* v = [MTLVertexDescriptor new];
        for (uint32_t i = 0; i < p.attribute_count; i++) { MTLVertexAttributeDescriptor* a = v.attributes[p.attributes[i].location]; a.bufferIndex = MF_BIND_VERTEX + p.attributes[i].slot; a.offset = p.attributes[i].offset; a.format = (MTLVertexFormat)p.attributes[i].vertex_format; }
        for (uint32_t i = 0; i < p.vertex_buffer_count; i++) { const mf_vertex_buffer& b = p.vertex_buffers[i]; MTLVertexBufferLayoutDescriptor* l = v.layouts[MF_BIND_VERTEX + b.slot]; l.stride = b.stride; l.stepFunction = b.step_rate ? MTLVertexStepFunctionPerInstance : MTLVertexStepFunctionPerVertex; l.stepRate = MAX(1u, b.step_rate); }
        d.vertexDescriptor = v;
    }
    for (uint32_t i = 0; i < p.color_count; i++) {
        const mf_color_target& c = p.colors[i]; if (!c.pixel_format) continue; MTL4RenderPipelineColorAttachmentDescriptor* a = d.colorAttachments[i]; a.pixelFormat = (MTLPixelFormat)c.pixel_format; a.writeMask = c.write_mask; if (!c.blend) continue;
        a.blendingState = MTL4BlendStateEnabled; a.rgbBlendOperation = (MTLBlendOperation)c.rgb_op; a.sourceRGBBlendFactor = (MTLBlendFactor)c.rgb_src; a.destinationRGBBlendFactor = (MTLBlendFactor)c.rgb_dst;
        a.alphaBlendOperation = (MTLBlendOperation)c.alpha_op; a.sourceAlphaBlendFactor = (MTLBlendFactor)c.alpha_src; a.destinationAlphaBlendFactor = (MTLBlendFactor)c.alpha_dst;
    }
    id<MTLRenderPipelineState> state = own_pipeline(d); if (!state) return MF_ERR_SHADER;
    MTLDepthStencilDescriptor* z = [MTLDepthStencilDescriptor new]; z.depthCompareFunction = (MTLCompareFunction)p.depth_compare; z.depthWriteEnabled = p.depth_write; if (p.stencil) { z.frontFaceStencil = stencil(p.front); z.backFaceStencil = stencil(p.back); }
    id<MTLDepthStencilState> depth = [ctx->device newDepthStencilStateWithDescriptor:z];
    Pipeline* o = new Pipeline; o->mtl = state; keep(state); o->depth = depth; keep(depth); o->descriptor = d; keep(d); o->desc = p; o->desc.name = nullptr; o->desc.vertex_msl = o->desc.fragment_msl = nullptr;
    for (uint32_t i = 0; i < p.uniform_count; i++) { strlcpy(o->names[i], p.uniforms[i].name, sizeof o->names[i]); o->desc.uniforms[i].name = o->names[i]; }    // only to find vanilla's own uniforms again, so a long name from a resource pack may be cut
    pipeline_created(o); *out = handle(o); return MF_OK;
} }
