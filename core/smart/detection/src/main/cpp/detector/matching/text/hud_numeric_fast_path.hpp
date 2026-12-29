/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_HUD_NUMERIC_FAST_PATH_HPP
#define MACRION_HUD_NUMERIC_FAST_PATH_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <string>
#include <string_view>
#include <vector>

#include "ocr_number_parser.hpp"

namespace smartautoclicker {

    enum class HudFastPathReason {
        OK = 0,
        INVALID_INPUT,
        ROI_OUT_OF_BOUNDS,
        LOW_CONTRAST_OR_BLANK,
        TOO_DENSE_OR_NOISY,
        MULTI_LINE_DETECTED,
        EMPTY_BANK,
        SEGMENT_COUNT_MISMATCH,
        GLYPH_LOW_CONFIDENCE,
        GLYPH_AMBIGUOUS_MARGIN,
        NUMBER_PARSE_REJECTED,
    };

    struct HudBox {
        int x = 0;
        int y = 0;
        int width = 0;
        int height = 0;
    };

    struct HudLineCropResult {
        bool eligible = false;
        HudFastPathReason reason = HudFastPathReason::INVALID_INPUT;
        HudBox tightBox;
        uint8_t bgLuma = 0;
        uint8_t threshold = 0;
        double activeFraction = 0.0;
        int bandCount = 0;
    };

    /**
     * Normalized 16x24 1-bit glyph signature (384 bits = 6 x uint64_t).
     * Allows O(1) bit-parallel Hamming comparison via popcount(a ^ b).
     */
    struct HudGlyphSignature {
        static constexpr int kW = 16;
        static constexpr int kH = 24;
        static constexpr size_t kWords = 6;

        char ch = '\0';
        float aspect = 1.0f; // width / height before normalization
        std::array<uint64_t, kWords> bits{};
    };

    inline int hudGlyphHammingDistance(const HudGlyphSignature& a, const HudGlyphSignature& b) {
        int dist = 0;
        for (size_t i = 0; i < HudGlyphSignature::kWords; ++i) {
            dist += __builtin_popcountll(a.bits[i] ^ b.bits[i]);
        }
        return dist;
    }

    inline uint8_t hudRgbToLuma(uint8_t r, uint8_t g, uint8_t b) {
        return static_cast<uint8_t>((77u * r + 150u * g + 29u * b + 128u) >> 8);
    }

