/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_SVTR_DYNAMIC_HPP
#define MACRION_OCR_SVTR_DYNAMIC_HPP

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <sstream>
#include <string>
#include <vector>

namespace smartautoclicker {

/**
 * OPT-IN APPROXIMATE: Single-Net Dynamic-Width SVTR-LCNet Graph Patcher (ZERO extra model RAM!).
 *
 * Discovery verified on real native ncnn-20260113 + Macrion's actual rec.ncnn.param/.bin:
 *   - 94.3% of SVTR's FLOPs are convolutional (1,207.38 / 1,280.73 MFLOPs at W=320, H=48).
 *   - MultiHeadAttention is only 0.84% (10.75 MFLOPs) and FFN is 0.72% (9.22 MFLOPs).
 *   - NO learned positional embedding (pos_embed) and NO T-dependent weights!
 *   - Replacing ONLY the 7 hardcoded T=40 integers with -1 (dynamic dimension) lets ONE single
 *     ncnn::Net (4.45 MiB, 0 extra RAM, 0 extra load time!) run ANY stride-8 width in [48..320]:
 *       reshape_82: 0=40 1=120     -> 0=-1 1=120
 *       gemm_0..3:  7=40           -> 7=-1
 *       reshape_83: 0=120 1=40 2=1 -> 0=120 1=-1 2=1
 *       gemm_4:     7=40           -> 7=-1
 *
 * Measured real host ncnn-20260113 (t=4, pack=1, light=1) on Macrion's real rec.ncnn.bin:
 *   W=320 (T=40): 13.33 ms   |   W=160 (T=20): 7.38 ms (1.81x)
 *   W=128 (T=16):  5.96 ms   |   W= 96 (T=12): 4.89 ms (2.73x)
 *   W= 80 (T=10):  4.33 ms   |   W= 48 (T= 6): 3.30 ms (4.04x)
 *   (vs old Macrion t=1 W=320 baseline = 26.00 ms -> 6.00x real speedup on "1250"!)
 *
 * Honesty / Safety:
 *   Shrinking T removes zero-padded keys/values from global MultiHeadAttention and LayerNorm,
 *   so outputs are NOT mathematically guaranteed to be bit-identical to W=320 on all edge cases.
 *   Therefore this path is STRICTLY OPT-IN with fail-closed topology validation.
 */

inline constexpr std::array<int, 7> kSvtrWidthBuckets = {64, 96, 128, 160, 192, 256, 320};

/** Round naturalWidth (+ small right context margin) up to the tightest valid stride-8 width in [48..320]. */
inline int ocrSelectSvtrDynamicWidth(int naturalWidth, int contextMarginPx = 16) noexcept {
    const int needed = std::max(48, naturalWidth + std::max(0, contextMarginPx));
    const int rounded = ((needed + 7) / 8) * 8;
    return std::clamp(rounded, 48, 320);
}

/** Legacy bucket selector kept for compatibility with bucketed callers/tests. */
inline int ocrSelectSvtrWidthBucket(int naturalWidth, int contextMarginPx = 8) noexcept {
    const int needed = std::max(1, naturalWidth) + std::max(0, contextMarginPx);
    for (int b : kSvtrWidthBuckets) {
        if (needed <= b) return b;
    }
    return 320;
}

/** Exact analytical FLOPs (2 * MACs) for Macrion's rec.ncnn architecture at H=48, width W=8*T. */
inline double ocrEstimateSvtrMflops(int width) noexcept {
    const int T = std::max(1, width / 8);
    constexpr double kCnnMflopsPerT = 1207.38 / 40.0;
    constexpr double kHeadMflopsPerT = 53.39 / 40.0;
    constexpr double kFfnMflopsPerT = 9.22 / 40.0;
    const double attnFlops = 2.0 * (8.0 * T * 120.0 * 120.0 + 4.0 * T * T * 120.0) / 1e6;
    return T * (kCnnMflopsPerT + kHeadMflopsPerT + kFfnMflopsPerT) + attnFlops;
}

struct SvtrPatchResult {
    bool ok = false;
    int targetWidth = 0; // -1 means truly dynamic (any stride-8 width in [48..320])
    int targetT = 0;     // -1 means dynamic
    int patchedLayers = 0;
    std::string paramText;
    std::string error;
};

/**
 * Patch Macrion's rec.ncnn.param text for either a fixed stride-8 targetWidth in (0, 320]
 * OR targetWidth == -1 for a single fully-dynamic ncnn::Net (0 extra RAM!).
 * Fails closed if unexpected topology or positional embeddings are detected.
 */
inline SvtrPatchResult ocrPatchSvtrParamForWidth(const std::string& baseParam, int targetWidth) {
    SvtrPatchResult res;
    res.targetWidth = targetWidth;
    const bool dynamic = (targetWidth == -1);
    if (!dynamic && (targetWidth <= 0 || targetWidth > 320 || (targetWidth % 8) != 0)) {
        res.error = "targetWidth must be -1 (dynamic) or in (0, 320] divisible by 8";
        return res;
    }
    const int T = dynamic ? -1 : (targetWidth / 8);
    const std::string tStr = dynamic ? "-1" : std::to_string(T);
    res.targetT = T;

    std::istringstream in(baseParam);
    std::ostringstream out;
    std::string line;
    int patched = 0;
    int reshaped = 0;
    int gemmed = 0;
    bool first = true;

    while (std::getline(in, line)) {
        if (!first) out << '\n';
        first = false;

        if (line.find("pos_embed") != std::string::npos || line.find("PositionEmbed") != std::string::npos) {
            res.error = "Unsupported positional embedding layer detected";
            return res;
        }

        std::istringstream ls(line);
        std::vector<std::string> tokens;
        std::string tok;
        while (ls >> tok) tokens.push_back(std::move(tok));

        if (tokens.size() >= 2) {
            const std::string& ltype = tokens[0];
            const std::string& lname = tokens[1];
            bool lineModified = false;

            if (ltype == "Reshape" && lname == "reshape_82") {
                for (size_t i = 2; i < tokens.size(); ++i) {
                    if (tokens[i] == "0=40") {
                        tokens[i] = "0=" + tStr;
                        lineModified = true;
                        ++reshaped;
                    }
                }
            } else if (ltype == "Reshape" && lname == "reshape_83") {
                for (size_t i = 2; i < tokens.size(); ++i) {
                    if (tokens[i] == "1=40") {
                        tokens[i] = "1=" + tStr;
                        lineModified = true;
                        ++reshaped;
                    }
                }
            } else if (ltype == "Gemm") {
                for (size_t i = 2; i < tokens.size(); ++i) {
                    if (tokens[i] == "7=40") {
                        tokens[i] = "7=" + tStr;
                        lineModified = true;
                        ++gemmed;
                    }
                }
            }

            if (lineModified) {
                ++patched;
                for (size_t i = 0; i < tokens.size(); ++i) {
                    if (i > 0) out << ' ';
                    out << tokens[i];
                }
                continue;
            }
        }
        out << line;
    }

    if (reshaped != 2 || gemmed != 5) {
        res.error = "Unexpected rec.ncnn.param topology (reshaped=" + std::to_string(reshaped) +
                    ", gemmed=" + std::to_string(gemmed) + ", expected 2 and 5)";
        return res;
    }

    res.ok = true;
    res.patchedLayers = patched;
    res.paramText = out.str();
    return res;
}

} // namespace smartautoclicker

#endif // MACRION_OCR_SVTR_DYNAMIC_HPP
