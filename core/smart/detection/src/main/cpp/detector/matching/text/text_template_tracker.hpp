/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_TEXT_TEMPLATE_TRACKER_HPP
#define MACRION_TEXT_TEMPLATE_TRACKER_HPP

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <list>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <string>
#include <vector>

namespace smartautoclicker {

    /**
     * Configuration for the experimental, default-off text-to-template tracker.
     *
     * This path is explicitly approximate (not exact DBNet/SVTR equivalence):
     * it harvests compact stroke-weighted signed-gradient patches from high-confidence
     * neural OCR teacher hits and uses localized normalized gradient correlation with
     * independent anti-distractor gates to accelerate repeated checks of the same
     * configured text condition. Any miss, uncertainty, or periodic revalidation check
     * falls back immediately to full DBNet/SVTR OCR.
     */
    struct TextTemplateTrackerConfig {
        bool enabled = false;

        // Teacher promotion gates (must be satisfied by real DBNet/SVTR OCR).
        float minPromoteMatchScore = 99.0f;       // Match score [0..100]
        float minPromoteRecConfidence = 0.90f;    // SVTR mean token probability [0..1]
        int minPatchWidth = 12;
        int minPatchHeight = 8;
        int maxPatchWidth = 512;
        int maxPatchHeight = 128;

        // Template normalization (keeps standard UI labels at 1:1 crisp stroke resolution
        // while compacting oversized banners).
        int maxTemplateHeight = 48;
        int maxTemplateWidth = 384;
        size_t maxSearchStrokePoints = 160;
        size_t maxVerifyStrokePoints = 512;
        float strokeThresholdRel = 0.22f;         // Relative to 95th-percentile gradient magnitude
        float strokeThresholdMin = 12.0f;         // Absolute Sobel gradient floor (8-bit gray scale)

        // Independent runtime match confidence gates.
        float minGlobalScore = 0.78f;             // Signed normalized gradient correlation (same polarity)
        float minPolarityFlipScore = 0.85f;       // Higher bar if foreground/background polarity inverted
        float minStripScore = 0.65f;              // Worst active horizontal strip correlation
        float minOrientationAgree = 0.66f;        // Fraction of strong stroke pixels agreeing in angle (cos > 0.35)
        float minEnergyRatio = 0.20f;             // Target stroke gradient energy vs template energy
        float minPeakMargin = 0.10f;              // Margin over best spatially separated distractor peak
        float minStrokePixelFraction = 0.04f;     // Reject empty/flat patches

        // Localized search & optional small scale tolerance.
        int minSearchPad = 8;
        int maxSearchPad = 24;
        bool enableScaleFallback = true;
        float scaleStep = 0.10f;                  // Checks 0.90x and 1.10x only when 1.0x fails

        // Periodic baseline revalidation & cache safety bounds.
        uint32_t revalidateIntervalChecks = 25;   // Force full OCR after N consecutive template hits
        uint32_t maxAgeMs = 5000;                 // 0 disables wall-clock age cap
        size_t maxEntries = 16;
        size_t maxTotalBytes = 2u * 1024u * 1024u; // 2 MiB hard cap
    };

    enum class TextTemplateRejectReason : uint8_t {
        NONE = 0,
        DISABLED,
        NO_ENTRY,
        REVALIDATION_DUE,
        INVALID_WINDOW,
        LOW_GLOBAL_SCORE,
        LOW_ENERGY,
        LOW_PEAK_MARGIN,
        LOW_STRIP_SCORE,
        LOW_ORIENTATION_AGREE,
    };

    struct TextTemplateTrackerStats {
        uint64_t attempts = 0;
        uint64_t hits = 0;
        uint64_t scaleHits = 0;
        uint64_t polarityFlipHits = 0;
        uint64_t fallbacksNoEntry = 0;
        uint64_t fallbacksRevalidation = 0;
        uint64_t fallbacksLowScore = 0;
        uint64_t fallbacksGate = 0;
        uint64_t promotions = 0;
        uint64_t promotionsRejected = 0;
        uint64_t evictionsDisagreement = 0;
        uint64_t evictionsCapacity = 0;

        void reset() { *this = TextTemplateTrackerStats{}; }
    };

