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
    resizedBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);

    isInitialized = true;
    return true;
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

    for (const auto& detectionResult : detectionResults) {
        cv::Mat crop = detectionResult.crop;
        if (crop.empty()) continue;

        // 1. Preprocess using member buffers
        // This is safe because we process one crop at a time (Sequential)
        ncnn::Mat input = preprocess(crop, recognizer.isRtlAlphabet());

        // 2. Inference
        ncnn::Extractor extractor = recognizer.create_extractor();
        extractor.set_light_mode(true);

        ncnn::Mat output;
        if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
            throw std::runtime_error("OCR recognition inference failed");
        }
        if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                (output.dims != 2 && output.dims != 3)) {
            throw std::runtime_error("OCR recognition returned an invalid probability tensor");
        }

        // 3. Decode
        results.push_back(decode(
                recognizer.getDictionary(),
                detectionResult.boundingBox,
                recognizer.isRtlAlphabet(),
                output));
    }

    return results;
}

ncnn::Mat TextRecognizer::preprocess(const cv::Mat& crop, bool isRtlAlphabet) {
    constexpr int targetHeight = PADDLE_CTC_INPUT_HEIGHT;
    constexpr int maxWidth = PADDLE_CTC_INPUT_WIDTH;
    const int resizedWidth = paddleCtcResizedWidth(crop.cols, crop.rows);

    cv::resize(
            crop,
            resizedBuffer,
            cv::Size(resizedWidth, targetHeight),
            0, 0,
            cv::INTER_LINEAR);

    // Always clear and use the full 320px buffer — SVTR requires fixed width
    paddedBuffer.setTo(cv::Scalar(0, 0, 0));
    int xOffset = isRtlAlphabet ? (maxWidth - resizedWidth) : 0;
    resizedBuffer.copyTo(paddedBuffer(cv::Rect(xOffset, 0, resizedWidth, targetHeight)));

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
        clearPaddleCtcPadding(channel.row(0), resizedWidth, isRtlAlphabet);
    }
    return input;
}

TextRecognizerResult TextRecognizer::decode(
        const std::vector<std::string>& dictionary,
        const cv::Rect& boundingBox,
        bool isRtlAlphabet,
        const ncnn::Mat& output)
{

    const int numClasses = output.w;
    const int sequenceLength = output.h;
    if (dictionary.size() != static_cast<size_t>(numClasses) || dictionary.empty() ||
            !dictionary.front().empty()) {
        throw std::runtime_error("OCR recognition returned an incompatible dictionary size");
    }

    float totalConfidence = 0.f;
    int confidenceCount = 0;
    int previousIndex = 0;

    tokens.clear();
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

        tokens.push_back(dictionary[bestIndex]);
        totalConfidence += bestScore;
        confidenceCount++;
    }

    // Reverse token order for RTL alphabets
    if (isRtlAlphabet) std::reverse(tokens.begin(), tokens.end());

    std::string recognizedText;
    size_t totalLen = 0;
    for (const auto& t : tokens) totalLen += t.size();
    recognizedText.reserve(totalLen);
    for (const auto& token : tokens) {
        recognizedText += token;
    }

    float confidence = confidenceCount > 0 ? totalConfidence / static_cast<float>(confidenceCount) : 0.f;
    LOGD("TextRecognizer", "\"%s\" (conf=%.3f)", recognizedText.c_str(), confidence);

    return {boundingBox, recognizedText, confidence};
}
