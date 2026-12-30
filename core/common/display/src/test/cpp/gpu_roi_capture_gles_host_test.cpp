// Host offscreen Mesa EGL/GLES 3.0 software comparator for Macrion's production
// GLSL ES 3.00 ROI/Luma extraction shaders.
// Uses already-installed libEGL.so.1 + libGLESv2.so.2 via dlopen and NDK headers.
// NOTE: Timing on Mesa llvmpipe is NOT representative of mobile GPU latency; this
// harness verifies shader compilation, bit-exact pixel parity, alpha preservation,
// alignment/stride, and coordinate transforms.

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>

#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "../../main/cpp/gpu_roi_capture_plan.hpp"
#include "../../main/cpp/gpu_roi_capture_shaders.hpp"

using namespace macrion::display::gpu_roi;

namespace {

struct GlFns {
    // EGL
    EGLDisplay (*eglGetDisplay)(EGLNativeDisplayType) = nullptr;
    EGLBoolean (*eglInitialize)(EGLDisplay, EGLint*, EGLint*) = nullptr;
    EGLBoolean (*eglChooseConfig)(EGLDisplay, const EGLint*, EGLConfig*, EGLint, EGLint*) = nullptr;
    EGLContext (*eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint*) = nullptr;
    EGLSurface (*eglCreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint*) = nullptr;
    EGLBoolean (*eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext) = nullptr;
    EGLBoolean (*eglDestroySurface)(EGLDisplay, EGLSurface) = nullptr;
    EGLBoolean (*eglDestroyContext)(EGLDisplay, EGLContext) = nullptr;
    EGLBoolean (*eglTerminate)(EGLDisplay) = nullptr;
    // GLES3
    const GLubyte* (*glGetString)(GLenum) = nullptr;
    GLenum (*glGetError)() = nullptr;
    GLuint (*glCreateShader)(GLenum) = nullptr;
    void (*glShaderSource)(GLuint, GLsizei, const GLchar* const*, const GLint*) = nullptr;
    void (*glCompileShader)(GLuint) = nullptr;
    void (*glGetShaderiv)(GLuint, GLenum, GLint*) = nullptr;
    void (*glGetShaderInfoLog)(GLuint, GLsizei, GLsizei*, GLchar*) = nullptr;
    void (*glDeleteShader)(GLuint) = nullptr;
    GLuint (*glCreateProgram)() = nullptr;
    void (*glAttachShader)(GLuint, GLuint) = nullptr;
    void (*glLinkProgram)(GLuint) = nullptr;
    void (*glGetProgramiv)(GLuint, GLenum, GLint*) = nullptr;
    void (*glGetProgramInfoLog)(GLuint, GLsizei, GLsizei*, GLchar*) = nullptr;
    void (*glDeleteProgram)(GLuint) = nullptr;
    void (*glUseProgram)(GLuint) = nullptr;
    GLint (*glGetUniformLocation)(GLuint, const GLchar*) = nullptr;
    void (*glUniform1i)(GLint, GLint) = nullptr;
    void (*glUniform2i)(GLint, GLint, GLint) = nullptr;
    void (*glGenVertexArrays)(GLsizei, GLuint*) = nullptr;
    void (*glBindVertexArray)(GLuint) = nullptr;
    void (*glDeleteVertexArrays)(GLsizei, const GLuint*) = nullptr;
    void (*glGenTextures)(GLsizei, GLuint*) = nullptr;
    void (*glBindTexture)(GLenum, GLuint) = nullptr;
    void (*glDeleteTextures)(GLsizei, const GLuint*) = nullptr;
    void (*glTexParameteri)(GLenum, GLenum, GLint) = nullptr;
    void (*glTexImage2D)(GLenum, GLint, GLint, GLsizei, GLsizei, GLint, GLenum, GLenum, const void*) = nullptr;
    void (*glTexStorage2D)(GLenum, GLsizei, GLenum, GLsizei, GLsizei) = nullptr;
    void (*glActiveTexture)(GLenum) = nullptr;
    void (*glGenFramebuffers)(GLsizei, GLuint*) = nullptr;
    void (*glBindFramebuffer)(GLenum, GLuint) = nullptr;
    void (*glDeleteFramebuffers)(GLsizei, const GLuint*) = nullptr;
    void (*glFramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, GLint) = nullptr;
    GLenum (*glCheckFramebufferStatus)(GLenum) = nullptr;
    void (*glViewport)(GLint, GLint, GLsizei, GLsizei) = nullptr;
    void (*glScissor)(GLint, GLint, GLsizei, GLsizei) = nullptr;
    void (*glEnable)(GLenum) = nullptr;
    void (*glDisable)(GLenum) = nullptr;
    void (*glDrawArrays)(GLenum, GLint, GLsizei) = nullptr;
    void (*glPixelStorei)(GLenum, GLint) = nullptr;
    void (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void*) = nullptr;
};

template <typename T>
void loadSym(void* lib, const char* name, T* out) {
    *out = reinterpret_cast<T>(dlsym(lib, name));
    assert(*out != nullptr);
}

GlFns loadGl() {
    void* libEgl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    void* libGl = dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_LOCAL);
    assert(libEgl != nullptr && libGl != nullptr);
    GlFns f;
    loadSym(libEgl, "eglGetDisplay", &f.eglGetDisplay);
    loadSym(libEgl, "eglInitialize", &f.eglInitialize);
    loadSym(libEgl, "eglChooseConfig", &f.eglChooseConfig);
    loadSym(libEgl, "eglCreateContext", &f.eglCreateContext);
    loadSym(libEgl, "eglCreatePbufferSurface", &f.eglCreatePbufferSurface);
    loadSym(libEgl, "eglMakeCurrent", &f.eglMakeCurrent);
    loadSym(libEgl, "eglDestroySurface", &f.eglDestroySurface);
    loadSym(libEgl, "eglDestroyContext", &f.eglDestroyContext);
    loadSym(libEgl, "eglTerminate", &f.eglTerminate);

