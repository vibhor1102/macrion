#include "gpu_roi_capture_gles.hpp"

#include <android/api-level.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cerrno>
#include <poll.h>
#include <unistd.h>

#include <cstring>
#include <vector>

#include "gpu_roi_capture_shaders.hpp"

#define GPU_ROI_TAG "GpuRoiCaptureGles"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, GPU_ROI_TAG, __VA_ARGS__)

namespace macrion::display::gpu_roi {

namespace {

bool hasExtension(const char* extensions, const char* target) {
    if (extensions == nullptr || target == nullptr) return false;
    const size_t targetLen = std::strlen(target);
    const char* p = extensions;
    while ((p = std::strstr(p, target)) != nullptr) {
        const char end = p[targetLen];
        if ((p == extensions || p[-1] == ' ') && (end == '\0' || end == ' ')) {
            return true;
        }
        p += targetLen;
    }
    return false;
}

GLuint compileShader(GLenum type, const char* source, std::string* outError) {
    const GLuint shader = glCreateShader(type);
    if (shader == 0) {
        *outError = "glCreateShader returned 0";
        return 0;
    }
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled != GL_TRUE) {
        GLint logLen = 0;
        glGetShaderiv(shader, GL_INFO_LOG_LENGTH, &logLen);
        std::string info(static_cast<size_t>(logLen > 0 ? logLen : 1), '\0');
        if (logLen > 0) {
            glGetShaderInfoLog(shader, logLen, nullptr, info.data());
        }
        glDeleteShader(shader);
        *outError = std::string("Shader compile failed: ") + info;
        return 0;
    }
    return shader;
}

GLuint linkProgram(const char* vsSource, const char* fsSource, std::string* outError) {
    const GLuint vs = compileShader(GL_VERTEX_SHADER, vsSource, outError);
    if (vs == 0) return 0;
    const GLuint fs = compileShader(GL_FRAGMENT_SHADER, fsSource, outError);
    if (fs == 0) {
        glDeleteShader(vs);
        return 0;
    }
    const GLuint program = glCreateProgram();
    if (program == 0) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        *outError = "glCreateProgram returned 0";
        return 0;
    }
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = GL_FALSE;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    if (linked != GL_TRUE) {
        GLint logLen = 0;
        glGetProgramiv(program, GL_INFO_LOG_LENGTH, &logLen);
        std::string info(static_cast<size_t>(logLen > 0 ? logLen : 1), '\0');
        if (logLen > 0) {
            glGetProgramInfoLog(program, logLen, nullptr, info.data());
        }
        glDeleteProgram(program);
        *outError = std::string("Program link failed: ") + info;
        return 0;
    }
    return program;
}

bool waitFdReadable(int fd, int timeoutMs) {
    if (fd < 0) return true;
    struct pollfd pfd{};
    pfd.fd = fd;
    pfd.events = POLLIN;
    int ret = -1;
    do {
        ret = poll(&pfd, 1, timeoutMs);
    } while (ret < 0 && errno == EINTR);
    if (ret <= 0) return false;
    if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) return false;
    return (pfd.revents & POLLIN) != 0;
}

}  // namespace

GpuRoiCaptureEngine::~GpuRoiCaptureEngine() {
    destroy();
}

bool GpuRoiCaptureEngine::loadAndroidSymbols(std::string* outError) {
    if (android_get_device_api_level() < 29) {
        *outError = "Android API level < 29 (requires ImageReader usage constructor and AHardwareBuffer)";
        return false;
    }
    libAndroid_ = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    if (libAndroid_ == nullptr) {
        *outError = "dlopen(libandroid.so) failed";
        return false;
    }
    fnAhbDescribe_ = reinterpret_cast<decltype(fnAhbDescribe_)>(
            dlsym(libAndroid_, "AHardwareBuffer_describe"));
    fnAhbAcquire_ = reinterpret_cast<decltype(fnAhbAcquire_)>(
            dlsym(libAndroid_, "AHardwareBuffer_acquire"));
    fnAhbRelease_ = reinterpret_cast<decltype(fnAhbRelease_)>(
            dlsym(libAndroid_, "AHardwareBuffer_release"));
    if (!fnAhbDescribe_ || !fnAhbAcquire_ || !fnAhbRelease_) {
        *outError = "Missing required AHardwareBuffer_* symbols in libandroid.so";
        return false;
    }
    return true;
}

