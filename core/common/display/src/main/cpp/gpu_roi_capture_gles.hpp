#ifndef MACRION_GPU_ROI_CAPTURE_GLES_HPP
#define MACRION_GPU_ROI_CAPTURE_GLES_HPP

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <cstdint>
#include <string>

#include "gpu_roi_capture_plan.hpp"

namespace macrion::display::gpu_roi {

struct GpuCapabilityReport {
    bool supported = false;
    bool usesExternalOes = false;
    bool supportsNativeFenceSync = false;
    bool supportsFenceSync = false;
    bool supportsWaitSync = false;
    bool supportsDirectR8Readback = false;
    bool supportsSurfacelessContext = false;
    int32_t maxTextureSize = 0;
    int32_t eglMajor = 0;
    int32_t eglMinor = 0;
    std::string glVendor;
    std::string glRenderer;
    std::string glVersion;
    std::string failureReason;
};

struct AhbImportResult {
    bool ok = false;
    int32_t width = 0;
    int32_t height = 0;
    uint32_t format = 0;
    std::string error;
};

// Android API 29+ EGL/GLES 3.0 + AHardwareBuffer ROI/Luma pre-pass engine.
// Threading contract: all methods must be called on the same single owner thread
// that holds the EGL context (or serialized externally with a mutex).
class GpuRoiCaptureEngine {
public:
    GpuRoiCaptureEngine() = default;
    ~GpuRoiCaptureEngine();

    GpuRoiCaptureEngine(const GpuRoiCaptureEngine&) = delete;
    GpuRoiCaptureEngine& operator=(const GpuRoiCaptureEngine&) = delete;

    // Initializes EGL/GLES3, probes required extensions, compiles & links extraction shaders.
    // Returns a structured report; if supported == false, the engine stays cleanly uninitialized.
    GpuCapabilityReport initializeAndProbe();

    // Imports an AHardwareBuffer zero-copy as an EGLImage texture.
    // Takes ownership of an acquire ref on `buffer` until releaseFrame().
    // If `acquireFenceFd >= 0`, this engine does NOT close it; caller keeps FD ownership.
    AhbImportResult importHardwareBuffer(AHardwareBuffer* buffer, int acquireFenceFd);

    // Extracts all RGBA8888 slots in `plan` into caller-owned `outRgbaBuffer`.
    // Returns false on any GL error, bounds failure, or missing imported frame.
    bool extractRgbaAtlas(
            const AtlasPlan& plan,
            uint8_t* outRgbaBuffer,
            int64_t outCapacityBytes,
            int32_t flipY,
            std::string* outError);

    // Extracts all Luma8 slots in `plan` into caller-owned `outLumaBuffer`.
    bool extractLumaAtlas(
            const AtlasPlan& plan,
            uint8_t* outLumaBuffer,
            int64_t outCapacityBytes,
            int32_t flipY,
            std::string* outError);

    // Stage-2 on-demand exact RGBA8888 readback of a single candidate ROI from the SAME
    // live imported AHardwareBuffer (e.g. for HSV verification after a Stage-1 luma hit).
    bool extractSingleRgbaRoi(
            int32_t frameWidth,
            int32_t frameHeight,
            int32_t roiX,
            int32_t roiY,
            int32_t roiWidth,
            int32_t roiHeight,
            int32_t rowAlignment,
            int32_t flipY,
            uint8_t* outRgbaBuffer,
            int64_t outCapacityBytes,
            std::string* outError);

    // Waits for pending GPU work (glFinish) before releasing the imported EGLImage and AHB ref.
    void releaseFrame();

    // Destroys all GL/EGL resources cleanly. Safe to call multiple times.
    void destroy();

    [[nodiscard]] const GpuCapabilityReport& capabilityReport() const { return report_; }
    [[nodiscard]] bool hasImportedFrame() const { return activeEglImage_ != EGL_NO_IMAGE_KHR; }

private:
    struct ProgramHandles {
        GLuint program = 0;
        GLint uSource = -1;
        GLint uSrcOrigin = -1;
        GLint uDstOrigin = -1;
        GLint uFrameSize = -1;
        GLint uFlipY = -1;
    };

    bool loadAndroidSymbols(std::string* outError);
    bool initEglContext(std::string* outError);
    bool compilePrograms(std::string* outError);
    bool ensureFboCapacity(
            GLuint* fbo,
            GLuint* colorTex,
            int32_t* curWidth,
            int32_t* curHeight,
            GLenum internalFormat,
            int32_t width,
            int32_t height,
            std::string* outError);
    bool waitAcquireFence(int acquireFenceFd);
    bool drawAndReadSlotList(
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
            std::string* outError);

    // Dynamically resolved libandroid.so symbols (safe on minSdk 24)
    void* libAndroid_ = nullptr;
    void (*fnAhbDescribe_)(const AHardwareBuffer*, AHardwareBuffer_Desc*) = nullptr;
    void (*fnAhbAcquire_)(AHardwareBuffer*) = nullptr;
    void (*fnAhbRelease_)(AHardwareBuffer*) = nullptr;

    // Dynamically resolved EGL / GLES extension procs
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC fnGetNativeClientBuffer_ = nullptr;
    PFNEGLCREATEIMAGEKHRPROC fnCreateImageKhr_ = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC fnDestroyImageKhr_ = nullptr;
    PFNEGLCREATESYNCKHRPROC fnCreateSyncKhr_ = nullptr;
    PFNEGLWAITSYNCKHRPROC fnWaitSyncKhr_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC fnDestroySyncKhr_ = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC fnEglImageTargetTexture2d_ = nullptr;

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    EGLImageKHR activeEglImage_ = EGL_NO_IMAGE_KHR;
    AHardwareBuffer* activeAhb_ = nullptr;
    int32_t activeFrameWidth_ = 0;
    int32_t activeFrameHeight_ = 0;

    GLuint vao_ = 0;
    GLuint sourceTex_ = 0;
    GLenum sourceTexTarget_ = GL_TEXTURE_2D;

    GLuint rgbaFbo_ = 0;
    GLuint rgbaFboTex_ = 0;
    int32_t rgbaFboWidth_ = 0;
    int32_t rgbaFboHeight_ = 0;

    GLuint lumaFbo_ = 0;
    GLuint lumaFboTex_ = 0;
    int32_t lumaFboWidth_ = 0;
    int32_t lumaFboHeight_ = 0;

    ProgramHandles rgbaProgram_;
    ProgramHandles lumaProgram_;

    GpuCapabilityReport report_;
};

}  // namespace macrion::display::gpu_roi

#endif  // MACRION_GPU_ROI_CAPTURE_GLES_HPP
