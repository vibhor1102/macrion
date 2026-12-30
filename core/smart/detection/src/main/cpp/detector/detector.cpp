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
    if (tileWaveMode != TileWaveMode::Baseline) {
        const cv::Mat& colorMat = screenImage->getColorMat();
        if (!colorMat.empty() && colorMat.type() == CV_8UC4) {
            tileWaveArena.beginFrame(
                    colorMat.data,
                    colorMat.cols,
                    colorMat.rows,
                    colorMat.step,
                    screenImage->getFrameId());
        } else {
            tileWaveArena.endFrame();
        }
    }
}

void Detector::releaseScreenImage() {
    tileWaveArena.endFrame();
    textMatcher->clearFrameRoiCache();
}

void Detector::setTileWaveMode(TileWaveMode mode) {
    if (tileWaveMode == mode) return;
    tileWaveMode = mode;
    tileWaveArena.bumpConfigGeneration();
    templateMatcher->setAdaptiveHsvVerifierEnabled(mode != TileWaveMode::Baseline);
    if (mode == TileWaveMode::Baseline) {
        textMatcher->setOcrRuntimeOptions(/*cropCacheEnabled=*/false, /*fastProposerEnabled=*/false);
        tileWaveArena.resetAll();
    } else if (mode == TileWaveMode::ApproxFastVision) {
        textMatcher->setOcrRuntimeOptions(/*cropCacheEnabled=*/true, /*fastProposerEnabled=*/true);
    } else {
        textMatcher->setOcrRuntimeOptions(/*cropCacheEnabled=*/true, /*fastProposerEnabled=*/false);
    }
}

void Detector::clearTileWaveCache() {
    tileWaveArena.resetAll();
    textMatcher->clearCaches();
}

void Detector::setOcrNumThreads(int threads) {
    textMatcher->setNumThreads(threads);
}

void Detector::setOcrCropCacheBudget(size_t maxEntries, size_t maxTotalBytes, size_t maxSingleCropBytes) {
    textMatcher->setCropCacheBudget(maxEntries, maxTotalBytes, maxSingleCropBytes);
}

void Detector::resetOcrTelemetry() {
    textMatcher->resetTelemetry();
}

void Detector::cancelTileWave() {
    tileWaveCancelToken.cancel();
}

void Detector::resetTileWaveCancel() {
    tileWaveCancelToken.reset();
}