    struct TextTemplateMatchOutcome {
        bool matched = false;
        cv::Rect matchedBoxInRoi;      // Relative to detectionArea
        float confidenceScore = 0.0f;  // [0..100], mapped from correlation score
        float globalCorrelation = 0.0f;
        float minStripCorrelation = 0.0f;
        float orientationAgreement = 0.0f;
        float peakMargin = 0.0f;
        float scale = 1.0f;
        bool polarityFlipped = false;
        std::string teacherText;
        TextTemplateRejectReason rejectReason = TextTemplateRejectReason::NONE;
    };

    /**
     * Bounded, in-memory, privacy-preserving cache of stroke-weighted signed-gradient
     * templates harvested from high-confidence DBNet/SVTR detections.
     *
     * No images, strings, or templates are ever written to disk or logged.
     */
    class TextTemplateTracker {
    public:
        struct CacheKey {
            std::string conditionText;
            std::string recognitionModelId;
            cv::Rect detectionArea;
            int threshold = 0;

            bool operator==(const CacheKey& other) const {
                return threshold == other.threshold
                        && detectionArea == other.detectionArea
                        && recognitionModelId == other.recognitionModelId
                        && conditionText == other.conditionText;
            }
        };

        struct StripRange {
            int xStart = 0;
            int xEnd = 0;
            double templateEnergy = 0.0;
        };

        struct StrokeSample {
            int16_t x = 0;
            int16_t y = 0;
            float gx = 0.0f;
            float gy = 0.0f;
            float mag2 = 0.0f;
        };

        struct Entry {
            CacheKey key;
            cv::Rect lastBoxInRoi;     // Tight box relative to detectionArea
            int origWidth = 0;
            int origHeight = 0;
            int tplWidth = 0;
            int tplHeight = 0;
            float tplScale = 1.0f;     // tplSize / origSize

            std::vector<StrokeSample> searchSamples;  // Compact evenly-spaced sample for fast coarse-to-fine search
            std::vector<StrokeSample> verifySamples;  // Full/dense stroke set for independent gate verification
            std::vector<std::vector<StrokeSample>> stripSamples; // Per-strip stroke sets for anti-distractor gate
            std::vector<StripRange> activeStrips;

            double searchEnergy = 0.0;
            double verifyEnergy = 0.0;
            double templateEnergy = 0.0;
            float templateMeanGradMag = 0.0f;
            size_t byteSize = 0;

            uint32_t hitsSinceRevalidate = 0;
            uint64_t createdAtMs = 0;
            uint64_t lastValidatedAtMs = 0;
            std::string teacherText;
        };

    private:
        TextTemplateTrackerConfig config;
        TextTemplateTrackerStats stats;
        std::list<Entry> lru;
        size_t totalBytes = 0;