    loadSym(libGl, "glGetString", &f.glGetString);
    loadSym(libGl, "glGetError", &f.glGetError);
    loadSym(libGl, "glCreateShader", &f.glCreateShader);
    loadSym(libGl, "glShaderSource", &f.glShaderSource);
    loadSym(libGl, "glCompileShader", &f.glCompileShader);
    loadSym(libGl, "glGetShaderiv", &f.glGetShaderiv);
    loadSym(libGl, "glGetShaderInfoLog", &f.glGetShaderInfoLog);
    loadSym(libGl, "glDeleteShader", &f.glDeleteShader);
    loadSym(libGl, "glCreateProgram", &f.glCreateProgram);
    loadSym(libGl, "glAttachShader", &f.glAttachShader);
    loadSym(libGl, "glLinkProgram", &f.glLinkProgram);
    loadSym(libGl, "glGetProgramiv", &f.glGetProgramiv);
    loadSym(libGl, "glGetProgramInfoLog", &f.glGetProgramInfoLog);
    loadSym(libGl, "glDeleteProgram", &f.glDeleteProgram);
    loadSym(libGl, "glUseProgram", &f.glUseProgram);
    loadSym(libGl, "glGetUniformLocation", &f.glGetUniformLocation);
    loadSym(libGl, "glUniform1i", &f.glUniform1i);
    loadSym(libGl, "glUniform2i", &f.glUniform2i);
    loadSym(libGl, "glGenVertexArrays", &f.glGenVertexArrays);
    loadSym(libGl, "glBindVertexArray", &f.glBindVertexArray);
    loadSym(libGl, "glDeleteVertexArrays", &f.glDeleteVertexArrays);
    loadSym(libGl, "glGenTextures", &f.glGenTextures);
    loadSym(libGl, "glBindTexture", &f.glBindTexture);
    loadSym(libGl, "glDeleteTextures", &f.glDeleteTextures);
    loadSym(libGl, "glTexParameteri", &f.glTexParameteri);
    loadSym(libGl, "glTexImage2D", &f.glTexImage2D);
    loadSym(libGl, "glTexStorage2D", &f.glTexStorage2D);
    loadSym(libGl, "glActiveTexture", &f.glActiveTexture);
    loadSym(libGl, "glGenFramebuffers", &f.glGenFramebuffers);
    loadSym(libGl, "glBindFramebuffer", &f.glBindFramebuffer);
    loadSym(libGl, "glDeleteFramebuffers", &f.glDeleteFramebuffers);
    loadSym(libGl, "glFramebufferTexture2D", &f.glFramebufferTexture2D);
    loadSym(libGl, "glCheckFramebufferStatus", &f.glCheckFramebufferStatus);
    loadSym(libGl, "glViewport", &f.glViewport);
    loadSym(libGl, "glScissor", &f.glScissor);
    loadSym(libGl, "glEnable", &f.glEnable);
    loadSym(libGl, "glDisable", &f.glDisable);
    loadSym(libGl, "glDrawArrays", &f.glDrawArrays);
    loadSym(libGl, "glPixelStorei", &f.glPixelStorei);
    loadSym(libGl, "glReadPixels", &f.glReadPixels);
    return f;
}

