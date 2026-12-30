#ifndef MACRION_TILE_WAVE_ARENA_HPP
#define MACRION_TILE_WAVE_ARENA_HPP

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "../matching/color/color_rgb_tile_cache.hpp"

namespace smartautoclicker {

    /**
     * Execution modes for the Macrion Tile-Wave Runtime (MTWR).
     *
     * Baseline is strictly default-OFF: zero arena allocations and untouched original paths.
     * ExactFull guarantees full metadata parity (detected, diff, confidence, centerX/Y, width/height, parsedNumber).
     * DecisionOnly guarantees exact boolean detected; rejected color conditions may store a lower-bound diff.
     * ApproxFastVision opts into approximate OCR/vision proposals (e.g., FastTextLineProposer + packed SVTR).
     */
    enum class TileWaveMode : int {
        Baseline = 0,
        ExactFull = 1,
        DecisionOnly = 2,
        ApproxFastVision = 3,
    };

    inline bool isValidTileWaveMode(int rawMode) {
        return rawMode >= static_cast<int>(TileWaveMode::Baseline) &&
               rawMode <= static_cast<int>(TileWaveMode::ApproxFastVision);
    }

    /**
     * Monotonic stamp attached to every cached record so geometry, stride, config,
     * or query revisions invalidate stale entries in O(1) time.
     */
    struct GenerationStamp {
        uint64_t geometryGen = 0;
        uint64_t strideGen = 0;
        uint64_t configGen = 0;
        uint64_t queryRevision = 0;

        bool operator==(const GenerationStamp& other) const {
            return geometryGen == other.geometryGen &&
                   strideGen == other.strideGen &&
                   configGen == other.configGen &&
                   queryRevision == other.queryRevision;
        }

        bool operator!=(const GenerationStamp& other) const {
            return !(*this == other);
        }
    };

    /**
     * Cooperative cancellation token checked at wave boundaries, between slots,
     * and before committing cache updates.
     */
    class CancelToken {
    public:
        void reset() { cancelled_.store(false, std::memory_order_release); }
        void cancel() { cancelled_.store(true, std::memory_order_release); }
        [[nodiscard]] bool isCancelled() const { return cancelled_.load(std::memory_order_acquire); }

    private:
        std::atomic<bool> cancelled_{false};
    };

    struct RoiRect {
        int x = 0;
        int y = 0;
        int width = 0;
        int height = 0;

        bool operator==(const RoiRect& other) const {
            return x == other.x && y == other.y && width == other.width && height == other.height;
        }
    };

    struct TileCheckSummary {
        bool valid = false;
        bool allClean = false;
        bool budgetExhausted = false;
        uint64_t maxModifiedFrameId = 0;
        size_t tilesChecked = 0;
        size_t tilesDirty = 0;
        size_t bytesCompared = 0;
    };

    struct WaveOutcomeRecord {
        bool valid = false;
        bool detected = false;
        double confidence = 0.0;
        double diff = 0.0;
        int centerX = 0;
        int centerY = 0;
        int width = 0;
        int height = 0;
        double parsedNumber = 0.0;
        bool hasParsedNumber = false;
        uint64_t validSinceFrameId = 0;
        GenerationStamp stamp{};
    };

    struct WaveOutcomeKey {
        int queryType = 0;          // 0=color, 1=image, 2=text, 3=number
        uint64_t targetDigest = 0;  // color int, template cacheKey hash, text hash, or format
        std::string targetKey;      // exact string key when hash collision must be impossible
        std::array<double, 3> targetRgb = {0.0, 0.0, 0.0};
        RoiRect roi{};
        int threshold = 0;
        int targetWidth = 0;
        int targetHeight = 0;
        bool decisionOnly = false;
        int modeTag = 0;
        int marginPx = 0;
        uint64_t queryRevision = 0;

        bool operator==(const WaveOutcomeKey& o) const {
            return queryType == o.queryType &&
                   targetDigest == o.targetDigest &&
                   targetKey == o.targetKey &&
                   targetRgb == o.targetRgb &&
                   roi == o.roi &&
                   threshold == o.threshold &&
                   targetWidth == o.targetWidth &&
                   targetHeight == o.targetHeight &&
                   decisionOnly == o.decisionOnly &&
                   modeTag == o.modeTag &&
                   marginPx == o.marginPx &&
                   queryRevision == o.queryRevision;
        }
    };

