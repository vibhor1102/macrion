/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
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
#ifndef MACRION_SELECTIVE_ROI_TRACKER_HPP
#define MACRION_SELECTIVE_ROI_TRACKER_HPP

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <limits>
#include <unordered_map>
#include <vector>

#include <opencv2/core.hpp>

namespace smartautoclicker::demand_driven {

/**
 * Exact byte-retained selective ROI dirty-tile tracker and per-query outcome cache.
 *
 * Unlike hash-only or full-screen dirty-tile caches, this tracker:
 * 1. ONLY reads, retains, and compares the exact row-packed RGBA bytes of tiles
 *    overlapping currently active visual queries (zero bytes touched/retained outside).
 * 2. Uses exact byte-for-byte `std::memcmp` comparisons (zero hash collision risk).
 * 3. Stores exact query outcomes keyed by full query identity (type, handle/color,
 *    ROI, threshold, decisionOnly flag, and global template/query/mode revision).
 * 4. Guarantees soundness via `validSinceFrameId >= max(tile.lastModifiedFrameId)`
 *    across every tile overlapping the query's margin-expanded ROI.
 *
 * Safety invariants:
 * - Frame dimension changes, rowStride/pixelStride changes, or explicit reset()
 *   clear all retained tile bytes and cached outcomes.
 * - Any template/text/mode change bumps `queryRevision_`, invalidating cached outcomes.
 * - Any newly activated tile starts unretained (dirty) and must be evaluated.
 * - A strict `maxRetainedBytes_` budget fails safe (reports dirty) rather than
 *   evicting active tiles or causing unbounded native memory growth.
 */
struct SelectiveRoiStats {
    uint64_t totalFrameBytes = 0;
    uint64_t bytesExamined = 0;
    uint64_t retainedBytes = 0;
    uint64_t tilesTracked = 0;
    uint64_t tilesDirty = 0;
    uint64_t tilesClean = 0;
    uint64_t roiQueriesTotal = 0;
    uint64_t roiQueriesClean = 0;
    uint64_t roiQueriesDirty = 0;
    uint64_t cachedOutcomeHits = 0;
    uint64_t cachedOutcomeMisses = 0;
    uint64_t budgetRejections = 0;

    void reset() {
        *this = SelectiveRoiStats{};
    }
};

struct CachedQueryKey {
    int type = 0;
    int handleOrColor = 0;
    int roiX = 0;
    int roiY = 0;
    int roiW = 0;
    int roiH = 0;
    int threshold = 0;
    bool decisionOnly = false;
    uint64_t queryRevision = 0;

    bool operator==(const CachedQueryKey& other) const noexcept {
        return type == other.type &&
               handleOrColor == other.handleOrColor &&
               roiX == other.roiX &&
               roiY == other.roiY &&
               roiW == other.roiW &&
               roiH == other.roiH &&
               threshold == other.threshold &&
               decisionOnly == other.decisionOnly &&
               queryRevision == other.queryRevision;
    }
};

struct CachedQueryKeyHash {
    size_t operator()(const CachedQueryKey& k) const noexcept {
        uint64_t h = 0x9e3779b97f4a7c15ULL;
        auto mix = [&](uint64_t v) {
            h ^= v + 0x9e3779b97f4a7c15ULL + (h << 6) + (h >> 2);
        };
        mix(static_cast<uint64_t>(k.type));
        mix(static_cast<uint64_t>(k.handleOrColor));
        mix((static_cast<uint64_t>(static_cast<uint32_t>(k.roiX)) << 32) |
            static_cast<uint32_t>(k.roiY));
        mix((static_cast<uint64_t>(static_cast<uint32_t>(k.roiW)) << 32) |
            static_cast<uint32_t>(k.roiH));
        mix((static_cast<uint64_t>(static_cast<uint32_t>(k.threshold)) << 1) |
            (k.decisionOnly ? 1ULL : 0ULL));
        mix(k.queryRevision);
        return static_cast<size_t>(h);
    }
};

struct CachedQueryOutcome {
    bool isDetected = false;
    double confidence = 0.0;
    int centerX = 0;
    int centerY = 0;
    int width = 0;
    int height = 0;
    double parsedNumber = std::numeric_limits<double>::quiet_NaN();
    uint64_t validSinceFrameId = 0;
};

class SelectiveRoiTracker {
public:
    static constexpr int kDefaultTileSize = 64;
    static constexpr uint64_t kDefaultMaxRetainedBytes = 32ULL * 1024ULL * 1024ULL; // 32 MiB

