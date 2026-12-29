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
#include <algorithm>
#include <cstring>
#include <memory>
#include <cpu.h>
#include <opencv2/core/utility.hpp>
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
    if (screenImage->processNewData(std::move(screenColorMat), metricsTag)) {
        const cv::Rect roi = screenImage->getRoi();
        if (roi.width != lastScreenWidth || roi.height != lastScreenHeight) {
            lastScreenWidth = roi.width;
            lastScreenHeight = roi.height;
            lastMatchAnchors.clear();
            haloCaches.clear();
            queryCaches.clear();
            borrowedTileHashes.clear();
        }
    }
}

void Detector::updateTileGridFromPlane(const uint8_t* data, int width, int height, int rowStride) {
    constexpr int kTile = macrion::display::exp::TileVersionGrid::kTileSize;
    if (data == nullptr || width <= 0 || height <= 0 || rowStride < width * 4) return;

    const int gridW = (width + kTile - 1) / kTile;
    const int gridH = (height + kTile - 1) / kTile;
    if (gridW <= 0 || gridW > macrion::display::exp::TileVersionGrid::kMaxGridW || gridH <= 0) {
        clearScreenTileGrid();
        return;
    }

    const size_t tileCount = static_cast<size_t>(gridW) * static_cast<size_t>(gridH);
    const bool reset = !hasActiveTileGrid ||
            activeTileGrid.width != width ||
            activeTileGrid.height != height ||
            borrowedTileHashes.size() != tileCount;

    if (reset) {
        activeTileGrid.width = width;
        activeTileGrid.height = height;
        activeTileGrid.gridW = gridW;
        activeTileGrid.gridH = gridH;
        activeTileGrid.frameMaxVersion = 1;
        activeTileGrid.rowMaxVersion.assign(static_cast<size_t>(gridH), 1);
        activeTileGrid.tileVersion.assign(tileCount, 1);
        borrowedTileHashes.assign(tileCount, 0);
        haloCaches.clear();
        activeTileGridGen = 1;
        activeTileGridEpoch++;
        hasActiveTileGrid = true;
    }

    const uint64_t nextGen = activeTileGridGen + (reset ? 0 : 1);
    uint64_t frameMax = activeTileGrid.frameMaxVersion;

    for (int ty = 0; ty < gridH; ++ty) {
        const int y0 = ty * kTile;
        const int y1 = std::min(height, y0 + kTile);
        uint64_t rowMax = activeTileGrid.rowMaxVersion[static_cast<size_t>(ty)];
        for (int tx = 0; tx < gridW; ++tx) {
            const int x0 = tx * kTile;
            const int x1 = std::min(width, x0 + kTile);
            const size_t byteWidth = static_cast<size_t>(x1 - x0) * 4;
            uint64_t h = 0xcbf29ce484222325ULL;
            for (int y = y0; y < y1; ++y) {
                const uint8_t* row = data + static_cast<size_t>(y) * static_cast<size_t>(rowStride) +
                        static_cast<size_t>(x0) * 4;
                size_t offset = 0;
                while (offset + 8 <= byteWidth) {
                    uint64_t word = 0;
                    std::memcpy(&word, row + offset, 8);
                    h ^= word;
                    h *= 0x100000001b3ULL;
                    offset += 8;
                }
                while (offset < byteWidth) {
                    h ^= row[offset++];
                    h *= 0x100000001b3ULL;
                }
            }
            const size_t idx = static_cast<size_t>(ty) * static_cast<size_t>(gridW) + static_cast<size_t>(tx);
            if (reset || borrowedTileHashes[idx] != h) {
                borrowedTileHashes[idx] = h;
                activeTileGrid.tileVersion[idx] = nextGen;
                rowMax = nextGen;
                frameMax = nextGen;
            }
        }
        activeTileGrid.rowMaxVersion[static_cast<size_t>(ty)] = rowMax;
    }
    activeTileGrid.frameMaxVersion = frameMax;
    activeTileGridGen = nextGen;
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
    if (!screenImage->processNewData(std::move(screenMat), metricsTag)) {
        return false;
    }
    if (width != lastScreenWidth || height != lastScreenHeight) {
        lastScreenWidth = width;
        lastScreenHeight = height;
        lastMatchAnchors.clear();
        haloCaches.clear();
        queryCaches.clear();
        borrowedTileHashes.clear();
    }
    if (experimentalHaloCacheEnabled) {
        updateTileGridFromPlane(data, width, height, rowStride);
    }
    return true;
}

