/*
 * Copyright (C) 2025 Kevin Buzeau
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

#ifndef MACRION_DETECTOR_HPP
#define MACRION_DETECTOR_HPP

#include <opencv2/imgproc/imgproc.hpp>
#include <cstdint>
#include <map>
#include <string>
#include <unordered_map>
#include <vector>

#include "matching/color/color_matcher.hpp"
#include "matching/color/color_matching_result.hpp"
#include "matching/template/template_matcher.hpp"
#include "matching/template/template_matching_result.hpp"
#include "matching/text/text_matcher.hpp"
#include "matching/text/text_matching_result.hpp"
#include "images/condition_image.hpp"
#include "images/prepared_template_cache.hpp"
#include "images/screen_image.hpp"
#include "images/selective_roi_tracker.hpp"

namespace smartautoclicker {

    /** Condition types supported by [Detector::evaluateConditionsBatch]. */
    enum BatchConditionType : int {
        BATCH_COND_IMAGE = 1,
        BATCH_COND_COLOR = 2,
        BATCH_COND_NUMBER = 3,
        BATCH_COND_TEXT = 4,
    };

    /** Evaluation flags packed into descriptor offset +8. */
    enum BatchConditionFlags : int {
        BATCH_FLAG_NONE = 0,
        BATCH_FLAG_STOP_AFTER_EVAL = 1 << 0,
        BATCH_FLAG_DECISION_ONLY = 1 << 1,
    };

    /** Result status codes written to outResults[slot * BATCH_RESULT_STRIDE]. */
    enum BatchResultStatus : int {
        BATCH_STATUS_NOT_EVALUATED = 0,
        BATCH_STATUS_EVALUATED = 1,
        BATCH_STATUS_CACHE_MISS = 2,
        BATCH_STATUS_SKIPPED_CLEAN_ROI = 3,
    };

    static constexpr int BATCH_DESCRIPTOR_STRIDE = 10;
    static constexpr int BATCH_RESULT_STRIDE = 8;

    class Detector {

    private:
        struct RegisteredTemplateKey {
            std::string cacheKey;
            int width = 0;
            int height = 0;
        };

        struct RegisteredTextQuery {
            std::string text;
            std::string modelId;
        };

        std::unique_ptr<ScreenImage> screenImage = std::make_unique<ScreenImage>();
        std::unique_ptr<ConditionImage> conditionImage = std::make_unique<ConditionImage>();
        PreparedTemplateLru<PreparedConditionData> preparedTemplates{0};

        std::unique_ptr<ColorMatcher> colorMatcher = std::make_unique<ColorMatcher>();
        std::unique_ptr<TemplateMatcher> templateMatcher = std::make_unique<TemplateMatcher>();
        std::unique_ptr<TextMatcher> textMatcher = std::make_unique<TextMatcher>();
        demand_driven::SelectiveRoiTracker selectiveRoiTracker;
        bool selectiveRoiTrackingEnabled = false;
        bool ohpcPreparationEnabled = false;

        std::vector<RegisteredTemplateKey> registeredTemplates;
        std::unordered_map<std::string, int> templateKeyToHandle;
        std::vector<RegisteredTextQuery> registeredTextQueries;
        std::unordered_map<std::string, int> textQueryToHandle;

    public:

        Detector() = default;

        bool loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);
        void setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag);
        bool setBorrowedScreenImage(std::unique_ptr<cv::Mat> borrowedColorMat, const char* metricsTag);
        void clearScreenImage();

        void setOhpcSearchMode(int rawMode);
        void setSelectiveRoiTrackingEnabled(bool enabled);
        void invalidateTrackedRoi(const cv::Rect& roi);
        void resetSelectiveRoiTracker();
        [[nodiscard]] const demand_driven::SelectiveRoiStats& getSelectiveRoiStats() const noexcept {
            return selectiveRoiTracker.stats();
        }

        void setTemplateCacheMaxBytes(size_t maxBytes);
        void clearPreparedTemplates();
        [[nodiscard]] size_t getPreparedTemplateCacheBytes() const;
        [[nodiscard]] size_t getPreparedTemplateCacheCount() const;

        int registerTemplateKey(const std::string& cacheKey, int expectedWidth, int expectedHeight);
        void clearTemplateKeys();
        int registerTextQuery(const std::string& conditionText, const std::string& recognitionModelId);
        void clearTextQueries();

        /**
         * Evaluate a flat primitive batch of conditions in one JNI crossing.
         *
         * Descriptor layout per condition (stride 10):
         *   [0] type (BatchConditionType)
         *   [1] handleOrColor (template handle, text handle, packed RGBA color, or NumberFormat ordinal)
         *   [2] shouldBeDetected (0 or 1)
         *   [3..6] roi (x, y, width, height)
         *   [7] threshold (1..100)
         *   [8] flags (BatchConditionFlags: STOP_AFTER_EVAL, DECISION_ONLY)
         *   [9] reserved (0)
         *
         * Output layout per condition (stride 8):
         *   [0] status (BatchResultStatus)
         *   [1] isDetected (0.0 or 1.0)
         *   [2] confidence
         *   [3..6] centerX/left, centerY/top, width, height
         *   [7] parsedNumber (NaN when not a valid number)
         */
        int evaluateConditionsBatch(
                int conditionOperator,
                const int* descriptors,
                int count,
                double* outResults);

        TemplateMatchingResult* detectPreparedImage(
                const std::string& cacheKey,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold,
                bool decisionOnly = false);

        TemplateMatchingResult* prepareAndDetectImage(
                const std::string& cacheKey,
                std::unique_ptr<cv::Mat> conditionMat,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold,
                bool decisionOnly = false);

        TemplateMatchingResult* detectImage(
                std::unique_ptr<cv::Mat> conditionMat,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold,
                bool decisionOnly = false);

        ColorMatchingResult* detectColor(
                int colorCondition,
                const cv::Rect& roi,
                int threshold);

        TextMatchingResult* detectText(
                const char* textCondition,
                const char* recognitionModelId,
                const cv::Rect &roi,
                int threshold);

        TextMatchingResult* detectNumber(const cv::Rect& roi, int threshold, NumberFormat numberFormat);

        [[nodiscard]] const TextMatchingResult* getLastTextMatchingResult() const;
    };
}

#endif //MACRION_DETECTOR_HPP