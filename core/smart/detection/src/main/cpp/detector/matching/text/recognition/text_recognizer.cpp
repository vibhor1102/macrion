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
 * along with this program.  See <http://www.gnu.org/licenses/>.
 */
#include "text_recognizer.hpp"
#include "paddle_ctc_input.hpp"
#include "../ocr_svtr_dynamic.hpp"
#include "../../../../logs/log.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgproc.hpp>
#include <optional>
#include <stdexcept>

using namespace smartautoclicker;

bool TextRecognizer::init(const std::map<std::string, std::string>& models) {
    alphabetRecognizers.clear();

    for (auto const& [id, path] : models) {
        AlphabetRecognizer recognizer;

        if (!recognizer.loadModel(id, path)) {
            LOGE("TextRecognizer", "Can't load model %s", id.c_str());
            alphabetRecognizers.clear();
            isInitialized = false;
            return false;
        }

        alphabetRecognizers[id] = std::move(recognizer);
    }

    // Pre-allocate padded buffer to the maximum possible width to avoid runtime reallocations
    paddedBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    stripBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    incrementalBackbones.clear();
    incrementalInitAttempted.clear();
    lastStats = {};

    isInitialized = true;
    return true;
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeText(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults,
        cv::Point roiOrigin)
{
    lastStats = {};
    std::vector<TextRecognizerResult> results;
    results.reserve(detectionResults.size());

    auto it = alphabetRecognizers.find(recognitionModelId);
    if (it == alphabetRecognizers.end()) {
        throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
    }
    auto& recognizer = it->second;
    const bool isRtl = recognizer.isRtlAlphabet();

    // Helper: run one detection crop through the #132 single dynamic-width SVTR net.
    auto recognizeCropDynamic = [&](const TextDetectorResult& det) -> std::optional<TextRecognizerResult> {
        const cv::Mat& crop = det.crop;
        if (crop.empty()) return std::nullopt;
        const int naturalWidth = paddleCtcNaturalWidth(crop.cols, crop.rows);
        const int interpolation = (naturalWidth < crop.cols || PADDLE_CTC_INPUT_HEIGHT < crop.rows)
                ? cv::INTER_AREA
                : cv::INTER_LINEAR;
        cv::resize(crop, stripBuffer, cv::Size(naturalWidth, PADDLE_CTC_INPUT_HEIGHT), 0, 0, interpolation);
        const auto windows = paddleCtcWindowPlan(naturalWidth);
        std::vector<PaddleCtcWindowTokens> windowResults;
        windowResults.reserve(windows.size());

        for (const auto& window : windows) {
            cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
            bool isDynamic = false;
            ncnn::Extractor extractor = recognizer.create_dynamic_extractor(isDynamic);
            const int targetWidth = isDynamic
                    ? ocrSelectSvtrDynamicWidth(window.width, 16)
                    : PADDLE_CTC_INPUT_WIDTH;
            ncnn::Mat input = preprocessSliceWidth(slice, targetWidth, isRtl);
            extractor.set_light_mode(true);
            ncnn::Mat output;
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR recognition inference failed");
            }
            if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                    (output.dims != 2 && output.dims != 3)) {
                throw std::runtime_error("OCR recognition returned an invalid probability tensor");
            }
            ++lastStats.dynamicCrops;
            // Compute strip X using the actual canvas width (targetWidth) so RTL offsets are exact.
            auto rawTokens = decodeTokens(recognizer.getDictionary(), window.startX, window.width, isRtl, output);
            if (isDynamic && targetWidth != PADDLE_CTC_INPUT_WIDTH && output.h > 0) {
                const float stepW = static_cast<float>(targetWidth) / static_cast<float>(output.h);
                const float xOffset = isRtl ? static_cast<float>(targetWidth - window.width) : 0.f;
                size_t tokIdx = 0;
                int prevIdx = 0;
                const auto& dict = recognizer.getDictionary();
                for (int t = 0; t < output.h && tokIdx < rawTokens.size(); ++t) {
                    const float* row = output.row(t);
                    int best = 0;
                    float bestScore = -1.f;
                    for (int c = 0; c < output.w; ++c) {
                        if (row[c] > bestScore) { bestScore = row[c]; best = c; }
                    }
                    if (best == 0) { prevIdx = 0; continue; }
                    if (best == prevIdx) continue;
                    prevIdx = best;
                    if (rawTokens[tokIdx].text == dict[best]) {
                        rawTokens[tokIdx].centerX = static_cast<float>(window.startX) + (static_cast<float>(t) + 0.5f) * stepW - xOffset;
                        ++tokIdx;
                    }
                }
            }
            windowResults.push_back(PaddleCtcWindowTokens{
                    window.startX,
                    window.width,
                    std::move(rawTokens),
            });
        }

        const auto stitchedTokens = paddleCtcStitchWindows(windowResults, isRtl);
        std::string recognizedText;
        float totalConfidence = 0.f;
        for (const auto& token : stitchedTokens) {
            recognizedText += token.text;
            totalConfidence += token.confidence;
        }
        const float confidence = !stitchedTokens.empty()
                ? totalConfidence / static_cast<float>(stitchedTokens.size())
                : 0.f;
        if (!paddleCtcIsNonBlankRecognition(recognizedText, confidence)) return std::nullopt;
        return TextRecognizerResult{det.boundingBox, recognizedText, confidence};
    };

    if (fastPathMode == TextRecognizerFastPathMode::SvtrDynamic) {
        for (const auto& det : detectionResults) {
            if (auto r = recognizeCropDynamic(det)) results.push_back(std::move(*r));
        }
        return results;
    }

    if (fastPathMode == TextRecognizerFastPathMode::SvtrPackWithIsolatedFallback && !isRtl) {
        const size_t n = detectionResults.size();
        std::vector<SvtrPackCropRequest> requests;
        std::vector<bool> handled(n, false);
        std::vector<std::optional<TextRecognizerResult>> outByIdx(n);

        for (size_t i = 0; i < n; ++i) {
            const cv::Mat& crop = detectionResults[i].crop;
            if (crop.empty()) {
                handled[i] = true;
                continue;
            }
            const int nw = paddleCtcNaturalWidth(crop.cols, crop.rows);
            if (nw > 0 && nw <= svtrPackConfig.maxPackableCropWidth) {
                requests.push_back(SvtrPackCropRequest{static_cast<int>(i), nw, true});
            }
        }

        const auto batches = ocrPlanSvtrBatches(requests, svtrPackConfig);
        cv::Mat packCanvas(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
        cv::Mat localStrip;

        for (const auto& batch : batches) {
            if (batch.slots.size() <= 1) continue; // Single-slot batches run tighter via SvtrDynamic below.
            ++lastStats.packedBatches;
            packCanvas.setTo(cv::Scalar(0, 0, 0));
            for (const auto& slot : batch.slots) {
                const cv::Mat& crop = detectionResults[static_cast<size_t>(slot.cropIndex)].crop;
                const int interp = (slot.width < crop.cols || PADDLE_CTC_INPUT_HEIGHT < crop.rows)
                        ? cv::INTER_AREA
                        : cv::INTER_LINEAR;
                cv::resize(crop, localStrip, cv::Size(slot.width, PADDLE_CTC_INPUT_HEIGHT), 0, 0, interp);
                localStrip.copyTo(packCanvas(cv::Rect(slot.startX, 0, slot.width, PADDLE_CTC_INPUT_HEIGHT)));
            }

            ncnn::Mat input = ncnn::Mat::from_pixels(
                    packCanvas.data, ncnn::Mat::PIXEL_RGB, PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT);
            input.substract_mean_normalize(meanVals, normVals);
            // Explicitly zero gutters and trailing padding after normalization.
            for (int c = 0; c < input.c; ++c) {
                float* chData = input.channel(c);
                for (int y = 0; y < PADDLE_CTC_INPUT_HEIGHT; ++y) {
                    float* row = chData + static_cast<size_t>(y) * PADDLE_CTC_INPUT_WIDTH;
                    int cursor = 0;
                    for (const auto& slot : batch.slots) {
                        if (slot.startX > cursor) {
                            std::fill(row + cursor, row + slot.startX, 0.f);
                        }
                        cursor = slot.startX + slot.width;
                    }
                    if (cursor < PADDLE_CTC_INPUT_WIDTH) {
                        std::fill(row + cursor, row + PADDLE_CTC_INPUT_WIDTH, 0.f);
                    }
                }
            }

            bool isDynamic = false;
            ncnn::Extractor extractor = recognizer.create_dynamic_extractor(isDynamic);
            extractor.set_light_mode(true);
            ncnn::Mat output;
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR packed recognition inference failed");
            }
            if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                    (output.dims != 2 && output.dims != 3)) {
                throw std::runtime_error("OCR packed recognition returned an invalid probability tensor");
            }

            const auto packedTokens = decodePackedTokens(recognizer.getDictionary(), PADDLE_CTC_INPUT_WIDTH, output);
            // Conservatively require every packed slot to emit at least one token; any empty slot
            // falls back to isolated SvtrDynamic so cross-crop attention cannot silently suppress weak text.
            std::vector<bool> expectNonEmpty(batch.slots.size(), true);
            const auto slotResults = ocrDemuxSvtrPackedTokens(batch, packedTokens, svtrPackConfig, expectNonEmpty);
            for (const auto& sr : slotResults) {
                const size_t idx = static_cast<size_t>(sr.cropIndex);
                if (sr.accepted && !sr.needsIsolatedFallback) {
                    handled[idx] = true;
                    if (paddleCtcIsNonBlankRecognition(sr.text, sr.confidence)) {
                        ++lastStats.packedCropsAccepted;
                        outByIdx[idx] = TextRecognizerResult{
                                detectionResults[idx].boundingBox, sr.text, sr.confidence};
                    }
                } else {
                    ++lastStats.isolatedFallbacks;
                }
            }
        }

        for (size_t i = 0; i < n; ++i) {
            if (!handled[i]) {
                outByIdx[i] = recognizeCropDynamic(detectionResults[i]);
            }
            if (outByIdx[i].has_value()) {
                results.push_back(std::move(*outByIdx[i]));
            }
        }
        return results;
    }

    OcrIncrementalBackbone* incBackbone = nullptr;
    if (fastPathMode == TextRecognizerFastPathMode::ExactSplitBackbone) {
        if (!incrementalInitAttempted[recognitionModelId]) {
            incrementalInitAttempted[recognitionModelId] = true;
            auto bb = std::make_unique<OcrIncrementalBackbone>();
            bb->setCompressedTailEnabled(false); // Strictly exact path (compTail=0).
            const std::string paramPath = recognizer.getModelDir() + "/rec.ncnn.param";
            bb->registerModelParamSha256(recognitionModelId, detail::ocrSha256File(paramPath));
            incrementalBackbones[recognitionModelId] = std::move(bb);
        }
        auto bit = incrementalBackbones.find(recognitionModelId);
        if (bit != incrementalBackbones.end()) incBackbone = bit->second.get();
    }

    for (const auto& detectionResult : detectionResults) {
        const cv::Mat& crop = detectionResult.crop;
        if (crop.empty()) continue;

        const int naturalWidth = paddleCtcNaturalWidth(crop.cols, crop.rows);
        const int interpolation = (naturalWidth < crop.cols || PADDLE_CTC_INPUT_HEIGHT < crop.rows)
                ? cv::INTER_AREA
                : cv::INTER_LINEAR;
        cv::resize(
                crop,
                stripBuffer,
                cv::Size(naturalWidth, PADDLE_CTC_INPUT_HEIGHT),
                0, 0,
                interpolation);

        const auto windows = paddleCtcWindowPlan(naturalWidth);
        std::vector<PaddleCtcWindowTokens> windowResults;
        windowResults.reserve(windows.size());

        for (const auto& window : windows) {
            cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
            ncnn::Mat input = preprocessSlice(slice, isRtl);

            ncnn::Mat output;
            bool usedSplit = false;
            if (incBackbone != nullptr) {
                OcrIncrementalBackbone::CacheKey key;
                key.modelId = recognitionModelId;
                key.roiX = roiOrigin.x;
                key.roiY = roiOrigin.y;
                key.boxX = detectionResult.boundingBox.x;
                key.boxY = detectionResult.boundingBox.y;
                key.boxW = detectionResult.boundingBox.width;
                key.boxH = detectionResult.boundingBox.height;
                key.windowStartX = window.startX;
                key.isRtl = isRtl;
                usedSplit = incBackbone->run(
                        [&]() { return recognizer.create_extractor(); },
                        key, input, window.width, isRtl, output);
                if (usedSplit) {
                    ++lastStats.splitBackboneCalls;
                } else {
                    ++lastStats.splitBackboneFallbacks;
                }
            }

            if (!usedSplit) {
                ncnn::Extractor extractor = recognizer.create_extractor();
                extractor.set_light_mode(true);
                if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                    throw std::runtime_error("OCR recognition inference failed");
                }
            }
            if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                    (output.dims != 2 && output.dims != 3)) {
                throw std::runtime_error("OCR recognition returned an invalid probability tensor");
            }

            windowResults.push_back(PaddleCtcWindowTokens{
                    window.startX,
                    window.width,
                    decodeTokens(recognizer.getDictionary(), window.startX, window.width, isRtl, output),
            });
        }

        const auto stitchedTokens = paddleCtcStitchWindows(windowResults, isRtl);
        std::string recognizedText;
        size_t totalLen = 0;
        float totalConfidence = 0.f;
        for (const auto& token : stitchedTokens) {
            totalLen += token.text.size();
            totalConfidence += token.confidence;
        }
        recognizedText.reserve(totalLen);
        for (const auto& token : stitchedTokens) {
            recognizedText += token.text;
        }

        const float confidence = !stitchedTokens.empty()
                ? totalConfidence / static_cast<float>(stitchedTokens.size())
                : 0.f;
        LOGD("TextRecognizer", "\"%s\" (conf=%.3f, windows=%zu)",
             recognizedText.c_str(), confidence, windows.size());
        if (!paddleCtcIsNonBlankRecognition(recognizedText, confidence)) continue;

        results.push_back({detectionResult.boundingBox, recognizedText, confidence});
    }

    return results;
}

