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
#ifndef MACRION_TEXT_DETECTOR_HPP
#define MACRION_TEXT_DETECTOR_HPP

#include <opencv2/core/types.hpp>
#include <utility>
#include <allocator.h>
#include <net.h>

#include "text_detector_result.hpp"
#include "../ocr_dbnet_atlas.hpp"
#include "../ocr_direct_plane.hpp"
#include "../ocr_fast_postproc.hpp"
#include "../ocr_runtime_config.hpp"
#include "../../../images/screen_image.hpp"


namespace smartautoclicker {

    /**
     * Handles the detection of text areas within an image.
     * Uses an NCNN-based model (typically PaddleOCR's DB detector) to identify bounding boxes
     * containing text.
     */
    class TextDetector {

    public:

        bool isInitialized = false;

        /**
         * Initialize detector and load models
         * @param modelPath The path to the folder containing the detection models.
         */
        bool init(const std::string& modelPath);


        /**
         * Detect the text boxes within the provided crop.
         * @param screenCrop the cv::Mat containing the image to detect on.
         *
         * @return a list of of detected text boxes with their relevant crops
         */
        std::vector<TextDetectorResult> detectText(const cv::Mat& screenCrop);

        /**
         * OPT-IN: Run DBNet once over a shelf-packed stride-32 atlas canvas containing multiple
         * dirty ROIs. Any ROI flagged for gutter bleed or near-threshold peak score automatically
         * falls back to isolated standalone detectText().
         */
        std::vector<std::vector<TextDetectorResult>> detectTextsAtlas(
                const std::vector<cv::Mat>& rgbScreenCrops,
                OcrRuntimeStats& stats);

        void setRuntimeConfig(const OcrRuntimeConfig& config);

        /**
         * Opt-in reusable ncnn::UnlockedPoolAllocator instances attached to Extractors
         * (safe post-load; never mutates ncnn::Net::opt). Call trimAllocatorPools() on
         * Android onTrimMemory to immediately release idle tensor memory back to the OS.
         */
        void setPooledAllocatorsEnabled(bool enabled) noexcept {
            usePooledAllocators = enabled;
            if (!enabled) {
                trimAllocatorPools();
            }
        }
        [[nodiscard]] bool isPooledAllocatorsEnabled() const noexcept { return usePooledAllocators; }
        void trimAllocatorPools() noexcept {
            blobAllocator.clear();
            workspaceAllocator.clear();
        }

    private:
        /** Image normalization mean values (RGB) for PP-OCRv3/v4 Multilingual. */
        static constexpr float meanVals[3] = {
                127.5f,
                127.5f,
                127.5f
        };

        /** Image normalization scale values (1/std). */
        static constexpr float normVals[3] = {
                1.f / 127.5f,
                1.f / 127.5f,
                1.f / 127.5f
        };

        cv::Mat kernelClose  = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(5, 3));
        cv::Mat kernelDilate = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(40, 3));

        /** NCNN text detector.*/
        std::unique_ptr<ncnn::Net> ncnnDetector = std::make_unique<ncnn::Net>();
        OcrRuntimeConfig runtimeConfig;
        OcrChwFloatBuffer atlasChwBuffer;
        bool usePooledAllocators = false;
        mutable ncnn::UnlockedPoolAllocator blobAllocator;
        mutable ncnn::UnlockedPoolAllocator workspaceAllocator;

        /**
         * Performs the neural network inference.
         * @param paddedRgb The normalized and padded input image.
         * @param output The raw output tensor from the network.
         */
        void detectText(const cv::Mat &paddedRgb, ncnn::Mat& output) const;

        /**
         * Post-processes the network output into grouped contours and retains the un-dilated
         * thresholded binary mask for tight crop recovery.
         */
        cv::Mat processDetectionOutput(const cv::Mat& scoreMap, cv::Mat& rawBinary) ;

        /**
         * Finds external contours in the binary score map.
         * @param scoreMap The binary map produced by processDetectionOutput.
         * @return A vector of detected contours.
         */
        static std::vector<std::vector<cv::Point>> findContours(const cv::Mat& scoreMap) ;

        /**
         * Filters the detected contours based on detection confidence and geometry.
         *
         * @param contours The raw contours found in the binary map.
         * @param scoreMap The raw float32 score map from the detector.
         * @param resizedSize The size of the image before padding.
         *
         * @return A new vector containing only the valid contours.
         */
        static std::vector<std::vector<cv::Point>> filterContours(
                const std::vector<std::vector<cv::Point>>& contours,
                const cv::Mat& scoreMap,
                const cv::Size& resizedSize) ;

        /**
         * Calculates bounding boxes from detected contours and rescales them.
         *
         * @param contours Validated contours.
         * @param originalRoi The original input image (for coordinate reference).
         * @param resizedSize The size of the image before padding.
         * @param scaleX Horizontal scale factor.
         * @param scaleY Vertical scale factor.
         * @return A list of bounding boxes in original coordinate space.
         */
        static std::vector<cv::Rect> getBoundingBoxes(
                const std::vector<std::vector<cv::Point>>& contours,
                const cv::Mat& rawBinary,
                const cv::Mat& originalRoi,
                const cv::Size& resizedSize,
                float scaleX,
                float scaleY) ;

        /**
         * Packages the bounding boxes and image into the final result structure.
         * @param originalRoi The original input image.
         * @param boundingBoxes The list of detected text areas.
         * @return A vector of packaged results.
         */
        static std::vector<TextDetectorResult> formatResults(
                const cv::Mat& originalRoi,
                const std::vector<cv::Rect>& boundingBoxes) ;
    };
}


#endif //MACRION_TEXT_DETECTOR_HPP