    struct WaveOutcomeKeyHasher {
        size_t operator()(const WaveOutcomeKey& k) const {
            size_t h = static_cast<size_t>(k.queryType);
            auto mix = [&h](uint64_t v) {
                h ^= static_cast<size_t>(v + 0x9e3779b97f4a7c15ULL + (h << 6) + (h >> 2));
            };
            mix(k.targetDigest);
            mix(static_cast<uint64_t>(std::hash<std::string>{}(k.targetKey)));
            mix(static_cast<uint64_t>(std::hash<double>{}(k.targetRgb[0])));
            mix(static_cast<uint64_t>(std::hash<double>{}(k.targetRgb[1])));
            mix(static_cast<uint64_t>(std::hash<double>{}(k.targetRgb[2])));
            mix(static_cast<uint64_t>(k.roi.x));
            mix(static_cast<uint64_t>(k.roi.y));
            mix(static_cast<uint64_t>(k.roi.width));
            mix(static_cast<uint64_t>(k.roi.height));
            mix(static_cast<uint64_t>(k.threshold));
            mix(static_cast<uint64_t>(k.targetWidth));
            mix(static_cast<uint64_t>(k.targetHeight));
            mix(static_cast<uint64_t>(k.decisionOnly ? 1 : 0));
            mix(static_cast<uint64_t>(k.modeTag));
            mix(static_cast<uint64_t>(k.marginPx));
            mix(k.queryRevision);
            return h;
        }
    };

    /**
     * Unified per-detector frame arena:
     * - Single byte-exact 32x32 RGBA tile retention (memcmp, zero hash collision risk)
     * - Shared ExactRgbTileSumCache (16x16 uint16_t sums) incrementally invalidated by exact dirty tiles
     * - O(1) GenerationStamp invalidation on geometry, stride, config, or queryRevision changes
     * - Bounded memory budget with fail-safe eviction and zero unqueried tile allocation
     */
    class TileWaveArena {
    public:
        static constexpr int kTileSize = 32;
        static constexpr size_t kDefaultMaxTileBytes = 32ULL * 1024ULL * 1024ULL;
        static constexpr size_t kMaxOutcomeEntries = 512;

        explicit TileWaveArena(size_t maxTileBytes = kDefaultMaxTileBytes)
                : maxTileBytes_(maxTileBytes) {}

        [[nodiscard]] GenerationStamp currentStamp() const {
            return stamp_;
        }

        [[nodiscard]] uint64_t currentFrameId() const {
            return currentFrameId_;
        }

        [[nodiscard]] uint64_t currentEpoch() const {
            return currentEpoch_;
        }

        [[nodiscard]] size_t retainedTileBytes() const {
            return retainedBytes_;
        }

        [[nodiscard]] size_t outcomeCacheSize() const {
            return outcomes_.size();
        }

        [[nodiscard]] size_t staleInvalidationCount() const {
            return staleInvalidations_;
        }

        [[nodiscard]] ExactRgbTileSumCache& colorTileCache() {
            return colorTileCache_;
        }

        [[nodiscard]] const ExactRgbTileSumCache& colorTileCache() const {
            return colorTileCache_;
        }

        void setMaxTileBytes(size_t maxBytes) {
            if (maxBytes == maxTileBytes_) return;
            maxTileBytes_ = maxBytes;
            if (retainedBytes_ > maxTileBytes_) {
                clearTilesAndOutcomes();
            }
        }

        void bumpConfigGeneration() {
            ++stamp_.configGen;
            outcomes_.clear();
            colorTileCache_.reset();
            ++staleInvalidations_;
        }

        void bumpQueryRevision() {
            ++stamp_.queryRevision;
            outcomes_.clear();
            ++staleInvalidations_;
        }

        void resetAll() {
            clearTilesAndOutcomes();
            ++stamp_.configGen;
            ++staleInvalidations_;
        }