bool GpuRoiCaptureEngine::initEglContext(std::string* outError) {
    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display_ == EGL_NO_DISPLAY) {
        *outError = "eglGetDisplay failed";
        return false;
    }
    EGLint major = 0;
    EGLint minor = 0;
    if (eglInitialize(display_, &major, &minor) != EGL_TRUE) {
        *outError = "eglInitialize failed";
        return false;
    }
    report_.eglMajor = major;
    report_.eglMinor = minor;

    const char* eglExts = eglQueryString(display_, EGL_EXTENSIONS);
    if (!hasExtension(eglExts, "EGL_KHR_image_base") ||
            !hasExtension(eglExts, "EGL_ANDROID_image_native_buffer") ||
            !hasExtension(eglExts, "EGL_ANDROID_get_native_client_buffer")) {
        *outError = "Missing required EGL AHardwareBuffer image extensions";
        return false;
    }
    report_.supportsFenceSync = hasExtension(eglExts, "EGL_KHR_fence_sync");
    report_.supportsWaitSync = hasExtension(eglExts, "EGL_KHR_wait_sync");
    report_.supportsNativeFenceSync = report_.supportsFenceSync &&
            report_.supportsWaitSync &&
            hasExtension(eglExts, "EGL_ANDROID_native_fence_sync");
    report_.supportsSurfacelessContext = hasExtension(eglExts, "EGL_KHR_surfaceless_context");

    fnGetNativeClientBuffer_ = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
            eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    fnCreateImageKhr_ = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
            eglGetProcAddress("eglCreateImageKHR"));
    fnDestroyImageKhr_ = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
            eglGetProcAddress("eglDestroyImageKHR"));
    fnEglImageTargetTexture2d_ = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
            eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (!fnGetNativeClientBuffer_ || !fnCreateImageKhr_ || !fnDestroyImageKhr_ ||
            !fnEglImageTargetTexture2d_) {
        *outError = "Failed to resolve EGLImage/AHB extension function pointers";
        return false;
    }
    if (report_.supportsFenceSync && report_.supportsWaitSync) {
        fnCreateSyncKhr_ = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(
                eglGetProcAddress("eglCreateSyncKHR"));
        fnWaitSyncKhr_ = reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(
                eglGetProcAddress("eglWaitSyncKHR"));
        fnDestroySyncKhr_ = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(
                eglGetProcAddress("eglDestroySyncKHR"));
        if (!fnCreateSyncKhr_ || !fnWaitSyncKhr_ || !fnDestroySyncKhr_) {
            report_.supportsFenceSync = false;
            report_.supportsWaitSync = false;
            report_.supportsNativeFenceSync = false;
        }
    }

    const EGLint configAttribs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_SURFACE_TYPE, report_.supportsSurfacelessContext ? 0 : EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_NONE
    };
    EGLConfig config = nullptr;
    EGLint numConfigs = 0;
    if (eglChooseConfig(display_, configAttribs, &config, 1, &numConfigs) != EGL_TRUE ||
            numConfigs < 1) {
        *outError = "No EGL GLES3 RGBA8888 config available";
        return false;
    }

    const EGLint ctxAttribs[] = {
            EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL_NONE
    };
    context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, ctxAttribs);
    if (context_ == EGL_NO_CONTEXT) {
        *outError = "eglCreateContext(GLES3) failed";
        return false;
    }

    if (report_.supportsSurfacelessContext) {
        if (eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, context_) != EGL_TRUE) {
            // Fall back to a 1x1 Pbuffer surface if surfaceless makeCurrent fails on driver.
            report_.supportsSurfacelessContext = false;
        }
    }
    if (!report_.supportsSurfacelessContext) {
        const EGLint pbufAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        surface_ = eglCreatePbufferSurface(display_, config, pbufAttribs);
        if (surface_ == EGL_NO_SURFACE) {
            *outError = "eglCreatePbufferSurface(1x1) failed";
            return false;
        }
        if (eglMakeCurrent(display_, surface_, surface_, context_) != EGL_TRUE) {
            *outError = "eglMakeCurrent(pbuffer) failed";
            return false;
        }
    }

    const char* glExts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    const char* vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
    const char* renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const char* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    report_.glVendor = vendor ? vendor : "";
    report_.glRenderer = renderer ? renderer : "";
    report_.glVersion = version ? version : "";

    const bool hasEglImage = hasExtension(glExts, "GL_OES_EGL_image");
    const bool hasExternalEssl3 = hasExtension(glExts, "GL_OES_EGL_image_external_essl3");
    if (!hasEglImage && !hasExternalEssl3) {
        *outError = "Missing GL_OES_EGL_image and GL_OES_EGL_image_external_essl3";
        return false;
    }
    // Prefer external OES on mobile drivers when available for broad AHardwareBuffer format support.
    report_.usesExternalOes = hasExternalEssl3;
    sourceTexTarget_ = report_.usesExternalOes ? GL_TEXTURE_EXTERNAL_OES : GL_TEXTURE_2D;

    GLint maxTexSize = 0;
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTexSize);
    report_.maxTextureSize = maxTexSize;
    if (maxTexSize < 512) {
        *outError = "GL_MAX_TEXTURE_SIZE too small";
        return false;
    }
    return true;
}