    /**
     * Tier A (Detector-Free Tight HUD Line Finder):
     * Isolates a single horizontal HUD text/number band directly from RGBA pixels without running
     * Paddle DBNet. Bails out conservatively on multi-line crops, blank/noisy ROIs, or oversized ROIs.
     */
    inline HudLineCropResult findHudSingleLineCrop(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int width,
            int height,
            std::vector<uint8_t>* outBinaryMask = nullptr
    ) {
        HudLineCropResult res;
        if (!rgbaData || width <= 0 || height <= 0 || rgbaRowStrideBytes < static_cast<size_t>(width) * 4u) {
            res.reason = HudFastPathReason::INVALID_INPUT;
            return res;
        }
        if (width < 16 || width > 960 || height < 14 || height > 160 || height > width) {
            res.reason = HudFastPathReason::ROI_OUT_OF_BOUNDS;
            return res;
        }

        const size_t totalPixels = static_cast<size_t>(width) * static_cast<size_t>(height);
        std::vector<uint8_t> gray(totalPixels);
        for (int y = 0; y < height; ++y) {
            const uint8_t* row = rgbaData + static_cast<size_t>(y) * rgbaRowStrideBytes;
            uint8_t* dst = gray.data() + static_cast<size_t>(y) * static_cast<size_t>(width);
            for (int x = 0; x < width; ++x) {
                const uint8_t* p = row + static_cast<size_t>(x) * 4u;
                dst[x] = hudRgbToLuma(p[0], p[1], p[2]);
            }
        }

        // Estimate background luminance from border pixels (top/bottom rows + left/right columns).
        std::vector<uint8_t> border;
        border.reserve(static_cast<size_t>(2 * width + 2 * height));
        for (int x = 0; x < width; ++x) {
            border.push_back(gray[static_cast<size_t>(x)]);
            border.push_back(gray[static_cast<size_t>(height - 1) * static_cast<size_t>(width) + static_cast<size_t>(x)]);
        }
        for (int y = 1; y < height - 1; ++y) {
            border.push_back(gray[static_cast<size_t>(y) * static_cast<size_t>(width)]);
            border.push_back(gray[static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(width - 1)]);
        }
        std::nth_element(border.begin(), border.begin() + border.size() / 2, border.end());
        const uint8_t bgLuma = border[border.size() / 2];
        res.bgLuma = bgLuma;

        // Compute adaptive foreground deviation threshold.
        double sumSq = 0.0;
        for (uint8_t g : gray) {
            const double d = static_cast<double>(static_cast<int>(g) - static_cast<int>(bgLuma));
            sumSq += d * d;
        }
        const double stddev = std::sqrt(sumSq / static_cast<double>(totalPixels));
        const int thr = std::clamp(static_cast<int>(std::lround(stddev * 1.15)), 24, 96);
        res.threshold = static_cast<uint8_t>(thr);

        std::vector<uint8_t> localMask;
        std::vector<uint8_t>& mask = outBinaryMask ? *outBinaryMask : localMask;
        mask.assign(totalPixels, 0u);

        std::vector<int> rowCounts(static_cast<size_t>(height), 0);
        int minX = width, maxX = -1, minY = height, maxY = -1;
        size_t activeCount = 0;

        for (int y = 0; y < height; ++y) {
            const uint8_t* gRow = gray.data() + static_cast<size_t>(y) * static_cast<size_t>(width);
            uint8_t* mRow = mask.data() + static_cast<size_t>(y) * static_cast<size_t>(width);
            int rc = 0;
            for (int x = 0; x < width; ++x) {
                if (std::abs(static_cast<int>(gRow[x]) - static_cast<int>(bgLuma)) >= thr) {
                    mRow[x] = 1u;
                    ++rc;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
            rowCounts[static_cast<size_t>(y)] = rc;
            if (rc > 0) {
                activeCount += static_cast<size_t>(rc);
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
            }
        }

        res.activeFraction = static_cast<double>(activeCount) / static_cast<double>(totalPixels);
        if (res.activeFraction < 0.005 || maxX < minX || maxY < minY) {
            res.reason = HudFastPathReason::LOW_CONTRAST_OR_BLANK;
            return res;
        }
        if (res.activeFraction > 0.85) {
            res.reason = HudFastPathReason::TOO_DENSE_OR_NOISY;
            return res;
        }

        // Multi-line guard: count significant horizontal bands separated by >= 2 empty/near-empty rows.
        const int peakRow = *std::max_element(rowCounts.begin(), rowCounts.end());
        const int bandMinCount = std::max(2, peakRow / 12);
        int bandCount = 0;
        bool inBand = false;
        int curBandHeight = 0;
        int emptyGap = 0;
        for (int y = 0; y < height; ++y) {
            if (rowCounts[static_cast<size_t>(y)] >= bandMinCount) {
                if (!inBand) {
                    inBand = true;
                    curBandHeight = 0;
                    emptyGap = 0;
                }
                ++curBandHeight;
                emptyGap = 0;
            } else if (inBand) {
                ++emptyGap;
                if (emptyGap >= 2) {
                    if (curBandHeight >= 4) ++bandCount;
                    inBand = false;
                }
            }
        }
        if (inBand && curBandHeight >= 4) ++bandCount;
        res.bandCount = bandCount;
        if (bandCount > 1) {
            res.reason = HudFastPathReason::MULTI_LINE_DETECTED;
            return res;
        }

        const int bandH = maxY - minY + 1;
        const int padX = std::max(4, bandH / 4);
        const int padY = std::max(3, bandH / 6);
        const int left = std::max(0, minX - padX);
        const int top = std::max(0, minY - padY);
        const int right = std::min(width, maxX + 1 + padX);
        const int bottom = std::min(height, maxY + 1 + padY);

        res.eligible = true;
        res.reason = HudFastPathReason::OK;
        res.tightBox = HudBox{left, top, right - left, bottom - top};
        return res;
    }

    /**
     * Segments a single-line binary foreground mask into individual glyph boxes using
     * vertical projection columns. Returns left-to-right ordered boxes.
     */
    inline std::vector<HudBox> segmentHudGlyphBoxes(
            const uint8_t* binaryMask,
            int fullWidth,
            const HudBox& lineBox
    ) {
        std::vector<HudBox> boxes;
        if (!binaryMask || lineBox.width <= 0 || lineBox.height <= 0) return boxes;

        std::vector<int> colCounts(static_cast<size_t>(lineBox.width), 0);
        for (int dy = 0; dy < lineBox.height; ++dy) {
            const uint8_t* row = binaryMask + static_cast<size_t>(lineBox.y + dy) * static_cast<size_t>(fullWidth) +
                                 static_cast<size_t>(lineBox.x);
            for (int dx = 0; dx < lineBox.width; ++dx) {
                if (row[dx]) ++colCounts[static_cast<size_t>(dx)];
            }
        }

        bool inGlyph = false;
        int startX = 0;
        for (int dx = 0; dx <= lineBox.width; ++dx) {
            const bool active = (dx < lineBox.width) && (colCounts[static_cast<size_t>(dx)] > 0);
            if (active && !inGlyph) {
                inGlyph = true;
                startX = dx;
            } else if (!active && inGlyph) {
                inGlyph = false;
                // Trim vertical bounds tightly to the individual glyph.
                int minY = lineBox.height, maxY = -1;
                for (int dy = 0; dy < lineBox.height; ++dy) {
                    const uint8_t* row = binaryMask + static_cast<size_t>(lineBox.y + dy) * static_cast<size_t>(fullWidth) +
                                         static_cast<size_t>(lineBox.x);
                    for (int gx = startX; gx < dx; ++gx) {
                        if (row[gx]) {
                            if (dy < minY) minY = dy;
                            if (dy > maxY) maxY = dy;
                            break;
                        }
                    }
                }
                if (maxY >= minY) {
                    boxes.push_back(HudBox{
                            lineBox.x + startX,
                            lineBox.y + minY,
                            dx - startX,
                            maxY - minY + 1});
                }
            }
        }
        return boxes;
    }

    /**
     * Resamples a glyph bounding box to a 16x24 1-bit signature (nearest-neighbor).
     */
    inline HudGlyphSignature extractHudGlyphSignature(
            const uint8_t* binaryMask,
            int fullWidth,
            const HudBox& box,
            char label = '\0'
    ) {
        HudGlyphSignature sig;
        sig.ch = label;
        sig.aspect = (box.height > 0) ? (static_cast<float>(box.width) / static_cast<float>(box.height)) : 1.0f;

        for (int y = 0; y < HudGlyphSignature::kH; ++y) {
            const int srcY = box.y + (y * box.height) / HudGlyphSignature::kH;
            const uint8_t* row = binaryMask + static_cast<size_t>(srcY) * static_cast<size_t>(fullWidth);
            for (int x = 0; x < HudGlyphSignature::kW; ++x) {
                const int srcX = box.x + (x * box.width) / HudGlyphSignature::kW;
                if (row[srcX]) {
                    const size_t bitIdx = static_cast<size_t>(y) * HudGlyphSignature::kW + static_cast<size_t>(x);
                    sig.bits[bitIdx >> 6] |= (uint64_t{1} << (bitIdx & 63u));
                }
            }
        }
        return sig;
    }

    struct HudGlyphMatchResult {
        bool matched = false;
        HudFastPathReason fallbackReason = HudFastPathReason::EMPTY_BANK;
        std::string recognizedText;
        double parsedNumber = std::numeric_limits<double>::lowest();
        int maxGlyphHamming = 0;
        int minGlyphMargin = 0;
        size_t glyphCount = 0;
    };

    /**
     * Tier B (Opt-In Approximate Self-Bootstrapped Bit-Parallel Glyph Matcher):
     * Explicitly NOT exact neural OCR parity — designed for fixed-font numeric HUD counters where
     * the existing rec.ncnn model bootstraps the glyph bank once. Rejects conservatively on any
     * low-confidence, ambiguous, or unparseable result so callers fall back to Tier A / full OCR.
     */
    class HudGlyphBank {
    public:
        std::vector<HudGlyphSignature> templates;

        void clear() { templates.clear(); }
        [[nodiscard]] size_t size() const { return templates.size(); }

        /**
         * Learns glyph templates from a clean single-line crop + teacher string (e.g. from rec.ncnn).
         * Returns false if vertical projection cannot cleanly separate one box per character.
         */
        bool learnFromTeacher(
                const uint8_t* binaryMask,
                int fullWidth,
                const HudBox& lineBox,
                std::string_view teacherText
        ) {
            const auto boxes = segmentHudGlyphBoxes(binaryMask, fullWidth, lineBox);
            if (boxes.empty() || boxes.size() != teacherText.size()) return false;
            for (size_t i = 0; i < boxes.size(); ++i) {
                const char c = teacherText[i];
                const HudGlyphSignature sig = extractHudGlyphSignature(binaryMask, fullWidth, boxes[i], c);
                // Deduplicate identical labels if an identical signature already exists.
                bool exists = false;
                for (const auto& existing : templates) {
                    if (existing.ch == c && hudGlyphHammingDistance(existing, sig) <= 4) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) templates.push_back(sig);
            }
            return true;
        }

        [[nodiscard]] HudGlyphMatchResult matchNumber(
                const uint8_t* binaryMask,
                int fullWidth,
                const HudBox& lineBox,
                NumberFormat format,
                int maxBitError = 48,
                int minMargin = 16
        ) const {
            HudGlyphMatchResult out;
            if (templates.empty()) {
                out.fallbackReason = HudFastPathReason::EMPTY_BANK;
                return out;
            }
            const auto boxes = segmentHudGlyphBoxes(binaryMask, fullWidth, lineBox);
            if (boxes.empty()) {
                out.fallbackReason = HudFastPathReason::LOW_CONTRAST_OR_BLANK;
                return out;
            }

            std::string decoded;
            decoded.reserve(boxes.size());
            int worstDist = 0;
            int smallestMargin = std::numeric_limits<int>::max();

            for (const auto& box : boxes) {
                const HudGlyphSignature sig = extractHudGlyphSignature(binaryMask, fullWidth, box);
                int bestDist = 385;
                int secondDist = 385;
                char bestChar = '\0';

                for (const auto& tmpl : templates) {
                    // Mild aspect-ratio penalty prevents thin '.' / ',' / '-' from matching wide '0'/'8'.
                    const float aspectDelta = std::abs(sig.aspect - tmpl.aspect);
                    const int d = hudGlyphHammingDistance(sig, tmpl) + static_cast<int>(aspectDelta * 40.0f);
                    if (d < bestDist) {
                        if (tmpl.ch != bestChar) secondDist = bestDist;
                        bestDist = d;
                        bestChar = tmpl.ch;
                    } else if (tmpl.ch != bestChar && d < secondDist) {
                        secondDist = d;
                    }
                }

                if (bestDist > maxBitError) {
                    out.fallbackReason = HudFastPathReason::GLYPH_LOW_CONFIDENCE;
                    out.maxGlyphHamming = bestDist;
                    out.glyphCount = boxes.size();
                    return out;
                }
                const int margin = (templates.size() > 1) ? (secondDist - bestDist) : 384;
                if (margin < minMargin) {
                    out.fallbackReason = HudFastPathReason::GLYPH_AMBIGUOUS_MARGIN;
                    out.maxGlyphHamming = bestDist;
                    out.minGlyphMargin = margin;
                    out.glyphCount = boxes.size();
                    return out;
                }

                if (bestDist > worstDist) worstDist = bestDist;
                if (margin < smallestMargin) smallestMargin = margin;
                decoded.push_back(bestChar);
            }

            out.recognizedText = decoded;
            out.maxGlyphHamming = worstDist;
            out.minGlyphMargin = (smallestMargin == std::numeric_limits<int>::max()) ? 0 : smallestMargin;
            out.glyphCount = boxes.size();

            const auto parsed = parseOcrNumber(decoded, format);
            if (!parsed.has_value()) {
                out.fallbackReason = HudFastPathReason::NUMBER_PARSE_REJECTED;
                return out;
            }

            out.matched = true;
            out.fallbackReason = HudFastPathReason::OK;
            out.parsedNumber = *parsed;
            return out;
        }
    };

    /**
     * Isolation key for per-ROI opt-in HUD glyph banks.
     * Separates banks across screen geometry, ROI coordinates/dimensions, and background polarity.
     */
    struct HudRoiBankKey {
        int screenWidth = 0;
        int screenHeight = 0;
        int roiX = 0;
        int roiY = 0;
        int roiWidth = 0;
        int roiHeight = 0;
        bool darkBackground = false;

        bool operator==(const HudRoiBankKey& o) const {
            return screenWidth == o.screenWidth &&
                   screenHeight == o.screenHeight &&
                   roiX == o.roiX &&
                   roiY == o.roiY &&
                   roiWidth == o.roiWidth &&
                   roiHeight == o.roiHeight &&
                   darkBackground == o.darkBackground;
        }
    };

    /**
     * Bounded, geometry-aware cache of per-ROI approximate HudGlyphBank entries.
     * - Invalidates all entries when screen dimensions change.
     * - Automatically resets a bank after `kResetBankAfterFallbacks` consecutive misses
     *   (e.g., font/theme change) so the next clean teacher read re-bootstraps it.
     * - Strictly separate from TextMatcher's shared OcrRoiCache so Text conditions
     *   sharing the same ROI always receive full neural OCR results.
     */
    class HudNumericRoiCache {
    public:
        static constexpr size_t kMaxEntries = 16;
        static constexpr int kResetBankAfterFallbacks = 3;
        static constexpr float kTeacherMinConfidence = 0.90f;

        struct Entry {
            HudRoiBankKey key;
            HudGlyphBank bank;
            int consecutiveFallbacks = 0;
        };

        void clear() {
            entries_.clear();
            activeScreenWidth_ = 0;
            activeScreenHeight_ = 0;
        }

        [[nodiscard]] size_t size() const { return entries_.size(); }

        void syncScreenGeometry(int screenWidth, int screenHeight) {
            if (activeScreenWidth_ != screenWidth || activeScreenHeight_ != screenHeight) {
                entries_.clear();
                activeScreenWidth_ = screenWidth;
                activeScreenHeight_ = screenHeight;
            }
        }

        [[nodiscard]] HudGlyphBank* find(const HudRoiBankKey& key) {
            syncScreenGeometry(key.screenWidth, key.screenHeight);
            for (auto& e : entries_) {
                if (e.key == key) return &e.bank;
            }
            return nullptr;
        }

        void recordHit(const HudRoiBankKey& key) {
            for (auto& e : entries_) {
                if (e.key == key) {
                    e.consecutiveFallbacks = 0;
                    return;
                }
            }
        }

        void recordFallback(const HudRoiBankKey& key) {
            for (auto it = entries_.begin(); it != entries_.end(); ++it) {
                if (it->key == key) {
                    ++it->consecutiveFallbacks;
                    if (it->consecutiveFallbacks >= kResetBankAfterFallbacks) {
                        entries_.erase(it);
                    }
                    return;
                }
            }
        }

        bool bootstrapFromTeacher(
                const HudRoiBankKey& key,
                const uint8_t* binaryMask,
                int fullWidth,
                const HudBox& lineBox,
                std::string_view teacherText,
                float teacherConfidence
        ) {
            if (teacherConfidence < kTeacherMinConfidence) return false;
            syncScreenGeometry(key.screenWidth, key.screenHeight);

            for (auto& e : entries_) {
                if (e.key == key) {
                    const bool ok = e.bank.learnFromTeacher(binaryMask, fullWidth, lineBox, teacherText);
                    if (ok) e.consecutiveFallbacks = 0;
                    return ok;
                }
            }

            HudGlyphBank bank;
            if (!bank.learnFromTeacher(binaryMask, fullWidth, lineBox, teacherText)) {
                return false;
            }
            if (entries_.size() >= kMaxEntries) {
                entries_.erase(entries_.begin());
            }
            entries_.push_back(Entry{key, std::move(bank), 0});
            return true;
        }

    private:
        int activeScreenWidth_ = 0;
        int activeScreenHeight_ = 0;
        std::vector<Entry> entries_;
    };

} // namespace smartautoclicker

#endif // MACRION_HUD_NUMERIC_FAST_PATH_HPP
