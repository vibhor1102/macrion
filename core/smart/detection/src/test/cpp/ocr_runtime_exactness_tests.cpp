/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <string>
#include <unordered_set>
#include <vector>

#include "../../main/cpp/detector/matching/text/ocr_direct_plane.hpp"
#include "../../main/cpp/detector/matching/text/ocr_fast_postproc.hpp"
#include "../../main/cpp/detector/matching/text/ocr_runtime_config.hpp"
#include "../../main/cpp/detector/matching/text/ocr_svtr_dynamic.hpp"

using namespace smartautoclicker;

namespace {

std::string readFile(const std::string& path) {
    std::ifstream in(path);
    if (!in) return "";
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

} // namespace

int main() {
    std::cout << "=== 1. Default OcrRuntimeConfig Preserves Baseline ===\n";
    OcrRuntimeConfig def;
    assert(def.toFlags() == OCR_FLAG_NONE);
    assert(!def.exactSharedCache && !def.exactFuzzyMatcher && !def.ncnnTuning &&
           !def.flatRoiSkip && !def.directPlanePreprocess && !def.fastPostProc &&
           !def.dbnetAtlas && !def.svtrDynamicWidth && !def.svtrPack && !def.adaptiveHudGlyphBank);
    std::cout << "  PASS: All 10 flags default to false (flags == 0)\n";

    std::cout << "\n=== 2. Real rec.ncnn.param Dynamic-Width Patcher & FLOPs ===\n";
    const std::string paramPath =
            "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.param";
    const std::string baseParam = readFile(paramPath);
    assert(!baseParam.empty());

    const double baseFlops = ocrEstimateSvtrMflops(320);
    double prevFlops = 0.0;
    for (int w : kSvtrWidthBuckets) {
        const auto patched = ocrPatchSvtrParamForWidth(baseParam, w);
        assert(patched.ok);
        assert(patched.patchedLayers == 7); // reshape_82, reshape_83, gemm_0..4
        assert(patched.targetT == w / 8);
        const double f = ocrEstimateSvtrMflops(w);
        assert(f > prevFlops);
        prevFlops = f;
        std::cout << "  W=" << std::setw(3) << w << " (T=" << std::setw(2) << (w / 8)
                  << "): " << std::fixed << std::setprecision(2) << f << " MFLOPs ("
                  << (baseFlops / f) << "x fewer FLOPs vs 320)\n";
    }
    // Verify single fully-dynamic -1 patch (0 extra RAM!).
    const auto dynPatched = ocrPatchSvtrParamForWidth(baseParam, -1);
    assert(dynPatched.ok && dynPatched.patchedLayers == 7 && dynPatched.targetT == -1);
    // Fail-closed rejection on positional embeddings & bad widths.
    assert(!ocrPatchSvtrParamForWidth(baseParam + "\nPositionEmbed pe 1 1 0 1\n", 160).ok);
    assert(!ocrPatchSvtrParamForWidth(baseParam, 100).ok); // not divisible by 8
    assert(!ocrPatchSvtrParamForWidth("7767517\n1 1\nInput in0 0 1 in0\n", 160).ok);
    std::cout << "  PASS: Fail-closed guards verified\n";

    std::cout << "\n=== 3. Bilinear Rounding Precision Audit ===\n";
    constexpr int srcW = 137, srcH = 39, dstW = 160, dstH = 48;
    std::vector<uint8_t> rgba(srcW * srcH * 4);
    for (int y = 0; y < srcH; ++y) {
        for (int x = 0; x < srcW; ++x) {
            const size_t i = (static_cast<size_t>(y) * srcW + x) * 4;
            rgba[i + 0] = static_cast<uint8_t>((x * 7 + y * 13) & 255);
            rgba[i + 1] = static_cast<uint8_t>((x * 11 + y * 5) & 255);
            rgba[i + 2] = static_cast<uint8_t>((x * 3 + y * 19) & 255);
            rgba[i + 3] = 255;
        }
    }
    OcrChwFloatBuffer chw;
    chw.ensureSize(dstW, dstH);
    ocrFusedResizeNormalizeChw(rgba.data(), srcW * 4, srcW, srcH, 4, chw, 0, 0, dstW, dstH);
    double maxDiff = 0.0, sumDiff = 0.0;
    for (int dy = 0; dy < dstH; ++dy) {
        double sy = std::clamp((dy + 0.5) * (static_cast<double>(srcH) / dstH) - 0.5, 0.0, static_cast<double>(srcH - 1));
        int y0 = static_cast<int>(sy), y1 = std::min(y0 + 1, srcH - 1);
        double fy = sy - y0;
        for (int dx = 0; dx < dstW; ++dx) {
            double sx = std::clamp((dx + 0.5) * (static_cast<double>(srcW) / dstW) - 0.5, 0.0, static_cast<double>(srcW - 1));
            int x0 = static_cast<int>(sx), x1 = std::min(x0 + 1, srcW - 1);
            double fx = sx - x0;
            for (int c = 0; c < 3; ++c) {
                auto px = [&](int x, int y) { return static_cast<double>(rgba[(static_cast<size_t>(y) * srcW + x) * 4 + c]); };
                double ref = (1 - fx) * (1 - fy) * px(x0, y0) + fx * (1 - fy) * px(x1, y0) +
                             (1 - fx) * fy * px(x0, y1) + fx * fy * px(x1, y1);
                double refNorm = (ref - 127.5) / 127.5;
                double got = static_cast<double>(chw.plane(c)[static_cast<size_t>(dy) * dstW + dx]);
                double d = std::abs(refNorm - got);
                maxDiff = std::max(maxDiff, d);
                sumDiff += d;
            }
        }
    }
    std::cout << "  Max normalized diff vs FP64 bilinear: " << std::scientific << maxDiff
              << ", mean diff: " << (sumDiff / (dstW * dstH * 3)) << "\n";
    assert(maxDiff < 1e-4);

    std::cout << "\n=== 4. Near-Flat Spread Boundary Audit (spread 0..10) ===\n";
    for (int spread : {0, 1, 2, 3, 4, 6, 10}) {
        std::vector<uint8_t> buf(64 * 24 * 4, 128);
        buf[(10 * 64 + 20) * 4 + 0] = static_cast<uint8_t>(128 + spread);
        auto d = ocrComputePlaneDigest(buf.data(), 64 * 4, 64, 24, 4, /*maxFlatSpread=*/2);
        const bool expectedFlat = (spread <= 2);
        assert(d.isFlat == expectedFlat);
        std::cout << "  spread=" << std::setw(2) << spread << " -> isFlat=" << (d.isFlat ? "true" : "false") << "\n";
    }

    std::cout << "\n=== 5. 128-bit Digest Collision & Row-Transposition Audit ===\n";
    std::unordered_set<uint64_t> seenLo, seenHi;
    std::vector<uint8_t> base(32 * 16 * 4, 42);
    for (int i = 0; i < 2000; ++i) {
        std::vector<uint8_t> cur = base;
        cur[static_cast<size_t>(i % cur.size())] ^= static_cast<uint8_t>(1u + (i / cur.size()));
        auto d = ocrComputePlaneDigest(cur.data(), 32 * 4, 32, 16, 4);
        if (!seenLo.insert(d.digest.lo).second) {
            std::cerr << "  lo collision at i=" << i << "\n";
            return 1;
        }
        if (!seenHi.insert(d.digest.hi).second) {
            std::cerr << "  hi collision at i=" << i << "\n";
            return 1;
        }
    }
    // Distinct vertically transposed rows must produce distinct digests.
    std::vector<uint8_t> tA(4 * 2 * 4, 0), tB(4 * 2 * 4, 0);
    tA[0] = 255; // row 0
    tB[16] = 255; // row 1
    assert(ocrComputePlaneDigest(tA.data(), 16, 4, 2, 4).digest !=
           ocrComputePlaneDigest(tB.data(), 16, 4, 2, 4).digest);
    std::cout << "  PASS: 2000/2000 unique single-byte flips (both lanes), row transposition distinct\n";

    std::cout << "\n=== 6. Contour Merging Audit (tight vertical lines vs wide horizontal gap) ===\n";
    constexpr int W = 240, H = 80;
    std::vector<float> sm(W * H, 0.0f);
    auto box = [&](int x, int y, int bw, int bh, float v) {
        for (int yy = y; yy < y + bh; ++yy)
            for (int xx = x; xx < x + bw; ++xx)
                sm[yy * W + xx] = v;
    };
    box(10, 10, 50, 12, 0.9f); // line 1 word A
    box(76, 10, 40, 12, 0.9f); // line 1 word B (16px gap <= 20 -> merges)
    box(10, 24, 90, 12, 0.9f); // line 2 (2px vertical gap -> MUST stay separate!)
    box(10, 50, 40, 12, 0.9f); // line 3 word A
    box(80, 50, 40, 12, 0.9f); // line 3 word B (30px gap > 20 -> stays separate!)
    // Explicit narrow gap=20 keeps 30px word gap split, merges 16px, keeps vertical 2px separate.
    auto lines = ocrFastExtractLineBoxes(sm.data(), W, W, H, 0.3f, 0.5f, 20, 6);
    assert(lines.size() == 4);
    assert(lines[0].x == 10 && lines[0].width == 106); // merged word A+B
    assert(lines[1].y == 24 && lines[1].width == 90);  // separate vertical row
    // Default baseline-matched gap=39 merges 30px word gap (matching cv::dilate 40x3!).
    auto lines39 = ocrFastExtractLineBoxes(sm.data(), W, W, H, 0.3f, 0.5f);
    assert(lines39.size() == 3);
    assert(lines39[2].x == 10 && lines39[2].width == 110);
    std::cout << "  PASS: gap=20 -> 4 lines; baseline-matched default gap=39 -> 3 lines (matches dilate 40x3!)\n";

    std::cout << "\nALL EXACTNESS & DYNAMIC-SVTR CHECKS PASSED.\n";
    return 0;
}