ncnn::Mat TextRecognizer::preprocessSliceWidth(const cv::Mat& slice, int targetWidth, bool isRtlAlphabet) {
    constexpr int targetHeight = PADDLE_CTC_INPUT_HEIGHT;
    const int sliceWidth = std::min(slice.cols, targetWidth);
    cv::Mat roi = paddedBuffer(cv::Rect(0, 0, targetWidth, targetHeight));
    roi.setTo(cv::Scalar(0, 0, 0));
    const int xOffset = isRtlAlphabet ? (targetWidth - sliceWidth) : 0;
    slice(cv::Rect(0, 0, sliceWidth, targetHeight)).copyTo(
            roi(cv::Rect(xOffset, 0, sliceWidth, targetHeight)));

    // Use contiguous slice row copy when targetWidth < paddedBuffer.cols.
    cv::Mat contiguous = (targetWidth == PADDLE_CTC_INPUT_WIDTH) ? roi : roi.clone();
    ncnn::Mat input = ncnn::Mat::from_pixels(
            contiguous.data,
            ncnn::Mat::PIXEL_RGB,
            targetWidth,
            targetHeight);
    input.substract_mean_normalize(meanVals, normVals);
    for (int c = 0; c < input.c; ++c) {
        ncnn::Mat channel = input.channel(c);
        for (int y = 0; y < targetHeight; ++y) {
            float* row = channel.row(y);
            if (isRtlAlphabet) {
                const int padCols = targetWidth - sliceWidth;
                if (padCols > 0) std::fill(row, row + padCols, 0.f);
            } else {
                if (sliceWidth < targetWidth) std::fill(row + sliceWidth, row + targetWidth, 0.f);
            }
        }
    }
    return input;
}