    explicit SelectiveRoiTracker(
            int tileSize = kDefaultTileSize,
            uint64_t maxRetainedBytes = kDefaultMaxRetainedBytes)
        : tileSize_(std::max(16, tileSize)),
          maxRetainedBytes_(maxRetainedBytes) {}

    void reset() {
        frameWidth_ = 0;
        frameHeight_ = 0;
        lastRowStride_ = 0;
        lastPixelStride_ = 0;
        tilesX_ = 0;
        tilesY_ = 0;
        hasPreviousFrame_ = false;
        currentFrameId_ = 0;
        retainedBytes_ = 0;
        tiles_.clear();
        queryOutcomes_.clear();
        ++queryRevision_;
        stats_.reset();
    }

    /**
     * Bump the global query/template/mode revision and clear cached query outcomes.
     * Retained tile pixel bytes remain valid because only the matchers changed.
     */
    void invalidateQueryOutcomes() {
        queryOutcomes_.clear();
        ++queryRevision_;
    }

    uint64_t queryRevision() const noexcept { return queryRevision_; }

    /**
     * Prepare the tracker for a new frame. Does NOT scan any pixels.
     * Geometry changes automatically clear all retained tile bytes and cached outcomes.
     */
    void beginFrame(uint64_t frameId, int width, int height) {
        if (width <= 0 || height <= 0) {
            reset();
            return;
        }
        // Frame ID 0 is reserved as the uninitialized sentinel.
        const uint64_t safeFrameId = (frameId == 0) ? 1 : frameId;
        if (width != frameWidth_ || height != frameHeight_) {
            frameWidth_ = width;
            frameHeight_ = height;
            lastRowStride_ = 0;
            lastPixelStride_ = 0;
            tilesX_ = (width + tileSize_ - 1) / tileSize_;
            tilesY_ = (height + tileSize_ - 1) / tileSize_;
            const size_t totalTiles = static_cast<size_t>(tilesX_) * static_cast<size_t>(tilesY_);
            tiles_.assign(totalTiles, TileSnapshot{});
            queryOutcomes_.clear();
            ++queryRevision_;
            retainedBytes_ = 0;
            hasPreviousFrame_ = false;
        }
        currentFrameId_ = safeFrameId;
        stats_.totalFrameBytes += static_cast<uint64_t>(width) * static_cast<uint64_t>(height) * 4ULL;
        stats_.retainedBytes = retainedBytes_;
    }

    void endFrame() {
        hasPreviousFrame_ = (frameWidth_ > 0 && frameHeight_ > 0);
        stats_.retainedBytes = retainedBytes_;
    }

    /** Force every tile overlapping [roi] (expanded by [marginPx]) dirty and drop retained state. */
    void invalidateRoi(const cv::Rect& roi, int marginPx = 0) {
        if (frameWidth_ <= 0 || frameHeight_ <= 0) return;
        const cv::Rect expanded = expandAndClamp(roi, marginPx);
        if (expanded.empty()) return;
        const int tx0 = expanded.x / tileSize_;
        const int ty0 = expanded.y / tileSize_;
        const int tx1 = (expanded.x + expanded.width - 1) / tileSize_;
        const int ty1 = (expanded.y + expanded.height - 1) / tileSize_;
        for (int ty = ty0; ty <= ty1; ++ty) {
            for (int tx = tx0; tx <= tx1; ++tx) {
                TileSnapshot& tile = tiles_[tileIndex(tx, ty)];
                if (tile.hasBytes) {
                    retainedBytes_ -= tile.pixels.size();
                    tile.pixels.clear();
                    tile.hasBytes = false;
                }
                tile.lastCheckedFrameId = 0;
                tile.lastModifiedFrameId = currentFrameId_;
                tile.dirtyThisFrame = 1;
            }
        }
        stats_.retainedBytes = retainedBytes_;
    }

