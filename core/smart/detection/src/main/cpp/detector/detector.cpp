/*
 * Copyright (C) 2026 Kevin Buzeau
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
#include <android/log.h>
#include <android/bitmap.h>
#include <memory>
#include <opencv2/imgproc/imgproc_c.h>

#include "../logs/log.h"
#include "../utils/roi.h"
#include "detector.hpp"

using namespace cv;
using namespace smartautoclicker;


bool Detector::loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    return textMatcher->init(detectionModelPath, recognitionModels);
}

void Detector::setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag) {
    screenImage->processNewData(std::move(screenColorMat), metricsTag);
}

bool Detector::setScreenBuffer(
        uint8_t* data,
        int width,
        int height,
        int rowStride,
        int pixelStride,
        const char* metricsTag
) {
    if (data == nullptr || pixelStride != 4 || width <= 0 || height <= 0 || rowStride < width * 4) {
        return false;
    }
    auto screenMat = std::make_unique<cv::Mat>(
            height, width, CV_8UC4, data, static_cast<size_t>(rowStride));
    return screenImage->processNewData(std::move(screenMat), metricsTag);
}

void Detector::clearScreenImage() {
    screenImage->clear();
}

int Detector::registerTemplateKey(const std::string& cacheKey, int expectedWidth, int expectedHeight) {
    auto it = templateKeyToHandle.find(cacheKey);
    if (it != templateKeyToHandle.end()) {
        auto& entry = templateKeyTable[static_cast<size_t>(it->second)];
        entry.expectedWidth = expectedWidth;
        entry.expectedHeight = expectedHeight;
        return it->second;
    }
    const int handle = static_cast<int>(templateKeyTable.size());
    templateKeyTable.push_back(TemplateKeyEntry{cacheKey, expectedWidth, expectedHeight});
    templateKeyToHandle.emplace(cacheKey, handle);
    return handle;
}

void Detector::clearTemplateKeyHandles() {
    templateKeyTable.clear();
    templateKeyToHandle.clear();
}

int Detector::registerTextQuery(const std::string& conditionText, const std::string& recognitionModelId) {
    const std::string composite = recognitionModelId + '\0' + conditionText;
    auto it = textQueryToHandle.find(composite);
    if (it != textQueryToHandle.end()) {
        return it->second;
    }
    const int handle = static_cast<int>(textQueryTable.size());
    textQueryTable.push_back(TextQueryEntry{conditionText, recognitionModelId});
    textQueryToHandle.emplace(composite, handle);
    return handle;
}

void Detector::clearTextQueryHandles() {
    textQueryTable.clear();
    textQueryToHandle.clear();
}

int Detector::evaluateConditionsBatch(
        int op,
        const int* descriptors,
        int count,
        double* outResults
) {
    if (descriptors == nullptr || outResults == nullptr || count <= 0) return 0;

    for (int i = 0; i < count; ++i) {
        const int* d = descriptors + static_cast<size_t>(i) * kCondDescStride;
        double* out = outResults + static_cast<size_t>(i) * kCondResultStride;
        out[0] = static_cast<double>(BatchResultStatus::NOT_EVALUATED);
        out[1] = 0.0;
        out[2] = 0.0;
        out[3] = 0.0;
        out[4] = 0.0;
        out[5] = 0.0;
        out[6] = 0.0;
        out[7] = 0.0;

        const auto type = static_cast<BatchConditionType>(d[0]);
        const cv::Rect roi(d[1], d[2], d[3], d[4]);
        const int threshold = d[5];
        const int payload = d[6];
        const int flags = d[7];
        const bool shouldBeDetected = (flags & FLAG_SHOULD_BE_DETECTED) != 0;

        bool isDetected = false;
        if (type == BatchConditionType::IMAGE) {
            if (payload < 0 || static_cast<size_t>(payload) >= templateKeyTable.size()) {
                out[0] = static_cast<double>(BatchResultStatus::CACHE_MISS);
                return i + 1;
            }
            const auto& entry = templateKeyTable[static_cast<size_t>(payload)];
            const PreparedConditionData* cached = preparedTemplates.get(std::string_view{entry.key});
            if (!cached || cached->width != entry.expectedWidth || cached->height != entry.expectedHeight) {
                out[0] = static_cast<double>(BatchResultStatus::CACHE_MISS);
                return i + 1;
            }
            templateMatcher->reset();
            conditionImage->loadPrepared(*cached);
            if (TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
                templateMatcher->matchTemplate(*screenImage, *conditionImage, roi, threshold);
            }
            const auto* res = templateMatcher->getMatchingResults();
            isDetected = res->isDetected();
            out[0] = static_cast<double>(BatchResultStatus::EVALUATED);
            out[1] = isDetected ? 1.0 : 0.0;
            out[2] = static_cast<double>(res->getResultAreaCenterX());
            out[3] = static_cast<double>(res->getResultAreaCenterY());
            out[4] = static_cast<double>(res->getResultAreaWidth());
            out[5] = static_cast<double>(res->getResultAreaHeight());
            out[6] = res->getResultConfidence();
        } else if (type == BatchConditionType::COLOR) {
            const auto* res = detectColor(payload, roi, threshold);
            isDetected = res->isDetected();
            out[0] = static_cast<double>(BatchResultStatus::EVALUATED);
            out[1] = isDetected ? 1.0 : 0.0;
            out[2] = static_cast<double>(res->getResultAreaCenterX());
            out[3] = static_cast<double>(res->getResultAreaCenterY());
            out[4] = static_cast<double>(res->getResultAreaWidth());
            out[5] = static_cast<double>(res->getResultAreaHeight());
            out[6] = res->getResultConfidence();
        } else if (type == BatchConditionType::NUMBER) {
            const auto format = static_cast<NumberFormat>(payload);
            const auto* res = detectNumber(roi, threshold, format);
            isDetected = res->isDetected();
            out[0] = static_cast<double>(BatchResultStatus::EVALUATED);
            out[1] = isDetected ? 1.0 : 0.0;
            out[2] = static_cast<double>(res->getResultAreaCenterX());
            out[3] = static_cast<double>(res->getResultAreaCenterY());
            out[4] = static_cast<double>(res->getResultAreaWidth());
            out[5] = static_cast<double>(res->getResultAreaHeight());
            // Match jni_detection_result.cpp: normalize OCR 0..100 score to 0..1.
            out[6] = res->getResultConfidence() / 100.0;
            out[7] = res->getRecognizedNumber();
        } else if (type == BatchConditionType::TEXT) {
            if (payload < 0 || static_cast<size_t>(payload) >= textQueryTable.size()) {
                out[0] = static_cast<double>(BatchResultStatus::CACHE_MISS);
                return i + 1;
            }
            const auto& entry = textQueryTable[static_cast<size_t>(payload)];
            const auto* res = textMatcher->matchText(
                    *screenImage, entry.conditionText, entry.recognitionModelId, roi, threshold);
            isDetected = res->isDetected();
            out[0] = static_cast<double>(BatchResultStatus::EVALUATED);
            out[1] = isDetected ? 1.0 : 0.0;
            out[2] = static_cast<double>(res->getResultAreaCenterX());
            out[3] = static_cast<double>(res->getResultAreaCenterY());
            out[4] = static_cast<double>(res->getResultAreaWidth());
            out[5] = static_cast<double>(res->getResultAreaHeight());
            // Match jni_detection_result.cpp: normalize OCR 0..100 score to 0..1.
            out[6] = res->getResultConfidence() / 100.0;
            out[7] = res->getRecognizedNumber();
        } else {
            return i;
        }

        if ((flags & FLAG_STOP_AFTER_EVAL) != 0) return i + 1;
        const bool fulfilled = (isDetected == shouldBeDetected);
        if (op == 1 && fulfilled) return i + 1;   // OR short-circuit
        if (op == 0 && !fulfilled) return i + 1;  // AND short-circuit
    }
    return count;
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
}

size_t Detector::getPreparedTemplateCacheBytes() const {
    return preparedTemplates.currentBytes();
}

size_t Detector::getPreparedTemplateCacheCount() const {
    return preparedTemplates.size();
}

TemplateMatchingResult* Detector::detectPreparedImage(
        const std::string& cacheKey,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
) {
    const PreparedConditionData* cached = preparedTemplates.get(cacheKey);
    if (!cached || cached->width != targetConditionWidth || cached->height != targetConditionHeight) {
        return nullptr;
    }

    templateMatcher->reset();
    conditionImage->loadPrepared(*cached);

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::prepareAndDetectImage(
        const std::string& cacheKey,
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
) {
    templateMatcher->reset();
    if (!conditionMat || conditionMat->empty() || targetConditionWidth <= 0 || targetConditionHeight <= 0) {
        return templateMatcher->getMatchingResults();
    }

    PreparedConditionData prepared = ConditionImage::prepareFromMat(
            *conditionMat,
            targetConditionWidth,
            targetConditionHeight);
    if (prepared.grayMat.empty()) {
        return templateMatcher->getMatchingResults();
    }

    conditionImage->loadPrepared(prepared);
    const size_t entryBytes = prepared.byteSize;
    preparedTemplates.put(cacheKey, std::move(prepared), entryBytes);

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::detectImage(
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
) {
    templateMatcher->reset();

    // Load condition and resize to requested size
    conditionImage->processNewData(
            std::move(conditionMat),
            targetConditionWidth,
            targetConditionHeight);

    // Check if the condition fits in the detection area
    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    // Apply template matching and get global results
    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold);

    return templateMatcher->getMatchingResults();
}

ColorMatchingResult* Detector::detectColor(int colorCondition, const cv::Rect& roi, int threshold) {
    colorMatcher->reset();

    // Verify area validity
    if (!ColorMatcher::isRoiValidForMatching(screenImage->getRoi(), roi)) {
        return colorMatcher->getMatchingResults();
    }

    // Create the color int (RGBA) into a scalar of size 3 (RGB)
    cv::Scalar conditionColor(
            (double)((colorCondition >> 16) & 0xFF),
            (double)((colorCondition >> 8) & 0xFF),
            (double)(colorCondition & 0xFF));

    // Apply color matching and get global results.
    colorMatcher->matchColor(
            *screenImage,
            conditionColor,
            roi,
            threshold);

    return colorMatcher->getMatchingResults();
}

TextMatchingResult* Detector::detectText(const char* textCondition, const char* recognitionModelId, const cv::Rect& roi, int threshold) {
    return textMatcher->matchText(
            *screenImage,
            std::string(textCondition),
            std::string(recognitionModelId),
            roi,
            threshold);
}

TextMatchingResult* Detector::detectNumber(const cv::Rect& roi, int threshold, NumberFormat numberFormat) {
    return textMatcher->matchNumber(*screenImage, roi, threshold, numberFormat);
}

const TextMatchingResult* Detector::getLastTextMatchingResult() const {
    return textMatcher ? textMatcher->getMatchingResult() : nullptr;
}
