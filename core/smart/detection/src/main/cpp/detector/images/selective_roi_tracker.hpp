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
#include <vector>

#include <opencv2/core.hpp>

namespace smartautoclicker::demand_driven {

/**
 * Selective ROI dirty-tile tracker.
 *
 * Unlike full-screen dirty-tile caches, this tracker ONLY reads, hashes, and
 * retains tile fingerprints for the exact pixel regions overlapping currently
 * active visual queries. Unrelated animations outside active ROIs examine
 * zero bytes and never trigger false dirtying.
 *
 * Safety invariants:
 * - Frame dimension changes, pixel/row stride mismatches, or explicit reset()
 *   invalidate all tracked tiles.
 * - Any tile not previously seen on the immediately preceding frame starts dirty.
 * - Hashing reads every byte of every covered tile pixel (no subsampling),
 *   using a strong 64-bit mixing hash + exact per-row length/stride keying.
 */
struct SelectiveRoiStats {
    uint64_t totalFrameBytes = 0;
    uint64_t bytesExamined = 0;
    uint64_t tilesTracked = 0;
    uint64_t tilesDirty = 0;
    uint64_t roiQueriesTotal = 0;
    uint64_t roiQueriesClean = 0;
    uint64_t roiQueriesDirty = 0;

    void reset() {
        *this = SelectiveRoiStats{};
    }
};

class SelectiveRoiTracker {
public:
    static constexpr int kDefaultTileSize = 64;

    explicit SelectiveRoiTracker(int tileSize = kDefaultTileSize)
        : tileSize_(std::max(16, tileSize)) {}

    void reset() {
        frameWidth_ = 0;
        frameHeight_ = 0;
        lastRowStride_ = 0;
        lastPixelStride_ = 0;
        tilesX_ = 0;
        tilesY_ = 0;
        hasPreviousFrame_ = false;
        currentFrameId_ = 0;
        tileEpoch_.clear();
        tileHashes_.clear();
        tileDirty_.clear();
        tileLastUpdatedFrame_.clear();
        stats_.reset();
    }

    /**
     * Prepare the tracker for a new frame. Does NOT scan any pixels.
     * Geometry changes automatically clear all cached tile history.
     */
    void beginFrame(uint64_t frameId, int width, int height) {
        if (width <= 0 || height <= 0) {
            reset();
            return;
        }
        if (width != frameWidth_ || height != frameHeight_) {
            frameWidth_ = width;
            frameHeight_ = height;
            tilesX_ = (width + tileSize_ - 1) / tileSize_;
            tilesY_ = (height + tileSize_ - 1) / tileSize_;
            const size_t totalTiles = static_cast<size_t>(tilesX_) * static_cast<size_t>(tilesY_);
            tileEpoch_.assign(totalTiles, 0);
            tileHashes_.assign(totalTiles, 0);
            tileDirty_.assign(totalTiles, 1);
            tileLastUpdatedFrame_.assign(totalTiles, 0);
            hasPreviousFrame_ = false;
        }
        currentFrameId_ = frameId;
        stats_.totalFrameBytes += static_cast<uint64_t>(width) * static_cast<uint64_t>(height) * 4ULL;
    }

    void endFrame() {
        hasPreviousFrame_ = (frameWidth_ > 0 && frameHeight_ > 0);
    }

    /** Force a specific ROI (e.g., newly enabled condition or invalidated screen region) dirty. */
    void invalidateRoi(const cv::Rect& roi) {
        if (frameWidth_ <= 0 || frameHeight_ <= 0) return;
        const cv::Rect clamped = roi & cv::Rect(0, 0, frameWidth_, frameHeight_);
        if (clamped.empty()) return;
        const int tx0 = clamped.x / tileSize_;
        const int ty0 = clamped.y / tileSize_;
        const int tx1 = (clamped.x + clamped.width - 1) / tileSize_;
        const int ty1 = (clamped.y + clamped.height - 1) / tileSize_;
        for (int ty = ty0; ty <= ty1; ++ty) {
            for (int tx = tx0; tx <= tx1; ++tx) {
                const size_t idx = tileIndex(tx, ty);
                tileEpoch_[idx] = 0;
                tileDirty_[idx] = 1;
            }
        }
    }

