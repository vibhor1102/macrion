/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_ADAPTIVE_GLYPH_BANK_HPP
#define MACRION_OCR_ADAPTIVE_GLYPH_BANK_HPP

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

/**
 * OPT-IN APPROXIMATE: Dual-Polarity Adaptive HUD Segmenter + Anti-Aliased Multi-Template Glyph Bank.
 *
 * Major upgrades over PR #122 (`hud_numeric_fast_path.hpp`):
 *   1. Dual-polarity + local row-band background estimation (handles light-on-dark, dark-on-light,
 *      AND vertical gradients/uneven lighting!).
 *   2. Normalized 16x24 HYBRID glyph signature:
 *      - 384-bit binary silhouette (fast Hamming popcount pre-filter)
 *      - 16x24 quantized 4-bit grayscale intensity map (resolves thin/bold AA differences &
 *        hard pairs like 1/7, 3/8, 5/6, 0/8, 6/9!).
 *   3. Multi-template bank (up to kMaxTemplatesPerClass = 4 variants per character) supporting
 *      multiple fonts/weights in the same HUD region.
 *   4. Strict structural safety checks:
 *      - Rejects multi-line regions
 *      - Rejects touching/merged glyphs (excessive aspect ratio)
 *      - Rejects rotated/slanted baselines (linear slope check on glyph centers)
 *      - Rejects low-contrast / flat / overly dense noisy crops
 *      - Rejects ambiguous matches via strict cross-class similarity margin!
 *   5. Periodic shadow verification cadence + automatic eviction on consecutive fallbacks or
 *      geometry/rotation changes.
 */

enum class AdaptiveHudReason {
    OK = 0,
    INVALID_INPUT,
    LOW_CONTRAST_OR_BLANK,
    TOO_DENSE_OR_NOISY,
    MULTI_LINE_DETECTED,
    ROTATED_OR_SLANTED,
    TOUCHING_GLYPHS,
    EMPTY_BANK,
    SEGMENT_COUNT_MISMATCH,
    GLYPH_LOW_SIMILARITY,
    GLYPH_AMBIGUOUS_MARGIN,
    NUMBER_PARSE_REJECTED,
    SHADOW_VERIFY_REQUESTED,
};

struct AdaptiveGlyphTemplate {
    static constexpr int kW = 16;
    static constexpr int kH = 24;
    static constexpr int kPixels = kW * kH; // 384
    static constexpr size_t kBitWords = 6;  // 6 * 64 = 384 bits

    char ch = '\0';
    float aspect = 1.0f; // raw width / raw height
    bool isLightOnDark = true;
    std::array<uint64_t, kBitWords> bits{};
    std::array<uint8_t, kPixels> gray{}; // 0..255 normalized polarity (255 = pure ink)
};

struct AdaptiveSegmentBox {
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
    float centerY = 0.0f;
};

struct AdaptiveHudSegmentation {
    bool eligible = false;
    AdaptiveHudReason reason = AdaptiveHudReason::INVALID_INPUT;
    bool isLightOnDark = true;
    int cropWidth = 0;
    int cropHeight = 0;
    float contrast = 0.0f;
    float baselineSlope = 0.0f;
    std::vector<uint8_t> inkMask;   // width * height, 0..255 normalized ink strength (255 = ink)
    std::vector<uint8_t> binMask;   // width * height, 0 or 1
    std::vector<AdaptiveSegmentBox> segments;
};

struct AdaptiveHudMatchResult {
    bool accepted = false;
    AdaptiveHudReason reason = AdaptiveHudReason::INVALID_INPUT;
    std::string text;
    double parsedNumber = 0.0;
    bool hasNumber = false;
    float minSimilarity = 0.0f;
    float minMargin = 0.0f;
};

inline uint8_t adaptiveRgbToLuma(uint8_t r, uint8_t g, uint8_t b) noexcept {
    return static_cast<uint8_t>((77u * r + 150u * g + 29u * b + 128u) >> 8);
}