std::vector<SvtrPackToken> TextRecognizer::decodePackedTokens(
        const std::vector<std::string>& dictionary,
        int batchWidth,
        const ncnn::Mat& output) const
{
    const int numClasses = output.w;
    const int sequenceLength = output.h;
    if (dictionary.size() != static_cast<size_t>(numClasses) || dictionary.empty() ||
            !dictionary.front().empty() || sequenceLength <= 0) {
        throw std::runtime_error("OCR recognition returned an incompatible dictionary size");
    }

    std::vector<SvtrPackToken> decoded;
    decoded.reserve(static_cast<size_t>(sequenceLength));
    int previousIndex = 0;
    const float stepPx = static_cast<float>(batchWidth) / static_cast<float>(sequenceLength);

    for (int t = 0; t < sequenceLength; ++t) {
        const float* scores = output.row(t);
        int bestIndex = 0;
        float bestScore = -1.f;
        float secondScore = -1.f;
        for (int c = 0; c < numClasses; ++c) {
            const float s = scores[c];
            if (!std::isfinite(s) || s < 0.f || s > 1.f) {
                throw std::runtime_error("OCR recognition returned an invalid character probability");
            }
            if (s > bestScore) {
                secondScore = bestScore;
                bestScore = s;
                bestIndex = c;
            } else if (s > secondScore) {
                secondScore = s;
            }
        }
        if (bestIndex == 0) {
            previousIndex = 0;
            continue;
        }
        if (bestIndex == previousIndex) continue;
        previousIndex = bestIndex;
        const float centerX = (static_cast<float>(t) + 0.5f) * stepPx;
        decoded.push_back(SvtrPackToken{
                dictionary[bestIndex],
                bestScore,
                std::max(0.f, bestScore - std::max(0.f, secondScore)),
                centerX,
        });
    }
    return decoded;
}

