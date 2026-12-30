#ifndef MACRION_GPU_ROI_CAPTURE_SHADERS_HPP
#define MACRION_GPU_ROI_CAPTURE_SHADERS_HPP

namespace macrion::display::gpu_roi::shaders {

// Fullscreen-triangle vertex shader for GLSL ES 3.00.
// Requires no VBO; draw with glDrawArrays(GL_TRIANGLES, 0, 3).
inline constexpr const char* kFullscreenVertexShader = R"(#version 300 es
precision highp float;
void main() {
    vec2 pos = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
}
)";

// Lossless RGBA8888 ROI extractor using GL_TEXTURE_2D (texelFetch, exact integer coords).
// No filtering, no downscaling, no alpha premultiplication.
// Maps output fragment coordinate inside glViewport(dstX, dstY, roiW, roiH) back to
// exact source texel (srcX + localX, srcY + localY) with explicit Y-orientation flag.
inline constexpr const char* kRgbaExtractFragment2D = R"(#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSource;
uniform ivec2 uSrcOrigin;      // Top-left (srcX, srcY) in source frame space
uniform ivec2 uDstOrigin;      // (dstX, dstY) in atlas viewport space
uniform ivec2 uFrameSize;      // (frameWidth, frameHeight)
uniform int uFlipY;            // 1 if source row 0 is at bottom of GL texture, 0 if at top
out vec4 fragColor;
void main() {
    ivec2 local = ivec2(floor(gl_FragCoord.xy)) - uDstOrigin;
    int sx = clamp(uSrcOrigin.x + local.x, 0, uFrameSize.x - 1);
    int syTop = clamp(uSrcOrigin.y + local.y, 0, uFrameSize.y - 1);
    int sy = (uFlipY != 0) ? (uFrameSize.y - 1 - syTop) : syTop;
    fragColor = texelFetch(uSource, ivec2(sx, sy), 0);
}
)";

// Exact OpenCV BT.601 fixed-point RGBA -> Luma8 extractor using GL_TEXTURE_2D.
// Matches: Y = (4899 * R + 9617 * G + 1868 * B + 8192) >> 14
// Writes Y/255.0 to R channel of an R8 render target.
inline constexpr const char* kLumaExtractFragment2D = R"(#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSource;
uniform ivec2 uSrcOrigin;
uniform ivec2 uDstOrigin;
uniform ivec2 uFrameSize;
uniform int uFlipY;
out float fragLuma;
void main() {
    ivec2 local = ivec2(floor(gl_FragCoord.xy)) - uDstOrigin;
    int sx = clamp(uSrcOrigin.x + local.x, 0, uFrameSize.x - 1);
    int syTop = clamp(uSrcOrigin.y + local.y, 0, uFrameSize.y - 1);
    int sy = (uFlipY != 0) ? (uFrameSize.y - 1 - syTop) : syTop;
    vec4 rgba = texelFetch(uSource, ivec2(sx, sy), 0);
    int r = int(clamp(floor(rgba.r * 255.0 + 0.5), 0.0, 255.0));
    int g = int(clamp(floor(rgba.g * 255.0 + 0.5), 0.0, 255.0));
    int b = int(clamp(floor(rgba.b * 255.0 + 0.5), 0.0, 255.0));
    int y = (4899 * r + 9617 * g + 1868 * b + 8192) >> 14;
    fragLuma = float(clamp(y, 0, 255)) / 255.0;
}
)";

// Lossless RGBA8888 ROI extractor using GL_TEXTURE_EXTERNAL_OES for mobile drivers
// that require external sampling for AHardwareBuffer / EGLImage imports.
inline constexpr const char* kRgbaExtractFragmentExternalOes = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;
uniform samplerExternalOES uSource;
uniform ivec2 uSrcOrigin;
uniform ivec2 uDstOrigin;
uniform ivec2 uFrameSize;
uniform int uFlipY;
out vec4 fragColor;
void main() {
    ivec2 local = ivec2(floor(gl_FragCoord.xy)) - uDstOrigin;
    int sx = clamp(uSrcOrigin.x + local.x, 0, uFrameSize.x - 1);
    int syTop = clamp(uSrcOrigin.y + local.y, 0, uFrameSize.y - 1);
    int sy = (uFlipY != 0) ? (uFrameSize.y - 1 - syTop) : syTop;
    vec2 uv = (vec2(float(sx), float(sy)) + 0.5) / vec2(uFrameSize);
    fragColor = texture(uSource, uv);
}
)";

// Exact OpenCV BT.601 fixed-point RGBA -> Luma8 extractor using GL_TEXTURE_EXTERNAL_OES.
inline constexpr const char* kLumaExtractFragmentExternalOes = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;
uniform samplerExternalOES uSource;
uniform ivec2 uSrcOrigin;
uniform ivec2 uDstOrigin;
uniform ivec2 uFrameSize;
uniform int uFlipY;
out float fragLuma;
void main() {
    ivec2 local = ivec2(floor(gl_FragCoord.xy)) - uDstOrigin;
    int sx = clamp(uSrcOrigin.x + local.x, 0, uFrameSize.x - 1);
    int syTop = clamp(uSrcOrigin.y + local.y, 0, uFrameSize.y - 1);
    int sy = (uFlipY != 0) ? (uFrameSize.y - 1 - syTop) : syTop;
    vec2 uv = (vec2(float(sx), float(sy)) + 0.5) / vec2(uFrameSize);
    vec4 rgba = texture(uSource, uv);
    int r = int(clamp(floor(rgba.r * 255.0 + 0.5), 0.0, 255.0));
    int g = int(clamp(floor(rgba.g * 255.0 + 0.5), 0.0, 255.0));
    int b = int(clamp(floor(rgba.b * 255.0 + 0.5), 0.0, 255.0));
    int y = (4899 * r + 9617 * g + 1868 * b + 8192) >> 14;
    fragLuma = float(clamp(y, 0, 255)) / 255.0;
}
)";

}  // namespace macrion::display::gpu_roi::shaders

#endif  // MACRION_GPU_ROI_CAPTURE_SHADERS_HPP