bool Detector::evaluateTileWaveBatch(
        const std::vector<WaveQueryDescriptor>& queries,
        const std::vector<WaveEventDescriptor>& events,
        std::vector<WaveOutcomeRecord>& outResults,
        std::vector<WaveEventState>& outEventStates,
        TileWaveMetrics& outMetrics
) {
    const cv::Mat& colorMat = screenImage->getColorMat();
    if (colorMat.empty() || colorMat.type() != CV_8UC4) {
        return false;
    }

    auto evaluator = [&](int, const WaveQueryDescriptor& q, TileWaveMode mode) -> WaveOutcomeRecord {
        WaveOutcomeRecord rec{};
        const cv::Rect roi(q.roi.x, q.roi.y, q.roi.width, q.roi.height);
        switch (q.type) {
            case WaveQueryType::Color: {
                const int packedRgb =
                        ((static_cast<int>(q.targetRgb[0]) & 0xFF) << 16) |
                        ((static_cast<int>(q.targetRgb[1]) & 0xFF) << 8) |
                        (static_cast<int>(q.targetRgb[2]) & 0xFF);
                ColorMatchingResult* res = detectColor(packedRgb, roi, q.threshold);
                if (res) {
                    rec.valid = true;
                    rec.detected = res->isDetected();
                    rec.diff = 1.0 - res->getResultConfidence();
                    rec.centerX = res->getResultAreaCenterX();
                    rec.centerY = res->getResultAreaCenterY();
                    rec.width = q.roi.width;
                    rec.height = q.roi.height;
                    rec.confidence = res->getResultConfidence();
                }
                break;
            }
            case WaveQueryType::Image: {
                TemplateMatchingResult* res = detectPreparedImage(
                        q.targetKey, q.targetWidth, q.targetHeight, roi, q.threshold);
                if (res) {
                    rec.valid = true;
                    rec.detected = res->isDetected();
                    rec.confidence = res->getResultConfidence();
                    rec.centerX = res->getResultAreaCenterX();
                    rec.centerY = res->getResultAreaCenterY();
                    rec.width = res->getResultAreaWidth();
                    rec.height = res->getResultAreaHeight();
                }
                break;
            }
            case WaveQueryType::Text: {
                const size_t sep = q.targetKey.find('\n');
                if (sep != std::string::npos) {
                    const std::string modelId = q.targetKey.substr(0, sep);
                    const std::string text = q.targetKey.substr(sep + 1);
                    TextMatchingResult* res = detectText(text.c_str(), modelId.c_str(), roi, q.threshold);
                    if (res) {
                        rec.valid = true;
                        rec.detected = res->isDetected();
                        rec.confidence = res->getResultConfidence();
                        rec.centerX = res->getResultAreaCenterX();
                        rec.centerY = res->getResultAreaCenterY();
                        rec.width = res->getResultAreaWidth();
                        rec.height = res->getResultAreaHeight();
                    }
                }
                (void)mode;
                break;
            }
            case WaveQueryType::Number: {
                const NumberFormat fmt = static_cast<NumberFormat>(q.targetWidth);
                TextMatchingResult* res = detectNumber(roi, q.threshold, fmt);
                if (res) {
                    rec.valid = true;
                    rec.detected = res->isDetected();
                    rec.confidence = res->getResultConfidence();
                    rec.centerX = res->getResultAreaCenterX();
                    rec.centerY = res->getResultAreaCenterY();
                    rec.width = res->getResultAreaWidth();
                    rec.height = res->getResultAreaHeight();
                    rec.parsedNumber = res->getRecognizedNumber();
                    rec.hasParsedNumber = res->isDetected();
                }
                break;
            }
        }
        return rec;
    };

    // Preserve strict zero-allocation default-OFF Baseline guarantee.
    if (tileWaveMode == TileWaveMode::Baseline) {
        outMetrics = TileWaveMetrics{};
        outMetrics.totalQueries = queries.size();
        outResults.assign(queries.size(), WaveOutcomeRecord{});
        outEventStates.assign(events.size(), WaveEventState::Undecided);
        for (size_t i = 0; i < queries.size(); ++i) {
            if (tileWaveCancelToken.isCancelled()) {
                outMetrics.cancelled = true;
                return false;
            }
            outResults[i] = evaluator(static_cast<int>(i), queries[i], TileWaveMode::Baseline);
        }
        for (size_t evIdx = 0; evIdx < events.size(); ++evIdx) {
            const auto& ev = events[evIdx];
            bool ok = (ev.op == WaveEventOperator::And);
            for (const auto& ref : ev.conditions) {
                if (ref.queryIndex < 0 || static_cast<size_t>(ref.queryIndex) >= queries.size()) {
                    return false;
                }
                const bool det = ref.negated
                        ? !outResults[static_cast<size_t>(ref.queryIndex)].detected
                        : outResults[static_cast<size_t>(ref.queryIndex)].detected;
                if (ev.op == WaveEventOperator::And && !det) ok = false;
                if (ev.op == WaveEventOperator::Or && det) ok = true;
            }
            outEventStates[evIdx] = ok ? WaveEventState::Matched : WaveEventState::Rejected;
        }
        return true;
    }

    if (!tileWaveArena.isFrameValid() ||
        tileWaveArena.frameData() != colorMat.data ||
        tileWaveArena.frameWidth() != colorMat.cols ||
        tileWaveArena.frameHeight() != colorMat.rows ||
        tileWaveArena.frameStrideBytes() != colorMat.step ||
        tileWaveArena.currentFrameId() != screenImage->getFrameId()) {
        tileWaveArena.beginFrame(
                colorMat.data,
                colorMat.cols,
                colorMat.rows,
                colorMat.step,
                screenImage->getFrameId());
    }

    const bool ok = TileWaveScheduler::execute(
            tileWaveArena,
            tileWaveMode,
            queries,
            events,
            &tileWaveCancelToken,
            evaluator,
            outResults,
            outEventStates,
            outMetrics);
    return ok;
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
    if (tileWaveMode != TileWaveMode::Baseline) {
        tileWaveArena.bumpQueryRevision();
    }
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
    if (tileWaveMode != TileWaveMode::Baseline) {
        tileWaveArena.bumpQueryRevision();
    }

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