    /**
     * Byte-exact check whether every tile overlapping [roi] (expanded by [marginPx])
     * is identical to the previously retained frame bytes.
     *
     * On success, if [outMaxTileModFrame] is non-null, writes the maximum
     * `lastModifiedFrameId` across all overlapping tiles so callers can validate
     * cached query outcomes precisely.
     */
    bool isRoiUnchanged(
            const uint8_t* data,
            size_t rowStride,
            int pixelStride,
            const cv::Rect& roi,
            int marginPx = 0,
            uint64_t* outMaxTileModFrame = nullptr,
            bool* outAllRetained = nullptr) {
        ++stats_.roiQueriesTotal;
        if (outMaxTileModFrame) *outMaxTileModFrame = currentFrameId_;
        if (outAllRetained) *outAllRetained = false;

        if (!data || frameWidth_ <= 0 || frameHeight_ <= 0 || pixelStride < 4) {
            ++stats_.roiQueriesDirty;
            return false;
        }
        const size_t minRowBytes = static_cast<size_t>(frameWidth_ - 1) * static_cast<size_t>(pixelStride) + 4ULL;
        if (rowStride < minRowBytes) {
            ++stats_.roiQueriesDirty;
            return false;
        }

        // Stride changes invalidate all retained tile snapshots.
        if (lastRowStride_ != 0 && (rowStride != lastRowStride_ || pixelStride != lastPixelStride_)) {
            invalidateAllTiles();
        }
        lastRowStride_ = rowStride;
        lastPixelStride_ = pixelStride;

        const cv::Rect clamped = expandAndClamp(roi, marginPx);
        if (clamped.empty()) {
            if (outMaxTileModFrame) *outMaxTileModFrame = 0;
            if (outAllRetained) *outAllRetained = true;
            ++stats_.roiQueriesClean;
            return true;
        }

        const int tx0 = clamped.x / tileSize_;
        const int ty0 = clamped.y / tileSize_;
        const int tx1 = (clamped.x + clamped.width - 1) / tileSize_;
        const int ty1 = (clamped.y + clamped.height - 1) / tileSize_;

        bool anyDirty = false;
        bool allRetained = true;
        uint64_t maxModFrame = 0;

        for (int ty = ty0; ty <= ty1; ++ty) {
            for (int tx = tx0; tx <= tx1; ++tx) {
                TileSnapshot& tile = tiles_[tileIndex(tx, ty)];
                if (tile.lastCheckedFrameId != currentFrameId_) {
                    updateTileExact(tile, data, rowStride, pixelStride, tx, ty);
                }
                if (!tile.hasBytes) {
                    allRetained = false;
                    anyDirty = true;
                }
                if (tile.dirtyThisFrame != 0) {
                    anyDirty = true;
                }
                if (tile.lastModifiedFrameId > maxModFrame) {
                    maxModFrame = tile.lastModifiedFrameId;
                }
            }
        }

        if (outMaxTileModFrame) *outMaxTileModFrame = maxModFrame;
        if (outAllRetained) *outAllRetained = allRetained;
        stats_.retainedBytes = retainedBytes_;

        if (anyDirty) {
            ++stats_.roiQueriesDirty;
            return false;
        }
        ++stats_.roiQueriesClean;
        return true;
    }

    /** Convenience overload for cv::Mat (CV_8UC4 RGBA). */
    bool isRoiUnchanged(
            const cv::Mat& rgbaFrame,
            const cv::Rect& roi,
            int marginPx = 0,
            uint64_t* outMaxTileModFrame = nullptr,
            bool* outAllRetained = nullptr) {
        if (rgbaFrame.empty() || rgbaFrame.type() != CV_8UC4) {
            ++stats_.roiQueriesTotal;
            ++stats_.roiQueriesDirty;
            if (outMaxTileModFrame) *outMaxTileModFrame = currentFrameId_;
            if (outAllRetained) *outAllRetained = false;
            return false;
        }
        return isRoiUnchanged(rgbaFrame.data, rgbaFrame.step, 4, roi, marginPx, outMaxTileModFrame, outAllRetained);
    }

    /**
     * Look up an exact cached query outcome for [key].
     *
     * Returns non-null ONLY when:
     * - all overlapping tiles of the query's ROI are byte-exact retained (`allTilesRetained`), AND
     * - an outcome exists with the exact matching [key] (incl. `decisionOnly` and `queryRevision`), AND
     * - `outcome.validSinceFrameId >= maxTileModFrame` (no byte changed since evaluation).
     */
    const CachedQueryOutcome* lookupCachedOutcome(
            const CachedQueryKey& key,
            bool allTilesRetained,
            uint64_t maxTileModFrame) {
        if (!allTilesRetained || !hasPreviousFrame_) {
            ++stats_.cachedOutcomeMisses;
            return nullptr;
        }
        auto it = queryOutcomes_.find(key);
        if (it == queryOutcomes_.end()) {
            ++stats_.cachedOutcomeMisses;
            return nullptr;
        }
        if (it->second.validSinceFrameId == 0 || it->second.validSinceFrameId < maxTileModFrame) {
            ++stats_.cachedOutcomeMisses;
            return nullptr;
        }
        ++stats_.cachedOutcomeHits;
        return &it->second;
    }