    /**
     * Check whether every pixel tile overlapping [roi] is byte-hash-identical to the
     * previous frame. Hashes each tile at most once per frame.
     *
     * Returns true ONLY if:
     * - a previous frame exists for the same geometry, AND
     * - every overlapping tile was previously hashed and matches bit-for-bit hash, AND
     * - none of the overlapping tiles were explicitly invalidated.
     */
    bool isRoiUnchanged(
        const uint8_t* data,
        size_t rowStride,
        int pixelStride,
        const cv::Rect& roi) {
        ++stats_.roiQueriesTotal;
        if (!data || frameWidth_ <= 0 || frameHeight_ <= 0 || pixelStride < 4) {
            ++stats_.roiQueriesDirty;
            return false;
        }
        if (lastRowStride_ != 0 && (rowStride != lastRowStride_ || pixelStride != lastPixelStride_)) {
            std::fill(tileEpoch_.begin(), tileEpoch_.end(), 0);
            std::fill(tileDirty_.begin(), tileDirty_.end(), 1);
            hasPreviousFrame_ = false;
        }
        lastRowStride_ = rowStride;
        lastPixelStride_ = pixelStride;
        const cv::Rect clamped = roi & cv::Rect(0, 0, frameWidth_, frameHeight_);
        if (clamped.empty()) {
            ++stats_.roiQueriesClean;
            return true;
        }

        const int tx0 = clamped.x / tileSize_;
        const int ty0 = clamped.y / tileSize_;
        const int tx1 = (clamped.x + clamped.width - 1) / tileSize_;
        const int ty1 = (clamped.y + clamped.height - 1) / tileSize_;

        bool anyDirty = false;
        for (int ty = ty0; ty <= ty1; ++ty) {
            for (int tx = tx0; tx <= tx1; ++tx) {
                const size_t idx = tileIndex(tx, ty);
                if (tileLastUpdatedFrame_[idx] != currentFrameId_) {
                    const uint64_t newHash = hashTile(data, rowStride, pixelStride, tx, ty);
                    const bool hadPrior = hasPreviousFrame_ && (tileEpoch_[idx] != 0);
                    const bool changed = !hadPrior || (tileHashes_[idx] != newHash);
                    tileHashes_[idx] = newHash;
                    tileEpoch_[idx] = currentFrameId_;
                    tileLastUpdatedFrame_[idx] = currentFrameId_;
                    tileDirty_[idx] = changed ? 1 : 0;
                    ++stats_.tilesTracked;
                    if (changed) ++stats_.tilesDirty;
                }
                if (tileDirty_[idx] != 0) {
                    anyDirty = true;
                }
            }
        }

        if (anyDirty) {
            ++stats_.roiQueriesDirty;
            return false;
        }
        ++stats_.roiQueriesClean;
        return true;
    }

    /** Convenience overload for cv::Mat (CV_8UC4 RGBA). */
    bool isRoiUnchanged(const cv::Mat& rgbaFrame, const cv::Rect& roi) {
        if (rgbaFrame.empty() || rgbaFrame.type() != CV_8UC4) {
            ++stats_.roiQueriesTotal;
            ++stats_.roiQueriesDirty;
            return false;
        }
        return isRoiUnchanged(rgbaFrame.data, rgbaFrame.step, 4, roi);
    }

    const SelectiveRoiStats& stats() const { return stats_; }
    void resetStats() { stats_.reset(); }