void Detector::setExperimentalPyramidEnabled(bool enabled) {
    templateMatcher->setExperimentalPyramidEnabled(enabled);
    if (!enabled) lastMatchAnchors.clear();
}

bool Detector::isExperimentalPyramidEnabled() const {
    return templateMatcher->isExperimentalPyramidEnabled();
}

void Detector::setExperimentalHaloCacheEnabled(bool enabled) {
    experimentalHaloCacheEnabled = enabled;
    if (!enabled) haloCaches.clear();
}

bool Detector::isExperimentalHaloCacheEnabled() const {
    return experimentalHaloCacheEnabled;
}

void Detector::setScreenTileGrid(
        uint64_t frameGen,
        uint64_t epoch,
        int width,
        int height,
        int gridW,
        int gridH,
        uint64_t frameMaxVersion,
        std::vector<uint64_t> rowMaxVersion,
        std::vector<uint64_t> tileVersion
) {
    const size_t expectedTiles = static_cast<size_t>(gridW) * static_cast<size_t>(gridH);
    if (width <= 0 || height <= 0 || gridW <= 0 || gridW > macrion::display::exp::TileVersionGrid::kMaxGridW ||
            gridH <= 0 || rowMaxVersion.size() != static_cast<size_t>(gridH) ||
            tileVersion.size() != expectedTiles) {
        clearScreenTileGrid();
        return;
    }
    if (!hasActiveTileGrid || epoch != activeTileGridEpoch ||
            width != activeTileGrid.width || height != activeTileGrid.height ||
            frameGen < activeTileGridGen) {
        haloCaches.clear();
    }
    activeTileGrid.width = width;
    activeTileGrid.height = height;
    activeTileGrid.gridW = gridW;
    activeTileGrid.gridH = gridH;
    activeTileGrid.frameMaxVersion = frameMaxVersion;
    activeTileGrid.rowMaxVersion = std::move(rowMaxVersion);
    activeTileGrid.tileVersion = std::move(tileVersion);
    activeTileGridGen = frameGen;
    activeTileGridEpoch = epoch;
    hasActiveTileGrid = true;
}

void Detector::clearScreenTileGrid() {
    hasActiveTileGrid = false;
    activeTileGridGen = 0;
    activeTileGridEpoch = 0;
    haloCaches.clear();
    borrowedTileHashes.clear();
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
                const bool useSharedTextured =
                        templateMatcher->getSharedTexturedMode() != shared_exp::TexturedSearchMode::Disabled;
                if (!useSharedTextured && experimentalHaloCacheEnabled && hasActiveTileGrid &&
                        activeTileGrid.width == screenImage->getRoi().width &&
                        activeTileGrid.height == screenImage->getRoi().height) {
                    const auto hsvScalar = conditionImage->hasPreparedMetadata()
                            ? conditionImage->getPreparedHsvMean()
                            : conditionImage->getHsvMean();
                    const std::array<double, 3> targetHsv = {hsvScalar.val[0], hsvScalar.val[1], hsvScalar.val[2]};
                    const bool isFlat = conditionImage->hasPreparedMetadata() && conditionImage->isPreparedFlat();
                    const exp::HaloMatchResult halo = haloCaches[entry.key].match(
                            screenImage->getColorMat(),
                            screenImage->getGrayMat(),
                            conditionImage->getColorMat(),
                            conditionImage->getGrayMat(),
                            targetHsv,
                            roi,
                            threshold,
                            isFlat,
                            activeTileGrid,
                            activeTileGridGen,
                            /*allowColorPrePass=*/true);
                    auto* haloOut = templateMatcher->getMatchingResults();
                    if (halo.found) {
                        haloOut->updateResults(
                                cv::Rect(halo.x, halo.y, conditionImage->getGrayMat().cols, conditionImage->getGrayMat().rows),
                                halo.score);
                        haloOut->markResultAsDetected();
                        lastMatchAnchors[entry.key] = {halo.x, halo.y, true};
                    } else {
                        lastMatchAnchors[entry.key].valid = false;
                    }
                } else {
                    shared_exp::QueryCacheState* qCache =
                            (templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::FastPyramid4Tier)
                            ? &queryCaches[entry.key]
                            : nullptr;
                    templateMatcher->matchTemplate(
                            *screenImage,
                            *conditionImage,
                            roi,
                            threshold,
                            &lastMatchAnchors[entry.key],
                            qCache);
                }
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

        if (op != BATCH_OP_EVAL_ALL) {
            if ((flags & FLAG_STOP_AFTER_EVAL) != 0) return i + 1;
            const bool fulfilled = (isDetected == shouldBeDetected);
            if (op == BATCH_OP_OR && fulfilled) return i + 1;   // OR short-circuit
            if (op == BATCH_OP_AND && !fulfilled) return i + 1;  // AND short-circuit
        }
    }
    return count;
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
    lastMatchAnchors.clear();
    haloCaches.clear();
    queryCaches.clear();
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
    lastMatchAnchors.clear();
    haloCaches.clear();
    queryCaches.clear();
}