bool GpuRoiCaptureEngine::compilePrograms(std::string* outError) {
    const char* rgbaFs = report_.usesExternalOes
            ? shaders::kRgbaExtractFragmentExternalOes
            : shaders::kRgbaExtractFragment2D;
    const char* lumaFs = report_.usesExternalOes
            ? shaders::kLumaExtractFragmentExternalOes
            : shaders::kLumaExtractFragment2D;

    rgbaProgram_.program = linkProgram(shaders::kFullscreenVertexShader, rgbaFs, outError);
    if (rgbaProgram_.program == 0) return false;
    rgbaProgram_.uSource = glGetUniformLocation(rgbaProgram_.program, "uSource");
    rgbaProgram_.uSrcOrigin = glGetUniformLocation(rgbaProgram_.program, "uSrcOrigin");
    rgbaProgram_.uDstOrigin = glGetUniformLocation(rgbaProgram_.program, "uDstOrigin");
    rgbaProgram_.uFrameSize = glGetUniformLocation(rgbaProgram_.program, "uFrameSize");
    rgbaProgram_.uFlipY = glGetUniformLocation(rgbaProgram_.program, "uFlipY");

    lumaProgram_.program = linkProgram(shaders::kFullscreenVertexShader, lumaFs, outError);
    if (lumaProgram_.program == 0) return false;
    lumaProgram_.uSource = glGetUniformLocation(lumaProgram_.program, "uSource");
    lumaProgram_.uSrcOrigin = glGetUniformLocation(lumaProgram_.program, "uSrcOrigin");
    lumaProgram_.uDstOrigin = glGetUniformLocation(lumaProgram_.program, "uDstOrigin");
    lumaProgram_.uFrameSize = glGetUniformLocation(lumaProgram_.program, "uFrameSize");
    lumaProgram_.uFlipY = glGetUniformLocation(lumaProgram_.program, "uFlipY");

    glGenVertexArrays(1, &vao_);
    glGenTextures(1, &sourceTex_);
    glBindTexture(sourceTexTarget_, sourceTex_);
    glTexParameteri(sourceTexTarget_, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(sourceTexTarget_, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(sourceTexTarget_, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(sourceTexTarget_, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(sourceTexTarget_, 0);
    if (glGetError() != GL_NO_ERROR) {
        *outError = "GL error configuring source texture";
        return false;
    }

    // Verify GL_RED/GL_UNSIGNED_BYTE readback support on GL_R8 FBO (not mandated by GLES 3.0).
    GLuint probeFbo = 0;
    GLuint probeTex = 0;
    glGenFramebuffers(1, &probeFbo);
    glGenTextures(1, &probeTex);
    glBindTexture(GL_TEXTURE_2D, probeTex);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, 4, 4);
    glBindFramebuffer(GL_FRAMEBUFFER, probeFbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, probeTex, 0);
    bool r8ReadbackOk = false;
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
        GLint implFmt = 0;
        GLint implType = 0;
        glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, &implFmt);
        glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, &implType);
        if (implFmt == GL_RED && implType == GL_UNSIGNED_BYTE) {
            uint8_t scratch[16] = {};
            glPixelStorei(GL_PACK_ALIGNMENT, 1);
            glReadPixels(0, 0, 4, 4, GL_RED, GL_UNSIGNED_BYTE, scratch);
            r8ReadbackOk = (glGetError() == GL_NO_ERROR);
        }
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDeleteFramebuffers(1, &probeFbo);
    glDeleteTextures(1, &probeTex);
    report_.supportsDirectR8Readback = r8ReadbackOk;
    if (!r8ReadbackOk) {
        *outError = "Driver does not report GL_RED/GL_UNSIGNED_BYTE readback for GL_R8 FBO";
        return false;
    }
    return true;
}

GpuCapabilityReport GpuRoiCaptureEngine::initializeAndProbe() {
    destroy();
    report_ = GpuCapabilityReport{};
    std::string error;
    if (!loadAndroidSymbols(&error) || !initEglContext(&error) || !compilePrograms(&error)) {
        report_.supported = false;
        report_.failureReason = error.empty() ? "Unknown GLES initialization failure" : error;
        destroy();
        return report_;
    }
    report_.supported = true;
    return report_;
}

bool GpuRoiCaptureEngine::waitAcquireFence(int acquireFenceFd) {
    if (acquireFenceFd < 0) return true;
    if (report_.supportsNativeFenceSync && fnCreateSyncKhr_ && fnWaitSyncKhr_ && fnDestroySyncKhr_) {
        const int dupFd = dup(acquireFenceFd);
        if (dupFd >= 0) {
            const EGLint attribs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, dupFd, EGL_NONE};
            EGLSyncKHR sync = fnCreateSyncKhr_(display_, EGL_SYNC_NATIVE_FENCE_ANDROID, attribs);
            if (sync != EGL_NO_SYNC_KHR) {
                const EGLint waitOk = fnWaitSyncKhr_(display_, sync, 0);
                fnDestroySyncKhr_(display_, sync);
                if (waitOk == EGL_TRUE) return true;
            } else {
                close(dupFd);
            }
        }
    }
    // Safe fallback: bounded CPU poll on fence FD (never hang indefinitely on broken driver).
    return waitFdReadable(acquireFenceFd, 250);
}

