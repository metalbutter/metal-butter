package dev.metalbutter.core;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;

/** Implemented by dev.metalbutter.shader.MetalShaders. */
public interface ShaderPart extends Part {
    /** Called from several worker threads at once. The SPIR-V is gone when this returns. finishCompile() gives a NativePipeline. */
    BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo info);
}