        static uint64_t defaultNowMs() {
            using namespace std::chrono;
            return static_cast<uint64_t>(
                    duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
        }

        static size_t estimateEntryBytes(const Entry& e) {
            size_t bytes = sizeof(Entry);
            bytes += e.key.conditionText.capacity() + e.key.recognitionModelId.capacity();
            bytes += e.teacherText.capacity();
            bytes += e.searchSamples.capacity() * sizeof(StrokeSample);
            bytes += e.verifySamples.capacity() * sizeof(StrokeSample);
            bytes += e.stripSamples.capacity() * sizeof(std::vector<StrokeSample>);
            for (const auto& s : e.stripSamples) {
                bytes += s.capacity() * sizeof(StrokeSample);
            }
            bytes += e.activeStrips.capacity() * sizeof(StripRange);
            return bytes;
        }

        void eraseIt(std::list<Entry>::iterator it) {
            if (it->byteSize <= totalBytes) {
                totalBytes -= it->byteSize;
            } else {
                totalBytes = 0;
            }
            lru.erase(it);
        }

        std::list<Entry>::iterator findEntry(const CacheKey& key) {
            for (auto it = lru.begin(); it != lru.end(); ++it) {
                if (it->key == key) return it;
            }
            return lru.end();
        }

        void evictForBudget(size_t incomingBytes) {
            while (!lru.empty() && (lru.size() >= config.maxEntries || totalBytes + incomingBytes > config.maxTotalBytes)) {
                auto backIt = std::prev(lru.end());
                eraseIt(backIt);
                ++stats.evictionsCapacity;
            }
        }

        static void computeGray(const cv::Mat& imageCrop, cv::Mat& grayOut) {
            if (imageCrop.channels() == 1) {
                grayOut = imageCrop;
            } else if (imageCrop.channels() == 3) {
                cv::cvtColor(imageCrop, grayOut, cv::COLOR_RGB2GRAY);
            } else if (imageCrop.channels() == 4) {
                cv::cvtColor(imageCrop, grayOut, cv::COLOR_RGBA2GRAY);
            } else {
                grayOut.release();
            }
        }

        static void computeSobelGrad(const cv::Mat& gray, cv::Mat& gx, cv::Mat& gy) {
            cv::Sobel(gray, gx, CV_32F, 1, 0, 3);
            cv::Sobel(gray, gy, CV_32F, 0, 1, 3);
        }

        static float percentileOfNonZero(const cv::Mat& mag, float percentile) {
            std::vector<float> vals;
            vals.reserve(mag.total() / 2 + 1);
            for (int y = 0; y < mag.rows; ++y) {
                const float* row = mag.ptr<float>(y);
                for (int x = 0; x < mag.cols; ++x) {
                    if (row[x] > 1.0f) vals.push_back(row[x]);
                }
            }
            if (vals.empty()) return 0.0f;
            const size_t idx = std::min(
                    vals.size() - 1,
                    static_cast<size_t>(std::floor(percentile * static_cast<float>(vals.size() - 1))));
            std::nth_element(vals.begin(), vals.begin() + static_cast<ptrdiff_t>(idx), vals.end());
            return vals[idx];
        }

        bool buildEntryFromCrop(
                const CacheKey& key,
                const cv::Mat& rgbRoi,
                const cv::Rect& boxInRoi,
                const std::string& teacherText,
                uint64_t nowMs,
                Entry& out) const
        {
            const cv::Rect roiBounds(0, 0, rgbRoi.cols, rgbRoi.rows);
            const cv::Rect clamped = boxInRoi & roiBounds;
            if (clamped.width < config.minPatchWidth || clamped.height < config.minPatchHeight ||
                    clamped.width > config.maxPatchWidth || clamped.height > config.maxPatchHeight) {
                return false;
            }

            cv::Mat grayPatch;
            computeGray(rgbRoi(clamped), grayPatch);
            if (grayPatch.empty()) return false;

            float tplScale = 1.0f;
            cv::Mat scaledGray = grayPatch;
            const float scaleByH = (grayPatch.rows > config.maxTemplateHeight)
                    ? static_cast<float>(config.maxTemplateHeight) / static_cast<float>(grayPatch.rows)
                    : 1.0f;
            const float scaleByW = (grayPatch.cols > config.maxTemplateWidth)
                    ? static_cast<float>(config.maxTemplateWidth) / static_cast<float>(grayPatch.cols)
                    : 1.0f;
            const float desiredScale = std::min(scaleByH, scaleByW);
            if (desiredScale < 0.999f) {
                const int newW = std::max(config.minPatchWidth, static_cast<int>(std::round(grayPatch.cols * desiredScale)));
                const int newH = std::max(config.minPatchHeight, static_cast<int>(std::round(grayPatch.rows * desiredScale)));
                cv::resize(grayPatch, scaledGray, cv::Size(newW, newH), 0, 0, cv::INTER_AREA);
                tplScale = static_cast<float>(scaledGray.rows) / static_cast<float>(grayPatch.rows);
            }

            // Slight Gaussian pre-smoothing suppresses single-pixel animation noise while keeping glyph edges crisp.
            cv::Mat smoothed;
            cv::GaussianBlur(scaledGray, smoothed, cv::Size(3, 3), 0.7);

            cv::Mat gx, gy;
            computeSobelGrad(smoothed, gx, gy);

            cv::Mat mag;
            cv::magnitude(gx, gy, mag);
            const float p95 = percentileOfNonZero(mag, 0.95f);
            const float magThreshold = std::max(config.strokeThresholdMin, p95 * config.strokeThresholdRel);

            std::vector<StrokeSample> allStrokes;
            allStrokes.reserve(gx.total() / 3 + 1);

            double energy = 0.0;
            double magSum = 0.0;
            for (int y = 0; y < gx.rows; ++y) {
                const float* gxRow = gx.ptr<float>(y);
                const float* gyRow = gy.ptr<float>(y);
                const float* mRow = mag.ptr<float>(y);
                for (int x = 0; x < gx.cols; ++x) {
                    const float m = mRow[x];
                    if (m < magThreshold) continue;
                    const float tx = gxRow[x];
                    const float ty = gyRow[x];
                    const float m2 = tx * tx + ty * ty;
                    allStrokes.push_back(StrokeSample{static_cast<int16_t>(x), static_cast<int16_t>(y), tx, ty, m2});
                    energy += static_cast<double>(m2);
                    magSum += m;
                }
            }

            const float strokeFrac = static_cast<float>(allStrokes.size()) / static_cast<float>(std::max<size_t>(1, gx.total()));
            if (allStrokes.size() < 16 || strokeFrac < config.minStrokePixelFraction || energy < 1.0) {
                return false;
            }

            auto subsampleEven = [](const std::vector<StrokeSample>& src, size_t maxCount, std::vector<StrokeSample>& dst, double& outEnergy) {
                dst.clear();
                outEnergy = 0.0;
                if (src.empty()) return;
                if (src.size() <= maxCount) {
                    dst = src;
                    for (const auto& s : dst) outEnergy += static_cast<double>(s.mag2);
                    return;
                }
                dst.reserve(maxCount);
                const double step = static_cast<double>(src.size()) / static_cast<double>(maxCount);
                for (size_t i = 0; i < maxCount; ++i) {
                    const size_t idx = std::min(src.size() - 1, static_cast<size_t>(i * step));
                    dst.push_back(src[idx]);
                    outEnergy += static_cast<double>(src[idx].mag2);
                }
            };

            std::vector<StrokeSample> searchSamples;
            std::vector<StrokeSample> verifySamples;
            double searchEnergy = 0.0;
            double verifyEnergy = 0.0;
            subsampleEven(allStrokes, config.maxSearchStrokePoints, searchSamples, searchEnergy);
            subsampleEven(allStrokes, config.maxVerifyStrokePoints, verifySamples, verifyEnergy);
            if (searchSamples.empty() || verifySamples.empty() || searchEnergy < 1.0 || verifyEnergy < 1.0) {
                return false;
            }

            // Build horizontal strip ranges for independent per-segment verification
            // (defeats single-character substitutions like START vs STAGE, CLAIM vs CLIMB).
            const int targetStrips = std::clamp(gx.cols / 22, 3, 6);
            std::vector<StripRange> strips;
            std::vector<std::vector<StrokeSample>> stripSamples;
            strips.reserve(static_cast<size_t>(targetStrips));
            stripSamples.reserve(static_cast<size_t>(targetStrips));
            for (int s = 0; s < targetStrips; ++s) {
                const int x0 = (s * gx.cols) / targetStrips;
                const int x1 = ((s + 1) * gx.cols) / targetStrips;
                if (x1 <= x0) continue;
                std::vector<StrokeSample> bucket;
                double sEnergy = 0.0;
                for (const auto& pt : allStrokes) {
                    if (pt.x >= x0 && pt.x < x1) {
                        bucket.push_back(pt);
                        sEnergy += static_cast<double>(pt.mag2);
                    }
                }
                if (sEnergy > energy * 0.06 && bucket.size() >= 4) {
                    std::vector<StrokeSample> compactBucket;
                    double compactEnergy = 0.0;
                    subsampleEven(bucket, 96, compactBucket, compactEnergy);
                    if (compactEnergy > 1.0) {
                        strips.push_back(StripRange{x0, x1, compactEnergy});
                        stripSamples.push_back(std::move(compactBucket));
                    }
                }
            }
            if (strips.empty()) return false;

            out.key = key;
            out.lastBoxInRoi = clamped;
            out.origWidth = clamped.width;
            out.origHeight = clamped.height;
            out.tplWidth = gx.cols;
            out.tplHeight = gx.rows;
            out.tplScale = tplScale;
            out.searchSamples = std::move(searchSamples);
            out.verifySamples = std::move(verifySamples);
            out.stripSamples = std::move(stripSamples);
            out.activeStrips = std::move(strips);
            out.searchEnergy = searchEnergy;
            out.verifyEnergy = verifyEnergy;
            out.templateEnergy = energy;
            out.templateMeanGradMag = static_cast<float>(magSum / static_cast<double>(allStrokes.size()));
            out.hitsSinceRevalidate = 0;
            out.createdAtMs = nowMs;
            out.lastValidatedAtMs = nowMs;
            out.teacherText = teacherText;
            out.byteSize = estimateEntryBytes(out);
            return true;
        }

        TextTemplateMatchOutcome evaluateAtScale(
                const Entry& entry,
                const cv::Mat& rgbRoi,
                float scaleFactor) const
        {
            TextTemplateMatchOutcome outcome;
            const int expectedW = std::max(entry.tplWidth, static_cast<int>(std::round(entry.origWidth * scaleFactor)));
            const int expectedH = std::max(entry.tplHeight, static_cast<int>(std::round(entry.origHeight * scaleFactor)));
            const int pad = std::clamp(entry.origHeight / 3, config.minSearchPad, config.maxSearchPad);

            const int centerX = entry.lastBoxInRoi.x + entry.lastBoxInRoi.width / 2;
            const int centerY = entry.lastBoxInRoi.y + entry.lastBoxInRoi.height / 2;
            const cv::Rect rawWin(
                    centerX - expectedW / 2 - pad,
                    centerY - expectedH / 2 - pad,
                    expectedW + 2 * pad,
                    expectedH + 2 * pad);
            const cv::Rect win = rawWin & cv::Rect(0, 0, rgbRoi.cols, rgbRoi.rows);
            if (win.width < expectedW || win.height < expectedH) {
                outcome.rejectReason = TextTemplateRejectReason::INVALID_WINDOW;
                return outcome;
            }

            cv::Mat winGray;
            computeGray(rgbRoi(win), winGray);

            // Resize search window to template coordinate scale (only a tiny localized patch).
            const float effScale = entry.tplScale / scaleFactor;
            cv::Mat scaledWinGray = winGray;
            if (std::abs(effScale - 1.0f) > 1e-3f) {
                const int sw = std::max(entry.tplWidth, static_cast<int>(std::round(win.width * effScale)));
                const int sh = std::max(entry.tplHeight, static_cast<int>(std::round(win.height * effScale)));
                const int interp = (effScale < 1.0f) ? cv::INTER_AREA : cv::INTER_LINEAR;
                cv::resize(winGray, scaledWinGray, cv::Size(sw, sh), 0, 0, interp);
            }
            if (scaledWinGray.cols < entry.tplWidth || scaledWinGray.rows < entry.tplHeight) {
                outcome.rejectReason = TextTemplateRejectReason::INVALID_WINDOW;
                return outcome;
            }

            cv::Mat smoothed;
            cv::GaussianBlur(scaledWinGray, smoothed, cv::Size(3, 3), 0.7);
            cv::Mat ix, iy;
            computeSobelGrad(smoothed, ix, iy);

            const int tw = entry.tplWidth;
            const int th = entry.tplHeight;
            const int maxX = scaledWinGray.cols - tw;
            const int maxY = scaledWinGray.rows - th;
            const int mapW = maxX + 1;
            const int mapH = maxY + 1;

            // Fast sparse masked signed-gradient correlation (avoids dense matchTemplate & CV_64F integral).
            const double searchTplNorm = std::sqrt(entry.searchEnergy);
            const double minSearchEnergy = entry.searchEnergy * config.minEnergyRatio * 0.5;
            auto scoreSparseAt = [&](int ox, int oy, const std::vector<StrokeSample>& samples, double tplNorm, double minE, float& outSigned) -> bool {
                double dot = 0.0;
                double tEnergy = 0.0;
                for (const auto& s : samples) {
                    const float gx = ix.ptr<float>(oy + s.y)[ox + s.x];
                    const float gy = iy.ptr<float>(oy + s.y)[ox + s.x];
                    dot += static_cast<double>(s.gx) * gx + static_cast<double>(s.gy) * gy;
                    tEnergy += static_cast<double>(gx) * gx + static_cast<double>(gy) * gy;
                }
                if (tEnergy < minE) {
                    outSigned = 0.0f;
                    return false;
                }
                outSigned = static_cast<float>(dot / (tplNorm * std::sqrt(std::max(1.0, tEnergy))));
                return true;
            };

            // Stage A: coarse grid search (stride 2) to quickly locate candidate peak & distractor peak.
            constexpr int kCoarseStride = 2;
            const int exclX = std::max(4, tw / 6);
            const int exclY = std::max(3, th / 3);
            float bestAbs = -1.0f;
            cv::Point bestPt(0, 0);
            struct CoarsePeak { int x; int y; float absScore; };
            std::vector<CoarsePeak> coarsePeaks;
            coarsePeaks.reserve(((mapW + 1) / kCoarseStride) * ((mapH + 1) / kCoarseStride) + 1);

            for (int y = 0; y <= maxY; y += kCoarseStride) {
                for (int x = 0; x <= maxX; x += kCoarseStride) {
                    float s = 0.0f;
                    if (!scoreSparseAt(x, y, entry.searchSamples, searchTplNorm, minSearchEnergy, s)) continue;
                    const float a = std::abs(s);
                    coarsePeaks.push_back(CoarsePeak{x, y, a});
                    if (a > bestAbs) {
                        bestAbs = a;
                        bestPt = cv::Point(x, y);
                    }
                }
            }
            if (bestAbs < 0.0f) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_ENERGY;
                return outcome;
            }

            // Stage B: refine exact 1px peak in [-1..+1] neighborhood around coarse best.
            const int rx0 = std::max(0, bestPt.x - 1);
            const int rx1 = std::min(maxX, bestPt.x + 1);
            const int ry0 = std::max(0, bestPt.y - 1);
            const int ry1 = std::min(maxY, bestPt.y + 1);
            for (int y = ry0; y <= ry1; ++y) {
                for (int x = rx0; x <= rx1; ++x) {
                    float s = 0.0f;
                    if (!scoreSparseAt(x, y, entry.searchSamples, searchTplNorm, minSearchEnergy, s)) continue;
                    const float a = std::abs(s);
                    if (a > bestAbs) {
                        bestAbs = a;
                        bestPt = cv::Point(x, y);
                    }
                }
            }

            const int bx = bestPt.x;
            const int by = bestPt.y;

            // Gate 1: Full/dense verify-set masked normalized signed gradient correlation.
            const double verifyTplNorm = std::sqrt(entry.verifyEnergy);
            const double minVerifyEnergy = entry.verifyEnergy * config.minEnergyRatio;
            float maskedSigned = 0.0f;
            if (!scoreSparseAt(bx, by, entry.verifySamples, verifyTplNorm, minVerifyEnergy, maskedSigned)) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_ENERGY;
                return outcome;
            }