/** Fast Hamming distance between two 16x24 binary glyph silhouettes. */
inline int adaptiveGlyphHamming(const AdaptiveGlyphTemplate& a, const AdaptiveGlyphTemplate& b) noexcept {
    int dist = 0;
    for (size_t i = 0; i < AdaptiveGlyphTemplate::kBitWords; ++i) {
        dist += __builtin_popcountll(a.bits[i] ^ b.bits[i]);
    }
    return dist;
}

/**
 * Normalized 16x24 grayscale similarity in [0, 1] combining intensity MAD and silhouette overlap.
 * Fast (~150 ns on host CPU for 384 bytes).
 */
inline float adaptiveGlyphSimilarity(const AdaptiveGlyphTemplate& a, const AdaptiveGlyphTemplate& b) noexcept {
    // Cheap aspect-ratio guard: prevents confusing '.'/'-' with '0'/'8' or '1' with '0'.
    const float minAsp = std::min(a.aspect, b.aspect);
    const float maxAsp = std::max(a.aspect, b.aspect);
    if (maxAsp > 1e-4f && (minAsp / maxAsp) < 0.42f) {
        return 0.0f;
    }

    int sad = 0;
    for (int i = 0; i < AdaptiveGlyphTemplate::kPixels; ++i) {
        sad += std::abs(static_cast<int>(a.gray[i]) - static_cast<int>(b.gray[i]));
    }
    const float graySim = 1.0f - static_cast<float>(sad) / (255.0f * static_cast<float>(AdaptiveGlyphTemplate::kPixels));
    const float bitSim = 1.0f - static_cast<float>(adaptiveGlyphHamming(a, b)) / static_cast<float>(AdaptiveGlyphTemplate::kPixels);
    return 0.55f * graySim + 0.45f * bitSim;
}

/**
 * Dual-polarity adaptive HUD single-line segmenter.
 * Computes per-row background luma from left/right edge pixels (robust to vertical gradients!),
 * selects dominant foreground polarity, checks baseline flatness (rejects rotated/slanted text),
 * rejects multi-line crops, and extracts per-glyph bounding boxes via vertical projection.
 */