        /**
         * Bind a borrowed RGBA_8888 frame directly (zero full-frame copy).
         * Detects geometry or stride changes and bumps GenerationStamp automatically.
         */
        bool beginFrame(
                const uint8_t* rgbaData,
                int width,
                int height,
                size_t strideBytes,
                uint64_t frameId
        ) {
            if (!rgbaData || width <= 0 || height <= 0 || strideBytes < static_cast<size_t>(width) * 4ULL) {
                currentData_ = nullptr;
                frameValid_ = false;
                return false;
            }

            bool geometryChanged = (width != width_ || height != height_);
            bool strideChanged = (strideBytes != strideBytes_);
            if (geometryChanged || strideChanged) {
                if (geometryChanged) ++stamp_.geometryGen;
                if (strideChanged) ++stamp_.strideGen;
                clearTilesAndOutcomes();
                width_ = width;
                height_ = height;
                strideBytes_ = strideBytes;
                tilesX_ = (width + kTileSize - 1) / kTileSize;
                tilesY_ = (height + kTileSize - 1) / kTileSize;
                const size_t totalTiles = static_cast<size_t>(tilesX_) * static_cast<size_t>(tilesY_);
                tiles_.assign(totalTiles, TileSlot{});
                ++staleInvalidations_;
            }

            currentData_ = rgbaData;
            currentFrameId_ = frameId;
            // Monotonic internal epoch ensures even reused/wrapped caller frameIds cannot serve stale entries.
            ++currentEpoch_;
            frameValid_ = true;
            dirtyRectsThisFrame_.clear();
            colorCacheBound_ = false;
            return true;
        }

        [[nodiscard]] bool isFrameValid() const {
            return frameValid_;
        }

        void endFrame() {
            currentData_ = nullptr;
            frameValid_ = false;
            colorCacheBound_ = false;
            // Clear raw frame pointer retained by colorTileCache_.
            colorTileCache_.reset();
        }