ncnn::Mat TextRecognizer::preprocessSlice(const cv::Mat& slice, bool isRtlAlphabet) {
    constexpr int targetHeight = PADDLE_CTC_INPUT_HEIGHT;
    constexpr int maxWidth = PADDLE_CTC_INPUT_WIDTH;
    const int sliceWidth = slice.cols;

    // Always clear and use the full 320px buffer — SVTR requires fixed width
    paddedBuffer.setTo(cv::Scalar(0, 0, 0));
    int xOffset = isRtlAlphabet ? (maxWidth - sliceWidth) : 0;
    slice.copyTo(paddedBuffer(cv::Rect(xOffset, 0, sliceWidth, targetHeight)));

    // Always pass maxWidth — SVTR attention is frozen at 320px
    ncnn::Mat input = ncnn::Mat::from_pixels(
            paddedBuffer.data,
            ncnn::Mat::PIXEL_RGB,
            maxWidth,
            targetHeight);

    input.substract_mean_normalize(meanVals, normVals);
    // The recognition model expects padding to be zero after normalization.
    for (int c = 0; c < input.c; ++c) {
        ncnn::Mat channel = input.channel(c);
        clearPaddleCtcPadding(channel.row(0), sliceWidth, isRtlAlphabet);
    }
    return input;
}

