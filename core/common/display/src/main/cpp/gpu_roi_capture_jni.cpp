#include <android/hardware_buffer_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <cstdint>
#include <string>
#include <vector>

#include "gpu_roi_capture_gles.hpp"
#include "gpu_roi_capture_plan.hpp"

using macrion::display::gpu_roi::AtlasPlan;
using macrion::display::gpu_roi::GpuCapabilityReport;
using macrion::display::gpu_roi::GpuRoiCaptureEngine;
using macrion::display::gpu_roi::PackedRoiSlot;
using macrion::display::gpu_roi::RoiPixelFormat;

namespace {

GpuRoiCaptureEngine* asEngine(jlong handle) {
    return reinterpret_cast<GpuRoiCaptureEngine*>(handle);
}

using AhbFromJavaFn = AHardwareBuffer* (*)(JNIEnv*, jobject);

AhbFromJavaFn resolveAhbFromJava() {
    static AhbFromJavaFn fn = []() -> AhbFromJavaFn {
        void* lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (lib == nullptr) return nullptr;
        return reinterpret_cast<AhbFromJavaFn>(dlsym(lib, "AHardwareBuffer_fromHardwareBuffer"));
    }();
    return fn;
}

bool unpackSlots(
        JNIEnv* env,
        jintArray packedSlots,
        RoiPixelFormat format,
        int32_t rowStrideBytes,
        std::vector<PackedRoiSlot>* outSlots) {
    outSlots->clear();
    if (packedSlots == nullptr) return false;
    const jsize len = env->GetArrayLength(packedSlots);
    constexpr jsize kFieldsPerSlot = 7;  // id, srcX, srcY, dstX, dstY, width, height
    if (len <= 0 || (len % kFieldsPerSlot) != 0) return false;

    std::vector<jint> raw(static_cast<size_t>(len));
    env->GetIntArrayRegion(packedSlots, 0, len, raw.data());
    const size_t count = static_cast<size_t>(len / kFieldsPerSlot);
    outSlots->reserve(count);
    for (size_t i = 0; i < count; ++i) {
        const size_t base = i * static_cast<size_t>(kFieldsPerSlot);
        PackedRoiSlot s;
        s.id = raw[base + 0];
        s.srcX = raw[base + 1];
        s.srcY = raw[base + 2];
        s.dstX = raw[base + 3];
        s.dstY = raw[base + 4];
        s.width = raw[base + 5];
        s.height = raw[base + 6];
        s.format = format;
        s.pixelStrideBytes = format == RoiPixelFormat::Rgba8888 ? 4 : 1;
        s.rowStrideBytes = rowStrideBytes;
        outSlots->push_back(s);
    }
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_createAndProbe(
        JNIEnv* /* env */,
        jclass /* clazz */) {
    auto* engine = new GpuRoiCaptureEngine();
    engine->initializeAndProbe();
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_isSupported(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle) {
    auto* engine = asEngine(handle);
    return (engine != nullptr && engine->capabilityReport().supported) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_getMaxTextureSize(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle) {
    auto* engine = asEngine(handle);
    return engine != nullptr ? engine->capabilityReport().maxTextureSize : 0;
}

JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_usesExternalOes(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle) {
    auto* engine = asEngine(handle);
    return (engine != nullptr && engine->capabilityReport().usesExternalOes) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_getReportSummary(
        JNIEnv* env,
        jclass /* clazz */,
        jlong handle) {
    auto* engine = asEngine(handle);
    if (engine == nullptr) return env->NewStringUTF("null_engine");
    const GpuCapabilityReport& r = engine->capabilityReport();
    std::string summary;
    if (r.supported) {
        summary = "supported=true egl=" + std::to_string(r.eglMajor) + "." + std::to_string(r.eglMinor) +
                " maxTex=" + std::to_string(r.maxTextureSize) +
                " extOes=" + (r.usesExternalOes ? "true" : "false") +
                " nativeFence=" + (r.supportsNativeFenceSync ? "true" : "false") +
                " surfaceless=" + (r.supportsSurfacelessContext ? "true" : "false") +
                " vendor=" + r.glVendor +
                " renderer=" + r.glRenderer +
                " version=" + r.glVersion;
    } else {
        summary = "supported=false reason=" + r.failureReason;
    }
    return env->NewStringUTF(summary.c_str());
}

JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_importHardwareBuffer(
        JNIEnv* env,
        jclass /* clazz */,
        jlong handle,
        jobject hardwareBuffer,
        jint acquireFenceFd) {
    auto* engine = asEngine(handle);
    if (engine == nullptr || hardwareBuffer == nullptr) return JNI_FALSE;
    const auto fnFromJava = resolveAhbFromJava();
    if (fnFromJava == nullptr) return JNI_FALSE;
    AHardwareBuffer* ahb = fnFromJava(env, hardwareBuffer);
    if (ahb == nullptr) return JNI_FALSE;
    return engine->importHardwareBuffer(ahb, acquireFenceFd).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_extractAtlas(
        JNIEnv* env,
        jclass /* clazz */,
        jlong handle,
        jboolean isLuma,
        jint atlasWidth,
        jint atlasHeight,
        jint rowStrideBytes,
        jint rowAlignment,
        jint flipY,
        jintArray packedSlots,
        jobject outDirectBuffer) {
    auto* engine = asEngine(handle);
    if (engine == nullptr || outDirectBuffer == nullptr) return JNI_FALSE;
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(outDirectBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(outDirectBuffer);
    if (dst == nullptr || capacity <= 0) return JNI_FALSE;

    AtlasPlan plan;
    plan.rowAlignment = rowAlignment;
    std::string error;
    if (isLuma == JNI_TRUE) {
        plan.lumaAtlasWidth = atlasWidth;
        plan.lumaAtlasHeight = atlasHeight;
        plan.lumaRowStrideBytes = rowStrideBytes;
        if (!unpackSlots(env, packedSlots, RoiPixelFormat::Luma8, rowStrideBytes, &plan.lumaSlots)) {
            return JNI_FALSE;
        }
        return engine->extractLumaAtlas(plan, dst, capacity, flipY, &error) ? JNI_TRUE : JNI_FALSE;
    } else {
        plan.rgbaAtlasWidth = atlasWidth;
        plan.rgbaAtlasHeight = atlasHeight;
        plan.rgbaRowStrideBytes = rowStrideBytes;
        if (!unpackSlots(env, packedSlots, RoiPixelFormat::Rgba8888, rowStrideBytes, &plan.rgbaSlots)) {
            return JNI_FALSE;
        }
        return engine->extractRgbaAtlas(plan, dst, capacity, flipY, &error) ? JNI_TRUE : JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_extractSingleRgbaRoi(
        JNIEnv* env,
        jclass /* clazz */,
        jlong handle,
        jint frameWidth,
        jint frameHeight,
        jint roiX,
        jint roiY,
        jint roiWidth,
        jint roiHeight,
        jint rowAlignment,
        jint flipY,
        jobject outDirectBuffer) {
    auto* engine = asEngine(handle);
    if (engine == nullptr || outDirectBuffer == nullptr) return JNI_FALSE;
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(outDirectBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(outDirectBuffer);
    if (dst == nullptr || capacity <= 0) return JNI_FALSE;

    std::string error;
    return engine->extractSingleRgbaRoi(
            frameWidth, frameHeight, roiX, roiY, roiWidth, roiHeight,
            rowAlignment, flipY, dst, capacity, &error) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_releaseFrame(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle) {
    auto* engine = asEngine(handle);
    if (engine != nullptr) engine->releaseFrame();
}

JNIEXPORT void JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_experimental_GpuRoiCaptureNative_destroy(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle) {
    delete asEngine(handle);
}

}  // extern "C"