void Detector::setSharedTexturedMode(int mode) {
    shared_exp::TexturedSearchMode parsed = shared_exp::TexturedSearchMode::Disabled;
    if (mode == static_cast<int>(shared_exp::TexturedSearchMode::ExactIntegral)) {
        parsed = shared_exp::TexturedSearchMode::ExactIntegral;
    } else if (mode == static_cast<int>(shared_exp::TexturedSearchMode::FastPyramid4Tier)) {
        parsed = shared_exp::TexturedSearchMode::FastPyramid4Tier;
    }
    if (templateMatcher->getSharedTexturedMode() != parsed) {
        templateMatcher->setSharedTexturedMode(parsed);
        // Drop cached query states and rebuild shared template handles lazily on next prepare.
        queryCaches.clear();
    }
}

int Detector::getSharedTexturedMode() const {
    return static_cast<int>(templateMatcher->getSharedTexturedMode());
}

int Detector::getLastSharedTexturedPathUsed() const {
    return templateMatcher->getLastSharedPathUsed();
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

    shared_exp::QueryCacheState* qCache =
            (templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::FastPyramid4Tier)
            ? &queryCaches[cacheKey]
            : nullptr;
    if (experimentalHaloCacheEnabled && hasActiveTileGrid &&
            activeTileGrid.width == screenImage->getRoi().width &&
            activeTileGrid.height == screenImage->getRoi().height &&
            templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::Disabled) {
        const auto hsvScalar = conditionImage->hasPreparedMetadata()
                ? conditionImage->getPreparedHsvMean()
                : conditionImage->getHsvMean();
        const std::array<double, 3> targetHsv = {hsvScalar.val[0], hsvScalar.val[1], hsvScalar.val[2]};
        const bool isFlat = conditionImage->hasPreparedMetadata() && conditionImage->isPreparedFlat();
        const exp::HaloMatchResult halo = haloCaches[cacheKey].match(
                screenImage->getColorMat(),
                screenImage->getGrayMat(),
                conditionImage->getColorMat(),
                conditionImage->getGrayMat(),
                targetHsv,
                roi,
                threshold,
                isFlat,
                activeTileGrid,
                activeTileGridGen,
                /*allowColorPrePass=*/true);
        auto* out = templateMatcher->getMatchingResults();
        if (halo.found) {
            out->updateResults(
                    cv::Rect(halo.x, halo.y, conditionImage->getGrayMat().cols, conditionImage->getGrayMat().rows),
                    halo.score);
            out->markResultAsDetected();
            lastMatchAnchors[cacheKey] = {halo.x, halo.y, true};
        } else {
            lastMatchAnchors[cacheKey].valid = false;
        }
        return out;
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            &lastMatchAnchors[cacheKey],
            qCache);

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

    const bool buildShared =
            (templateMatcher->getSharedTexturedMode() != shared_exp::TexturedSearchMode::Disabled);
    PreparedConditionData prepared = ConditionImage::prepareFromMat(
            *conditionMat,
            targetConditionWidth,
            targetConditionHeight,
            buildShared);
    if (prepared.grayMat.empty()) {
        return templateMatcher->getMatchingResults();
    }

    conditionImage->loadPrepared(prepared);
    const size_t entryBytes = prepared.byteSize;
    preparedTemplates.put(cacheKey, std::move(prepared), entryBytes);

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    shared_exp::QueryCacheState* qCache = nullptr;
    if (templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::FastPyramid4Tier) {
        qCache = &queryCaches[cacheKey];
        qCache->invalidate();
    }
    if (experimentalHaloCacheEnabled && hasActiveTileGrid &&
            activeTileGrid.width == screenImage->getRoi().width &&
            activeTileGrid.height == screenImage->getRoi().height &&
            templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::Disabled) {
        const auto hsvScalar = conditionImage->hasPreparedMetadata()
                ? conditionImage->getPreparedHsvMean()
                : conditionImage->getHsvMean();
        const std::array<double, 3> targetHsv = {hsvScalar.val[0], hsvScalar.val[1], hsvScalar.val[2]};
        const bool isFlat = conditionImage->hasPreparedMetadata() && conditionImage->isPreparedFlat();
        const exp::HaloMatchResult halo = haloCaches[cacheKey].match(
                screenImage->getColorMat(),
                screenImage->getGrayMat(),
                conditionImage->getColorMat(),
                conditionImage->getGrayMat(),
                targetHsv,
                roi,
                threshold,
                isFlat,
                activeTileGrid,
                activeTileGridGen,
                /*allowColorPrePass=*/true);
        auto* out = templateMatcher->getMatchingResults();
        if (halo.found) {
            out->updateResults(
                    cv::Rect(halo.x, halo.y, conditionImage->getGrayMat().cols, conditionImage->getGrayMat().rows),
                    halo.score);
            out->markResultAsDetected();
            lastMatchAnchors[cacheKey] = {halo.x, halo.y, true};
        } else {
            lastMatchAnchors[cacheKey].valid = false;
        }
        return out;
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            &lastMatchAnchors[cacheKey],
            qCache);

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
            threshold,
            nullptr);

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

