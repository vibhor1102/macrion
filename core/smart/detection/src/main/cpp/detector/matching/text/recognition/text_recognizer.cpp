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
#include "text_recognizer.hpp"
#include "paddle_ctc_input.hpp"
#include "../../../../logs/log.h"

#include <opencv2/imgproc.hpp>
#include <cmath>
#include <optional>
#include <stdexcept>

using namespace smartautoclicker;

bool TextRecognizer::init(const std::map<std::string, std::string>& models) {
    alphabetRecognizers.clear();
    cropLruCache.clear();

    for (auto const& [id, path] : models) {
        AlphabetRecognizer recognizer;

        if (!recognizer.loadModel(id, path)) {
            LOGE("TextRecognizer", "Can't load model %s", id.c_str());
            alphabetRecognizers.clear();
            isInitialized = false;
            return false;
        }
        if (runtimeConfig.svtrDynamicWidth) {
            recognizer.ensureDynamicWidthBucketsLoaded();
        }

        alphabetRecognizers[id] = std::move(recognizer);
    }

    paddedBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    stripBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    chwBuffer.ensureSize(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT);
    cropLruCache.clear();

    isInitialized = true;
    return true;
}

void TextRecognizer::setRuntimeConfig(const OcrRuntimeConfig& config) {
    const bool loadDynamicNow = config.svtrDynamicWidth && !runtimeConfig.svtrDynamicWidth;
    runtimeConfig = config;
    if (loadDynamicNow) {
        for (auto& [id, recognizer] : alphabetRecognizers) {
            recognizer.ensureDynamicWidthBucketsLoaded();
        }
    }
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeText(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults,
        OcrRuntimeStats* outStats)
{
    std::vector<uint8_t> valid;
    auto indexed = recognizeTextIndexed(recognitionModelId, detectionResults, valid, outStats);
    std::vector<TextRecognizerResult> results;
    results.reserve(indexed.size());
    for (size_t i = 0; i < indexed.size(); ++i) {
        if (i < valid.size() && valid[i]) results.push_back(std::move(indexed[i]));
    }
    return results;
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeTextIndexed(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults,
        std::vector<uint8_t>& outValid,
        OcrRuntimeStats* outStats)
{
    outValid.assign(detectionResults.size(), 0);

    auto it = alphabetRecognizers.find(recognitionModelId);
    if (it == alphabetRecognizers.end()) {
        throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
    }
    auto& recognizer = it->second;
    const bool isRtl = recognizer.isRtlAlphabet();

    std::vector<std::optional<TextRecognizerResult>> slotResults(detectionResults.size());
    std::vector<OcrSharedCacheKey> cacheKeys(detectionResults.size());
    std::vector<size_t> pendingIndices;
    pendingIndices.reserve(detectionResults.size());

    for (size_t i = 0; i < detectionResults.size(); ++i) {
        const cv::Mat& crop = detectionResults[i].crop;
        if (crop.empty()) continue;

        if (runtimeConfig.exactSharedCache || runtimeConfig.flatRoiSkip) {
            const OcrDigestResult digest = ocrComputePlaneDigest(
                    crop.data, crop.step, crop.cols, crop.rows, crop.channels(), /*maxFlatSpread=*/2);
            if (runtimeConfig.flatRoiSkip && digest.isFlat) {
                if (outStats) ++outStats->flatRoiSkips;
                continue;
            }
            if (runtimeConfig.exactSharedCache) {
                OcrSharedCacheKey key{digest.digest, crop.cols, crop.rows, recognitionModelId};
                if (const auto* cached = cropLruCache.getVerified(key, crop.data, crop.step, crop.channels())) {
                    if (outStats) ++outStats->sharedCacheHits;
                    if (paddleCtcIsNonBlankRecognition(cached->first, cached->second)) {
                        slotResults[i] = TextRecognizerResult{
                                detectionResults[i].boundingBox, cached->first, cached->second};
                    }
                    continue;
                }
                cacheKeys[i] = std::move(key);
            }
        }
        pendingIndices.push_back(i);
    }

    // Opt-in SVTR-Pack: pack multiple short LTR height-48 crops into one 320x48 canvas
    // separated by normalized-zero gutters, with conservative uncertainty fallback.
    std::vector<size_t> isolatedIndices;
    if (runtimeConfig.svtrPack && !isRtl && pendingIndices.size() >= 2) {
        std::vector<SvtrPackCropRequest> packReqs;
        packReqs.reserve(pendingIndices.size());
        for (size_t idx : pendingIndices) {
            const cv::Mat& crop = detectionResults[idx].crop;
            const int natW = paddleCtcNaturalWidth(crop.cols, crop.rows);
            packReqs.push_back(SvtrPackCropRequest{static_cast<int>(idx), natW, true});
        }
        const SvtrPackConfig cfg;
        const auto batches = ocrPlanSvtrBatches(packReqs, cfg);
        for (const auto& batch : batches) {
            if (batch.slots.size() < 2) {
                isolatedIndices.push_back(static_cast<size_t>(batch.slots.front().cropIndex));
                continue;
            }
            chwBuffer.ensureSize(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT);
            std::fill(chwBuffer.data.begin(), chwBuffer.data.end(), 0.0f);
            std::vector<bool> contrastFlags(batch.slots.size(), true);
            for (const auto& s : batch.slots) {
                const cv::Mat& crop = detectionResults[static_cast<size_t>(s.cropIndex)].crop;
                ocrFusedResizeNormalizeChw(
                        crop.data, crop.step, crop.cols, crop.rows, crop.channels(),
                        chwBuffer, s.startX, 0, s.width, PADDLE_CTC_INPUT_HEIGHT);
            }
            ncnn::Mat input(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3, chwBuffer.data.data());
            ncnn::Extractor extractor = recognizer.create_extractor();
            extractor.set_light_mode(true);
            ncnn::Mat output;
            if (outStats) {
                ++outStats->svtrCalls;
                ++outStats->svtrPackedBatches;
            }
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR packed recognition inference failed");
            }
            const auto packedTokens = decodePackedTokens(recognizer.getDictionary(), output);
            const auto demuxed = ocrDemuxSvtrPackedTokens(batch, packedTokens, cfg, contrastFlags);
            for (const auto& r : demuxed) {
                const size_t idx = static_cast<size_t>(r.cropIndex);
                if (r.needsIsolatedFallback) {
                    if (outStats) ++outStats->svtrPackedFallbacks;
                    isolatedIndices.push_back(idx);
                } else {
                    if (runtimeConfig.exactSharedCache) {
                        const cv::Mat& packedCrop = detectionResults[idx].crop;
                        cropLruCache.put(cacheKeys[idx], packedCrop.data, packedCrop.step, packedCrop.channels(), {r.text, r.confidence});
                    }
                    if (paddleCtcIsNonBlankRecognition(r.text, r.confidence)) {
                        slotResults[idx] = TextRecognizerResult{
                                detectionResults[idx].boundingBox, r.text, r.confidence};
                    }
                }
            }
        }
    } else {
        isolatedIndices = std::move(pendingIndices);
    }

    for (size_t idx : isolatedIndices) {
        const auto& detectionResult = detectionResults[idx];
        const cv::Mat& crop = detectionResult.crop;
        if (crop.empty()) continue;

        const int naturalWidth = paddleCtcNaturalWidth(crop.cols, crop.rows);
        const auto windows = paddleCtcWindowPlan(naturalWidth);
        std::vector<PaddleCtcWindowTokens> windowResults;
        windowResults.reserve(windows.size());

        // Use direct-plane fused preprocessing only when opted in for single-window crops;
        // multi-window crops slice from stripBuffer, so populate it whenever windows.size() > 1.
        if (!runtimeConfig.directPlanePreprocess || windows.size() > 1) {
            const int interpolation = (naturalWidth < crop.cols || PADDLE_CTC_INPUT_HEIGHT < crop.rows)
                    ? cv::INTER_AREA
                    : cv::INTER_LINEAR;
            cv::resize(crop, stripBuffer, cv::Size(naturalWidth, PADDLE_CTC_INPUT_HEIGHT), 0, 0, interpolation);
        }

        for (const auto& window : windows) {
            int effectiveWidth = PADDLE_CTC_INPUT_WIDTH;
            ncnn::Extractor extractor = (runtimeConfig.svtrDynamicWidth && !isRtl && window.width < PADDLE_CTC_INPUT_WIDTH)
                    ? recognizer.create_extractor_for_width(window.width, effectiveWidth)
                    : recognizer.create_extractor();
            extractor.set_light_mode(true);

            ncnn::Mat input;
            if (runtimeConfig.directPlanePreprocess || effectiveWidth < PADDLE_CTC_INPUT_WIDTH) {
                chwBuffer.ensureSize(effectiveWidth, PADDLE_CTC_INPUT_HEIGHT);
                const int padRight = effectiveWidth - window.width;
                if (isRtl) {
                    const int xOff = effectiveWidth - window.width;
                    ocrFillChwRect(chwBuffer, 0, 0, xOff, PADDLE_CTC_INPUT_HEIGHT, 0.f, 0.f, 0.f);
                    if (windows.size() == 1) {
                        ocrFusedResizeNormalizeChw(
                                crop.data, crop.step, crop.cols, crop.rows, crop.channels(),
                                chwBuffer, xOff, 0, window.width, PADDLE_CTC_INPUT_HEIGHT);
                    } else {
                        cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
                        ocrFusedResizeNormalizeChw(
                                slice.data, slice.step, slice.cols, slice.rows, slice.channels(),
                                chwBuffer, xOff, 0, window.width, PADDLE_CTC_INPUT_HEIGHT);
                    }
                } else {
                    if (padRight > 0) {
                        ocrFillChwRect(chwBuffer, window.width, 0, padRight, PADDLE_CTC_INPUT_HEIGHT, 0.f, 0.f, 0.f);
                    }
                    if (windows.size() == 1) {
                        ocrFusedResizeNormalizeChw(
                                crop.data, crop.step, crop.cols, crop.rows, crop.channels(),
                                chwBuffer, 0, 0, window.width, PADDLE_CTC_INPUT_HEIGHT);
                    } else {
                        cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
                        ocrFusedResizeNormalizeChw(
                                slice.data, slice.step, slice.cols, slice.rows, slice.channels(),
                                chwBuffer, 0, 0, window.width, PADDLE_CTC_INPUT_HEIGHT);
                    }
                }
                input = ncnn::Mat(effectiveWidth, PADDLE_CTC_INPUT_HEIGHT, 3, chwBuffer.data.data());
            } else {
                cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
                input = preprocessSlice(slice, isRtl);
            }

            if (outStats) {
                ++outStats->svtrCalls;
                if (effectiveWidth < PADDLE_CTC_INPUT_WIDTH) ++outStats->svtrDynamicWidthCalls;
            }

            ncnn::Mat output;
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR recognition inference failed");
            }
            if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                    (output.dims != 2 && output.dims != 3)) {
                throw std::runtime_error("OCR recognition returned an invalid probability tensor");
            }

            auto tokens = decodeTokens(recognizer.getDictionary(), window.startX, window.width, isRtl, output, effectiveWidth);

            // Conservative confidence-gated fallback: if a dynamic-width (<320px) read is
            // ambiguous (avg token confidence < 0.85f), re-run isolated at full baseline W=320.
            // Eliminates rare short-context diffs (e.g. f02_score_lbl conf=0.681) with ~0 cost on clean reads.
            if (effectiveWidth < PADDLE_CTC_INPUT_WIDTH && !tokens.empty()) {
                float cSum = 0.f;
                for (const auto& t : tokens) cSum += t.confidence;
                const float avgConf = cSum / static_cast<float>(tokens.size());
                if (avgConf < 0.85f) {
                    if (runtimeConfig.directPlanePreprocess && windows.size() == 1) {
                        chwBuffer.ensureSize(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT);
                        ocrFillChwRect(chwBuffer, window.width, 0, PADDLE_CTC_INPUT_WIDTH - window.width,
                                       PADDLE_CTC_INPUT_HEIGHT, 0.f, 0.f, 0.f);
                        ocrFusedResizeNormalizeChw(
                                crop.data, crop.step, crop.cols, crop.rows, crop.channels(),
                                chwBuffer, 0, 0, window.width, PADDLE_CTC_INPUT_HEIGHT);
                        input = ncnn::Mat(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3, chwBuffer.data.data());
                    } else {
                        cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
                        input = preprocessSlice(slice, isRtl);
                    }
                    ncnn::Extractor fbEx = recognizer.create_extractor();
                    fbEx.set_light_mode(true);
                    ncnn::Mat fbOut;
                    if (outStats) ++outStats->svtrCalls;
                    if (fbEx.input("in0", input) == 0 && fbEx.extract("out0", fbOut) == 0 &&
                        !fbOut.empty() && fbOut.c == 1 && fbOut.elempack == 1 &&
                        fbOut.elemsize == sizeof(float) && (fbOut.dims == 2 || fbOut.dims == 3)) {
                        tokens = decodeTokens(recognizer.getDictionary(), window.startX, window.width, isRtl, fbOut,
                                              PADDLE_CTC_INPUT_WIDTH);
                    }
                }
            }

            windowResults.push_back(PaddleCtcWindowTokens{
                    window.startX,
                    window.width,
                    std::move(tokens),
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
        for (const auto& token : stitchedTokens) recognizedText += token.text;

        const float confidence = !stitchedTokens.empty()
                ? totalConfidence / static_cast<float>(stitchedTokens.size())
                : 0.f;
        LOGD("TextRecognizer", "\"%s\" (conf=%.3f, windows=%zu)",
             recognizedText.c_str(), confidence, windows.size());
        if (runtimeConfig.exactSharedCache) {
            cropLruCache.put(cacheKeys[idx], crop.data, crop.step, crop.channels(), {recognizedText, confidence});
        }
        if (!paddleCtcIsNonBlankRecognition(recognizedText, confidence)) continue;

        slotResults[idx] = TextRecognizerResult{detectionResult.boundingBox, recognizedText, confidence};
    }

    std::vector<TextRecognizerResult> indexed(detectionResults.size());
    for (size_t i = 0; i < slotResults.size(); ++i) {
        if (slotResults[i].has_value()) {
            outValid[i] = 1;
            indexed[i] = std::move(*slotResults[i]);
        }
    }
    return indexed;
}

ncnn::Mat TextRecognizer::preprocessSlice(const cv::Mat& slice, bool isRtlAlphabet) {
    constexpr int targetHeight = PADDLE_CTC_INPUT_HEIGHT;
    constexpr int maxWidth = PADDLE_CTC_INPUT_WIDTH;
    const int sliceWidth = slice.cols;

    paddedBuffer.setTo(cv::Scalar(0, 0, 0));
    int xOffset = isRtlAlphabet ? (maxWidth - sliceWidth) : 0;
    slice.copyTo(paddedBuffer(cv::Rect(xOffset, 0, sliceWidth, targetHeight)));

    ncnn::Mat input = ncnn::Mat::from_pixels(
            paddedBuffer.data, ncnn::Mat::PIXEL_RGB, maxWidth, targetHeight);
    input.substract_mean_normalize(meanVals, normVals);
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
        const ncnn::Mat& output,
        int effectiveInputWidth) const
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
        if (bestIndex == 0) {
            previousIndex = 0;
            continue;
        }
        if (bestIndex == previousIndex) continue;
        previousIndex = bestIndex;

        const int xOffset = isRtlAlphabet ? (effectiveInputWidth - windowWidth) : 0;
        const float stepWidth = static_cast<float>(effectiveInputWidth) / static_cast<float>(sequenceLength);
        const float centerX = static_cast<float>(windowStartX) + (static_cast<float>(t) + 0.5f) * stepWidth -
                              static_cast<float>(xOffset);
        decoded.push_back(PaddleCtcToken{dictionary[bestIndex], bestScore, centerX});
    }
    return decoded;
}