GLuint compileProgram(const GlFns& gl, const char* vsSrc, const char* fsSrc) {
    auto compile = [&](GLenum type, const char* src) -> GLuint {
        GLuint s = gl.glCreateShader(type);
        gl.glShaderSource(s, 1, &src, nullptr);
        gl.glCompileShader(s);
        GLint ok = GL_FALSE;
        gl.glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
        if (ok != GL_TRUE) {
            GLchar buf[1024] = {};
            gl.glGetShaderInfoLog(s, sizeof(buf) - 1, nullptr, buf);
            std::fprintf(stderr, "Shader compile error: %s\n", buf);
            assert(false);
        }
        return s;
    };
    GLuint vs = compile(GL_VERTEX_SHADER, vsSrc);
    GLuint fs = compile(GL_FRAGMENT_SHADER, fsSrc);
    GLuint prog = gl.glCreateProgram();
    gl.glAttachShader(prog, vs);
    gl.glAttachShader(prog, fs);
    gl.glLinkProgram(prog);
    gl.glDeleteShader(vs);
    gl.glDeleteShader(fs);
    GLint ok = GL_FALSE;
    gl.glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (ok != GL_TRUE) {
        GLchar buf[1024] = {};
        gl.glGetProgramInfoLog(prog, sizeof(buf) - 1, nullptr, buf);
        std::fprintf(stderr, "Program link error: %s\n", buf);
        assert(false);
    }
    return prog;
}

