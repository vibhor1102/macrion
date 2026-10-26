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
#include <map>
#include <stdexcept>

#include "jni/jni.hpp"
#include "detector/detector.hpp"
#include "detector/images/template_rotation.hpp"

using namespace smartautoclicker;

namespace {
    std::string copyJavaString(JNIEnv* env, jstring value) {
        if (!value) throw std::invalid_argument("OCR model identifiers and paths must be strings");
        const char* chars = env->GetStringUTFChars(value, nullptr);
        if (!chars) throw std::runtime_error("OCR model text could not be read");
        try {
            std::string copy(chars);
            env->ReleaseStringUTFChars(value, chars);
            return copy;
        } catch (...) {
            env->ReleaseStringUTFChars(value, chars);
            throw;
        }
    }

    std::string copyJavaStringElement(JNIEnv* env, jobjectArray array, jsize index) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(array, index));
        try {
            std::string copy = copyJavaString(env, value);
            env->DeleteLocalRef(value);
            return copy;
        } catch (...) {
            if (value) env->DeleteLocalRef(value);
            throw;
        }
    }

    jobject newNativeTextBlock(JNIEnv* env, jclass type, jmethodID constructor, const TextRecognizerResult& block) {
        auto bytes = env->NewByteArray(static_cast<jsize>(block.text.size()));
        if (!bytes) return nullptr;
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(block.text.size()),
            reinterpret_cast<const jbyte*>(block.text.data()));
        if (env->ExceptionCheck()) { env->DeleteLocalRef(bytes); return nullptr; }
        auto words = env->NewObjectArray(static_cast<jsize>(block.words.size()), type, nullptr);
        if (!words) { env->DeleteLocalRef(bytes); return nullptr; }
        for (size_t i = 0; i < block.words.size(); ++i) {
            auto word = newNativeTextBlock(env, type, constructor, block.words[i]);
            if (!word) { env->DeleteLocalRef(words); env->DeleteLocalRef(bytes); return nullptr; }
            env->SetObjectArrayElement(words, static_cast<jsize>(i), word);
            env->DeleteLocalRef(word);
            if (env->ExceptionCheck()) { env->DeleteLocalRef(words); env->DeleteLocalRef(bytes); return nullptr; }
        }
        auto item = env->NewObject(type, constructor, bytes, block.boundingBox.x, block.boundingBox.y,
            block.boundingBox.x + block.boundingBox.width, block.boundingBox.y + block.boundingBox.height,
            static_cast<jdouble>(block.confidence), words);
        env->DeleteLocalRef(words);
        env->DeleteLocalRef(bytes);
        return item;
    }
}

