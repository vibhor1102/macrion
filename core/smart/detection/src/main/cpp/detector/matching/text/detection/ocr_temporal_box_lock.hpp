/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_TEMPORAL_BOX_LOCK_HPP
#define MACRION_OCR_TEMPORAL_BOX_LOCK_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <list>
#include <opencv2/core.hpp>
#include <vector>

#include "paddle_db_padding.hpp"

namespace smartautoclicker {

/**
 * Opt-in (default OFF) Temporal Text-Box Lock with Margin-Ink Guard.
 *
 * For changing HUD counters, timers, scores, and live labels, cross-frame
 * pixel caches get 0% hit because characters change every frame, yet the
 * text bounding boxes usually remain fixed. Instead of re-running DBNet
 * (det.ncnn) on every frame just to rediscover the same boxes, this guard
 * verifies in ~15-30 us that:
 *   1. The ROI background color has not drifted materially.
 *   2. No new high-contrast ink appeared outside the cached boxes.
 *   3. Each cached box's outer margin ring is still clean background
 *      (detecting horizontal/vertical text growth immediately).
 *   4. Each cached box still contains ink inside (detecting cleared text).
 *   5. Periodic refresh caps consecutive skips to bound any slow drift.
 *
 * When all checks pass, the caller reuses the cached boxes and runs full
 * neural recognition (rec.ncnn) on the fresh pixels. On any failure, the
 * caller falls back to full det.ncnn and updates the lock.
 *
 * Note: this is a heuristic detector skip (may miss very low-contrast new
 * text outside locked boxes), so it is strictly opt-in and defaults to false.
 */
class OcrTemporalBoxLock {
public:
    struct Config {
        int inkThreshold = 45;          // Max per-channel RGB diff from background
        int bgDriftTolerance = 28;      // Max per-channel RGB drift vs locked bg
        int minInkPixelsPerBox = 8;     // Minimum ink pixels inside each locked box
        int maxConsecutiveHits = 30;    // Force periodic full det.ncnn refresh
        size_t maxEntries = 16;
    };

    struct Stats {
        uint64_t lookups = 0;
        uint64_t hits = 0;
        uint64_t missesNoEntry = 0;
        uint64_t missesRefresh = 0;
        uint64_t missesBgDrift = 0;
        uint64_t missesOutsideInk = 0;
        uint64_t missesEmptyBox = 0;
    };

    OcrTemporalBoxLock() = default;
    explicit OcrTemporalBoxLock(Config cfg) : config(cfg) {}

    void clear() {
        entries.clear();
        stats = {};
    }

    const Stats& getStats() const { return stats; }

    /**
     * Attempt to reuse prior DBNet bounding boxes for the given RGB ROI.
     * Returns true and populates [outBoxes] if every guard passes.
     */
    bool tryReuse(
            const cv::Rect& detectionArea,
            const cv::Mat& rgbCrop,
            std::vector<cv::Rect>& outBoxes)
    {
        stats.lookups++;
        if (rgbCrop.empty() || rgbCrop.type() != CV_8UC3 ||
            rgbCrop.cols != detectionArea.width || rgbCrop.rows != detectionArea.height) {
            stats.missesNoEntry++;
            return false;
        }

        auto it = findEntry(detectionArea);
        if (it == entries.end()) {
            stats.missesNoEntry++;
            return false;
        }

        if (it->consecutiveHits >= config.maxConsecutiveHits) {
            stats.missesRefresh++;
            return false;
        }

        const RgbSample bg = estimateBackground(rgbCrop);
        if (channelMaxDiff(bg, it->background) > config.bgDriftTolerance) {
            stats.missesBgDrift++;
            return false;
        }

        const int w = rgbCrop.cols;
        const int h = rgbCrop.rows;

        // 1. Check that each cached box is in-bounds and still holds ink.
        for (const auto& box : it->boxes) {
            if (box.x < 0 || box.y < 0 || box.width <= 0 || box.height <= 0 ||
                box.x + box.width > w || box.y + box.height > h) {
                stats.missesEmptyBox++;
                return false;
            }
            if (countInkInRect(rgbCrop, box, bg) < config.minInkPixelsPerBox) {
                stats.missesEmptyBox++;
                return false;
            }
        }

        // 2. Check that NO ink lies outside the cached boxes (which also checks
        //    each box's outer margin ring for growing/shifting glyphs).
        if (hasInkOutsideBoxes(rgbCrop, it->boxes, bg)) {
            stats.missesOutsideInk++;
            return false;
        }

        it->consecutiveHits++;
        if (it != entries.begin()) {
            entries.splice(entries.begin(), entries, it);
        }
        outBoxes = it->boxes;
        stats.hits++;
        return true;
    }