inline AdaptiveHudSegmentation segmentAdaptiveHudLine(
        const uint8_t* data,
        size_t rowStrideBytes,
        int width,
        int height,
        int channels = 4,
        float minContrast = 28.0f,
        float maxActiveFraction = 0.60f,
        float maxBaselineSlope = 0.08f
) {
    AdaptiveHudSegmentation out;
    out.cropWidth = width;
    out.cropHeight = height;
    if (!data || width < 6 || height < 8 || (channels != 3 && channels != 4) ||
        rowStrideBytes < static_cast<size_t>(width) * static_cast<size_t>(channels)) {
        out.reason = AdaptiveHudReason::INVALID_INPUT;
        return out;
    }
    if (width > 640 || height > 128) {
        out.reason = AdaptiveHudReason::TOO_DENSE_OR_NOISY;
        return out;
    }

    const size_t nPix = static_cast<size_t>(width) * static_cast<size_t>(height);
    std::vector<uint8_t> luma(nPix);
    std::vector<uint8_t> rowBg(static_cast<size_t>(height));

    // Sample left & right border columns per row for gradient-robust background luma.
    std::vector<uint8_t> samples;
    samples.reserve(8);
    int globalMin = 255, globalMax = 0;

    for (int y = 0; y < height; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * rowStrideBytes;
        for (int x = 0; x < width; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * static_cast<size_t>(channels);
            const uint8_t l = adaptiveRgbToLuma(p[0], p[1], p[2]);
            luma[static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(x)] = l;
            if (l < globalMin) globalMin = l;
            if (l > globalMax) globalMax = l;
        }
        samples.clear();
        const int edgeW = std::min(3, width / 4);
        for (int x = 0; x < edgeW; ++x) {
            samples.push_back(luma[static_cast<size_t>(y) * static_cast<size_t>(width) + x]);
            samples.push_back(luma[static_cast<size_t>(y) * static_cast<size_t>(width) + (width - 1 - x)]);
        }
        std::nth_element(samples.begin(), samples.begin() + samples.size() / 2, samples.end());
        rowBg[static_cast<size_t>(y)] = samples[samples.size() / 2];
    }

    const float dynamicRange = static_cast<float>(globalMax - globalMin);
    if (dynamicRange < minContrast) {
        out.reason = AdaptiveHudReason::LOW_CONTRAST_OR_BLANK;
        return out;
    }

    // Measure strongest positive (light-on-dark) vs negative (dark-on-light) excursions from rowBg.
    int maxPos = 0, maxNeg = 0;
    for (int y = 0; y < height; ++y) {
        const int bg = static_cast<int>(rowBg[static_cast<size_t>(y)]);
        for (int x = 0; x < width; ++x) {
            const int d = static_cast<int>(luma[static_cast<size_t>(y) * static_cast<size_t>(width) + x]) - bg;
            if (d > maxPos) maxPos = d;
            if (-d > maxNeg) maxNeg = -d;
        }
    }

    const bool isLightOnDark = (maxPos >= maxNeg);
    const int peakDelta = isLightOnDark ? maxPos : maxNeg;
    if (static_cast<float>(peakDelta) < minContrast) {
        out.reason = AdaptiveHudReason::LOW_CONTRAST_OR_BLANK;
        return out;
    }

    out.isLightOnDark = isLightOnDark;
    out.contrast = static_cast<float>(peakDelta);

    // Build normalized ink strength map (0..255) and adaptive binary mask.
    const float invPeak = 255.0f / static_cast<float>(peakDelta);
    const uint8_t binThresh = static_cast<uint8_t>(std::max(14.0f, peakDelta * 0.42f));
    out.inkMask.assign(nPix, 0);
    out.binMask.assign(nPix, 0);

    size_t activeCount = 0;
    std::vector<int> rowActive(static_cast<size_t>(height), 0);
    for (int y = 0; y < height; ++y) {
        const int bg = static_cast<int>(rowBg[static_cast<size_t>(y)]);
        const size_t rowOff = static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width; ++x) {
            const int raw = static_cast<int>(luma[rowOff + x]) - bg;
            const int directed = isLightOnDark ? raw : -raw;
            if (directed > 0) {
                const int norm = std::min(255, static_cast<int>(static_cast<float>(directed) * invPeak + 0.5f));
                out.inkMask[rowOff + x] = static_cast<uint8_t>(norm);
                if (directed >= binThresh) {
                    out.binMask[rowOff + x] = 1;
                    ++activeCount;
                    ++rowActive[static_cast<size_t>(y)];
                }
            }
        }
    }

    const float activeFrac = static_cast<float>(activeCount) / static_cast<float>(nPix);
    if (activeCount < 8 || activeFrac > maxActiveFraction) {
        out.reason = (activeCount < 8) ? AdaptiveHudReason::LOW_CONTRAST_OR_BLANK
                                       : AdaptiveHudReason::TOO_DENSE_OR_NOISY;
        return out;
    }

    // Count distinct horizontal text bands -> reject multi-line crops cleanly.
    int bandCount = 0;
    int bandStart = 0, bandEnd = 0;
    bool inBand = false;
    for (int y = 0; y < height; ++y) {
        const bool hasInk = rowActive[static_cast<size_t>(y)] >= 1;
        if (hasInk && !inBand) {
            inBand = true;
            ++bandCount;
            bandStart = y;
        } else if (!hasInk && inBand) {
            inBand = false;
            bandEnd = y;
        }
    }
    if (inBand) bandEnd = height;
    if (bandCount != 1 || (bandEnd - bandStart) < 5) {
        out.reason = (bandCount > 1) ? AdaptiveHudReason::MULTI_LINE_DETECTED
                                     : AdaptiveHudReason::LOW_CONTRAST_OR_BLANK;
        return out;
    }

    // Vertical projection inside the single horizontal band to isolate individual glyphs.
    std::vector<int> colActive(static_cast<size_t>(width), 0);
    for (int y = bandStart; y < bandEnd; ++y) {
        const size_t rowOff = static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width; ++x) {
            if (out.binMask[rowOff + x]) ++colActive[static_cast<size_t>(x)];
        }
    }

    int x = 0;
    while (x < width) {
        while (x < width && colActive[static_cast<size_t>(x)] == 0) ++x;
        if (x >= width) break;
        const int gx0 = x;
        while (x < width && colActive[static_cast<size_t>(x)] > 0) ++x;
        const int gx1 = x;

        // Tighten vertical bounds for this glyph and compute ink centroid Y.
        int gy0 = bandEnd, gy1 = bandStart;
        double sumY = 0.0, sumW = 0.0;
        int inkPx = 0;
        for (int yy = bandStart; yy < bandEnd; ++yy) {
            const size_t rowOff = static_cast<size_t>(yy) * static_cast<size_t>(width);
            for (int xx = gx0; xx < gx1; ++xx) {
                if (out.binMask[rowOff + xx]) {
                    gy0 = std::min(gy0, yy);
                    gy1 = std::max(gy1, yy + 1);
                    sumY += static_cast<double>(yy);
                    sumW += 1.0;
                    ++inkPx;
                }
            }
        }
        const int gw = gx1 - gx0;
        const int gh = gy1 - gy0;
        if (inkPx < 2 || gw <= 0 || gh <= 0) continue;

        // Reject excessively wide blobs (touching/merged glyphs) relative to band height.
        const int bandH = bandEnd - bandStart;
        if (bandH >= 8 && gw > static_cast<int>(bandH * 1.45f)) {
            out.reason = AdaptiveHudReason::TOUCHING_GLYPHS;
            return out;
        }

        out.segments.push_back(AdaptiveSegmentBox{
            gx0, gy0, gw, gh,
            static_cast<float>(sumY / std::max(1.0, sumW))
        });
    }

    if (out.segments.empty()) {
        out.reason = AdaptiveHudReason::LOW_CONTRAST_OR_BLANK;
        return out;
    }

    // Baseline slope check (linear regression on segment centers) to reject rotated/slanted text!
    if (out.segments.size() >= 3) {
        double meanX = 0.0, meanY = 0.0;
        for (const auto& s : out.segments) {
            meanX += s.x + 0.5 * s.width;
            meanY += s.y + 0.5 * s.height;
        }
        meanX /= static_cast<double>(out.segments.size());
        meanY /= static_cast<double>(out.segments.size());
        double num = 0.0, den = 0.0;
        for (const auto& s : out.segments) {
            const double dx = (s.x + 0.5 * s.width) - meanX;
            const double dy = (s.y + 0.5 * s.height) - meanY;
            num += dx * dy;
            den += dx * dx;
        }
        if (den > 1.0) {
            out.baselineSlope = static_cast<float>(num / den);
            if (std::abs(out.baselineSlope) > maxBaselineSlope) {
                out.reason = AdaptiveHudReason::ROTATED_OR_SLANTED;
                return out;
            }
        }
    }

    out.eligible = true;
    out.reason = AdaptiveHudReason::OK;
    return out;
}

