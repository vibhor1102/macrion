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
#ifndef MACRION_TEXT_RECOGNIZER_HPP
#define MACRION_TEXT_RECOGNIZER_HPP

#include <opencv2/core.hpp>
#include <map>
#include <net.h>

#include "../detection/text_detector_result.hpp"
#include "../ocr_direct_plane.hpp"
#include "../ocr_runtime_config.hpp"
#include "../ocr_svtr_pack.hpp"
#include "alphabet_recognizer.hpp"
#include "paddle_ctc_input.hpp"
#include "text_recognizer_result.hpp"

namespace smartautoclicker {

    /**
     * Handles the recognition of text (OCR) within detected text areas.
     * Supports the original baseline 320x48 SVTR path by default plus independently opt-in:
     *   - exact cross-frame per-crop digest LRU
     *   - direct-plane fused bilinear CHW preprocessing
     *   - dynamic-width SVTR buckets (patched rec.ncnn.param, same weights)
     *   - multi-crop gutter-isolated SVTR packing with conservative fallback
     */
    class TextRecognizer {

    public:

        bool isInitialized = false;

        bool init(const std::map<std::string, std::string>& recognitionModels);

        std::vector<TextRecognizerResult> recognizeText(
                const std::string& recognitionModelId,
                const std::vector<TextDetectorResult>& detectionResults,
                OcrRuntimeStats* outStats = nullptr);

        /**
         * Same as recognizeText() but preserves exact 1:1 input index mapping (empty boundingBox
         * indicates a blank/skipped crop) so cross-ROI batch callers never conflate identical
         * local bounding boxes from different ROIs.
         */
        std::vector<TextRecognizerResult> recognizeTextIndexed(
                const std::string& recognitionModelId,
                const std::vector<TextDetectorResult>& detectionResults,
                std::vector<uint8_t>& outValid,
                OcrRuntimeStats* outStats = nullptr);

        void setRuntimeConfig(const OcrRuntimeConfig& config);
        void setPackedRecognitionEnabled(bool enabled) { runtimeConfig.svtrPack = enabled; }
        void clearCropCache() { cropLruCache.clear(); }

    private:

        static constexpr float meanVals[3] = {127.5f, 127.5f, 127.5f};
        static constexpr float normVals[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};

        std::map<std::string, AlphabetRecognizer> alphabetRecognizers;
        OcrRuntimeConfig runtimeConfig;

        cv::Mat stripBuffer;
        cv::Mat paddedBuffer;
        OcrChwFloatBuffer chwBuffer;
        OcrPixelVerifiedCropCache<std::pair<std::string, float>> cropLruCache{128, 4u * 1024u * 1024u, 256u * 1024u};

        ncnn::Mat preprocessSlice(const cv::Mat& slice, bool isRtlAlphabet);

        std::vector<smartautoclicker::PaddleCtcToken> decodeTokens(
                const std::vector<std::string>& dictionary,
                int windowStartX,
                int windowWidth,
                bool isRtlAlphabet,
                const ncnn::Mat& output,
                int effectiveInputWidth = PADDLE_CTC_INPUT_WIDTH) const;

        std::vector<SvtrPackToken> decodePackedTokens(
                const std::vector<std::string>& dictionary,
                const ncnn::Mat& output) const;
    };

} // smartautoclicker

#endif //MACRION_TEXT_RECOGNIZER_HPP