    /** Record fresh DBNet bounding boxes for a ROI. */
    void update(
            const cv::Rect& detectionArea,
            const cv::Mat& rgbCrop,
            const std::vector<cv::Rect>& boxes)
    {
        if (rgbCrop.empty() || rgbCrop.type() != CV_8UC3 || boxes.empty()) {
            auto it = findEntry(detectionArea);
            if (it != entries.end()) entries.erase(it);
            return;
        }

        const RgbSample bg = estimateBackground(rgbCrop);
        auto it = findEntry(detectionArea);
        if (it == entries.end()) {
            if (entries.size() >= config.maxEntries) {
                entries.pop_back();
            }
            entries.push_front(Entry{detectionArea, bg, boxes, 0});
        } else {
            it->background = bg;
            it->boxes = boxes;
            it->consecutiveHits = 0;
            if (it != entries.begin()) {
                entries.splice(entries.begin(), entries, it);
            }
        }
    }

private:
    struct Entry {
        cv::Rect detectionArea;
        RgbSample background{};
        std::vector<cv::Rect> boxes;
        int consecutiveHits = 0;
    };

    Config config{};
    std::list<Entry> entries;
    Stats stats;

    typename std::list<Entry>::iterator findEntry(const cv::Rect& area) {
        for (auto it = entries.begin(); it != entries.end(); ++it) {
            if (it->detectionArea == area) return it;
        }
        return entries.end();
    }

    static RgbSample estimateBackground(const cv::Mat& rgb) {
        const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
                rgb.cols,
                rgb.rows,
                [&](int x, int y) -> RgbSample {
                    const cv::Vec3b& px = rgb.at<cv::Vec3b>(y, x);
                    return {px[0], px[1], px[2]};
                });
        return edgeColors.fallback;
    }

    static int channelMaxDiff(const RgbSample& a, const RgbSample& b) {
        return std::max({
            std::abs(static_cast<int>(a.r) - static_cast<int>(b.r)),
            std::abs(static_cast<int>(a.g) - static_cast<int>(b.g)),
            std::abs(static_cast<int>(a.b) - static_cast<int>(b.b)),
        });
    }

    bool isInk(const cv::Vec3b& px, const RgbSample& bg) const {
        const int dr = std::abs(static_cast<int>(px[0]) - static_cast<int>(bg.r));
        const int dg = std::abs(static_cast<int>(px[1]) - static_cast<int>(bg.g));
        const int db = std::abs(static_cast<int>(px[2]) - static_cast<int>(bg.b));
        return std::max({dr, dg, db}) >= config.inkThreshold;
    }

    int countInkInRect(const cv::Mat& rgb, const cv::Rect& r, const RgbSample& bg) const {
        int count = 0;
        const int xEnd = r.x + r.width;
        const int yEnd = r.y + r.height;
        for (int y = r.y; y < yEnd; ++y) {
            const cv::Vec3b* row = rgb.ptr<cv::Vec3b>(y);
            for (int x = r.x; x < xEnd; ++x) {
                if (isInk(row[x], bg)) {
                    if (++count >= config.minInkPixelsPerBox) return count;
                }
            }
        }
        return count;
    }

    bool hasInkOutsideBoxes(
            const cv::Mat& rgb,
            const std::vector<cv::Rect>& boxes,
            const RgbSample& bg) const
    {
        const int w = rgb.cols;
        const int h = rgb.rows;
        // Any ink strictly outside [b.x, b.x+b.width) x [b.y, b.y+b.height) fails the guard.
        for (int y = 0; y < h; ++y) {
            const cv::Vec3b* row = rgb.ptr<cv::Vec3b>(y);
            for (int x = 0; x < w; ++x) {
                if (!isInk(row[x], bg)) continue;
                bool insideAny = false;
                for (const auto& b : boxes) {
                    if (x >= b.x && x < b.x + b.width &&
                        y >= b.y && y < b.y + b.height) {
                        insideAny = true;
                        break;
                    }
                }
                if (!insideAny) return true;
            }
        }
        return false;
    }
};

} // namespace smartautoclicker

#endif // MACRION_OCR_TEMPORAL_BOX_LOCK_HPP
