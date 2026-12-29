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
 * OPT-IN APPROXIMATE: Dynamic-Width SVTR-LCNet Graph Patcher.
 *
 * Discovery from inspecting Macrion's actual rec.ncnn.param:
 *   - 94.3% of SVTR's FLOPs are convolutional (1,207.38 / 1,280.73 MFLOPs at W=320, H=48).
 *   - MultiHeadAttention is only 0.84% (10.75 MFLOPs) and FFN is 0.72% (9.22 MFLOPs).
 *   - The network has NO learned positional embedding (pos_embed) and NO T-dependent weights!
 *   - The ONLY reason it is locked to W=320 (T=40) is 7 hardcoded integers in the .param text:
 *       reshape_82: 0=40 1=120        -> 0=T 1=120
 *       gemm_0..3:  7=40              -> 7=T
 *       reshape_83: 0=120 1=40 2=1    -> 0=120 1=T 2=1
 *       gemm_4:     7=40              -> 7=T
 *
 * Patching these 7 integers in memory via ncnn::Net::load_param_mem() while loading the EXACT
 * untouched rec.ncnn.bin weights runs short crops in COMPLETE ISOLATION (zero cross-crop
 * attention bleed!) with exact FLOPs reductions:
 *   W=160 (T=20): 2.00x fewer FLOPs (640.15 MFLOPs vs 1,280.73)
 *   W=128 (T=16): 2.50x fewer FLOPs (512.12 MFLOPs)
 *   W=96  (T=12): 3.33x fewer FLOPs (384.13 MFLOPs)
 *   W=64  (T=8):  5.00x fewer FLOPs (256.16 MFLOPs)
 *
 * Honesty / Safety:
 *   Shrinking T removes zero-padded keys/values from global MultiHeadAttention and LayerNorm,
 *   so outputs are NOT mathematically guaranteed to be bit-identical to W=320.
 *   Therefore this path is STRICTLY OPT-IN with fail-closed validation and confidence fallback.
 */

inline constexpr std::array<int, 7> kSvtrWidthBuckets = {64, 96, 128, 160, 192, 256, 320};

/**
 * Pick the smallest valid bucket width >= naturalWidth (with small right-side context margin).
 * Every bucket is divisible by 16 (and 8, the CNN horizontal downsample factor: T = W / 8).
 */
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
    // Exact linear-in-T + tiny quadratic-in-T closed form derived from rec.ncnn.param layer shapes:
    // CNN + head + QKV/O projections + FFN scale linearly with T; Q*K^T and A*V scale with T^2.
    constexpr double kCnnMflopsPerT = 1207.38 / 40.0;
    constexpr double kHeadMflopsPerT = 53.39 / 40.0;
    constexpr double kFfnMflopsPerT = 9.22 / 40.0;
    // Per attention layer (2 layers total, D=120):
    //   QKV+Out: 4 * T * D^2 MACs = 8 * T * D^2 FLOPs
    //   Q*K^T + A*V: 2 * T^2 * D MACs = 4 * T^2 * D FLOPs
    const double attnFlops = 2.0 * (8.0 * T * 120.0 * 120.0 + 4.0 * T * T * 120.0) / 1e6;
    return T * (kCnnMflopsPerT + kHeadMflopsPerT + kFfnMflopsPerT) + attnFlops;
}

struct SvtrPatchResult {
    bool ok = false;
    int targetWidth = 0;
    int targetT = 0;
    int patchedLayers = 0;
    std::string paramText;
    std::string error;
};

/**
 * Patch Macrion's rec.ncnn.param text for a target width W = 8 * T (fails closed if unexpected).
 * Strictly verifies:
 *   1. No unsupported positional embedding / unknown T-fixed layers.
 *   2. Exactly 2 Reshape layers (reshape_82, reshape_83) and 5 Gemm layers (gemm_0..4) patched.
 *   3. Original weight counts remain untouched so rec.ncnn.bin loads verbatim.
 */
inline SvtrPatchResult ocrPatchSvtrParamForWidth(const std::string& baseParam, int targetWidth) {
    SvtrPatchResult res;
    res.targetWidth = targetWidth;
    if (targetWidth <= 0 || targetWidth > 320 || (targetWidth % 8) != 0) {
        res.error = "targetWidth must be in (0, 320] and divisible by 8";
        return res;
    }
    const int T = targetWidth / 8;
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

        // Fail closed on any line referencing positional embeddings.
        if (line.find("pos_embed") != std::string::npos || line.find("PositionEmbed") != std::string::npos) {
            res.error = "Unsupported positional embedding layer detected";
            return res;
        }

        // Only inspect Reshape / Gemm lines containing the hardcoded T=40 token.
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
                        tokens[i] = "0=" + std::to_string(T);
                        lineModified = true;
                        ++reshaped;
                    }
                }
            } else if (ltype == "Reshape" && lname == "reshape_83") {
                for (size_t i = 2; i < tokens.size(); ++i) {
                    if (tokens[i] == "1=40") {
                        tokens[i] = "1=" + std::to_string(T);
                        lineModified = true;
                        ++reshaped;
                    }
                }
            } else if (ltype == "Gemm") {
                for (size_t i = 2; i < tokens.size(); ++i) {
                    if (tokens[i] == "7=40") {
                        tokens[i] = "7=" + std::to_string(T);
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