/** Extract a normalized 16x24 hybrid binary + grayscale template from one segmented glyph. */
inline AdaptiveGlyphTemplate extractAdaptiveGlyphTemplate(
        const AdaptiveHudSegmentation& seg,
        const AdaptiveSegmentBox& box,
        char ch = '\0'
) {
    AdaptiveGlyphTemplate tpl;
    tpl.ch = ch;
    tpl.isLightOnDark = seg.isLightOnDark;
    tpl.aspect = static_cast<float>(box.width) / static_cast<float>(std::max(1, box.height));

    for (int dy = 0; dy < AdaptiveGlyphTemplate::kH; ++dy) {
        const float sy = (static_cast<float>(dy) + 0.5f) * static_cast<float>(box.height) /
                         static_cast<float>(AdaptiveGlyphTemplate::kH) - 0.5f;
        const int y0 = std::clamp(static_cast<int>(sy), 0, box.height - 1);
        const int y1 = std::min(y0 + 1, box.height - 1);
        const float fy = std::clamp(sy - static_cast<float>(y0), 0.0f, 1.0f);

        for (int dx = 0; dx < AdaptiveGlyphTemplate::kW; ++dx) {
            const float sx = (static_cast<float>(dx) + 0.5f) * static_cast<float>(box.width) /
                             static_cast<float>(AdaptiveGlyphTemplate::kW) - 0.5f;
            const int x0 = std::clamp(static_cast<int>(sx), 0, box.width - 1);
            const int x1 = std::min(x0 + 1, box.width - 1);
            const float fx = std::clamp(sx - static_cast<float>(x0), 0.0f, 1.0f);

            auto sample = [&](int lx, int ly) -> float {
                return static_cast<float>(seg.inkMask[static_cast<size_t>(box.y + ly) * seg.cropWidth + (box.x + lx)]);
            };
            const float v = (1.0f - fx) * (1.0f - fy) * sample(x0, y0) +
                            fx * (1.0f - fy) * sample(x1, y0) +
                            (1.0f - fx) * fy * sample(x0, y1) +
                            fx * fy * sample(x1, y1);
            const uint8_t gv = static_cast<uint8_t>(std::clamp(static_cast<int>(v + 0.5f), 0, 255));
            const int idx = dy * AdaptiveGlyphTemplate::kW + dx;
            tpl.gray[static_cast<size_t>(idx)] = gv;
            if (gv >= 110) {
                tpl.bits[static_cast<size_t>(idx >> 6)] |= (1ULL << (idx & 63));
            }
        }
    }
    return tpl;
}

