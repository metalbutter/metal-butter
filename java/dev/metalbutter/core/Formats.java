package dev.metalbutter.core;

import com.mojang.renderpearl.api.GpuFormat;

/** Vanilla's formats in Metal's numbers. */
public final class Formats {
    private Formats() {}

    /** Mtl.PixelFormat*, 0 = Metal has none (three-component formats, and D24S8 on Apple GPUs). */
    public static int pixel(GpuFormat f) {
        return switch (f) {
            case R8_UNORM -> Mtl.PixelFormatR8Unorm;
            case R8_SNORM -> Mtl.PixelFormatR8Snorm;
            case RG8_UNORM -> Mtl.PixelFormatRG8Unorm;
            case RG8_SNORM -> Mtl.PixelFormatRG8Snorm;
            case RGBA8_UNORM -> Mtl.PixelFormatRGBA8Unorm;
            case RGBA8_SNORM -> Mtl.PixelFormatRGBA8Snorm;
            case R16_UNORM -> Mtl.PixelFormatR16Unorm;
            case R16_SNORM -> Mtl.PixelFormatR16Snorm;
            case RG16_UNORM -> Mtl.PixelFormatRG16Unorm;
            case RG16_SNORM -> Mtl.PixelFormatRG16Snorm;
            case RGBA16_UNORM -> Mtl.PixelFormatRGBA16Unorm;
            case RGBA16_SNORM -> Mtl.PixelFormatRGBA16Snorm;
            case R8_UINT -> Mtl.PixelFormatR8Uint;
            case R8_SINT -> Mtl.PixelFormatR8Sint;
            case RG8_UINT -> Mtl.PixelFormatRG8Uint;
            case RG8_SINT -> Mtl.PixelFormatRG8Sint;
            case RGBA8_UINT -> Mtl.PixelFormatRGBA8Uint;
            case RGBA8_SINT -> Mtl.PixelFormatRGBA8Sint;
            case R16_UINT -> Mtl.PixelFormatR16Uint;
            case R16_SINT -> Mtl.PixelFormatR16Sint;
            case RG16_UINT -> Mtl.PixelFormatRG16Uint;
            case RG16_SINT -> Mtl.PixelFormatRG16Sint;
            case RGBA16_UINT -> Mtl.PixelFormatRGBA16Uint;
            case RGBA16_SINT -> Mtl.PixelFormatRGBA16Sint;
            case R32_UINT -> Mtl.PixelFormatR32Uint;
            case R32_SINT -> Mtl.PixelFormatR32Sint;
            case RG32_UINT -> Mtl.PixelFormatRG32Uint;
            case RG32_SINT -> Mtl.PixelFormatRG32Sint;
            case RGBA32_UINT -> Mtl.PixelFormatRGBA32Uint;
            case RGBA32_SINT -> Mtl.PixelFormatRGBA32Sint;
            case R16_FLOAT -> Mtl.PixelFormatR16Float;
            case RG16_FLOAT -> Mtl.PixelFormatRG16Float;
            case RGBA16_FLOAT -> Mtl.PixelFormatRGBA16Float;
            case R32_FLOAT -> Mtl.PixelFormatR32Float;
            case RG32_FLOAT -> Mtl.PixelFormatRG32Float;
            case RGBA32_FLOAT -> Mtl.PixelFormatRGBA32Float;
            case RGB10A2_UNORM -> Mtl.PixelFormatRGB10A2Unorm;
            case RGB10A2_UINT -> Mtl.PixelFormatRGB10A2Uint;
            case RG11B10_FLOAT -> Mtl.PixelFormatRG11B10Float;
            case D32_FLOAT -> Mtl.PixelFormatDepth32Float;
            case D32_FLOAT_S8_UINT -> Mtl.PixelFormatDepth32Float_Stencil8;
            case D16_UNORM -> Mtl.PixelFormatDepth16Unorm;
            case S8_UINT -> Mtl.PixelFormatStencil8;
            case RGB8_UNORM, RGB8_SNORM, RGB16_UNORM, RGB16_SNORM, RGB8_UINT, RGB8_SINT, RGB16_UINT, RGB16_SINT, RGB32_UINT, RGB32_SINT, RGB16_FLOAT, RGB32_FLOAT, D24_UNORM_S8_UINT -> 0;
        };
    }