std::vector<PaddleCtcToken> TextRecognizer::decodeTokens(
        const std::vector<std::string>& dictionary,
        int windowStartX,
        int windowWidth,
        bool isRtlAlphabet,
        const ncnn::Mat& output) const
{
    const int numClasses = output.w;
    const int sequenceLength = output.h;
    if (dictionary.size() != static_cast<size_t>(numClasses) || dictionary.empty() ||
            !dictionary.front().empty() || sequenceLength <= 0) {
        throw std::runtime_error("OCR recognition returned an incompatible dictionary size");
    }

    std::vector<PaddleCtcToken> decoded;
    decoded.reserve(static_cast<size_t>(sequenceLength));
    int previousIndex = 0;

    for (int t = 0; t < sequenceLength; t++) {
        const float* scores = output.row(t);
        int bestIndex = 0;
        float bestScore = -1.f;

        for (int c = 0; c < numClasses; c++) {
            const float score = scores[c];
            if (!std::isfinite(score) || score < 0.f || score > 1.f) {
                throw std::runtime_error("OCR recognition returned an invalid character probability");
            }
            if (score > bestScore) {
                bestScore = score;
                bestIndex = c;
            }
        }

        if (bestIndex == 0) { // blank token
            previousIndex = 0;
            continue;
        }

        if (bestIndex == previousIndex) continue;
        previousIndex = bestIndex;

        decoded.push_back(PaddleCtcToken{
                dictionary[bestIndex],
                bestScore,
                paddleCtcTokenStripX(windowStartX, windowWidth, t, sequenceLength, isRtlAlphabet),
        });
    }

    return decoded;
}
