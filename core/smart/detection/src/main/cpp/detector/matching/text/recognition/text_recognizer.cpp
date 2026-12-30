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
#include "../../../../logs/log.h"

#include <opencv2/imgproc.hpp>
#include <cmath>
#include <stdexcept>

using namespace smartautoclicker;

bool TextRecognizer::init(const std::map<std::string, std::string>& models) {
    alphabetRecognizers.clear();

    for (auto const& [id, path] : models) {
        AlphabetRecognizer recognizer;
        recognizer.setNumThreads(numThreads);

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

    isInitialized = true;
    return true;
}

void TextRecognizer::setCropCacheEnabled(bool enabled) {
    if (cropCacheEnabled == enabled) return;
    cropCacheEnabled = enabled;
    if (!cropCacheEnabled) {
        cropCache.clear();
    }
}

void TextRecognizer::setCropCacheBudget(size_t maxEntries, size_t maxTotalBytes, size_t maxSingleCropBytes) {
    cropCache = OcrPixelVerifiedCropCache(maxEntries, maxTotalBytes, maxSingleCropBytes);
}

void TextRecognizer::clearCropCache() {
    cropCache.clear();
}

void TextRecognizer::setNumThreads(int threads) {
    numThreads = threads > 0 ? threads : 1;
    for (auto& [_, rec] : alphabetRecognizers) {
        rec.setNumThreads(numThreads);
    }
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeText(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults)
{
    std::vector<TextRecognizerResult> results;
    results.reserve(detectionResults.size());

    auto it = alphabetRecognizers.find(recognitionModelId);
    if (it == alphabetRecognizers.end()) {
        throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
    }
    auto& recognizer = it->second;
    const bool isRtl = recognizer.isRtlAlphabet();

    for (const auto& detectionResult : detectionResults) {
        const cv::Mat& crop = detectionResult.crop;
        if (crop.empty()) continue;

        uint64_t cropDigest = 0;
        const bool tryCropCache = cropCacheEnabled &&
                crop.depth() == CV_8U &&
                cropCache.canCache(crop.cols, crop.rows, crop.channels(), crop.step);
        if (tryCropCache) {
            cropDigest = OcrPixelVerifiedCropCache::computeDigest(
                    recognitionModelId,
                    crop.data,
                    crop.cols,
                    crop.rows,
                    crop.channels(),
                    crop.step);
            const auto cached = cropCache.get(
                    recognitionModelId,
                    crop.data,
                    crop.cols,
                    crop.rows,
                    crop.channels(),
                    crop.step,
                    cropDigest);
            if (cached.valid) {
                ++cropCacheHits;
                if (paddleCtcIsNonBlankRecognition(cached.text, cached.confidence)) {
                    // Always preserve the ACTUAL current-frame bounding box!
                    results.push_back({detectionResult.boundingBox, cached.text, cached.confidence});
                }
                continue;
            }
            ++cropCacheMisses;
        }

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

            ncnn::Extractor extractor = recognizer.create_extractor();
            extractor.set_light_mode(true);

            ncnn::Mat output;
            ++svtrCalls;
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR recognition inference failed");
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
        if (tryCropCache) {
            cropCache.put(
                    recognitionModelId,
                    crop.data,
                    crop.cols,
                    crop.rows,
                    crop.channels(),
                    crop.step,
                    cropDigest,
                    recognizedText,
                    confidence);
        }
        if (!paddleCtcIsNonBlankRecognition(recognizedText, confidence)) continue;

        results.push_back({detectionResult.boundingBox, recognizedText, confidence});
    }

    return results;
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