void Detector::setOcrRuntimeFlags(uint32_t flags) {
    if (textMatcher) textMatcher->setRuntimeConfig(OcrRuntimeConfig::fromFlags(flags));
}

uint32_t Detector::getOcrRuntimeFlags() const {
    return textMatcher ? textMatcher->getRuntimeConfig().toFlags() : 0u;
}

void Detector::resetOcrRuntimeStats() {
    if (textMatcher) textMatcher->resetRuntimeStats();
}

OcrRuntimeStats Detector::getOcrRuntimeStats() const {
    return textMatcher ? textMatcher->getRuntimeStats() : OcrRuntimeStats{};
}

void Detector::clearOcrCaches() {
    if (textMatcher) textMatcher->clearCaches();
}

std::vector<OcrBatchResult> Detector::detectTextBatch(const std::vector<OcrBatchQuery>& queries) {
    if (!textMatcher) return {};
    return textMatcher->matchBatch(*screenImage, queries);
}

void Detector::setSustainedModeEnabled(bool enabled) {
    sustainedModeEnabled = enabled;
    if (textMatcher) {
        textMatcher->setPooledAllocatorsEnabled(enabled);
    }
    if (!enabled) {
        sustainedArena.reset();
        sustainedImagePool.clear();
    }
}

void Detector::applySustainedThreadBudget(int openCvThreads, int ncnnOmpThreads) {
    const int safeCv = std::max(1, openCvThreads);
    const int safeNcnn = std::max(1, ncnnOmpThreads);
    if (safeCv != sustainedOpenCvThreads) {
        cv::setNumThreads(safeCv);
        sustainedOpenCvThreads = safeCv;
    }
    if (safeNcnn != sustainedNcnnThreads) {
        // Safe runtime OpenMP thread limit; never mutates ncnn::Net::opt post-load.
        ncnn::set_omp_num_threads(safeNcnn);
        sustainedNcnnThreads = safeNcnn;
    }
}

void Detector::trimSustainedNativePools(size_t targetBytes, bool clearCaches) {
    sustainedImagePool.trimToBytes(targetBytes);
    sustainedArena.reset();
    if (textMatcher) {
        textMatcher->trimAllocatorPools(clearCaches);
    }
    if (clearCaches) {
        lastMatchAnchors.clear();
        haloCaches.clear();
        queryCaches.clear();
    }
}

void Detector::getSustainedNativeStats(int64_t* outStats, int count) const noexcept {
    if (!outStats || count <= 0) return;
    const auto& a = sustainedArena.stats();
    const auto& p = sustainedImagePool.stats();
    const int64_t values[10] = {
            static_cast<int64_t>(a.allocations),
            static_cast<int64_t>(a.arenaHits),
            static_cast<int64_t>(a.overflowAllocs),
            static_cast<int64_t>(a.highWaterBytes),
            static_cast<int64_t>(p.acquires),
            static_cast<int64_t>(p.exactHits + p.capacityReuseHits),
            static_cast<int64_t>(p.trims),
            static_cast<int64_t>(p.peakRetainedBytes),
            static_cast<int64_t>(sustainedOpenCvThreads),
            static_cast<int64_t>(sustainedNcnnThreads),
    };
    const int n = std::min(count, 10);
    for (int i = 0; i < n; ++i) outStats[i] = values[i];
}