void runExtractorAndVerify(
        const GlFns& gl,
        GLuint vao,
        GLuint srcTex,
        GLuint prog,
        const std::vector<uint8_t>& frameRgba,
        int32_t frameW,
        int32_t frameH,
        const std::vector<PackedRoiSlot>& slots,
        int32_t atlasW,
        int32_t atlasH,
        int32_t rowStride,
        int32_t alignment,
        int32_t flipY,
        bool isLuma) {
    GLuint fbo = 0, tex = 0;
    gl.glGenFramebuffers(1, &fbo);
    gl.glGenTextures(1, &tex);
    gl.glBindTexture(GL_TEXTURE_2D, tex);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    gl.glTexStorage2D(GL_TEXTURE_2D, 1, isLuma ? GL_R8 : GL_RGBA8, atlasW, atlasH);
    gl.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    gl.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    assert(gl.glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);

    gl.glUseProgram(prog);
    gl.glActiveTexture(GL_TEXTURE0);
    gl.glBindTexture(GL_TEXTURE_2D, srcTex);
    gl.glUniform1i(gl.glGetUniformLocation(prog, "uSource"), 0);
    gl.glUniform2i(gl.glGetUniformLocation(prog, "uFrameSize"), frameW, frameH);
    gl.glUniform1i(gl.glGetUniformLocation(prog, "uFlipY"), flipY);

    gl.glBindVertexArray(vao);
    gl.glEnable(GL_SCISSOR_TEST);
    gl.glDisable(GL_BLEND);
    gl.glDisable(GL_DEPTH_TEST);

    const GLint uSrcOrigin = gl.glGetUniformLocation(prog, "uSrcOrigin");
    const GLint uDstOrigin = gl.glGetUniformLocation(prog, "uDstOrigin");
    for (const auto& s : slots) {
        gl.glViewport(s.dstX, s.dstY, s.width, s.height);
        gl.glScissor(s.dstX, s.dstY, s.width, s.height);
        gl.glUniform2i(uSrcOrigin, s.srcX, s.srcY);
        gl.glUniform2i(uDstOrigin, s.dstX, s.dstY);
        gl.glDrawArrays(GL_TRIANGLES, 0, 3);
    }
    gl.glDisable(GL_SCISSOR_TEST);

    std::vector<uint8_t> out(static_cast<size_t>(rowStride) * atlasH, 0xAA);
    gl.glPixelStorei(GL_PACK_ALIGNMENT, alignment);
    gl.glReadPixels(0, 0, atlasW, atlasH, isLuma ? GL_RED : GL_RGBA, GL_UNSIGNED_BYTE, out.data());
    assert(gl.glGetError() == GL_NO_ERROR);

    gl.glBindFramebuffer(GL_FRAMEBUFFER, 0);
    gl.glDeleteFramebuffers(1, &fbo);
    gl.glDeleteTextures(1, &tex);

    // Verify bit-exact pixel parity against source RGBA (and exact OpenCV BT.601 luma).
    for (const auto& s : slots) {
        for (int ly = 0; ly < s.height; ++ly) {
            for (int lx = 0; lx < s.width; ++lx) {
                const int sx = s.srcX + lx;
                const int syTop = s.srcY + ly;
                const int syMem = flipY ? (frameH - 1 - syTop) : syTop;
                const size_t srcOff = (static_cast<size_t>(syMem) * frameW + sx) * 4;
                const uint8_t r = frameRgba[srcOff + 0];
                const uint8_t g = frameRgba[srcOff + 1];
                const uint8_t b = frameRgba[srcOff + 2];
                const uint8_t a = frameRgba[srcOff + 3];
                const size_t dstOff =
                        static_cast<size_t>(s.dstY + ly) * rowStride +
                        static_cast<size_t>(s.dstX + lx) * (isLuma ? 1 : 4);
                if (isLuma) {
                    const uint8_t expectedY = rgbaToLumaExactOpenCv(r, g, b);
                    if (out[dstOff] != expectedY) {
                        std::fprintf(stderr,
                                "Luma mismatch slot=%d (%d,%d) rgb=(%u,%u,%u) got=%u expected=%u\n",
                                s.id, lx, ly, r, g, b, out[dstOff], expectedY);
                        assert(false);
                    }
                } else {
                    if (out[dstOff + 0] != r || out[dstOff + 1] != g ||
                            out[dstOff + 2] != b || out[dstOff + 3] != a) {
                        std::fprintf(stderr,
                                "RGBA mismatch slot=%d (%d,%d) got=(%u,%u,%u,%u) expected=(%u,%u,%u,%u)\n",
                                s.id, lx, ly,
                                out[dstOff + 0], out[dstOff + 1], out[dstOff + 2], out[dstOff + 3],
                                r, g, b, a);
                        assert(false);
                    }
                }
            }
        }
    }
}

}  // namespace