            const bool flipped = (maskedSigned < 0.0f);
            const float polarity = flipped ? -1.0f : 1.0f;
            const float maskedAbs = std::abs(maskedSigned);

            const float requiredGlobal = flipped ? config.minPolarityFlipScore : config.minGlobalScore;
            outcome.globalCorrelation = maskedAbs;
            outcome.polarityFlipped = flipped;
            outcome.scale = scaleFactor;

            if (maskedAbs < requiredGlobal) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_GLOBAL_SCORE;
                return outcome;
            }

            // Gate 2: Spatially separated peak margin (rejects ambiguous repeated labels in local window).
            float secondBest = 0.0f;
            for (const auto& cp : coarsePeaks) {
                if (std::abs(cp.x - bx) <= exclX && std::abs(cp.y - by) <= exclY) continue;
                if (cp.absScore > secondBest) secondBest = cp.absScore;
            }
            const float peakMargin = bestAbs - secondBest;
            outcome.peakMargin = peakMargin;
            if (peakMargin < config.minPeakMargin) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_PEAK_MARGIN;
                return outcome;
            }

            // Gate 3: Independent horizontal strip minimum signed correlation (same global polarity).
            float minStrip = 1.0f;
            for (size_t sIdx = 0; sIdx < entry.activeStrips.size(); ++sIdx) {
                const auto& strip = entry.activeStrips[sIdx];
                const auto& samples = entry.stripSamples[sIdx];
                double sDot = 0.0;
                double sTargetEnergy = 0.0;
                for (const auto& s : samples) {
                    const float gx = ix.ptr<float>(by + s.y)[bx + s.x];
                    const float gy = iy.ptr<float>(by + s.y)[bx + s.x];
                    sDot += static_cast<double>(s.gx) * gx + static_cast<double>(s.gy) * gy;
                    sTargetEnergy += static_cast<double>(gx) * gx + static_cast<double>(gy) * gy;
                }
                const double sDenom = std::sqrt(strip.templateEnergy * std::max(1.0, sTargetEnergy));
                const float sCorr = polarity * static_cast<float>(sDot / sDenom);
                if (sCorr < minStrip) minStrip = sCorr;
            }
            outcome.minStripCorrelation = minStrip;
            if (minStrip < config.minStripScore) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_STRIP_SCORE;
                return outcome;
            }

            // Gate 4: Stroke-pixel gradient orientation agreement fraction.
            size_t agreeCount = 0;
            for (const auto& s : entry.verifySamples) {
                const float gx = ix.ptr<float>(by + s.y)[bx + s.x];
                const float gy = iy.ptr<float>(by + s.y)[bx + s.x];
                const float gMag2 = gx * gx + gy * gy;
                if (gMag2 < 16.0f) continue;
                const float cosAngle = polarity * (s.gx * gx + s.gy * gy) / std::sqrt(s.mag2 * gMag2);
                if (cosAngle > 0.35f) ++agreeCount;
            }
            const float agreeFrac = static_cast<float>(agreeCount) / static_cast<float>(entry.verifySamples.size());
            outcome.orientationAgreement = agreeFrac;
            if (agreeFrac < config.minOrientationAgree) {
                outcome.rejectReason = TextTemplateRejectReason::LOW_ORIENTATION_AGREE;
                return outcome;
            }

            // Map matched coordinates back to detectionArea space.
            const float invScaleX = static_cast<float>(win.width) / static_cast<float>(scaledWinGray.cols);
            const float invScaleY = static_cast<float>(win.height) / static_cast<float>(scaledWinGray.rows);
            const int matchedX = win.x + static_cast<int>(std::round(bx * invScaleX));
            const int matchedY = win.y + static_cast<int>(std::round(by * invScaleY));
            const int matchedW = std::min(rgbRoi.cols - matchedX, static_cast<int>(std::round(tw * invScaleX)));
            const int matchedH = std::min(rgbRoi.rows - matchedY, static_cast<int>(std::round(th * invScaleY)));
            const cv::Rect box = cv::Rect(matchedX, matchedY, matchedW, matchedH) & cv::Rect(0, 0, rgbRoi.cols, rgbRoi.rows);
            if (box.width <= 0 || box.height <= 0) {
                outcome.rejectReason = TextTemplateRejectReason::INVALID_WINDOW;
                return outcome;
            }

            outcome.matched = true;
            outcome.matchedBoxInRoi = box;
            // Conservative confidence mapping into [0..100] anchored to the worst gate.
            const float composite = std::min(maskedAbs, 0.5f * maskedAbs + 0.5f * std::max(0.0f, minStrip));
            outcome.confidenceScore = std::clamp(composite * 100.0f, 0.0f, 100.0f);
            outcome.rejectReason = TextTemplateRejectReason::NONE;
            return outcome;
        }

    public:
        void setConfig(const TextTemplateTrackerConfig& newConfig) {
            config = newConfig;
            if (!config.enabled) {
                clear();
            }
        }

        [[nodiscard]] const TextTemplateTrackerConfig& getConfig() const { return config; }
        [[nodiscard]] bool isEnabled() const { return config.enabled; }
        [[nodiscard]] const TextTemplateTrackerStats& getStats() const { return stats; }
        void resetStats() { stats.reset(); }

        [[nodiscard]] size_t size() const { return lru.size(); }
        [[nodiscard]] size_t currentBytes() const { return totalBytes; }

        void clear() {
            lru.clear();
            totalBytes = 0;
        }

        TextTemplateMatchOutcome tryMatch(
                const CacheKey& key,
                const cv::Mat& rgbRoi,
                uint64_t nowMs = 0)
        {
            TextTemplateMatchOutcome outcome;
            if (!config.enabled) {
                outcome.rejectReason = TextTemplateRejectReason::DISABLED;
                return outcome;
            }
            if (nowMs == 0) nowMs = defaultNowMs();
            ++stats.attempts;

            auto it = findEntry(key);
            if (it == lru.end()) {
                ++stats.fallbacksNoEntry;
                outcome.rejectReason = TextTemplateRejectReason::NO_ENTRY;
                return outcome;
            }

            // Periodic baseline revalidation (check count or wall-clock age).
            const bool countDue = (config.revalidateIntervalChecks > 0)
                    && (it->hitsSinceRevalidate >= config.revalidateIntervalChecks);
            const bool ageDue = (config.maxAgeMs > 0)
                    && (nowMs >= it->lastValidatedAtMs)
                    && ((nowMs - it->lastValidatedAtMs) >= config.maxAgeMs);
            if (countDue || ageDue) {
                ++stats.fallbacksRevalidation;
                outcome.rejectReason = TextTemplateRejectReason::REVALIDATION_DUE;
                return outcome;
            }

            // Touch LRU.
            lru.splice(lru.begin(), lru, it);

            // Stage 1: native scale (1.0x).
            outcome = evaluateAtScale(*it, rgbRoi, 1.0f);

            // Stage 2: optional small scale fallback (only on miss, with identical strict gates).
            if (!outcome.matched && config.enableScaleFallback && config.scaleStep > 0.0f) {
                for (float s : {1.0f - config.scaleStep, 1.0f + config.scaleStep}) {
                    if (s <= 0.5f || s >= 2.0f) continue;
                    auto scaledOutcome = evaluateAtScale(*it, rgbRoi, s);
                    if (scaledOutcome.matched && static_cast<int>(scaledOutcome.confidenceScore) >= key.threshold) {
                        outcome = scaledOutcome;
                        break;
                    }
                }
            }

            if (outcome.matched && static_cast<int>(outcome.confidenceScore) >= key.threshold) {
                ++stats.hits;
                if (outcome.polarityFlipped) ++stats.polarityFlipHits;
                if (std::abs(outcome.scale - 1.0f) > 1e-3f) ++stats.scaleHits;
                outcome.teacherText = it->teacherText;
                it->lastBoxInRoi = outcome.matchedBoxInRoi;
                ++it->hitsSinceRevalidate;
            } else {
                if (outcome.matched) {
                    // Below caller's threshold: do not commit hit state or anchor drift.
                    outcome.matched = false;
                    outcome.rejectReason = TextTemplateRejectReason::LOW_GLOBAL_SCORE;
                }
                if (outcome.rejectReason == TextTemplateRejectReason::LOW_GLOBAL_SCORE
                        || outcome.rejectReason == TextTemplateRejectReason::INVALID_WINDOW) {
                    ++stats.fallbacksLowScore;
                } else {
                    ++stats.fallbacksGate;
                }
            }
            return outcome;
        }

        /**
         * Updates the cache after a real DBNet/SVTR teacher evaluation.
         * Promotes on high-confidence exact/near-exact hits; immediately evicts on disagreement.
         */
        void observeTeacherResult(
                const CacheKey& key,
                const cv::Mat& rgbRoi,
                bool detected,
                float matchScore,
                float recognitionConfidence,
                const cv::Rect& boxInRoi,
                const std::string& teacherText,
                bool hasAmbiguousDuplicate,
                uint64_t nowMs = 0)
        {
            if (!config.enabled) return;
            if (nowMs == 0) nowMs = defaultNowMs();

            auto existing = findEntry(key);
            if (!detected) {
                if (existing != lru.end()) {
                    eraseIt(existing);
                    ++stats.evictionsDisagreement;
                }
                return;
            }

            // Require strict teacher quality to promote or refresh a template.
            if (hasAmbiguousDuplicate
                    || matchScore < config.minPromoteMatchScore
                    || recognitionConfidence < config.minPromoteRecConfidence) {
                ++stats.promotionsRejected;
                if (existing != lru.end()) {
                    // Teacher is no longer high-confidence on this label; evict stale template.
                    eraseIt(existing);
                    ++stats.evictionsDisagreement;
                }
                return;
            }

            Entry built;
            if (!buildEntryFromCrop(key, rgbRoi, boxInRoi, teacherText, nowMs, built)) {
                ++stats.promotionsRejected;
                if (existing != lru.end()) {
                    eraseIt(existing);
                    ++stats.evictionsDisagreement;
                }
                return;
            }

            if (existing != lru.end()) {
                eraseIt(existing);
            }
            if (config.maxEntries == 0 || built.byteSize > config.maxTotalBytes) {
                ++stats.promotionsRejected;
                return;
            }
            evictForBudget(built.byteSize);
            totalBytes += built.byteSize;
            lru.push_front(std::move(built));
            ++stats.promotions;
        }
    };

} // namespace smartautoclicker

#endif // MACRION_TEXT_TEMPLATE_TRACKER_HPP