    int tileSize() const { return tileSize_; }
    int tilesX() const { return tilesX_; }
    int tilesY() const { return tilesY_; }

private:
    size_t tileIndex(int tx, int ty) const {
        return static_cast<size_t>(ty) * static_cast<size_t>(tilesX_) + static_cast<size_t>(tx);
    }

    static inline uint64_t mix64(uint64_t k) {
        k ^= k >> 33;
        k *= 0xff51afd7ed558ccdULL;
        k ^= k >> 33;
        k *= 0xc4ceb9fe1a85ec53ULL;
        k ^= k >> 33;
        return k;
    }

    uint64_t hashTile(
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

        uint64_t h1 = 0x9e3779b97f4a7c15ULL ^ (static_cast<uint64_t>(w) << 32) ^ static_cast<uint64_t>(h);
        uint64_t h2 = 0xbf58476d1ce4e5b9ULL ^ (static_cast<uint64_t>(tx) << 16) ^ static_cast<uint64_t>(ty);

        if (pixelStride == 4) {
            const size_t rowBytes = static_cast<size_t>(w) * 4ULL;
            stats_.bytesExamined += rowBytes * static_cast<uint64_t>(h);
            for (int y = y0; y < y1; ++y) {
                const uint8_t* row = data + static_cast<size_t>(y) * rowStride + static_cast<size_t>(x0) * 4ULL;
                size_t i = 0;
                uint64_t rowAcc = static_cast<uint64_t>(y - y0) * 0x517cc1b727220a95ULL;
                while (i + 8 <= rowBytes) {
                    uint64_t word = 0;
                    std::memcpy(&word, row + i, sizeof(word));
                    rowAcc = (rowAcc ^ word) * 0x9e3779b97f4a7c15ULL;
                    rowAcc = (rowAcc << 13) | (rowAcc >> 51);
                    i += 8;
                }
                while (i < rowBytes) {
                    rowAcc = (rowAcc ^ row[i]) * 0x100000001b3ULL;
                    ++i;
                }
                h1 = (h1 ^ rowAcc) * 0x94d049bb133111ebULL;
                h2 = ((h2 << 7) | (h2 >> 57)) ^ rowAcc;
            }
        } else {
            const size_t stride = static_cast<size_t>(pixelStride);
            stats_.bytesExamined += static_cast<uint64_t>(w) * static_cast<uint64_t>(h) * 4ULL;
            for (int y = y0; y < y1; ++y) {
                const uint8_t* row = data + static_cast<size_t>(y) * rowStride + static_cast<size_t>(x0) * stride;
                uint64_t rowAcc = static_cast<uint64_t>(y - y0) * 0x517cc1b727220a95ULL;
                for (int x = 0; x < w; ++x) {
                    uint32_t px = 0;
                    std::memcpy(&px, row + static_cast<size_t>(x) * stride, 4);
                    rowAcc = (rowAcc ^ px) * 0x9e3779b97f4a7c15ULL;
                    rowAcc = (rowAcc << 11) | (rowAcc >> 53);
                }
                h1 = (h1 ^ rowAcc) * 0x94d049bb133111ebULL;
                h2 = ((h2 << 7) | (h2 >> 57)) ^ rowAcc;
            }
        }
        return mix64(h1 ^ (h2 * 0x9e3779b97f4a7c15ULL));
    }

    int tileSize_;
    int frameWidth_ = 0;
    int frameHeight_ = 0;
    size_t lastRowStride_ = 0;
    int lastPixelStride_ = 0;
    int tilesX_ = 0;
    int tilesY_ = 0;
    bool hasPreviousFrame_ = false;
    uint64_t currentFrameId_ = 0;
    std::vector<uint64_t> tileEpoch_;
    std::vector<uint64_t> tileHashes_;
    std::vector<uint8_t> tileDirty_;
    std::vector<uint64_t> tileLastUpdatedFrame_;
    SelectiveRoiStats stats_;
};

} // namespace smartautoclicker::demand_driven

#endif // MACRION_SELECTIVE_ROI_TRACKER_HPP
