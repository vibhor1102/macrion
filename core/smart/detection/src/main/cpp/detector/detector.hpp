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
#include <memory>
#include <string>
#include <unordered_map>
#include <vector>

#include "../../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "matching/color/color_matcher.hpp"
#include "matching/color/color_matching_result.hpp"
#include "matching/template/pyramid_template_search.hpp"
#include "matching/template/spatial_halo_cache.hpp"
#include "matching/template/template_matcher.hpp"
#include "matching/template/template_matching_result.hpp"
#include "matching/text/text_matcher.hpp"
#include "matching/text/text_matching_result.hpp"
#include "images/condition_image.hpp"
#include "images/prepared_template_cache.hpp"
#include "images/screen_image.hpp"
#include "../sustained/native_thread_budget.hpp"
#include "../sustained/sustained_arena.hpp"

namespace smartautoclicker {

    static constexpr int kCondDescStride = 8;
    static constexpr int kCondResultStride = 8;

    static constexpr int BATCH_OP_AND = 0;
    static constexpr int BATCH_OP_OR = 1;
    // Evaluates every slot in the batch without cross-slot short-circuiting (for canonical CSE cost waves).
    static constexpr int BATCH_OP_EVAL_ALL = 2;

    enum class BatchConditionType : int {
        IMAGE = 0,
        COLOR = 1,
        NUMBER = 2,
        TEXT = 3,
    };

    enum BatchConditionFlags : int {
        FLAG_SHOULD_BE_DETECTED = 1 << 0,
        // Stops batch immediately after evaluating this slot so Kotlin can apply dynamic counter comparisons.
        FLAG_STOP_AFTER_EVAL = 1 << 1,
    };

    enum class BatchResultStatus : int {
        NOT_EVALUATED = 0,
        EVALUATED = 1,
        CACHE_MISS = 2,
    };

    struct TemplateKeyEntry {
        std::string key;
        int expectedWidth = 0;
        int expectedHeight = 0;
    };

    struct TextQueryEntry {
        std::string conditionText;
        std::string recognitionModelId;
    };

    class Detector {

    private:
        std::unique_ptr<ScreenImage> screenImage = std::make_unique<ScreenImage>();
        std::unique_ptr<ConditionImage> conditionImage = std::make_unique<ConditionImage>();
        PreparedTemplateLru<PreparedConditionData> preparedTemplates{0};
        std::unordered_map<std::string, exp::LastMatchAnchor> lastMatchAnchors;
        std::unordered_map<std::string, exp::SpatialHaloCache> haloCaches;
        std::unordered_map<std::string, shared_exp::QueryCacheState> queryCaches;
        macrion::display::exp::TileVersionGrid activeTileGrid;
        std::vector<uint64_t> borrowedTileHashes;
        uint64_t activeTileGridGen = 0;
        uint64_t activeTileGridEpoch = 0;
        bool hasActiveTileGrid = false;
        bool experimentalHaloCacheEnabled = true;
        int lastScreenWidth = 0;
        int lastScreenHeight = 0;
        std::vector<TemplateKeyEntry> templateKeyTable;
        std::unordered_map<std::string, int> templateKeyToHandle;
        std::vector<TextQueryEntry> textQueryTable;
        std::unordered_map<std::string, int> textQueryToHandle;

        std::unique_ptr<ColorMatcher> colorMatcher = std::make_unique<ColorMatcher>();
        std::unique_ptr<TemplateMatcher> templateMatcher = std::make_unique<TemplateMatcher>();
        std::unique_ptr<TextMatcher> textMatcher = std::make_unique<TextMatcher>();

        // Opt-in sustained-performance runtime (arena, bounded LRU image pool, thread governor).
        bool sustainedModeEnabled = false;
        int sustainedOpenCvThreads = 1;
        int sustainedNcnnThreads = 1;
        macrion::sustained::ScratchArena sustainedArena{4 * 1024 * 1024};
        macrion::sustained::ReusableImagePool sustainedImagePool{16 * 1024 * 1024, 12};
        macrion::sustained::NativeThreadBudgetController sustainedThreadGovernor{
                macrion::sustained::NativeThreadBudgetController::Config{}};

    public:

        Detector() = default;

        bool loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);
        void setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag);
        bool setScreenBuffer(uint8_t* data, int width, int height, int rowStride, int pixelStride, const char* metricsTag);
        void clearScreenImage();

        void setExperimentalPyramidEnabled(bool enabled);
        [[nodiscard]] bool isExperimentalPyramidEnabled() const;

        void setExperimentalHaloCacheEnabled(bool enabled);
        [[nodiscard]] bool isExperimentalHaloCacheEnabled() const;

        void setScreenTileGrid(
                uint64_t frameGen,
                uint64_t epoch,
                int width,
                int height,
                int gridW,
                int gridH,
                uint64_t frameMaxVersion,
                std::vector<uint64_t> rowMaxVersion,
                std::vector<uint64_t> tileVersion);
        void clearScreenTileGrid();
        /** Updates activeTileGrid directly from a borrowed RGBA_8888 plane with zero full-frame copy. */
        void updateTileGridFromPlane(const uint8_t* data, int width, int height, int rowStride);

        int registerTemplateKey(const std::string& cacheKey, int expectedWidth, int expectedHeight);
        void clearTemplateKeyHandles();

        int registerTextQuery(const std::string& conditionText, const std::string& recognitionModelId);
        void clearTextQueryHandles();

        /**
         * Evaluates a flat primitive batch of IMAGE (prepared cache hit) and COLOR conditions
         * in order with exact AND (op=0) / OR (op=1) short-circuiting.
         * Returns the number of slots inspected (1..count); on IMAGE CACHE_MISS stops so Kotlin
         * can prepare the cold template and resume.
         */
        int evaluateConditionsBatch(
                int op,
                const int* descriptors,
                int count,
                double* outResults);

        void setTemplateCacheMaxBytes(size_t maxBytes);
        void clearPreparedTemplates();
        void setSharedTexturedMode(int mode);
        [[nodiscard]] int getSharedTexturedMode() const;
        [[nodiscard]] int getLastSharedTexturedPathUsed() const;
        [[nodiscard]] size_t getPreparedTemplateCacheBytes() const;
        [[nodiscard]] size_t getPreparedTemplateCacheCount() const;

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

        void setOcrRuntimeFlags(uint32_t flags);
        [[nodiscard]] uint32_t getOcrRuntimeFlags() const;
        void resetOcrRuntimeStats();
        [[nodiscard]] OcrRuntimeStats getOcrRuntimeStats() const;
        void clearOcrCaches();
        std::vector<OcrBatchResult> detectTextBatch(const std::vector<OcrBatchQuery>& queries);

        /**
         * Opt-in sustained-performance controls.
         * Never mutates ncnn::Net::opt post-load; uses Extractor pool allocators,
         * cv::setNumThreads, and ncnn::set_omp_num_threads safely at runtime.
         */
        void setSustainedModeEnabled(bool enabled);
        [[nodiscard]] bool isSustainedModeEnabled() const noexcept { return sustainedModeEnabled; }
        void applySustainedThreadBudget(int openCvThreads, int ncnnOmpThreads);
        void trimSustainedNativePools(size_t targetBytes, bool clearCaches);
        /** Writes up to 10 int64 counters into outStats. */
        void getSustainedNativeStats(int64_t* outStats, int count) const noexcept;
        macrion::sustained::ScratchArena& getSustainedArena() noexcept { return sustainedArena; }
        macrion::sustained::ReusableImagePool& getSustainedImagePool() noexcept { return sustainedImagePool; }
    };
}

#endif //MACRION_DETECTOR_HPP