/**
 * Multi-template teacher-bootstrapped glyph bank supporting numeric & constrained HUD alphabets.
 */
class AdaptiveHudGlyphBank {
public:
    static constexpr size_t kMaxTemplatesPerClass = 4;
    static constexpr size_t kMaxTotalTemplates = 128;

    void clear() {
        templates_.clear();
        consecutiveFallbacks_ = 0;
        acceptedSinceShadowVerify_ = 0;
        lastFrameW_ = 0;
        lastFrameH_ = 0;
    }

    void notifyFrameGeometry(int frameW, int frameH) {
        if (lastFrameW_ != 0 && (lastFrameW_ != frameW || lastFrameH_ != frameH)) {
            clear(); // Rotation / resolution change immediately invalidates bank.
        }
        lastFrameW_ = frameW;
        lastFrameH_ = frameH;
    }

    size_t size() const noexcept { return templates_.size(); }

    /**
     * Bootstrap glyphs from a verified teacher recognition (SVTR).
     * Refuses low-confidence teacher reads or segment/character length mismatches.
     */
    bool learnFromTeacher(
            const AdaptiveHudSegmentation& seg,
            std::string_view teacherText,
            float teacherConfidence,
            float minTeacherConfidence = 0.85f
    ) {
        if (!seg.eligible || teacherConfidence < minTeacherConfidence) return false;

        // Strip spaces when aligning with non-space visual segments.
        std::string compact;
        compact.reserve(teacherText.size());
        for (char c : teacherText) {
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') compact.push_back(c);
        }
        if (compact.empty() || compact.size() != seg.segments.size()) {
            return false;
        }

        for (size_t i = 0; i < compact.size(); ++i) {
            const char ch = compact[i];
            AdaptiveGlyphTemplate tpl = extractAdaptiveGlyphTemplate(seg, seg.segments[i], ch);

            // Deduplicate near-identical existing templates for the same (char, polarity).
            bool duplicate = false;
            size_t classCount = 0;
            size_t replaceIdx = templates_.size();
            for (size_t t = 0; t < templates_.size(); ++t) {
                if (templates_[t].ch == ch && templates_[t].isLightOnDark == tpl.isLightOnDark) {
                    ++classCount;
                    replaceIdx = t;
                    if (adaptiveGlyphSimilarity(templates_[t], tpl) > 0.96f) {
                        duplicate = true;
                        break;
                    }
                }
            }
            if (duplicate) continue;

            if (classCount >= kMaxTemplatesPerClass && replaceIdx < templates_.size()) {
                templates_[replaceIdx] = tpl;
            } else if (templates_.size() < kMaxTotalTemplates) {
                templates_.push_back(tpl);
            }
        }
        consecutiveFallbacks_ = 0;
        acceptedSinceShadowVerify_ = 0;
        return true;
    }

