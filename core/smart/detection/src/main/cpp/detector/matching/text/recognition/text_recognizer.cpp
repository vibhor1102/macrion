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
#include "../ocr_probe_debug.hpp"
#include "paddle_ctc_input.hpp"
#include "paddle_ctc_decode.hpp"
#include "../../../../logs/log.h"

#include <opencv2/imgproc.hpp>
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
        const std::vector<TextDetectorResult>& detectionResults,
        bool includeWordPositions)
{
    std::vector<TextRecognizerResult> results;
    results.reserve(detectionResults.size());

    auto it = alphabetRecognizers.find(recognitionModelId);
    if (it == alphabetRecognizers.end()) {
        throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
    }
    auto& recognizer = it->second;

    size_t cropIndex = 0;
    for (const auto& detectionResult : detectionResults) {
        cv::Mat crop = detectionResult.crop;
        if (crop.empty()) continue;
        if (isOcrProbeThread()) {
            saveOcrProbeImage("crop-" + std::to_string(cropIndex++), crop);
            LOGD("AdvancedOcrProbe", "OCR box x=%d y=%d width=%d height=%d", detectionResult.boundingBox.x,
                 detectionResult.boundingBox.y, detectionResult.boundingBox.width, detectionResult.boundingBox.height);
        }

        // 1. Preprocess using member buffers
        // This is safe because we process one crop at a time (Sequential)
        ncnn::Mat input = preprocess(crop, recognizer.isRtlAlphabet());

        // 2. Inference
        ncnn::Extractor extractor = recognizer.create_extractor();
        extractor.set_light_mode(true);

        ncnn::Mat output;
        if (extractor.input("in0", input) != 0) {
            throw std::runtime_error("OCR recognition could not accept its input");
        }
        int result = extractor.extract("out0", output);
        if (result != 0) {
            throw std::runtime_error("OCR recognition inference failed");
        }
        if (output.empty() || output.w <= 0 || output.h <= 0 || output.c != 1 ||
                output.elempack != 1 || output.elemsize != sizeof(float) || (output.dims != 2 && output.dims != 3)) {
            throw std::runtime_error("OCR recognition returned an invalid probability tensor");
        }

        // 3. Decode
        results.push_back(decode(
                recognizer.getDictionary(),
                detectionResult.boundingBox,
                recognizer.isRtlAlphabet(),
                paddleCtcResizedWidth(crop.cols, crop.rows),
                detectionResult.rotatedClockwise,
                includeWordPositions,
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

    // PaddleOCR normalizes the crop and then copies it into a zero-filled float
    // tensor. Normalizing raw black padding instead would leave -1 here.
    // Keep the reusable RGB buffer, but restore those unused columns to exactly 0.
    for (int c = 0; c < input.c; ++c) {
        ncnn::Mat channel = input.channel(c);
        clearPaddleCtcPadding(channel.row(0), resizedWidth, isRtlAlphabet);
    }
    saveOcrProbeInput(paddedBuffer, resizedWidth, isRtlAlphabet);
    return input;
}

TextRecognizerResult TextRecognizer::decode(
        const std::vector<std::string>& dictionary,
        const cv::Rect& boundingBox,
        bool isRtlAlphabet,
        int resizedWidth,
        bool rotatedClockwise,
        bool includeWordPositions,
        const ncnn::Mat& output)
{

    const int sequenceLength = output.h;
    auto decoded = decodePaddleCtc(dictionary, sequenceLength, output.w, isRtlAlphabet, includeWordPositions,
        [&](int t) { return output.row(t); });
    LOGD("TextRecognizer", "\"%s\" (conf=%.3f)", decoded.text.c_str(), decoded.confidence);

    TextRecognizerResult result{boundingBox, std::move(decoded.text), decoded.confidence};
    if (includeWordPositions && sequenceLength > 0) {
        for (const auto& word : paddleCtcWords(decoded.alignedTokens, sequenceLength, resizedWidth, isRtlAlphabet)) {
            cv::Rect box = boundingBox;
            if (rotatedClockwise) {
                // x in the rotated crop runs from the bottom to the top of the original crop.
                const auto [top, bottom] = paddleCtcWordPixelExtent(word, boundingBox.height, true);
                box.y += top;
                box.height = bottom - top;
            } else {
                const auto [left, right] = paddleCtcWordPixelExtent(word, boundingBox.width, false);
                box.x += left;
                box.width = right - left;
            }
            box &= boundingBox;
            if (!box.empty()) result.words.emplace_back(box, word.text, word.confidence);
        }
    }
    return result;
}