AhbImportResult GpuRoiCaptureEngine::importHardwareBuffer(
        AHardwareBuffer* buffer,
        int acquireFenceFd) {
    AhbImportResult result;
    if (!report_.supported) {
        result.error = "Engine not initialized or unsupported";
        return result;
    }
    if (buffer == nullptr) {
        result.error = "Null AHardwareBuffer";
        return result;
    }
    releaseFrame();

    if (!waitAcquireFence(acquireFenceFd)) {
        result.error = "Timed out waiting for capture acquire fence";
        return result;
    }

    AHardwareBuffer_Desc desc{};
    fnAhbDescribe_(buffer, &desc);
    if (desc.width == 0 || desc.height == 0) {
        result.error = "AHardwareBuffer has zero dimensions";
        return result;
    }
    if (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM &&
            desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM) {
        result.error = "Unsupported AHardwareBuffer pixel format (expected RGBA8888/RGBX8888)";
        return result;
    }

    EGLClientBuffer clientBuffer = fnGetNativeClientBuffer_(buffer);
    if (clientBuffer == nullptr) {
        result.error = "eglGetNativeClientBufferANDROID returned null";
        return result;
    }

    const EGLint imgAttribs[] = {
            EGL_IMAGE_PRESERVED_KHR, EGL_TRUE,
            EGL_NONE
    };
    EGLImageKHR image = fnCreateImageKhr_(
            display_, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuffer, imgAttribs);
    if (image == EGL_NO_IMAGE_KHR) {
        result.error = "eglCreateImageKHR(EGL_NATIVE_BUFFER_ANDROID) failed";
        return result;
    }

    glBindTexture(sourceTexTarget_, sourceTex_);
    fnEglImageTargetTexture2d_(sourceTexTarget_, image);
    const GLenum glErr = glGetError();
    glBindTexture(sourceTexTarget_, 0);
    if (glErr != GL_NO_ERROR) {
        fnDestroyImageKhr_(display_, image);
        result.error = "glEGLImageTargetTexture2DOES failed";
        return result;
    }

    fnAhbAcquire_(buffer);
    activeAhb_ = buffer;
    activeEglImage_ = image;
    activeFrameWidth_ = static_cast<int32_t>(desc.width);
    activeFrameHeight_ = static_cast<int32_t>(desc.height);

    result.ok = true;
    result.width = activeFrameWidth_;
    result.height = activeFrameHeight_;
    result.format = desc.format;
    return result;
}