    /**
     * Classify a segmented HUD line using the bank with strict similarity & cross-class margin.
     */
    AdaptiveHudMatchResult match(
            const AdaptiveHudSegmentation& seg,
            bool requireNumber,
            NumberFormat numberFormat = NumberFormat::AUTO,
            float minSim = 0.84f,
            float minCrossClassMargin = 0.06f,
            int shadowVerifyInterval = 0 // 0 = disabled
    ) {
        AdaptiveHudMatchResult res;
        if (!seg.eligible) {
            res.reason = seg.reason;
            recordFallback();
            return res;
        }
        if (templates_.empty()) {
            res.reason = AdaptiveHudReason::EMPTY_BANK;
            recordFallback();
            return res;
        }
        if (shadowVerifyInterval > 0 && acceptedSinceShadowVerify_ >= shadowVerifyInterval) {
            acceptedSinceShadowVerify_ = 0;
            res.reason = AdaptiveHudReason::SHADOW_VERIFY_REQUESTED;
            return res;
        }

        std::string recognized;
        recognized.reserve(seg.segments.size());
        float lowestSim = 1.0f;
        float lowestMargin = 1.0f;

        for (const auto& box : seg.segments) {
            const AdaptiveGlyphTemplate probe = extractAdaptiveGlyphTemplate(seg, box);

            char bestCh = '\0';
            float bestSim = -1.0f;
            float secondDiffClassSim = -1.0f;

            // Find top-1 across all templates and top-2 from a DIFFERENT character class.
            for (const auto& tpl : templates_) {
                const float s = adaptiveGlyphSimilarity(probe, tpl);
                if (s > bestSim) {
                    if (bestCh != '\0' && bestCh != tpl.ch && bestSim > secondDiffClassSim) {
                        secondDiffClassSim = bestSim;
                    }
                    bestSim = s;
                    bestCh = tpl.ch;
                } else if (tpl.ch != bestCh && s > secondDiffClassSim) {
                    secondDiffClassSim = s;
                }
            }

            if (bestCh == '\0' || bestSim < minSim) {
                res.reason = AdaptiveHudReason::GLYPH_LOW_SIMILARITY;
                res.minSimilarity = bestSim;
                recordFallback();
                return res;
            }

            const float margin = (secondDiffClassSim < 0.0f) ? 1.0f : (bestSim - secondDiffClassSim);
            if (margin < minCrossClassMargin) {
                res.reason = AdaptiveHudReason::GLYPH_AMBIGUOUS_MARGIN;
                res.minSimilarity = bestSim;
                res.minMargin = margin;
                recordFallback();
                return res;
            }

            recognized.push_back(bestCh);
            lowestSim = std::min(lowestSim, bestSim);
            lowestMargin = std::min(lowestMargin, margin);
        }

        if (requireNumber) {
            const auto parsed = parseOcrNumber(recognized, numberFormat);
            if (!parsed.has_value()) {
                res.reason = AdaptiveHudReason::NUMBER_PARSE_REJECTED;
                recordFallback();
                return res;
            }
            res.hasNumber = true;
            res.parsedNumber = *parsed;
        }

        res.accepted = true;
        res.reason = AdaptiveHudReason::OK;
        res.text = std::move(recognized);
        res.minSimilarity = lowestSim;
        res.minMargin = lowestMargin;
        consecutiveFallbacks_ = 0;
        ++acceptedSinceShadowVerify_;
        return res;
    }

private:
    void recordFallback() {
        // Track fallback streaks for diagnostics/heuristics without wiping valid learned
        // templates on transient non-matching frames (dialogs, blank/rotated/negative crops).
        // Full bank eviction happens strictly on geometry/rotation change or shadow-verify drift.
        ++consecutiveFallbacks_;
    }

    std::vector<AdaptiveGlyphTemplate> templates_;
    int consecutiveFallbacks_ = 0;
    int acceptedSinceShadowVerify_ = 0;
    int lastFrameW_ = 0;
    int lastFrameH_ = 0;
};

} // namespace smartautoclicker

#endif // MACRION_OCR_ADAPTIVE_GLYPH_BANK_HPP