std::vector<SvtrPackToken> TextRecognizer::decodePackedTokens(
        const std::vector<std::string>& dictionary,
        const ncnn::Mat& output) const
{
    const int numClasses = output.w;
    const int sequenceLength = output.h;
    if (dictionary.size() != static_cast<size_t>(numClasses) || dictionary.empty() ||
            !dictionary.front().empty() || sequenceLength <= 0) {
        throw std::runtime_error("OCR packed recognition returned an incompatible dictionary size");
    }

    std::vector<SvtrPackToken> decoded;
    decoded.reserve(static_cast<size_t>(sequenceLength));
    int previousIndex = 0;

    for (int t = 0; t < sequenceLength; ++t) {
        const float* scores = output.row(t);
        int bestIndex = 0;
        float bestScore = -1.f;
        float secondScore = -1.f;
        for (int c = 0; c < numClasses; ++c) {
            const float score = scores[c];
            if (!std::isfinite(score) || score < 0.f || score > 1.f) {
                throw std::runtime_error("OCR packed recognition returned an invalid probability");
            }
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                bestIndex = c;
            } else if (score > secondScore) {
                secondScore = score;
            }
        }
        if (bestIndex == 0) {
            previousIndex = 0;
            continue;
        }
        if (bestIndex == previousIndex) continue;
        previousIndex = bestIndex;
        const float margin = secondScore < 0.f ? bestScore : (bestScore - secondScore);
        decoded.push_back(SvtrPackToken{
                dictionary[bestIndex],
                bestScore,
                margin,
                paddleCtcTokenStripX(0, PADDLE_CTC_INPUT_WIDTH, t, sequenceLength, /*isRtlAlphabet=*/false),
        });
    }
    return decoded;
}