    /** Mtl.VertexFormat*, 0 = not a vertex format. */
    public static int vertex(GpuFormat f) {
        return switch (f) {
            case R8_UNORM -> Mtl.VertexFormatUCharNormalized;
            case R8_SNORM -> Mtl.VertexFormatCharNormalized;
            case RG8_UNORM -> Mtl.VertexFormatUChar2Normalized;
            case RG8_SNORM -> Mtl.VertexFormatChar2Normalized;
            case RGB8_UNORM -> Mtl.VertexFormatUChar3Normalized;
            case RGB8_SNORM -> Mtl.VertexFormatChar3Normalized;
            case RGBA8_UNORM -> Mtl.VertexFormatUChar4Normalized;
            case RGBA8_SNORM -> Mtl.VertexFormatChar4Normalized;
            case R16_UNORM -> Mtl.VertexFormatUShortNormalized;
            case R16_SNORM -> Mtl.VertexFormatShortNormalized;
            case RG16_UNORM -> Mtl.VertexFormatUShort2Normalized;
            case RG16_SNORM -> Mtl.VertexFormatShort2Normalized;
            case RGB16_UNORM -> Mtl.VertexFormatUShort3Normalized;
            case RGB16_SNORM -> Mtl.VertexFormatShort3Normalized;
            case RGBA16_UNORM -> Mtl.VertexFormatUShort4Normalized;
            case RGBA16_SNORM -> Mtl.VertexFormatShort4Normalized;
            case R8_UINT -> Mtl.VertexFormatUChar;
            case R8_SINT -> Mtl.VertexFormatChar;
            case RG8_UINT -> Mtl.VertexFormatUChar2;
            case RG8_SINT -> Mtl.VertexFormatChar2;
            case RGB8_UINT -> Mtl.VertexFormatUChar3;
            case RGB8_SINT -> Mtl.VertexFormatChar3;
            case RGBA8_UINT -> Mtl.VertexFormatUChar4;
            case RGBA8_SINT -> Mtl.VertexFormatChar4;
            case R16_UINT -> Mtl.VertexFormatUShort;
            case R16_SINT -> Mtl.VertexFormatShort;
            case RG16_UINT -> Mtl.VertexFormatUShort2;
            case RG16_SINT -> Mtl.VertexFormatShort2;
            case RGB16_UINT -> Mtl.VertexFormatUShort3;
            case RGB16_SINT -> Mtl.VertexFormatShort3;
            case RGBA16_UINT -> Mtl.VertexFormatUShort4;
            case RGBA16_SINT -> Mtl.VertexFormatShort4;
            case R32_UINT -> Mtl.VertexFormatUInt;
            case R32_SINT -> Mtl.VertexFormatInt;
            case RG32_UINT -> Mtl.VertexFormatUInt2;
            case RG32_SINT -> Mtl.VertexFormatInt2;
            case RGB32_UINT -> Mtl.VertexFormatUInt3;
            case RGB32_SINT -> Mtl.VertexFormatInt3;
            case RGBA32_UINT -> Mtl.VertexFormatUInt4;
            case RGBA32_SINT -> Mtl.VertexFormatInt4;
            case R16_FLOAT -> Mtl.VertexFormatHalf;
            case RG16_FLOAT -> Mtl.VertexFormatHalf2;
            case RGB16_FLOAT -> Mtl.VertexFormatHalf3;
            case RGBA16_FLOAT -> Mtl.VertexFormatHalf4;
            case R32_FLOAT -> Mtl.VertexFormatFloat;
            case RG32_FLOAT -> Mtl.VertexFormatFloat2;
            case RGB32_FLOAT -> Mtl.VertexFormatFloat3;
            case RGBA32_FLOAT -> Mtl.VertexFormatFloat4;
            case RGB10A2_UNORM -> Mtl.VertexFormatUInt1010102Normalized;
            case RG11B10_FLOAT -> Mtl.VertexFormatFloatRG11B10;
            case RGB10A2_UINT, D32_FLOAT, D32_FLOAT_S8_UINT, D24_UNORM_S8_UINT, D16_UNORM, S8_UINT -> 0;
        };
    }
}
