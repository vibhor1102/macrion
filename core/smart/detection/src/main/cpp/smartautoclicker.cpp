/*
 * Copyright (C) 2025 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/bitmap.h>
#include <jni.h>
#include <opencv2/imgproc/imgproc.hpp>
#include <cstdint>
#include <string>
#include <map>
#include <stdexcept>

#include "jni/jni.hpp"
#include "detector/detector.hpp"

using namespace smartautoclicker;

namespace {

class ScopedUtfChars {
public:
    ScopedUtfChars(JNIEnv* env, jstring string) :
            env(env), string(string), chars(string ? env->GetStringUTFChars(string, nullptr) : nullptr) {}

    ~ScopedUtfChars() {
        if (chars) env->ReleaseStringUTFChars(string, chars);
    }

    ScopedUtfChars(const ScopedUtfChars&) = delete;
    ScopedUtfChars& operator=(const ScopedUtfChars&) = delete;

    const char* get() const { return chars; }

private:
    JNIEnv* env;
    jstring string;
    const char* chars;
};

} // namespace

extern "C" {

    JNIEXPORT jlong JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_newDetector(
            JNIEnv *env,
            jobject self
    ) {
        return reinterpret_cast<jlong>(new Detector());
    }

    JNIEXPORT jboolean JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_loadDetectionModels(
            JNIEnv* env,
            jobject self,
            jstring detectionModelPath,
            jobjectArray recognitionModelIds,
            jobjectArray recognitionModelPaths
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !recognitionModelIds || !recognitionModelPaths) return JNI_FALSE;

        const jsize count = env->GetArrayLength(recognitionModelIds);
        if (count != env->GetArrayLength(recognitionModelPaths)) return JNI_FALSE;

        const ScopedUtfChars nativeDetectionPath(env, detectionModelPath);
        if (!nativeDetectionPath.get()) return JNI_FALSE;

        try {
            std::map<std::string, std::string> recognitionModels;
            for (jsize i = 0; i < count; i++) {
                auto key = static_cast<jstring>(env->GetObjectArrayElement(recognitionModelIds, i));
                if (!key) return JNI_FALSE;
                auto value = static_cast<jstring>(env->GetObjectArrayElement(recognitionModelPaths, i));
                if (!value) {
                    env->DeleteLocalRef(key);
                    return JNI_FALSE;
                }

                {
                    const ScopedUtfChars nativeKey(env, key);
                    if (!nativeKey.get()) return JNI_FALSE;
                    const ScopedUtfChars nativeValue(env, value);
                    if (!nativeValue.get()) return JNI_FALSE;
                    if (!recognitionModels.emplace(nativeKey.get(), nativeValue.get()).second) {
                        throw std::invalid_argument("OCR recognition model identifiers must be distinct");
                    }
                }

                env->DeleteLocalRef(key);
                env->DeleteLocalRef(value);
            }

            return detector->loadModels(nativeDetectionPath.get(), recognitionModels) ? JNI_TRUE : JNI_FALSE;
        } catch (const std::exception& error) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, error.what());
            return JNI_FALSE;
        } catch (...) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, "Could not load text recognition models");
            return JNI_FALSE;
        }
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setScreenImage(
            JNIEnv *env,
            jobject self,
            jobject screenBitmap,
            jstring metricsTag
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;

        const char* nativeMetricsTag = env->GetStringUTFChars(metricsTag, nullptr);
        if (nativeMetricsTag == nullptr) return;

        std::unique_ptr<cv::Mat> screenMat = loadMatFromRGBA8888Bitmap(env, screenBitmap);
        if (!screenMat) {
            env->ReleaseStringUTFChars(metricsTag, nativeMetricsTag);
            return;
        }

        try {
            detector->setScreenImage(std::move(screenMat), nativeMetricsTag);
        } catch (...) {
            releaseBitmapLock(env, screenBitmap);
            env->ReleaseStringUTFChars(metricsTag, nativeMetricsTag);
            throwRuntimeException(env, "Could not set the detection screen image");
            return;
        }

        env->ReleaseStringUTFChars(metricsTag, nativeMetricsTag);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setTemplateCacheMaxBytesNative(
            JNIEnv *env,
            jobject self,
            jlong maxBytes
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->setTemplateCacheMaxBytes(maxBytes > 0 ? static_cast<size_t>(maxBytes) : 0);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_clearPreparedTemplatesNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->clearPreparedTemplates();
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_detectPreparedImageNative(
            JNIEnv *env,
            jobject self,
            jstring cacheKey,
            jint conditionWidth,
            jint conditionHeight,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !cacheKey) return nullptr;

        const ScopedUtfChars nativeKey(env, cacheKey);
        if (!nativeKey.get()) return nullptr;

        try {
            TemplateMatchingResult* match = detector->detectPreparedImage(
                    std::string(nativeKey.get()),
                    conditionWidth,
                    conditionHeight,
                    cv::Rect(x, y, width, height),
                    threshold);
            if (!match) return nullptr;
            return toJniResult(env, match);
        } catch (const std::exception& error) {
            throwRuntimeException(env, error.what());
            return nullptr;
        } catch (...) {
            throwRuntimeException(env, "Invalid detection arguments for prepared image detection");
            return nullptr;
        }
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_prepareAndDetectImageNative(
            JNIEnv *env,
            jobject self,
            jstring cacheKey,
            jobject conditionBitmap,
            jint conditionWidth,
            jint conditionHeight,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !cacheKey) return nullptr;

        const ScopedUtfChars nativeKey(env, cacheKey);
        if (!nativeKey.get()) return nullptr;

        std::unique_ptr<cv::Mat> conditionMat = loadMatFromRGBA8888Bitmap(env, conditionBitmap);
        if (!conditionMat) return nullptr;

        jdoubleArray result = nullptr;
        try {
            result = toJniResult(env, detector->prepareAndDetectImage(
                    std::string(nativeKey.get()),
                    std::move(conditionMat),
                    conditionWidth,
                    conditionHeight,
                    cv::Rect(x, y, width, height),
                    threshold));
        } catch (const std::exception& error) {
            releaseBitmapLock(env, conditionBitmap);
            throwRuntimeException(env, error.what());
            return nullptr;
        } catch (...) {
            releaseBitmapLock(env, conditionBitmap);
            throwRuntimeException(env, "Invalid detection arguments for prepare-and-detect image detection");
            return nullptr;
        }

        releaseBitmapLock(env, conditionBitmap);
        return result;
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_detectImageNative(
            JNIEnv *env,
            jobject self,
            jobject conditionBitmap,
            jint conditionWidth,
            jint conditionHeight,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        std::unique_ptr<cv::Mat> conditionMat = loadMatFromRGBA8888Bitmap(env, conditionBitmap);
        if (!conditionMat) return nullptr;

        jdoubleArray result = nullptr;
        try {
            result = toJniResult(env, detector->detectImage(
                    std::move(conditionMat),
                    conditionWidth,
                    conditionHeight,
                    cv::Rect(x, y, width, height),
                    threshold));
        } catch (const std::exception& error) {
            releaseBitmapLock(env, conditionBitmap);
            throwRuntimeException(env, error.what());
            return nullptr;
        } catch (...) {
            releaseBitmapLock(env, conditionBitmap);
            throwRuntimeException(env, "Invalid detection arguments for image detection");
            return nullptr;
        }

        releaseBitmapLock(env, conditionBitmap);
        return result;
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_detectColorNative(
            JNIEnv *env,
            jobject self,
            jint conditionColor,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        try {
            return toJniResult(env, detector->detectColor(
                    conditionColor,
                    cv::Rect(x, y, width, height),
                    threshold));
        } catch (...) {
            throwRuntimeException(env, "Invalid detection arguments for color detection");
            return nullptr;
        }
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_detectTextNative(
            JNIEnv *env,
            jobject self,
            jstring conditionText,
            jstring recognitionModelId,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        const ScopedUtfChars nativeConditionText(env, conditionText);
        if (!nativeConditionText.get()) return nullptr;
        const ScopedUtfChars nativeRecognitionModelId(env, recognitionModelId);
        if (!nativeRecognitionModelId.get()) return nullptr;

        try {
            return toJniResult(env, detector->detectText(
                    nativeConditionText.get(),
                    nativeRecognitionModelId.get(),
                    cv::Rect(x, y, width, height),
                    threshold));
        } catch (const std::exception& error) {
            throwRuntimeException(env, error.what());
        } catch (...) {
            throwRuntimeException(env, "Text detection failed in the native engine");
        }
        return nullptr;
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_detectNumberNative(
            JNIEnv *env,
            jobject self,
            jint x,
            jint y,
            jint width,
            jint height,
            jint threshold,
            jint numberFormat
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        try {
            return toJniResult(env, detector->detectNumber(
                    cv::Rect(x, y, width, height),
                    threshold,
                    static_cast<NumberFormat>(numberFormat)));
        } catch (const std::exception& error) {
            throwRuntimeException(env, error.what());
        } catch (...) {
            throwRuntimeException(env, "Number detection failed in the native engine");
        }

        return nullptr;
    }

    JNIEXPORT jstring JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_getLastOcrRecognizedTextNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        const auto* lastResult = detector->getLastTextMatchingResult();
        if (!lastResult || lastResult->getRecognizedText().empty()) return nullptr;

        return env->NewStringUTF(lastResult->getRecognizedText().c_str());
    }

    JNIEXPORT jobjectArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_getLastOcrCandidateTextsNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        const auto* lastResult = detector->getLastTextMatchingResult();
        if (!lastResult || lastResult->getCandidates().empty()) return nullptr;

        const auto& candidates = lastResult->getCandidates();
        jclass stringClass = env->FindClass("java/lang/String");
        if (!stringClass) return nullptr;

        jobjectArray out = env->NewObjectArray(static_cast<jsize>(candidates.size()), stringClass, nullptr);
        if (!out) return nullptr;

        for (size_t i = 0; i < candidates.size(); ++i) {
            jstring text = env->NewStringUTF(candidates[i].text.c_str());
            if (!text) return nullptr;
            env->SetObjectArrayElement(out, static_cast<jsize>(i), text);
            env->DeleteLocalRef(text);
        }
        return out;
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_getLastOcrCandidateMetricsNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;

        const auto* lastResult = detector->getLastTextMatchingResult();
        if (!lastResult || lastResult->getCandidates().empty()) return nullptr;

        const auto& candidates = lastResult->getCandidates();
        const jsize stride = 6;
        jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(candidates.size()) * stride);
        if (!out) return nullptr;

        std::vector<jdouble> buffer;
        buffer.reserve(candidates.size() * stride);
        for (const auto& candidate : candidates) {
            buffer.push_back(static_cast<jdouble>(candidate.boundingBox.x));
            buffer.push_back(static_cast<jdouble>(candidate.boundingBox.y));
            buffer.push_back(static_cast<jdouble>(candidate.boundingBox.width));
            buffer.push_back(static_cast<jdouble>(candidate.boundingBox.height));
            buffer.push_back(static_cast<jdouble>(candidate.recognitionConfidence));
            buffer.push_back(static_cast<jdouble>(candidate.matchScore / 100.0));
        }

        env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(buffer.size()), buffer.data());
        return out;
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_releaseScreenImage(
            JNIEnv *env,
            jobject self,
            jobject screenBitmap
    ) {
        releaseBitmapLock(env, screenBitmap);
    }

    JNIEXPORT jboolean JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setScreenBufferNative(
            JNIEnv *env,
            jobject self,
            jobject directBuffer,
            jint offset,
            jint width,
            jint height,
            jint rowStride,
            jint pixelStride,
            jstring metadata
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !directBuffer || offset < 0 || width <= 0 || height <= 0 || pixelStride != 4) {
            return JNI_FALSE;
        }
        const jlong capacity = env->GetDirectBufferCapacity(directBuffer);
        auto* basePtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(directBuffer));
        if (!basePtr || capacity <= 0) return JNI_FALSE;

        const int64_t minRowBytes = static_cast<int64_t>(width) * 4;
        if (rowStride < minRowBytes) return JNI_FALSE;
        const int64_t requiredBytes =
                static_cast<int64_t>(offset) + static_cast<int64_t>(height - 1) * rowStride + minRowBytes;
        if (requiredBytes > capacity) return JNI_FALSE;

        const ScopedUtfChars nativeMetadata(env, metadata);
        auto mat = std::make_unique<cv::Mat>(height, width, CV_8UC4, basePtr + offset, static_cast<size_t>(rowStride));
        return detector->setBorrowedScreenImage(std::move(mat), nativeMetadata.get()) ? JNI_TRUE : JNI_FALSE;
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_clearScreenImageNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->clearScreenImage();
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setOhpcSearchModeNative(
            JNIEnv *env,
            jobject self,
            jint mode
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->setOhpcSearchMode(mode);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setSelectiveRoiTrackingEnabledNative(
            JNIEnv *env,
            jobject self,
            jboolean enabled
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->setSelectiveRoiTrackingEnabled(enabled == JNI_TRUE);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_invalidateTrackedRoiNative(
            JNIEnv *env,
            jobject self,
            jint x,
            jint y,
            jint width,
            jint height
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->invalidateTrackedRoi(cv::Rect(x, y, width, height));
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_resetSelectiveRoiTrackerNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->resetSelectiveRoiTracker();
    }

    JNIEXPORT jint JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_registerTemplateKeyNative(
            JNIEnv *env,
            jobject self,
            jstring cacheKey,
            jint expectedWidth,
            jint expectedHeight
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !cacheKey) return -1;
        const ScopedUtfChars keyChars(env, cacheKey);
        if (!keyChars.get()) return -1;
        return detector->registerTemplateKey(keyChars.get(), expectedWidth, expectedHeight);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_clearTemplateKeysNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->clearTemplateKeys();
    }

    JNIEXPORT jint JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_registerTextQueryNative(
            JNIEnv *env,
            jobject self,
            jstring conditionText,
            jstring recognitionModelId
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !conditionText || !recognitionModelId) return -1;
        const ScopedUtfChars textChars(env, conditionText);
        const ScopedUtfChars modelChars(env, recognitionModelId);
        if (!textChars.get() || !modelChars.get()) return -1;
        return detector->registerTextQuery(textChars.get(), modelChars.get());
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_clearTextQueriesNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->clearTextQueries();
    }

    JNIEXPORT jint JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_evaluateConditionsBatchNative(
            JNIEnv *env,
            jobject self,
            jint conditionOperator,
            jintArray descriptors,
            jint count,
            jdoubleArray outResults
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector || !descriptors || !outResults || count <= 0) return 0;

        const jsize descLen = env->GetArrayLength(descriptors);
        const jsize outLen = env->GetArrayLength(outResults);
        const int64_t requiredDescLen = static_cast<int64_t>(count) * BATCH_DESCRIPTOR_STRIDE;
        const int64_t requiredOutLen = static_cast<int64_t>(count) * BATCH_RESULT_STRIDE;
        if (static_cast<int64_t>(descLen) < requiredDescLen ||
            static_cast<int64_t>(outLen) < requiredOutLen) {
            return 0;
        }

        jint* descPtr = env->GetIntArrayElements(descriptors, nullptr);
        if (!descPtr) return 0;
        jdouble* outPtr = env->GetDoubleArrayElements(outResults, nullptr);
        if (!outPtr) {
            env->ReleaseIntArrayElements(descriptors, descPtr, JNI_ABORT);
            return 0;
        }

        int inspected = 0;
        try {
            inspected = detector->evaluateConditionsBatch(
                    conditionOperator,
                    descPtr,
                    count,
                    outPtr);
        } catch (const std::exception& error) {
            env->ReleaseDoubleArrayElements(outResults, outPtr, JNI_ABORT);
            env->ReleaseIntArrayElements(descriptors, descPtr, JNI_ABORT);
            if (!env->ExceptionCheck()) throwRuntimeException(env, error.what());
            return 0;
        } catch (...) {
            env->ReleaseDoubleArrayElements(outResults, outPtr, JNI_ABORT);
            env->ReleaseIntArrayElements(descriptors, descPtr, JNI_ABORT);
            if (!env->ExceptionCheck()) throwRuntimeException(env, "Batch condition evaluation failed");
            return 0;
        }

        env->ReleaseDoubleArrayElements(outResults, outPtr, 0);
        env->ReleaseIntArrayElements(descriptors, descPtr, JNI_ABORT);
        return inspected;
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_deleteDetector(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;

        delete detector;
    }
}
