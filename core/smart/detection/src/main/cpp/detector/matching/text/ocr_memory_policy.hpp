/*
 * Copyright (C) 2026 Macrion contributors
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
#ifndef MACRION_OCR_MEMORY_POLICY_HPP
#define MACRION_OCR_MEMORY_POLICY_HPP

#include <allocator.h>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>

#if defined(__GLIBC__)
#include <malloc.h>
#endif

#include "detection/paddle_db_padding.hpp"

namespace smartautoclicker {

    /**
     * Execution mode for Macrion's OCR memory lifecycle runtime.
     * Defaults to BASELINE (off) so existing production behavior is unchanged.
     */
    enum class OcrMemoryMode : int {
        /** Original eager load, default ncnn options, full-ROI RGB copy. */
        BASELINE = 0,
        /**
         * Lazy per-language DBNet/SVTR load, explicit idle TTL/unload,
         * thread-safe ncnn::PoolAllocator (use_local_pool_allocator=false),
         * fused RGBA crop/resize staging, and adaptive model retention.
         */
        LAZY_LOW_MEM = 1,
        /**
         * Same as LAZY_LOW_MEM, plus disables Winograd/SGEMM transformed weight
         * caches to cut peak DBNet inference HWM by ~95 MB on glibc x86_64.
         */
        ULTRA_LOW_MEM = 2,
    };

    struct OcrMemoryConfig {
        OcrMemoryMode mode = OcrMemoryMode::BASELINE;

        /** Bounded thread counts for ncnn inference (never unconstrained). */
        int detectorThreads = 1;
        int recognizerThreads = 1;

        /** Idle TTL before unloading DBNet / SVTR models (ms). */
        uint64_t detectorIdleTtlMs = 30000;
        uint64_t recognizerIdleTtlMs = 30000;

        /** Shorter idle TTL before clearing allocator pools & staging buffers (ms). */
        uint64_t poolTrimIdleTtlMs = 5000;

        /** Adaptive retention window and bounds for recognition models. */
        size_t baseRetainedRecModels = 1;
        size_t maxRetainedRecModels = 4;
        uint64_t adaptiveBurstWindowMs = 15000;

        /** Release free heap arenas via malloc_trim(0) on glibc after idle trim/unload. */
        bool callMallocTrim = true;

        [[nodiscard]] bool isLowMemoryEnabled() const noexcept {
            return mode != OcrMemoryMode::BASELINE;
        }

        [[nodiscard]] bool disableWinogradAndSgemm() const noexcept {
            return mode == OcrMemoryMode::ULTRA_LOW_MEM;
        }

        [[nodiscard]] int clampedDetectorThreads() const noexcept {
            return std::clamp(detectorThreads, 1, 8);
        }

        [[nodiscard]] int clampedRecognizerThreads() const noexcept {
            return std::clamp(recognizerThreads, 1, 8);
        }
    };

    struct OcrMemoryStats {
        bool detectorLoaded = false;
        size_t loadedRecModelCount = 0;
        size_t adaptiveRetentionTarget = 0;
        size_t activeInferences = 0;

        uint64_t detectorLoadCount = 0;
        uint64_t detectorUnloadCount = 0;
        uint64_t detectorLoadFailCount = 0;
        uint64_t detectorHitCount = 0;

        uint64_t recLoadCount = 0;
        uint64_t recUnloadCount = 0;
        uint64_t recLoadFailCount = 0;
        uint64_t recCacheHitCount = 0;
        uint64_t recEvictCount = 0;

        uint64_t poolTrimCount = 0;
        uint64_t deferredPoolTrimCount = 0;
        uint64_t stagingTrimCount = 0;
        uint64_t cancelledCount = 0;

        uint64_t totalDetectorLoadNs = 0;
        uint64_t totalRecLoadNs = 0;

        size_t stagingCapacityBytes = 0;
        std::atomic<uint64_t> fullScreenRgbAllocsAvoided{0};
        std::atomic<uint64_t> fusedCropCount{0};

        uint64_t blobPoolAllocs = 0;
        uint64_t blobPoolFrees = 0;
        uint64_t wsPoolAllocs = 0;
        uint64_t wsPoolFrees = 0;
    };

    inline uint64_t ocrMonotonicNowNs() noexcept {
        return static_cast<uint64_t>(
                std::chrono::duration_cast<std::chrono::nanoseconds>(
                        std::chrono::steady_clock::now().time_since_epoch()).count());
    }

    inline void ocrTrimOsHeap(bool enabled) noexcept {
        if (!enabled) return;
#if defined(__GLIBC__)
        malloc_trim(0);
#endif
    }

    /**
     * Thread-safe wrapper around ncnn::PoolAllocator (NOT UnlockedPoolAllocator,
     * which is unsafe under OpenMP / multi-threaded extraction).
     *
     * Tracks allocation/free counts and defers clear() until active borrows drop to zero.
     */
    class SafeCountingPoolAllocator final : public ncnn::Allocator {
    public:
        SafeCountingPoolAllocator() {
            // Moderate drop threshold releases oversized transient buffers promptly.
            pool.set_size_drop_threshold(2);
            pool.set_size_compare_ratio(0.75f);
        }

        void* fastMalloc(size_t size) override {
            allocCount.fetch_add(1, std::memory_order_relaxed);
            return pool.fastMalloc(size);
        }

        void fastFree(void* ptr) override {
            if (!ptr) return;
            freeCount.fetch_add(1, std::memory_order_relaxed);
            pool.fastFree(ptr);
        }

        void clear() {
            pool.clear();
        }

        [[nodiscard]] uint64_t getAllocCount() const noexcept {
            return allocCount.load(std::memory_order_relaxed);
        }

        [[nodiscard]] uint64_t getFreeCount() const noexcept {
            return freeCount.load(std::memory_order_relaxed);
        }

    private:
        ncnn::PoolAllocator pool;
        std::atomic<uint64_t> allocCount{0};
        std::atomic<uint64_t> freeCount{0};
    };

    /**
     * Reusable staging buffers for fused RGBA -> DBNet padded RGB input and
     * box-only RGBA -> RGB crop extraction.
     *
     * Avoids allocating a full-screen 3-channel RGB canvas (e.g., 7.78 MiB for
     * 1080x2400) on every OCR call. Caller must serialize access or hold the
     * runtime inference mutex while using staging buffers.
     */
    class OcrFusedStaging {
    public:
        /**
         * Build the centered stride-32 RGB input directly from an RGBA (CV_8UC4)
         * or RGB (CV_8UC3) source ROI without allocating a full-resolution RGB copy.
         */
        const cv::Mat& prepareDetectorInput(
                const cv::Mat& sourceCrop,
                const PaddleDbCenteredLayout& layout) {
            const cv::Size resizedSize(layout.resizedWidth, layout.resizedHeight);

            if (sourceCrop.channels() == 4) {
                // Resize RGBA directly (channels are independent in OpenCV resize)
                // so we never materialize a full-screen 3-channel RGB intermediate.
                if (sourceCrop.cols == resizedSize.width && sourceCrop.rows == resizedSize.height) {
                    resizedRgbaView = sourceCrop;
                } else {
                    cv::resize(sourceCrop, resizedRgba, resizedSize);
                    resizedRgbaView = resizedRgba;
                }

                const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
                        resizedRgbaView.cols,
                        resizedRgbaView.rows,
                        [&](int x, int y) -> RgbSample {
                            const cv::Vec4b& px = resizedRgbaView.at<cv::Vec4b>(y, x);
                            return {px[0], px[1], px[2]};
                        });

                fillPaddedBorders(layout, edgeColors);
                // Convert only the resized content region directly into paddedRgb's content rect.
                const cv::Rect contentRect(layout.contentX, layout.contentY, resizedSize.width, resizedSize.height);
                cv::Mat contentDst = paddedRgb(contentRect);
                cv::cvtColor(resizedRgbaView, contentDst, cv::COLOR_RGBA2RGB);
                fullScreenRgbAllocsAvoided.fetch_add(1, std::memory_order_relaxed);
            } else {
                if (sourceCrop.cols == resizedSize.width && sourceCrop.rows == resizedSize.height) {
                    resizedRgbView = sourceCrop;
                } else {
                    cv::resize(sourceCrop, resizedRgb, resizedSize);
                    resizedRgbView = resizedRgb;
                }

                const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
                        resizedRgbView.cols,
                        resizedRgbView.rows,
                        [&](int x, int y) -> RgbSample {
                            const cv::Vec3b& px = resizedRgbView.at<cv::Vec3b>(y, x);
                            return {px[0], px[1], px[2]};
                        });

                fillPaddedBorders(layout, edgeColors);
                const cv::Rect contentRect(layout.contentX, layout.contentY, resizedSize.width, resizedSize.height);
                resizedRgbView.copyTo(paddedRgb(contentRect));
            }

            updateCapacityAtomic();
            return paddedRgb;
        }

        /**
         * Convert only a single detected bounding box from RGBA to RGB.
         * Avoids keeping an entire full-screen RGB buffer alive just to slice small boxes.
         */
        cv::Mat extractBoxRgb(const cv::Mat& sourceCrop, const cv::Rect& box) {
            cv::Mat view = sourceCrop(box);
            cv::Mat rgbCrop;
            if (view.channels() == 4) {
                cv::cvtColor(view, rgbCrop, cv::COLOR_RGBA2RGB);
                fusedCropCount.fetch_add(1, std::memory_order_relaxed);
            } else {
                rgbCrop = view;
            }
            if (rgbCrop.rows > rgbCrop.cols) {
                cv::rotate(rgbCrop, rgbCrop, cv::ROTATE_90_CLOCKWISE);
            }
            return rgbCrop;
        }

        void shrinkToFit() {
            resizedRgba.release();
            resizedRgbaView.release();
            resizedRgb.release();
            resizedRgbView.release();
            paddedRgb.release();
            rawBinary.release();
            morphBinary.release();
            cachedCapacityBytes.store(0, std::memory_order_relaxed);
        }

        void updateCapacityAtomic() noexcept {
            auto matBytes = [](const cv::Mat& m) -> size_t {
                return m.empty() ? 0 : static_cast<size_t>(m.step[0]) * static_cast<size_t>(m.rows);
            };
            const size_t total = matBytes(resizedRgba) + matBytes(resizedRgb) + matBytes(paddedRgb) +
                                 matBytes(rawBinary) + matBytes(morphBinary);
            cachedCapacityBytes.store(total, std::memory_order_relaxed);
        }

        [[nodiscard]] size_t capacityBytes() const noexcept {
            return cachedCapacityBytes.load(std::memory_order_relaxed);
        }

        cv::Mat rawBinary;
        cv::Mat morphBinary;
        std::atomic<uint64_t> fullScreenRgbAllocsAvoided{0};
        std::atomic<uint64_t> fusedCropCount{0};

    private:
        std::atomic<size_t> cachedCapacityBytes{0};
        cv::Mat resizedRgba;
        cv::Mat resizedRgbaView;
        cv::Mat resizedRgb;
        cv::Mat resizedRgbView;
        cv::Mat paddedRgb;

        void fillPaddedBorders(
                const PaddleDbCenteredLayout& layout,
                const PaddleDbEdgeColors& edgeColors) {
            auto toScalar = [](const RgbSample& s) { return cv::Scalar(s.r, s.g, s.b); };
            const cv::Scalar fallbackScalar = toScalar(edgeColors.fallback);

            if (paddedRgb.rows != layout.paddedHeight ||
                paddedRgb.cols != layout.paddedWidth ||
                paddedRgb.type() != CV_8UC3) {
                paddedRgb.create(layout.paddedHeight, layout.paddedWidth, CV_8UC3);
            }

            const int contentLeft = layout.contentX;
            const int contentTop = layout.contentY;
            const int contentRight = contentLeft + layout.resizedWidth;
            const int contentBottom = contentTop + layout.resizedHeight;

            // Fill only the 4 border bands instead of repainting the interior content pixels.
            if (contentTop > 0) {
                paddedRgb(cv::Rect(0, 0, layout.paddedWidth, contentTop)).setTo(fallbackScalar);
                paddedRgb(cv::Rect(contentLeft, 0, layout.resizedWidth, contentTop))
                        .setTo(toScalar(edgeColors.top));
            }
            if (contentBottom < layout.paddedHeight) {
                paddedRgb(cv::Rect(0, contentBottom, layout.paddedWidth, layout.paddedHeight - contentBottom))
                        .setTo(fallbackScalar);
                paddedRgb(cv::Rect(contentLeft, contentBottom, layout.resizedWidth, layout.paddedHeight - contentBottom))
                        .setTo(toScalar(edgeColors.bottom));
            }
            if (contentLeft > 0) {
                paddedRgb(cv::Rect(0, contentTop, contentLeft, layout.resizedHeight))
                        .setTo(toScalar(edgeColors.left));
            }
            if (contentRight < layout.paddedWidth) {
                paddedRgb(cv::Rect(contentRight, contentTop, layout.paddedWidth - contentRight, layout.resizedHeight))
                        .setTo(toScalar(edgeColors.right));
            }
        }
    };

} // namespace smartautoclicker

#endif // MACRION_OCR_MEMORY_POLICY_HPP