        /**
         * Lazily verify every 32x32 tile overlapping [roi expanded by marginPx] via exact byte memcmp.
         * Unqueried tiles never allocate or touch memory.
         * Tracks dirty tiles so colorTileCache_ can be incrementally invalidated.
         */
        TileCheckSummary checkAndUpdateRoi(const RoiRect& roi, int marginPx) {
            TileCheckSummary summary{};
            if (!frameValid_ || !currentData_ || roi.width <= 0 || roi.height <= 0) {
                return summary;
            }
            if (marginPx < 0) marginPx = 0;

            const int64_t x0 = std::max<int64_t>(0, static_cast<int64_t>(roi.x) - marginPx);
            const int64_t y0 = std::max<int64_t>(0, static_cast<int64_t>(roi.y) - marginPx);
            const int64_t x1 = std::min<int64_t>(width_, static_cast<int64_t>(roi.x) + roi.width + marginPx);
            const int64_t y1 = std::min<int64_t>(height_, static_cast<int64_t>(roi.y) + roi.height + marginPx);
            if (x1 <= x0 || y1 <= y0) return summary;

            const int tx0 = static_cast<int>(x0 / kTileSize);
            const int ty0 = static_cast<int>(y0 / kTileSize);
            const int tx1 = static_cast<int>((x1 - 1) / kTileSize);
            const int ty1 = static_cast<int>((y1 - 1) / kTileSize);

            summary.valid = true;
            summary.allClean = true;

            for (int ty = ty0; ty <= ty1; ++ty) {
                const int py0 = ty * kTileSize;
                const int tileH = std::min(kTileSize, height_ - py0);
                for (int tx = tx0; tx <= tx1; ++tx) {
                    const int px0 = tx * kTileSize;
                    const int tileW = std::min(kTileSize, width_ - px0);
                    const size_t rowBytes = static_cast<size_t>(tileW) * 4ULL;
                    const size_t tileBytes = rowBytes * static_cast<size_t>(tileH);
                    const size_t idx = static_cast<size_t>(ty) * static_cast<size_t>(tilesX_) + static_cast<size_t>(tx);
                    TileSlot& slot = tiles_[idx];

                    ++summary.tilesChecked;

                    // Already verified in this exact monotonic epoch.
                    if (slot.checkedFrameId == currentEpoch_ && slot.hasCheckedThisFrame) {
                        if (slot.lastModifiedFrameId == currentEpoch_) {
                            summary.allClean = false;
                            ++summary.tilesDirty;
                        }
                        summary.maxModifiedFrameId = std::max(summary.maxModifiedFrameId, slot.lastModifiedFrameId);
                        continue;
                    }

                    // Ensure buffer allocated within budget.
                    if (slot.bytes.size() != tileBytes) {
                        const size_t delta = tileBytes > slot.bytes.size() ? tileBytes - slot.bytes.size() : 0;
                        if (delta > maxTileBytes_ || retainedBytes_ > maxTileBytes_ - delta) {
                            // Fail-safe budget exhaustion: mark dirty without crashing or dropping exactness.
                            slot.lastModifiedFrameId = currentEpoch_;
                            slot.checkedFrameId = currentEpoch_;
                            slot.hasCheckedThisFrame = true;
                            summary.allClean = false;
                            summary.budgetExhausted = true;
                            ++summary.tilesDirty;
                            summary.maxModifiedFrameId = std::max(summary.maxModifiedFrameId, slot.lastModifiedFrameId);
                            dirtyRectsThisFrame_.push_back({px0, py0, tileW, tileH});
                            continue;
                        }
                        const size_t oldSize = slot.bytes.size();
                        slot.bytes.resize(tileBytes);
                        retainedBytes_ = retainedBytes_ - oldSize + tileBytes;
                        // Newly populated tile: copy and mark dirty.
                        copyTile(px0, py0, tileW, tileH, slot.bytes.data(), rowBytes);
                        slot.initialized = true;
                        slot.lastModifiedFrameId = currentEpoch_;
                        slot.checkedFrameId = currentEpoch_;
                        slot.hasCheckedThisFrame = true;
                        summary.allClean = false;
                        ++summary.tilesDirty;
                        summary.bytesCompared += tileBytes;
                        summary.maxModifiedFrameId = std::max(summary.maxModifiedFrameId, slot.lastModifiedFrameId);
                        dirtyRectsThisFrame_.push_back({px0, py0, tileW, tileH});
                        continue;
                    }

                    // Exact row-by-row byte comparison.
                    bool dirty = !slot.initialized;
                    if (!dirty) {
                        for (int r = 0; r < tileH; ++r) {
                            const uint8_t* srcRow = currentData_ + static_cast<size_t>(py0 + r) * strideBytes_ +
                                                    static_cast<size_t>(px0) * 4ULL;
                            uint8_t* dstRow = slot.bytes.data() + static_cast<size_t>(r) * rowBytes;
                            summary.bytesCompared += rowBytes;
                            if (std::memcmp(srcRow, dstRow, rowBytes) != 0) {
                                dirty = true;
                                break;
                            }
                        }
                    }

                    if (dirty) {
                        copyTile(px0, py0, tileW, tileH, slot.bytes.data(), rowBytes);
                        slot.initialized = true;
                        slot.lastModifiedFrameId = currentEpoch_;
                        summary.allClean = false;
                        ++summary.tilesDirty;
                        dirtyRectsThisFrame_.push_back({px0, py0, tileW, tileH});
                    }
                    slot.checkedFrameId = currentEpoch_;
                    slot.hasCheckedThisFrame = true;
                    summary.maxModifiedFrameId = std::max(summary.maxModifiedFrameId, slot.lastModifiedFrameId);
                }
            }

            return summary;
        }

        /**
         * Ensure the shared 16x16 ExactRgbTileSumCache is bound to the current frame.
         * Uses incremental dirty-rect invalidation only if the entire frame was tracked;
         * otherwise safely falls back to bindFrame (which resets generation on new frameId).
         */
        void ensureColorTileCacheBound(bool incrementalDirtyTrusted = false) {
            if (!frameValid_ || !currentData_ || colorCacheBound_) return;
            if (incrementalDirtyTrusted && !dirtyRectsThisFrame_.empty()) {
                colorTileCache_.bindFrameWithDirtyRects(
                        currentData_, width_, height_, strideBytes_, currentEpoch_, dirtyRectsThisFrame_);
            } else {
                colorTileCache_.bindFrame(
                        currentData_, width_, height_, strideBytes_, currentEpoch_);
            }
            colorCacheBound_ = true;
        }