    /** Record a successfully evaluated query outcome for the current frame. */
    void storeQueryOutcome(const CachedQueryKey& key, CachedQueryOutcome outcome) {
        if (currentFrameId_ == 0) return;
        outcome.validSinceFrameId = currentFrameId_;
        queryOutcomes_[key] = outcome;
    }

    /** Build a [CachedQueryKey] tagged with the tracker's current `queryRevision_`. */
    CachedQueryKey makeKey(
            int type,
            int handleOrColor,
            const cv::Rect& roi,
            int threshold,
            bool decisionOnly) const noexcept {
        return CachedQueryKey{
            type,
            handleOrColor,
            roi.x,
            roi.y,
            roi.width,
            roi.height,
            threshold,
            decisionOnly,
            queryRevision_,
        };
    }

    const SelectiveRoiStats& stats() const noexcept { return stats_; }
    void resetStats() noexcept { stats_.reset(); }

    int tileSize() const noexcept { return tileSize_; }
    int tilesX() const noexcept { return tilesX_; }
    int tilesY() const noexcept { return tilesY_; }
    uint64_t retainedBytes() const noexcept { return retainedBytes_; }

private:
    struct TileSnapshot {
        std::vector<uint8_t> pixels;
        uint64_t lastCheckedFrameId = 0;
        uint64_t lastModifiedFrameId = 0;
        uint8_t dirtyThisFrame = 1;
        bool hasBytes = false;
    };

    size_t tileIndex(int tx, int ty) const noexcept {
        return static_cast<size_t>(ty) * static_cast<size_t>(tilesX_) + static_cast<size_t>(tx);
    }

    cv::Rect expandAndClamp(const cv::Rect& roi, int marginPx) const noexcept {
        const int m = std::max(0, marginPx);
        const int64_t x0 = static_cast<int64_t>(roi.x) - m;
        const int64_t y0 = static_cast<int64_t>(roi.y) - m;
        const int64_t x1 = static_cast<int64_t>(roi.x) + roi.width + m;
        const int64_t y1 = static_cast<int64_t>(roi.y) + roi.height + m;
        const int cx0 = static_cast<int>(std::clamp<int64_t>(x0, 0, frameWidth_));
        const int cy0 = static_cast<int>(std::clamp<int64_t>(y0, 0, frameHeight_));
        const int cx1 = static_cast<int>(std::clamp<int64_t>(x1, 0, frameWidth_));
        const int cy1 = static_cast<int>(std::clamp<int64_t>(y1, 0, frameHeight_));
        if (cx1 <= cx0 || cy1 <= cy0) return {};
        return cv::Rect(cx0, cy0, cx1 - cx0, cy1 - cy0);
    }

    void invalidateAllTiles() {
        for (TileSnapshot& tile : tiles_) {
            if (tile.hasBytes) {
                tile.pixels.clear();
                tile.hasBytes = false;
            }
            tile.lastCheckedFrameId = 0;
            tile.lastModifiedFrameId = currentFrameId_;
            tile.dirtyThisFrame = 1;
        }
        retainedBytes_ = 0;
        queryOutcomes_.clear();
        ++queryRevision_;
        hasPreviousFrame_ = false;
    }