bool GpuRoiCaptureEngine::ensureFboCapacity(
        GLuint* fbo,
        GLuint* colorTex,
        int32_t* curWidth,
        int32_t* curHeight,
        GLenum internalFormat,
        int32_t width,
        int32_t height,
        std::string* outError) {
    if (*fbo != 0 && *colorTex != 0 && *curWidth >= width && *curHeight >= height) {
        return true;
    }
    if (*fbo == 0) glGenFramebuffers(1, fbo);
    // glTexStorage2D allocates immutable storage; recreate the texture object when growing.
    *curWidth = 0;
    *curHeight = 0;
    if (*colorTex != 0) {
        glDeleteTextures(1, colorTex);
        *colorTex = 0;
    }
    glGenTextures(1, colorTex);

    glBindTexture(GL_TEXTURE_2D, *colorTex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexStorage2D(GL_TEXTURE_2D, 1, internalFormat, width, height);
    glBindTexture(GL_TEXTURE_2D, 0);

    glBindFramebuffer(GL_FRAMEBUFFER, *fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, *colorTex, 0);
    const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (status != GL_FRAMEBUFFER_COMPLETE) {
        *outError = "Compact ROI FBO incomplete";
        return false;
    }
    *curWidth = width;
    *curHeight = height;
    return true;
}

bool GpuRoiCaptureEngine::drawAndReadSlotList(
        const std::vector<PackedRoiSlot>& slots,
        int32_t frameWidth,
        int32_t frameHeight,
        int32_t atlasWidth,
        int32_t atlasHeight,
        int32_t rowStrideBytes,
        int32_t rowAlignment,
        int32_t flipY,
        bool isLuma,
        uint8_t* outBuffer,
        int64_t outCapacityBytes,
        std::string* outError) {
    if (!hasImportedFrame()) {
        *outError = "No active imported AHardwareBuffer frame";
        return false;
    }
    if (slots.empty()) return true;
    if (outBuffer == nullptr || atlasWidth <= 0 || atlasHeight <= 0 || rowStrideBytes <= 0) {
        *outError = "Invalid output buffer or atlas dimensions";
        return false;
    }
    int64_t requiredBytes = 0;
    if (!checkedMulInt64(rowStrideBytes, atlasHeight, &requiredBytes) ||
            outCapacityBytes < requiredBytes) {
        *outError = "Output buffer capacity too small for packed ROI atlas";
        return false;
    }
    const int32_t align = isValidAlignment(rowAlignment) ? rowAlignment : 4;
    const int32_t bpp = isLuma ? 1 : 4;
    const int64_t expectedStride = alignUp(static_cast<int64_t>(atlasWidth) * bpp, align);
    if (rowStrideBytes != expectedStride) {
        *outError = "Atlas row stride does not match GL_PACK_ALIGNMENT";
        return false;
    }

    GLuint* fbo = isLuma ? &lumaFbo_ : &rgbaFbo_;
    GLuint* tex = isLuma ? &lumaFboTex_ : &rgbaFboTex_;
    int32_t* curW = isLuma ? &lumaFboWidth_ : &rgbaFboWidth_;
    int32_t* curH = isLuma ? &lumaFboHeight_ : &rgbaFboHeight_;
    const GLenum internalFormat = isLuma ? GL_R8 : GL_RGBA8;
    if (!ensureFboCapacity(fbo, tex, curW, curH, internalFormat, atlasWidth, atlasHeight, outError)) {
        return false;
    }

    const ProgramHandles& prog = isLuma ? lumaProgram_ : rgbaProgram_;
    glBindFramebuffer(GL_FRAMEBUFFER, *fbo);
    glUseProgram(prog.program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(sourceTexTarget_, sourceTex_);
    glUniform1i(prog.uSource, 0);
    glUniform2i(prog.uFrameSize, frameWidth, frameHeight);
    glUniform1i(prog.uFlipY, flipY != 0 ? 1 : 0);

    glBindVertexArray(vao_);
    glEnable(GL_SCISSOR_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);

    for (const auto& slot : slots) {
        if (slot.width <= 0 || slot.height <= 0 ||
                slot.srcX < 0 || slot.srcY < 0 ||
                slot.dstX < 0 || slot.dstY < 0 ||
                static_cast<int64_t>(slot.srcX) + slot.width > frameWidth ||
                static_cast<int64_t>(slot.srcY) + slot.height > frameHeight ||
                static_cast<int64_t>(slot.dstX) + slot.width > atlasWidth ||
                static_cast<int64_t>(slot.dstY) + slot.height > atlasHeight) {
            glBindVertexArray(0);
            glBindTexture(sourceTexTarget_, 0);
            glUseProgram(0);
            glDisable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            *outError = "Slot bounds exceed frame or atlas dimensions";
            return false;
        }
        glViewport(slot.dstX, slot.dstY, slot.width, slot.height);
        glScissor(slot.dstX, slot.dstY, slot.width, slot.height);
        glUniform2i(prog.uSrcOrigin, slot.srcX, slot.srcY);
        glUniform2i(prog.uDstOrigin, slot.dstX, slot.dstY);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    glDisable(GL_SCISSOR_TEST);
    glBindVertexArray(0);
    glBindTexture(sourceTexTarget_, 0);
    glUseProgram(0);

    glPixelStorei(GL_PACK_ALIGNMENT, align);
    glPixelStorei(GL_PACK_ROW_LENGTH, 0);
    glPixelStorei(GL_PACK_SKIP_ROWS, 0);
    glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    glReadPixels(
            0, 0, atlasWidth, atlasHeight,
            isLuma ? GL_RED : GL_RGBA,
            GL_UNSIGNED_BYTE,
            outBuffer);

    const GLenum err = glGetError();
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (err != GL_NO_ERROR) {
        *outError = "GL error during ROI extraction/readback";
        return false;
    }
    return true;
}

bool GpuRoiCaptureEngine::extractRgbaAtlas(
        const AtlasPlan& plan,
        uint8_t* outRgbaBuffer,
        int64_t outCapacityBytes,
        int32_t flipY,
        std::string* outError) {
    return drawAndReadSlotList(
            plan.rgbaSlots,
            activeFrameWidth_,
            activeFrameHeight_,
            plan.rgbaAtlasWidth,
            plan.rgbaAtlasHeight,
            plan.rgbaRowStrideBytes,
            plan.rowAlignment,
            flipY,
            false,
            outRgbaBuffer,
            outCapacityBytes,
            outError);
}

bool GpuRoiCaptureEngine::extractLumaAtlas(
        const AtlasPlan& plan,
        uint8_t* outLumaBuffer,
        int64_t outCapacityBytes,
        int32_t flipY,
        std::string* outError) {
    return drawAndReadSlotList(
            plan.lumaSlots,
            activeFrameWidth_,
            activeFrameHeight_,
            plan.lumaAtlasWidth,
            plan.lumaAtlasHeight,
            plan.lumaRowStrideBytes,
            plan.rowAlignment,
            flipY,
            true,
            outLumaBuffer,
            outCapacityBytes,
            outError);
}

bool GpuRoiCaptureEngine::extractSingleRgbaRoi(
        int32_t /* frameWidth */,
        int32_t /* frameHeight */,
        int32_t roiX,
        int32_t roiY,
        int32_t roiWidth,
        int32_t roiHeight,
        int32_t rowAlignment,
        int32_t flipY,
        uint8_t* outRgbaBuffer,
        int64_t outCapacityBytes,
        std::string* outError) {
    if (!hasImportedFrame()) {
        *outError = "No active imported AHardwareBuffer frame";
        return false;
    }
    RoiRequest req;
    req.x = roiX;
    req.y = roiY;
    req.width = roiWidth;
    req.height = roiHeight;
    req.format = RoiPixelFormat::Rgba8888;
    req.requiresColorOrHsv = true;
    RoiRequest clamped;
    if (!clampRoiToFrame(req, activeFrameWidth_, activeFrameHeight_, &clamped)) {
        *outError = "Candidate ROI is empty after clamping";
        return false;
    }
    if (clamped.width > report_.maxTextureSize || clamped.height > report_.maxTextureSize) {
        *outError = "Candidate ROI exceeds GL_MAX_TEXTURE_SIZE";
        return false;
    }
    const int32_t align = isValidAlignment(rowAlignment) ? rowAlignment : 4;
    int64_t unalignedStride = 0;
    if (!checkedMulInt64(clamped.width, 4, &unalignedStride)) {
        *outError = "Candidate ROI stride overflow";
        return false;
    }
    const int64_t stride64 = alignUp(unalignedStride, align);
    if (stride64 <= 0 || stride64 > std::numeric_limits<int32_t>::max()) {
        *outError = "Candidate ROI stride exceeds int32_t";
        return false;
    }
    const int32_t stride = static_cast<int32_t>(stride64);
    PackedRoiSlot slot;
    slot.srcX = clamped.x;
    slot.srcY = clamped.y;
    slot.dstX = 0;
    slot.dstY = 0;
    slot.width = clamped.width;
    slot.height = clamped.height;
    slot.format = RoiPixelFormat::Rgba8888;
    slot.pixelStrideBytes = 4;
    slot.rowStrideBytes = stride;
    return drawAndReadSlotList(
            {slot},
            activeFrameWidth_,
            activeFrameHeight_,
            clamped.width,
            clamped.height,
            stride,
            align,
            flipY,
            false,
            outRgbaBuffer,
            outCapacityBytes,
            outError);
}

void GpuRoiCaptureEngine::releaseFrame() {
    if (activeEglImage_ != EGL_NO_IMAGE_KHR || activeAhb_ != nullptr) {
        if (display_ != EGL_NO_DISPLAY && context_ != EGL_NO_CONTEXT) {
            // Ensure all GPU reads of the imported EGLImage complete before releasing to producer.
            glFinish();
            if (activeEglImage_ != EGL_NO_IMAGE_KHR && fnDestroyImageKhr_) {
                fnDestroyImageKhr_(display_, activeEglImage_);
            }
        }
        activeEglImage_ = EGL_NO_IMAGE_KHR;
        if (activeAhb_ != nullptr && fnAhbRelease_) {
            fnAhbRelease_(activeAhb_);
        }
        activeAhb_ = nullptr;
        activeFrameWidth_ = 0;
        activeFrameHeight_ = 0;
    }
}

void GpuRoiCaptureEngine::destroy() {
    releaseFrame();
    if (display_ != EGL_NO_DISPLAY && context_ != EGL_NO_CONTEXT) {
        if (rgbaFbo_ != 0) { glDeleteFramebuffers(1, &rgbaFbo_); rgbaFbo_ = 0; }
        if (rgbaFboTex_ != 0) { glDeleteTextures(1, &rgbaFboTex_); rgbaFboTex_ = 0; }
        if (lumaFbo_ != 0) { glDeleteFramebuffers(1, &lumaFbo_); lumaFbo_ = 0; }
        if (lumaFboTex_ != 0) { glDeleteTextures(1, &lumaFboTex_); lumaFboTex_ = 0; }
        if (sourceTex_ != 0) { glDeleteTextures(1, &sourceTex_); sourceTex_ = 0; }
        if (vao_ != 0) { glDeleteVertexArrays(1, &vao_); vao_ = 0; }
        if (rgbaProgram_.program != 0) { glDeleteProgram(rgbaProgram_.program); rgbaProgram_ = {}; }
        if (lumaProgram_.program != 0) { glDeleteProgram(lumaProgram_.program); lumaProgram_ = {}; }
        rgbaFboWidth_ = rgbaFboHeight_ = 0;
        lumaFboWidth_ = lumaFboHeight_ = 0;
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (display_ != EGL_NO_DISPLAY) {
        if (surface_ != EGL_NO_SURFACE) {
            eglDestroySurface(display_, surface_);
            surface_ = EGL_NO_SURFACE;
        }
        if (context_ != EGL_NO_CONTEXT) {
            eglDestroyContext(display_, context_);
            context_ = EGL_NO_CONTEXT;
        }
        // Do NOT call eglTerminate(EGL_DEFAULT_DISPLAY): Android shares the default EGL display
        // across HWUI/Compose/Skia in the same process.
        display_ = EGL_NO_DISPLAY;
    }
    if (libAndroid_ != nullptr) {
        dlclose(libAndroid_);
        libAndroid_ = nullptr;
    }
    fnAhbDescribe_ = nullptr;
    fnAhbAcquire_ = nullptr;
    fnAhbRelease_ = nullptr;
}

}  // namespace macrion::display::gpu_roi