        [[nodiscard]] const WaveOutcomeRecord* lookupOutcome(
                const WaveOutcomeKey& key,
                uint64_t maxTileModifiedEpoch
        ) const {
            const auto it = outcomes_.find(key);
            if (it == outcomes_.end()) return nullptr;
            const WaveOutcomeRecord& rec = it->second;
            if (!rec.valid || rec.stamp != stamp_) return nullptr;
            if (rec.validSinceFrameId < maxTileModifiedEpoch) return nullptr;
            return &rec;
        }

        void storeOutcome(const WaveOutcomeKey& key, WaveOutcomeRecord record) {
            if (outcomes_.size() >= kMaxOutcomeEntries) {
                outcomes_.clear();
            }
            record.valid = true;
            record.stamp = stamp_;
            record.validSinceFrameId = currentEpoch_;
            outcomes_[key] = record;
        }

        [[nodiscard]] ColorMatchEvalResult evaluateColor(
                const RoiRect& roi,
                const std::array<double, 3>& targetRgb,
                int threshold,
                bool decisionOnly
        ) {
            ensureColorTileCacheBound(false);
            if (decisionOnly) {
                return colorTileCache_.matchColorExactBoundEarlyExit(
                        roi.x, roi.y, roi.width, roi.height, targetRgb, threshold);
            }
            return colorTileCache_.matchColorExact(
                    roi.x, roi.y, roi.width, roi.height, targetRgb, threshold);
        }

        /**
         * Invalidate a single frame's per-frame check flag cleanly when starting a new frameId
         * with the same geometry/stride.
         */
        void advanceFrameCheckFlags() {
            for (TileSlot& slot : tiles_) {
                slot.hasCheckedThisFrame = false;
            }
        }

        [[nodiscard]] const uint8_t* frameData() const { return currentData_; }
        [[nodiscard]] int frameWidth() const { return width_; }
        [[nodiscard]] int frameHeight() const { return height_; }
        [[nodiscard]] size_t frameStrideBytes() const { return strideBytes_; }
        [[nodiscard]] const std::vector<DirtyRect>& dirtyRectsThisFrame() const { return dirtyRectsThisFrame_; }

    private:
        struct TileSlot {
            std::vector<uint8_t> bytes;
            bool initialized = false;
            bool hasCheckedThisFrame = false;
            uint64_t checkedFrameId = 0;
            uint64_t lastModifiedFrameId = 0;
        };

        void copyTile(int px0, int py0, int /*tileW*/, int tileH, uint8_t* dst, size_t rowBytes) const {
            for (int r = 0; r < tileH; ++r) {
                const uint8_t* srcRow = currentData_ + static_cast<size_t>(py0 + r) * strideBytes_ +
                                        static_cast<size_t>(px0) * 4ULL;
                std::memcpy(dst + static_cast<size_t>(r) * rowBytes, srcRow, rowBytes);
            }
        }

        void clearTilesAndOutcomes() {
            tiles_.clear();
            retainedBytes_ = 0;
            outcomes_.clear();
            colorTileCache_.reset();
            dirtyRectsThisFrame_.clear();
            colorCacheBound_ = false;
            width_ = 0;
            height_ = 0;
            strideBytes_ = 0;
            tilesX_ = 0;
            tilesY_ = 0;
        }

        size_t maxTileBytes_;
        size_t retainedBytes_ = 0;
        size_t staleInvalidations_ = 0;

        GenerationStamp stamp_{};
        uint64_t currentFrameId_ = 0;
        uint64_t currentEpoch_ = 0;
        const uint8_t* currentData_ = nullptr;
        int width_ = 0;
        int height_ = 0;
        size_t strideBytes_ = 0;
        int tilesX_ = 0;
        int tilesY_ = 0;
        bool frameValid_ = false;
        bool colorCacheBound_ = false;

        std::vector<TileSlot> tiles_;
        std::vector<DirtyRect> dirtyRectsThisFrame_;
        std::unordered_map<WaveOutcomeKey, WaveOutcomeRecord, WaveOutcomeKeyHasher> outcomes_;
        ExactRgbTileSumCache colorTileCache_;
    };

} // namespace smartautoclicker

#endif // MACRION_TILE_WAVE_ARENA_HPP