int main() {
    GlFns gl = loadGl();
    EGLDisplay dpy = gl.eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(dpy != EGL_NO_DISPLAY);
    EGLint maj = 0, min = 0;
    assert(gl.eglInitialize(dpy, &maj, &min) == EGL_TRUE);

    const EGLint cfgAttribs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_NONE
    };
    EGLConfig cfg = nullptr;
    EGLint n = 0;
    assert(gl.eglChooseConfig(dpy, cfgAttribs, &cfg, 1, &n) == EGL_TRUE && n >= 1);

    const EGLint pbufAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    EGLSurface surf = gl.eglCreatePbufferSurface(dpy, cfg, pbufAttribs);
    assert(surf != EGL_NO_SURFACE);

    const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = gl.eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctxAttribs);
    assert(ctx != EGL_NO_CONTEXT);
    assert(gl.eglMakeCurrent(dpy, surf, surf, ctx) == EGL_TRUE);

    std::printf("Host GLES comparator: %s | %s\n",
            reinterpret_cast<const char*>(gl.glGetString(GL_RENDERER)),
            reinterpret_cast<const char*>(gl.glGetString(GL_VERSION)));

    // Compile our actual production GLSL ES 3.00 shaders.
    GLuint rgbaProg = compileProgram(
            gl, shaders::kFullscreenVertexShader, shaders::kRgbaExtractFragment2D);
    GLuint lumaProg = compileProgram(
            gl, shaders::kFullscreenVertexShader, shaders::kLumaExtractFragment2D);

    // Deterministic synthetic 256x192 RGBA8888 frame with full alpha spectrum (0..255).
    constexpr int32_t kW = 256;
    constexpr int32_t kH = 192;
    std::vector<uint8_t> frame(static_cast<size_t>(kW) * kH * 4);
    for (int y = 0; y < kH; ++y) {
        for (int x = 0; x < kW; ++x) {
            const size_t off = (static_cast<size_t>(y) * kW + x) * 4;
            frame[off + 0] = static_cast<uint8_t>((x * 7 + y * 13) & 0xFF);
            frame[off + 1] = static_cast<uint8_t>((x * 29 + y * 3) & 0xFF);
            frame[off + 2] = static_cast<uint8_t>((x * 11 + y * 31) & 0xFF);
            frame[off + 3] = static_cast<uint8_t>((x + y * 5) & 0xFF);  // incl. 0, 1, 127, 254, 255
        }
    }

    GLuint vao = 0;
    gl.glGenVertexArrays(1, &vao);
    GLuint srcTex = 0;
    gl.glGenTextures(1, &srcTex);
    gl.glBindTexture(GL_TEXTURE_2D, srcTex);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    gl.glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    gl.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, kW, kH, 0, GL_RGBA, GL_UNSIGNED_BYTE, frame.data());
    assert(gl.glGetError() == GL_NO_ERROR);

    const std::vector<RoiRequest> rois = {
            {1, 0, 0, 1, 1, RoiPixelFormat::Luma8},
            {2, 7, 13, 17, 19, RoiPixelFormat::Luma8},
            {3, 200, 150, 56, 42, RoiPixelFormat::Luma8},  // touches bottom-right edge
            {4, 3, 5, 5, 7, RoiPixelFormat::Rgba8888, true, false},
            {5, 100, 60, 101, 23, RoiPixelFormat::Rgba8888, true, true},
    };
    CaptureConsumerNeeds needs;
    needs.enabled = true;
    needs.gpuCapable = true;
    needs.rowAlignment = 4;
    const auto plan = planGpuRoiCapture(kW, kH, rois, needs);
    assert(plan.mode == CaptureMode::GpuRoiAtlasMixed);

    // Test both flipY=0 and flipY=1 and verify bit-exact parity.
    for (int flipY : {0, 1}) {
        runExtractorAndVerify(
                gl, vao, srcTex, rgbaProg, frame, kW, kH,
                plan.rgbaSlots, plan.rgbaAtlasWidth, plan.rgbaAtlasHeight,
                plan.rgbaRowStrideBytes, plan.rowAlignment, flipY, false);
        runExtractorAndVerify(
                gl, vao, srcTex, lumaProg, frame, kW, kH,
                plan.lumaSlots, plan.lumaAtlasWidth, plan.lumaAtlasHeight,
                plan.lumaRowStrideBytes, plan.rowAlignment, flipY, true);
    }

    gl.glDeleteTextures(1, &srcTex);
    gl.glDeleteVertexArrays(1, &vao);
    gl.glDeleteProgram(rgbaProg);
    gl.glDeleteProgram(lumaProg);
    gl.eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    gl.eglDestroySurface(dpy, surf);
    gl.eglDestroyContext(dpy, ctx);
    gl.eglTerminate(dpy);

    std::puts("gpu_roi_capture_gles_host_test: BIT-EXACT RGBA + LUMA PARITY PASSED (flipY=0 & 1)");
    return 0;
}
