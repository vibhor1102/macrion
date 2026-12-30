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
#include <string>
#include <limits>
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
        auto detector = getDetectorFromJavaRef(env, self);
        if (detector) {
            detector->releaseScreenImage();
        }
        releaseBitmapLock(env, screenBitmap);
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setTileWaveModeNative(
            JNIEnv *env,
            jobject self,
            jint mode
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        const int raw = static_cast<int>(mode);
        if (!isValidTileWaveMode(raw)) {
            throwRuntimeException(env, "Invalid TileWaveMode value");
            return;
        }
        detector->setTileWaveMode(static_cast<TileWaveMode>(raw));
    }

    JNIEXPORT jint JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_getTileWaveModeNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return 0;
        return static_cast<jint>(detector->getTileWaveMode());
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_clearTileWaveCacheNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->clearTileWaveCache();
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_cancelTileWaveNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->cancelTileWave();
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_resetTileWaveCancelNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;
        detector->resetTileWaveCancel();
    }

    JNIEXPORT jlong JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_getTileWaveRetainedBytesNative(
            JNIEnv *env,
            jobject self
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return 0;
        return static_cast<jlong>(detector->getTileWaveRetainedBytes());
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_evaluateTileWaveBatchNative(
            JNIEnv *env,
            jobject self,
            jintArray queryTypesArr,
            jobjectArray targetKeysArr,
            jlongArray targetDigestsArr,
            jintArray targetRgbsArr,
            jintArray roisArr,
            jintArray thresholdsArr,
            jintArray targetWidthsArr,
            jintArray targetHeightsArr,
            jbooleanArray decisionOnlyArr,
            jintArray marginPxsArr,
            jintArray eventOpsArr,
            jintArray eventOffsetsArr,
            jbooleanArray eventRequireAllArr,
            jintArray condQueryIndicesArr,
            jbooleanArray condNegatedArr
    ) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;
        if (!queryTypesArr || !targetKeysArr || !targetDigestsArr || !targetRgbsArr || !roisArr ||
            !thresholdsArr || !targetWidthsArr || !targetHeightsArr || !decisionOnlyArr ||
            !marginPxsArr || !eventOpsArr || !eventOffsetsArr || !eventRequireAllArr ||
            !condQueryIndicesArr || !condNegatedArr) {
            return nullptr;
        }

        const jsize queryCount = env->GetArrayLength(queryTypesArr);
        const jsize eventCount = env->GetArrayLength(eventOpsArr);
        const jsize condCount = env->GetArrayLength(condQueryIndicesArr);
        if (queryCount <= 0 || eventCount <= 0 || condCount < 0) return nullptr;
        // Overflow-safe bounds guarding eventCount + 1, queryCount * 4, and outLen = eventCount + queryCount * 10.
        if (eventCount >= std::numeric_limits<jsize>::max() ||
            queryCount > (std::numeric_limits<jsize>::max() - eventCount) / 10) {
            return nullptr;
        }
        if (env->GetArrayLength(targetKeysArr) != queryCount ||
            env->GetArrayLength(targetDigestsArr) != queryCount ||
            env->GetArrayLength(targetRgbsArr) != queryCount ||
            env->GetArrayLength(roisArr) != queryCount * 4 ||
            env->GetArrayLength(thresholdsArr) != queryCount ||
            env->GetArrayLength(targetWidthsArr) != queryCount ||
            env->GetArrayLength(targetHeightsArr) != queryCount ||
            env->GetArrayLength(decisionOnlyArr) != queryCount ||
            env->GetArrayLength(marginPxsArr) != queryCount ||
            env->GetArrayLength(eventOffsetsArr) != eventCount + 1 ||
            env->GetArrayLength(eventRequireAllArr) != eventCount ||
            env->GetArrayLength(condNegatedArr) != condCount) {
            return nullptr;
        }

        try {
            std::vector<jint> queryTypes(queryCount), targetRgbs(queryCount), rois(static_cast<size_t>(queryCount) * 4),
                    thresholds(queryCount), targetWidths(queryCount), targetHeights(queryCount), marginPxs(queryCount);
            std::vector<jlong> targetDigests(queryCount);
            std::vector<jboolean> decisionOnly(queryCount);
            env->GetIntArrayRegion(queryTypesArr, 0, queryCount, queryTypes.data());
            env->GetLongArrayRegion(targetDigestsArr, 0, queryCount, targetDigests.data());
            env->GetIntArrayRegion(targetRgbsArr, 0, queryCount, targetRgbs.data());
            env->GetIntArrayRegion(roisArr, 0, queryCount * 4, rois.data());
            env->GetIntArrayRegion(thresholdsArr, 0, queryCount, thresholds.data());
            env->GetIntArrayRegion(targetWidthsArr, 0, queryCount, targetWidths.data());
            env->GetIntArrayRegion(targetHeightsArr, 0, queryCount, targetHeights.data());
            env->GetBooleanArrayRegion(decisionOnlyArr, 0, queryCount, decisionOnly.data());
            env->GetIntArrayRegion(marginPxsArr, 0, queryCount, marginPxs.data());

            std::vector<jint> eventOps(eventCount), eventOffsets(eventCount + 1), condQueryIndices(condCount);
            std::vector<jboolean> eventRequireAll(eventCount), condNegated(condCount);
            env->GetIntArrayRegion(eventOpsArr, 0, eventCount, eventOps.data());
            env->GetIntArrayRegion(eventOffsetsArr, 0, eventCount + 1, eventOffsets.data());
            env->GetBooleanArrayRegion(eventRequireAllArr, 0, eventCount, eventRequireAll.data());
            if (condCount > 0) {
                env->GetIntArrayRegion(condQueryIndicesArr, 0, condCount, condQueryIndices.data());
                env->GetBooleanArrayRegion(condNegatedArr, 0, condCount, condNegated.data());
            }
            if (env->ExceptionCheck()) return nullptr;

            // Validate CSR offsets.
            if (eventOffsets[0] != 0 || eventOffsets[eventCount] != condCount) return nullptr;
            for (jsize i = 0; i < eventCount; ++i) {
                if (eventOffsets[i + 1] < eventOffsets[i]) return nullptr;
            }

            std::vector<WaveQueryDescriptor> queries(static_cast<size_t>(queryCount));
            for (jsize i = 0; i < queryCount; ++i) {
                auto& q = queries[static_cast<size_t>(i)];
                const int qt = static_cast<int>(queryTypes[i]);
                if (qt < 0 || qt > 3) return nullptr;
                q.type = static_cast<WaveQueryType>(qt);
                q.targetDigest = static_cast<uint64_t>(targetDigests[i]);
                if (q.type == WaveQueryType::Color) {
                    const uint32_t packedColor = static_cast<uint32_t>(targetRgbs[i]);
                    q.targetRgb = {
                            static_cast<double>((packedColor >> 16) & 0xFFu),
                            static_cast<double>((packedColor >> 8) & 0xFFu),
                            static_cast<double>(packedColor & 0xFFu),
                    };
                }
                auto keyObj = static_cast<jstring>(env->GetObjectArrayElement(targetKeysArr, i));
                if (env->ExceptionCheck()) return nullptr;
                if (keyObj) {
                    bool utfOk = true;
                    {
                        const ScopedUtfChars utf(env, keyObj);
                        if (env->ExceptionCheck()) {
                            utfOk = false;
                        } else if (utf.get()) {
                            q.targetKey.assign(utf.get());
                        }
                    }
                    env->DeleteLocalRef(keyObj);
                    if (!utfOk) return nullptr;
                }
                q.roi = {
                        static_cast<int>(rois[static_cast<size_t>(i) * 4 + 0]),
                        static_cast<int>(rois[static_cast<size_t>(i) * 4 + 1]),
                        static_cast<int>(rois[static_cast<size_t>(i) * 4 + 2]),
                        static_cast<int>(rois[static_cast<size_t>(i) * 4 + 3]),
                };
                q.threshold = static_cast<int>(thresholds[i]);
                q.targetWidth = static_cast<int>(targetWidths[i]);
                q.targetHeight = static_cast<int>(targetHeights[i]);
                q.decisionOnly = (decisionOnly[i] == JNI_TRUE);
                q.marginPx = static_cast<int>(marginPxs[i]);
            }

            std::vector<WaveEventDescriptor> events(static_cast<size_t>(eventCount));
            for (jsize i = 0; i < eventCount; ++i) {
                auto& ev = events[static_cast<size_t>(i)];
                ev.op = (eventOps[i] == 0) ? WaveEventOperator::And : WaveEventOperator::Or;
                ev.requireAllConditions = (eventRequireAll[i] == JNI_TRUE);
                const jint start = eventOffsets[i];
                const jint end = eventOffsets[i + 1];
                ev.conditions.reserve(static_cast<size_t>(end - start));
                for (jint c = start; c < end; ++c) {
                    const int qi = static_cast<int>(condQueryIndices[c]);
                    if (qi < 0 || qi >= static_cast<int>(queryCount)) return nullptr;
                    ev.conditions.push_back({qi, condNegated[c] == JNI_TRUE});
                }
            }

            std::vector<WaveOutcomeRecord> outResults;
            std::vector<WaveEventState> outEventStates;
            TileWaveMetrics metrics;
            const bool ok = detector->evaluateTileWaveBatch(queries, events, outResults, outEventStates, metrics);
            if (!ok || metrics.cancelled ||
                outEventStates.size() != static_cast<size_t>(eventCount) ||
                outResults.size() != static_cast<size_t>(queryCount)) {
                return nullptr;
            }

            const jsize outLen = eventCount + queryCount * 10;
            jdoubleArray outArr = env->NewDoubleArray(outLen);
            if (!outArr) return nullptr;
            std::vector<jdouble> packed(static_cast<size_t>(outLen), 0.0);
            for (jsize i = 0; i < eventCount; ++i) {
                packed[static_cast<size_t>(i)] = static_cast<jdouble>(static_cast<int>(outEventStates[static_cast<size_t>(i)]));
            }
            for (jsize i = 0; i < queryCount; ++i) {
                const auto& r = outResults[static_cast<size_t>(i)];
                const size_t base = static_cast<size_t>(eventCount) + static_cast<size_t>(i) * 10;
                packed[base + 0] = r.valid ? 1.0 : 0.0;
                packed[base + 1] = r.detected ? 1.0 : 0.0;
                packed[base + 2] = r.confidence;
                packed[base + 3] = r.diff;
                packed[base + 4] = static_cast<jdouble>(r.centerX);
                packed[base + 5] = static_cast<jdouble>(r.centerY);
                packed[base + 6] = static_cast<jdouble>(r.width);
                packed[base + 7] = static_cast<jdouble>(r.height);
                packed[base + 8] = r.parsedNumber;
                packed[base + 9] = r.hasParsedNumber ? 1.0 : 0.0;
            }
            env->SetDoubleArrayRegion(outArr, 0, outLen, packed.data());
            return outArr;
        } catch (const std::exception& error) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, error.what());
            return nullptr;
        } catch (...) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, "Could not evaluate Tile-Wave detection batch");
            return nullptr;
        }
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
