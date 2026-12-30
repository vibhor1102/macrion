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
#include <map>

#include "matching/color/color_matcher.hpp"
#include "matching/color/color_matching_result.hpp"
#include "matching/template/census_gradient_matcher.hpp"
#include "matching/template/template_matcher.hpp"
#include "matching/template/template_matching_result.hpp"
#include "matching/text/text_matcher.hpp"
#include "matching/text/text_matching_result.hpp"
#include "images/condition_image.hpp"
#include "images/prepared_template_cache.hpp"
#include "images/screen_image.hpp"

namespace smartautoclicker {

    class Detector {

    private:
        std::unique_ptr<ScreenImage> screenImage = std::make_unique<ScreenImage>();
        std::unique_ptr<ConditionImage> conditionImage = std::make_unique<ConditionImage>();
        PreparedTemplateLru<PreparedConditionData> preparedTemplates{0};

        std::unique_ptr<ColorMatcher> colorMatcher = std::make_unique<ColorMatcher>();
        std::unique_ptr<TemplateMatcher> templateMatcher = std::make_unique<TemplateMatcher>();
        std::unique_ptr<TextMatcher> textMatcher = std::make_unique<TextMatcher>();

        CensusConfig censusConfig{};  // Explicitly opt-in, default off.
        census_detail::ScreenCensusPyramid censusScreenPyramid;
        PreparedTemplateLru<census_detail::PreparedCensusTemplate> censusTemplates{0};
        CensusMatchResult lastCensusResult{};

    public:

        Detector() = default;

        bool loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);
        void setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag);

        void setTemplateCacheMaxBytes(size_t maxBytes);
        void clearPreparedTemplates();
        [[nodiscard]] size_t getPreparedTemplateCacheBytes() const;
        [[nodiscard]] size_t getPreparedTemplateCacheCount() const;

        void setCensusMatcherConfig(const CensusConfig& config);
        [[nodiscard]] const CensusConfig& getCensusMatcherConfig() const;
        [[nodiscard]] const CensusMatchResult& getLastCensusResult() const;
        void clearCensusCache();
        [[nodiscard]] size_t getCensusTemplateCacheBytes() const;
        [[nodiscard]] size_t getCensusScreenCacheBytes() const;

        TemplateMatchingResult* detectImageWithCensus(
                const std::string& cacheKey,
                std::unique_ptr<cv::Mat> conditionMat,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold);

        TemplateMatchingResult* detectPreparedImage(
                const std::string& cacheKey,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold);

        TemplateMatchingResult* prepareAndDetectImage(
                const std::string& cacheKey,
                std::unique_ptr<cv::Mat> conditionMat,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold);

        TemplateMatchingResult* detectImage(
                std::unique_ptr<cv::Mat> conditionMat,
                int targetConditionWidth,
                int targetConditionHeight,
                const cv::Rect& roi,
                int threshold);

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