extern "C" {

    JNIEXPORT jobjectArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_readTextNative(
            JNIEnv* env, jobject self, jstring modelId, jint x, jint y, jint width, jint height, jdouble inputScale) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;
        const char* model = env->GetStringUTFChars(modelId, nullptr);
        if (!model) return nullptr;
        std::vector<TextRecognizerResult> blocks;
        try {
            blocks = detector->readText(model, cv::Rect(x, y, width, height), inputScale);
        } catch (const std::exception& error) {
            env->ReleaseStringUTFChars(modelId, model);
            throwRuntimeException(env, error.what());
            return nullptr;
        } catch (...) {
            env->ReleaseStringUTFChars(modelId, model);
            throwRuntimeException(env, "Raw OCR failed in the native engine");
            return nullptr;
        }
        env->ReleaseStringUTFChars(modelId, model);
        auto type = env->FindClass("io/github/vibhor1102/macrion/core/detection/NativeTextBlock");
        if (!type) return nullptr;
        auto constructor = env->GetMethodID(type, "<init>", "([BIIIID[Lio/github/vibhor1102/macrion/core/detection/NativeTextBlock;)V");
        if (!constructor) { env->DeleteLocalRef(type); return nullptr; }
        auto output = env->NewObjectArray(static_cast<jsize>(blocks.size()), type, nullptr);
        if (!output) { env->DeleteLocalRef(type); return nullptr; }
        for (size_t i = 0; i < blocks.size(); ++i) {
            auto item = newNativeTextBlock(env, type, constructor, blocks[i]);
            if (!item) { env->DeleteLocalRef(type); return nullptr; }
            env->SetObjectArrayElement(output, static_cast<jsize>(i), item);
            env->DeleteLocalRef(item);
            if (env->ExceptionCheck()) { env->DeleteLocalRef(type); return nullptr; }
        }
        env->DeleteLocalRef(type);
        return output;
    }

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
        try {
            if (!recognitionModelIds || !recognitionModelPaths ||
                    env->GetArrayLength(recognitionModelIds) != env->GetArrayLength(recognitionModelPaths)) {
                throw std::invalid_argument("OCR recognition model identifiers and paths must correspond");
            }
            const std::string detectionPath = copyJavaString(env, detectionModelPath);
            std::map<std::string, std::string> recognitionModels;
            const jsize length = env->GetArrayLength(recognitionModelIds);
            for (jsize i = 0; i < length; ++i) {
                const auto key = copyJavaStringElement(env, recognitionModelIds, i);
                const auto value = copyJavaStringElement(env, recognitionModelPaths, i);
                if (!recognitionModels.emplace(key, value).second) {
                    throw std::invalid_argument("OCR recognition model identifiers must be distinct");
                }
            }
            auto detector = getDetectorFromJavaRef(env, self);
            return detector && detector->loadModels(detectionPath, recognitionModels) ? JNI_TRUE : JNI_FALSE;
        } catch (const std::exception& error) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, error.what());
        } catch (...) {
            if (!env->ExceptionCheck()) throwRuntimeException(env, "OCR model loading failed in the native engine");
        }
        return JNI_FALSE;
    }

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_setScreenImage(
            JNIEnv *env,
            jobject self,
            jobject screenBitmap,
            jstring metricsTag
    ) {
        const char* nativeMetricsTag = env->GetStringUTFChars(metricsTag, nullptr);
        if (nativeMetricsTag == nullptr) return;

        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return;

        std::unique_ptr<cv::Mat> screenMat = loadMatFromRGBA8888Bitmap(env, screenBitmap);
        if (!screenMat) return;

        detector->setScreenImage(std::move(screenMat), nativeMetricsTag);
        env->ReleaseStringUTFChars(metricsTag, nativeMetricsTag);
    }

    JNIEXPORT jintArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_rotatedTemplateSizeNative(
            JNIEnv* env, jobject self, jint width, jint height, jdouble rotation) {
        try {
            const auto geometry = templateRotationGeometry(width, height, rotation);
            const jint dimensions[] = {geometry.size.width, geometry.size.height};
            auto result = env->NewIntArray(2);
            if (result) env->SetIntArrayRegion(result, 0, 2, dimensions);
            return result;
        } catch (const std::exception& error) {
            throwRuntimeException(env, error.what());
        } catch (...) {
            throwRuntimeException(env, "Rotated template inspection failed");
        }
        return nullptr;
    }

    JNIEXPORT jdoubleArray JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_findImagesNative(
            JNIEnv* env, jobject self, jobject conditionBitmap, jint conditionWidth, jint conditionHeight,
            jint x, jint y, jint width, jint height, jdouble similarity, jdouble colorTolerance, jint limit,
            jint method, jboolean grayscale, jobject maskBitmap, jboolean maskGrayscale, jdouble threshold, jdouble maskThreshold,
            jdouble rotation, jint maskWidth, jint maskHeight, jdouble maskRotation) {
        auto detector = getDetectorFromJavaRef(env, self);
        if (!detector) return nullptr;
        auto condition = loadMatFromRGBA8888Bitmap(env, conditionBitmap);
        if (!condition) return nullptr;
        bool conditionLocked = true;
        bool maskLocked = false;
        auto release = [&]() {
            if (maskLocked) { releaseBitmapLock(env, maskBitmap); maskLocked = false; }
            if (conditionLocked) { releaseBitmapLock(env, conditionBitmap); conditionLocked = false; }
        };
        try {
            std::unique_ptr<cv::Mat> mask;
            if (maskBitmap) {
                if (env->IsSameObject(maskBitmap, conditionBitmap)) {
                    // The same owned asset can serve both roles; pin it once.
                    mask = std::make_unique<cv::Mat>(*condition);
                } else {
                    mask = loadMatFromRGBA8888Bitmap(env, maskBitmap);
                    if (!mask) { release(); return nullptr; }
                    maskLocked = true;
                }
            }
            const auto hits = detector->findImages(std::move(condition), conditionWidth, conditionHeight,
                cv::Rect(x, y, width, height), similarity, colorTolerance, limit, method, grayscale == JNI_TRUE,
                std::move(mask), maskGrayscale == JNI_TRUE, threshold, maskThreshold, rotation, maskWidth, maskHeight, maskRotation);
            std::vector<jdouble> values;
            values.reserve(hits.size() * 5);
            for (const auto& hit : hits) {
                values.insert(values.end(), {static_cast<double>(hit.bounds.x), static_cast<double>(hit.bounds.y),
                    static_cast<double>(hit.bounds.width), static_cast<double>(hit.bounds.height), hit.score});
            }
            release();
            auto result = env->NewDoubleArray(static_cast<jsize>(values.size()));
            if (result && !values.empty()) env->SetDoubleArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
            return result;
        } catch (const std::exception& error) {
            release();
            throwRuntimeException(env, error.what());
        } catch (...) {
            release();
            throwRuntimeException(env, "Image search failed in the native engine");
        }
        return nullptr;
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
        } catch (...) {
            releaseBitmapLock(env, conditionBitmap);
            throwRuntimeException(env, "Invalid detection arguments for image detection");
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

        const char* nativeConditionText = env->GetStringUTFChars(conditionText, nullptr);
        const char* nativeRecognitionModelId = env->GetStringUTFChars(recognitionModelId, nullptr);
        if (nativeConditionText == nullptr || nativeRecognitionModelId == nullptr) return nullptr;

        jdoubleArray result = nullptr;
        try {
            result = toJniResult(env, detector->detectText(
                    nativeConditionText,
                    nativeRecognitionModelId,
                    cv::Rect(x, y, width, height),
                    threshold));
        } catch (const std::exception& error) {
            throwRuntimeException(env, error.what());
        } catch (...) {
            throwRuntimeException(env, "Text detection failed in the native engine");
        }

        env->ReleaseStringUTFChars(conditionText, nativeConditionText);
        env->ReleaseStringUTFChars(recognitionModelId, nativeRecognitionModelId);
        return result;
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

    JNIEXPORT void JNICALL Java_io_github_vibhor1102_macrion_core_detection_NativeDetector_releaseScreenImage(
            JNIEnv *env,
            jobject self,
            jobject screenBitmap
    ) {
        releaseBitmapLock(env, screenBitmap);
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