    void updateTileExact(
            TileSnapshot& tile,
            const uint8_t* data,
            size_t rowStride,
            int pixelStride,
            int tx,
            int ty) {
        const int x0 = tx * tileSize_;
        const int y0 = ty * tileSize_;
        const int x1 = std::min(frameWidth_, x0 + tileSize_);
        const int y1 = std::min(frameHeight_, y0 + tileSize_);
        const int w = x1 - x0;
        const int h = y1 - y0;
        const size_t rowBytes = static_cast<size_t>(w) * 4ULL;
        const size_t tileBytes = rowBytes * static_cast<size_t>(h);

        tile.lastCheckedFrameId = currentFrameId_;
        ++stats_.tilesTracked;
        stats_.bytesExamined += tileBytes;

        // Enforce strict retained-byte budget before allocating a new tile snapshot.
        if (!tile.hasBytes) {
            if (retainedBytes_ + tileBytes > maxRetainedBytes_) {
                ++stats_.budgetRejections;
                ++stats_.tilesDirty;
                tile.dirtyThisFrame = 1;
                tile.lastModifiedFrameId = currentFrameId_;
                return;
            }
            tile.pixels.resize(tileBytes);
            copyTileBytes(data, rowStride, pixelStride, x0, y0, w, h, tile.pixels.data(), rowBytes);
            retainedBytes_ += tileBytes;
            tile.hasBytes = true;
            tile.dirtyThisFrame = 1;
            tile.lastModifiedFrameId = currentFrameId_;
            ++stats_.tilesDirty;
            return;
        }

        // Compare every byte of the active tile against the retained snapshot.
        bool changed = !hasPreviousFrame_ || (tile.pixels.size() != tileBytes);
        if (!changed) {
            if (pixelStride == 4) {
                for (int r = 0; r < h; ++r) {
                    const uint8_t* srcRow = data + static_cast<size_t>(y0 + r) * rowStride + static_cast<size_t>(x0) * 4ULL;
                    const uint8_t* dstRow = tile.pixels.data() + static_cast<size_t>(r) * rowBytes;
                    if (std::memcmp(srcRow, dstRow, rowBytes) != 0) {
                        changed = true;
                        break;
                    }
                }
            } else {
                const size_t stride = static_cast<size_t>(pixelStride);
                for (int r = 0; r < h && !changed; ++r) {
                    const uint8_t* srcRow = data + static_cast<size_t>(y0 + r) * rowStride + static_cast<size_t>(x0) * stride;
                    const uint8_t* dstRow = tile.pixels.data() + static_cast<size_t>(r) * rowBytes;
                    for (int c = 0; c < w; ++c) {
                        if (std::memcmp(srcRow + static_cast<size_t>(c) * stride, dstRow + static_cast<size_t>(c) * 4ULL, 4) != 0) {
                            changed = true;
                            break;
                        }
                    }
                }
            }
        }

        if (changed) {
            if (tile.pixels.size() != tileBytes) {
                retainedBytes_ = (retainedBytes_ >= tile.pixels.size() ? retainedBytes_ - tile.pixels.size() : 0) + tileBytes;
                tile.pixels.resize(tileBytes);
            }
            copyTileBytes(data, rowStride, pixelStride, x0, y0, w, h, tile.pixels.data(), rowBytes);
            tile.dirtyThisFrame = 1;
            tile.lastModifiedFrameId = currentFrameId_;
            ++stats_.tilesDirty;
        } else {
            tile.dirtyThisFrame = 0;
            ++stats_.tilesClean;
        }
    }

    static void copyTileBytes(
            const uint8_t* data,
            size_t rowStride,
            int pixelStride,
            int x0,
            int y0,
            int w,
            int h,
            uint8_t* dst,
            size_t dstRowBytes) {
        if (pixelStride == 4) {
            for (int r = 0; r < h; ++r) {
                const uint8_t* srcRow = data + static_cast<size_t>(y0 + r) * rowStride + static_cast<size_t>(x0) * 4ULL;
                std::memcpy(dst + static_cast<size_t>(r) * dstRowBytes, srcRow, dstRowBytes);
            }
        } else {
            const size_t stride = static_cast<size_t>(pixelStride);
            for (int r = 0; r < h; ++r) {
                const uint8_t* srcRow = data + static_cast<size_t>(y0 + r) * rowStride + static_cast<size_t>(x0) * stride;
                uint8_t* dstRow = dst + static_cast<size_t>(r) * dstRowBytes;
                for (int c = 0; c < w; ++c) {
                    std::memcpy(dstRow + static_cast<size_t>(c) * 4ULL, srcRow + static_cast<size_t>(c) * stride, 4);
                }
            }
        }
    }

    int tileSize_;
    uint64_t maxRetainedBytes_;
    int frameWidth_ = 0;
    int frameHeight_ = 0;
    size_t lastRowStride_ = 0;
    int lastPixelStride_ = 0;
    int tilesX_ = 0;
    int tilesY_ = 0;
    bool hasPreviousFrame_ = false;
    uint64_t currentFrameId_ = 0;
    uint64_t queryRevision_ = 1;
    uint64_t retainedBytes_ = 0;
    std::vector<TileSnapshot> tiles_;
    std::unordered_map<CachedQueryKey, CachedQueryOutcome, CachedQueryKeyHash> queryOutcomes_;
    SelectiveRoiStats stats_;
};

} // namespace smartautoclicker::demand_driven

#endif // MACRION_SELECTIVE_ROI_TRACKER_HPP
