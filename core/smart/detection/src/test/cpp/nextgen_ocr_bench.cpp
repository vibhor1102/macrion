/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "../../main/cpp/detector/matching/text/fuzzy_substring.hpp"
#include "../../main/cpp/detector/matching/text/ocr_adaptive_glyph_bank.hpp"
#include "../../main/cpp/detector/matching/text/ocr_dbnet_atlas.hpp"
#include "../../main/cpp/detector/matching/text/ocr_direct_plane.hpp"
#include "../../main/cpp/detector/matching/text/ocr_fast_postproc.hpp"
#include "../../main/cpp/detector/matching/text/ocr_svtr_pack.hpp"

using namespace smartautoclicker;

namespace {

struct RawImage {
    std::string label;
    std::string kind; // train / eval / neg / faint / blank / rotated / touching / gradient / dynamic
    std::string truth;
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgba;
};

bool loadPack(const std::string& path, std::vector<RawImage>& out) {
    std::ifstream in(path, std::ios::binary);
    if (!in) return false;
    uint32_t count = 0;
    in.read(reinterpret_cast<char*>(&count), 4);
    for (uint32_t i = 0; i < count; ++i) {
        auto readStr = [&]() -> std::string {
            uint32_t len = 0;
            in.read(reinterpret_cast<char*>(&len), 4);
            std::string s(len, '\0');
            in.read(s.data(), static_cast<std::streamsize>(len));
            return s;
        };
        RawImage img;
        img.label = readStr();
        img.kind = readStr();
        img.truth = readStr();
        uint32_t w = 0, h = 0;
        in.read(reinterpret_cast<char*>(&w), 4);
        in.read(reinterpret_cast<char*>(&h), 4);
        img.width = static_cast<int>(w);
        img.height = static_cast<int>(h);
        img.rgba.resize(static_cast<size_t>(w) * static_cast<size_t>(h) * 4u);
        in.read(reinterpret_cast<char*>(img.rgba.data()), static_cast<std::streamsize>(img.rgba.size()));
        out.push_back(std::move(img));
    }
    return true;
}

double msSince(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

// Baseline 3-pass preprocessing simulation matching current TextRecognizer / TextDetector:
// Pass 1: RGBA -> RGB copy
// Pass 2: RGB bilinear resize into temp buffer
// Pass 3: Copy into padded 320x48 canvas + normalize into float CHW
void baselinePreprocess3Pass(
        const uint8_t* rgba, int srcW, int srcH, int dstW, int dstH, int canvasW, int canvasH,
        std::vector<float>& outChw) {
    std::vector<uint8_t> rgb(static_cast<size_t>(srcW) * srcH * 3);
    for (int i = 0; i < srcW * srcH; ++i) {
        rgb[i * 3 + 0] = rgba[i * 4 + 0];
        rgb[i * 3 + 1] = rgba[i * 4 + 1];
        rgb[i * 3 + 2] = rgba[i * 4 + 2];
    }
    std::vector<uint8_t> resized(static_cast<size_t>(dstW) * dstH * 3);
    const float sx_scale = static_cast<float>(srcW) / static_cast<float>(dstW);
    const float sy_scale = static_cast<float>(srcH) / static_cast<float>(dstH);
    for (int dy = 0; dy < dstH; ++dy) {
        const float sy = std::clamp((dy + 0.5f) * sy_scale - 0.5f, 0.0f, static_cast<float>(srcH - 1));
        const int y0 = static_cast<int>(sy);
        const int y1 = std::min(y0 + 1, srcH - 1);
        const float fy = sy - static_cast<float>(y0);
        const float ify = 1.0f - fy;
        for (int dx = 0; dx < dstW; ++dx) {
            const float sx = std::clamp((dx + 0.5f) * sx_scale - 0.5f, 0.0f, static_cast<float>(srcW - 1));
            const int x0 = static_cast<int>(sx);
            const int x1 = std::min(x0 + 1, srcW - 1);
            const float fx = sx - static_cast<float>(x0);
            const float ifx = 1.0f - fx;
            const int di = (dy * dstW + dx) * 3;
            for (int c = 0; c < 3; ++c) {
                const float v = ifx * ify * rgb[(y0 * srcW + x0) * 3 + c] +
                                fx * ify * rgb[(y0 * srcW + x1) * 3 + c] +
                                ifx * fy * rgb[(y1 * srcW + x0) * 3 + c] +
                                fx * fy * rgb[(y1 * srcW + x1) * 3 + c];
                resized[di + c] = static_cast<uint8_t>(std::clamp(static_cast<int>(v + 0.5f), 0, 255));
            }
        }
    }
    std::vector<uint8_t> padded(static_cast<size_t>(canvasW) * canvasH * 3, 0);
    for (int dy = 0; dy < dstH; ++dy) {
        std::memcpy(padded.data() + static_cast<size_t>(dy) * canvasW * 3,
                    resized.data() + static_cast<size_t>(dy) * dstW * 3,
                    static_cast<size_t>(dstW) * 3);
    }
    outChw.resize(static_cast<size_t>(3) * canvasW * canvasH);
    const size_t plane = static_cast<size_t>(canvasW) * canvasH;
    constexpr float kMean = 127.5f, kInv = 1.0f / 127.5f;
    for (int y = 0; y < canvasH; ++y) {
        for (int x = 0; x < canvasW; ++x) {
            const size_t p = static_cast<size_t>(y) * canvasW + x;
            outChw[p] = (padded[p * 3 + 0] - kMean) * kInv;
            outChw[plane + p] = (padded[p * 3 + 1] - kMean) * kInv;
            outChw[2 * plane + p] = (padded[p * 3 + 2] - kMean) * kInv;
        }
    }
}

// Baseline reference substring similarity (copied verbatim from 83bce70ba text_matcher.cpp)
float baselineSimilarity(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;
    const int n = static_cast<int>(recognized.size());
    const int m = static_cast<int>(target.size());
    const int maxLen = std::max(n, m);
    int maxAllowedDistance = static_cast<int>(std::ceil((1.f - minSimilarity) * maxLen));
    if (std::abs(n - m) > maxAllowedDistance) return 0.f;
    auto norm = [](char c) { return (c >= 'A' && c <= 'Z') ? static_cast<char>(c + 32) : c; };
    std::vector<int> prevPrev(m + 1), prev(m + 1), curr(m + 1);
    for (int j = 0; j <= m; ++j) prev[j] = j;
    for (int i = 1; i <= n; ++i) {
        curr[0] = i;
        int rowMin = curr[0];
        char ca = norm(recognized[i - 1]);
        for (int j = 1; j <= m; ++j) {
            char cb = norm(target[j - 1]);
            int cost = (ca == cb) ? 0 : 1;
            int val = std::min({prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost});
            if (i > 1 && j > 1 && ca == norm(target[j - 2]) && norm(recognized[i - 2]) == cb) {
                val = std::min(val, prevPrev[j - 2] + 1);
            }
            curr[j] = val;
            rowMin = std::min(rowMin, val);
        }
        if (rowMin > maxAllowedDistance) return 0.f;
        std::swap(prevPrev, prev);
        std::swap(prev, curr);
    }
    return std::max(0.f, 1.f - static_cast<float>(prev[m]) / static_cast<float>(maxLen));
}

float baselineBestSubstring(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;
    if (recognized.find(target) != std::string::npos) return 1.f;
    const int targetLen = static_cast<int>(target.size());
    const int recognizedLen = static_cast<int>(recognized.size());
    if (recognizedLen <= targetLen) return baselineSimilarity(recognized, target, minSimilarity);
    float bestScore = 0.f;
    const int minWindow = std::max(1, targetLen - 2);
    const int maxWindow = std::min(recognizedLen, targetLen + 4);
    std::string window;
    for (int ws = minWindow; ws <= maxWindow; ++ws) {
        for (int start = 0; start <= recognizedLen - ws; ++start) {
            window.assign(recognized.data() + start, static_cast<size_t>(ws));
            float score = baselineSimilarity(window, target, minSimilarity);
            if (score > bestScore) {
                bestScore = score;
                if (bestScore == 1.f) return bestScore;
            }
        }
    }
    return bestScore;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "Usage: " << argv[0] << " <fixture_pack.bin>\n";
        return 1;
    }

    std::vector<RawImage> images;
    if (!loadPack(argv[1], images) || images.empty()) {
        std::cerr << "Failed to load fixture pack: " << argv[1] << "\n";
        return 1;
    }
    std::cout << "Loaded " << images.size() << " real & adversarial crops from " << argv[1] << "\n\n";

    // =========================================================================
    // 1. EXACT: Digest & Conservative Flat-ROI Skip (real + faint + blank)
    // =========================================================================
    int faintSkipped = 0, faintTotal = 0;
    int blankSkipped = 0, blankTotal = 0;
    int realSkipped = 0, realTotal = 0;
    for (const auto& img : images) {
        auto d = ocrComputePlaneDigest(img.rgba.data(), static_cast<size_t>(img.width) * 4u, img.width, img.height, 4, 2);
        if (img.kind == "faint") {
            ++faintTotal;
            if (d.isFlat) ++faintSkipped;
        } else if (img.kind == "blank") {
            ++blankTotal;
            if (d.isFlat) ++blankSkipped;
        } else if (img.kind == "real_fixture") {
            ++realTotal;
            if (d.isFlat) ++realSkipped;
        }
    }
    std::cout << "=== 1. EXACT Flat-ROI Skip & 128-bit Digest ===\n";
    std::cout << "  Blank ROIs skipped:       " << blankSkipped << "/" << blankTotal << "\n";
    std::cout << "  Faint text falsely skipped: " << faintSkipped << "/" << faintTotal << " (MUST be 0)\n";
    std::cout << "  Real fixture falsely skipped: " << realSkipped << "/" << realTotal << " (MUST be 0)\n";
    assert(faintSkipped == 0 && realSkipped == 0);

    // =========================================================================
    // 2. EXACT: Direct-Plane Fused Preprocess vs 3-Pass Baseline
    // =========================================================================
    {
        const RawImage* src = nullptr;
        for (const auto& img : images) {
            if (img.width >= 180 && img.height >= 40) { src = &img; break; }
        }
        assert(src != nullptr);
        constexpr int kIters = 1000;
        std::vector<float> baseOut;
        OcrChwFloatBuffer fastBuf;
        fastBuf.ensureSize(320, 48);

        auto t0 = std::chrono::steady_clock::now();
        for (int i = 0; i < kIters; ++i) {
            baselinePreprocess3Pass(src->rgba.data(), src->width, src->height, 220, 48, 320, 48, baseOut);
        }
        double baseMs = msSince(t0);

        auto t1 = std::chrono::steady_clock::now();
        for (int i = 0; i < kIters; ++i) {
            ocrFillChwRect(fastBuf, 220, 0, 100, 48, 0.0f, 0.0f, 0.0f);
            ocrFusedResizeNormalizeChw(src->rgba.data(), static_cast<size_t>(src->width) * 4u,
                                       src->width, src->height, 4, fastBuf, 0, 0, 220, 48);
        }
        double fastMs = msSince(t1);

        std::cout << "\n=== 2. EXACT Direct-Plane Fused Preprocess (1000 crops -> 3x48x320) ===\n";
        std::cout << "  Baseline 3-pass (alloc+cvt+resize+pad+norm): " << std::fixed << std::setprecision(2) << baseMs << " ms\n";
        std::cout << "  Fused direct-plane (0 heap alloc):           " << fastMs << " ms (" << (baseMs / fastMs) << "x faster)\n";
        // Anti-DCE check
        volatile float sink = baseOut[0] + fastBuf.data[0];
        (void)sink;
    }

    // =========================================================================
    // 3. EXACT: Fast Zero-Mask DBNet Score-Map Post-Processor
    // =========================================================================
    {
        constexpr int W = 320, H = 192;
        std::vector<float> score(W * H, 0.05f);
        auto paintBox = [&](int x, int y, int bw, int bh, float peak) {
            for (int yy = y; yy < y + bh; ++yy) {
                for (int xx = x; xx < x + bw; ++xx) {
                    score[yy * W + xx] = peak;
                }
            }
        };
        paintBox(12, 16, 120, 18, 0.91f);
        paintBox(140, 18, 42, 16, 0.87f); // same line within 20px gap -> should merge
        paintBox(12, 60, 90, 20, 0.82f);  // second line
        paintBox(12, 110, 40, 16, 0.35f); // below minPeakScore 0.50 -> rejected
        paintBox(200, 110, 3, 20, 0.95f); // thinner than minSidePx 6 -> rejected

        auto t0 = std::chrono::steady_clock::now();
        std::vector<FastDbBox> boxes;
        for (int i = 0; i < 1000; ++i) {
            boxes = ocrFastExtractLineBoxes(score.data(), W, W, H, 0.30f, 0.50f, 20, 6);
        }
        double ppMs = msSince(t0);
        std::cout << "\n=== 3. EXACT Zero-Mask DBNet Post-Proc (320x192 score map x 1000) ===\n";
        std::cout << "  Detected lines: " << boxes.size() << " (expected 2), time: " << ppMs << " ms (" << ppMs << " us/map)\n";
        assert(boxes.size() == 2);
        assert(boxes[0].x == 12 && boxes[0].width == 170); // merged 12..182
        assert(boxes[1].x == 12 && boxes[1].y == 60);
    }

    // =========================================================================
    // 4. OPT-IN APPROXIMATE: DBNet-Atlas Multi-ROI Shelf Packer & Bleed Guard
    // =========================================================================
    {
        // Typical dynamic 8-ROI game HUD (1080x2400 screen)
        std::vector<AtlasRoiRequest> rois = {
            {0, 180, 64, -1, -1, -1},  // HP
            {1, 180, 64, -1, -1, -1},  // MP
            {2, 220, 72, -1, -1, -1},  // Score
            {3, 160, 56, -1, -1, -1},  // Coins
            {4, 140, 52, -1, -1, -1},  // Timer
            {5, 200, 60, -1, -1, -1},  // Wave
            {6, 260, 80, -1, -1, -1},  // Status label
            {7, 190, 58, -1, -1, -1},  // Combo
        };
        auto batches = ocrPlanDbNetAtlases(rois, /*gutterPx=*/16, /*maxCanvas=*/960, /*maxPack=*/480);
        std::cout << "\n=== 4. OPT-IN DBNet-Atlas Multi-ROI Packing (8 HUD ROIs) ===\n";
        std::cout << "  Baseline DBNet calls: 8 -> Atlas DBNet calls: " << batches.size()
                  << " (" << (8.0 / static_cast<double>(batches.size())) << "x fewer detector calls)\n";
        std::cout << "  Atlas[0] canvas: " << batches[0].canvasWidth << "x" << batches[0].canvasHeight
                  << " (" << batches[0].placements.size() << " ROIs packed)\n";

        // Verify coordinate demux + gutter bleed fallback detection
        std::vector<float> fakeScore(static_cast<size_t>(batches[0].canvasWidth) * batches[0].canvasHeight, 0.0f);
        // Clean high-confidence text box inside ROI 0
        const auto& p0 = batches[0].placements[0];
        for (int y = p0.atlasY + 10; y < p0.atlasY + 30; ++y)
            for (int x = p0.atlasX + 10; x < p0.atlasX + 90; ++x)
                fakeScore[static_cast<size_t>(y) * batches[0].canvasWidth + x] = 0.90f;
        // Bleed crossing ROI 1's gutter border -> must trigger needsIsolatedFallback
        const auto& p1 = batches[0].placements[1];
        fakeScore[static_cast<size_t>(p1.atlasY - 1) * batches[0].canvasWidth + p1.atlasX + 20] = 0.75f;
        // Near-threshold peak score inside ROI 2 -> must trigger needsIsolatedFallback
        const auto& p2 = batches[0].placements[2];
        for (int y = p2.atlasY + 10; y < p2.atlasY + 26; ++y)
            for (int x = p2.atlasX + 10; x < p2.atlasX + 70; ++x)
                fakeScore[static_cast<size_t>(y) * batches[0].canvasWidth + x] = 0.52f;

        auto demux = ocrDemuxAtlasScoreMap(batches[0], fakeScore.data(), batches[0].canvasWidth);
        assert(!demux[0].needsIsolatedFallback && demux[0].boxes.size() == 1);
        assert(demux[1].needsIsolatedFallback);
        assert(demux[2].needsIsolatedFallback);
        std::cout << "  Safety guards verified: clean accepted, gutter-bleed fallback, near-threshold fallback\n";
    }

    // =========================================================================
    // 5. OPT-IN APPROXIMATE: SVTR-Pack Multi-Crop Gutter-Isolated Batcher
    // =========================================================================
    {
        // Typical 8 dynamic short HUD text/number crops (height-48 aspect-preserving widths)
        std::vector<SvtrPackCropRequest> crops = {
            {0, 64, true},  // "1250"
            {1, 48, true},  // "98%"
            {2, 80, true},  // "READY"
            {3, 56, true},  // "04:59"
            {4, 40, true},  // "OK"
            {5, 72, true},  // "Lv.12"
            {6, 52, true},  // "x100"
            {7, 68, true},  // "WAVE3"
        };
        SvtrPackConfig cfg;
        auto batches = ocrPlanSvtrBatches(crops, cfg);
        std::cout << "\n=== 5. OPT-IN SVTR-Pack Multi-Crop Packing (8 dynamic short crops) ===\n";
        std::cout << "  Baseline SVTR calls: 8 -> Packed SVTR calls: " << batches.size()
                  << " (" << (8.0 / static_cast<double>(batches.size())) << "x fewer recognizer calls)\n";
        for (size_t i = 0; i < batches.size(); ++i) {
            std::cout << "  Batch[" << i << "]: " << batches[i].slots.size()
                      << " crops, usedWidth=" << batches[i].usedWidth << "/320 ("
                      << std::setprecision(1) << (100.0 * batches[i].usedWidth / 320.0) << "% utilization)\n";
        }

        // Verify conservative demux guards (bleed in gutter + low confidence + low margin)
        const auto& b0 = batches[0];
        std::vector<SvtrPackToken> toks;
        // Slot 0: clean high-conf tokens
        toks.push_back({"A", 0.96f, 0.90f, b0.slots[0].startX + 12.0f});
        toks.push_back({"B", 0.94f, 0.88f, b0.slots[0].startX + 30.0f});
        // Slot 1: ambiguous low-margin token -> must trigger fallback
        toks.push_back({"1", 0.82f, 0.15f, b0.slots[1].startX + 16.0f});
        // Gutter bleed between slot 2 and slot 3 (if present)
        if (b0.slots.size() >= 4) {
            const float midGutter = 0.5f * (b0.slots[2].startX + b0.slots[2].width + b0.slots[3].startX);
            toks.push_back({"?", 0.40f, 0.20f, midGutter});
        }
        auto res = ocrDemuxSvtrPackedTokens(b0, toks, cfg);
        assert(res[0].accepted && res[0].text == "AB");
        assert(res[1].needsIsolatedFallback);
        if (b0.slots.size() >= 4) {
            assert(res[2].needsIsolatedFallback && res[3].needsIsolatedFallback);
        }
        std::cout << "  Safety guards verified: clean slot accepted, low-margin fallback, gutter-bleed fallback\n";
    }

    // =========================================================================
    // 6. EXACT: 3-Layer Multi-Window Fuzzy Substring Matcher Parity & Speed
    // =========================================================================
    {
        std::vector<std::pair<std::string, std::string>> cases = {
            {"Serif Regular: Chapter IV - Victory", "Chapter IV", },
            {"Play Round 44px START", "Play Round 44px START"},
            {"CLAIM +250 COINS NOW", "CLAlM +25O"},
            {"HP 12450 / 15000 MP 880 / 1000", "12450 / 15000"},
            {"Press START to begin the dungeon raid", "dungeon riad"},
            {"Completely unrelated status message", "VICTORY"},
            {"abcdefghij", "axcdefyhij"},
            {"COlNS: 9,876.54", "Coins: 9,876"},
        };
        FuzzySubstringScratch scratch;
        int mismatches = 0;
        for (const auto& [rec, tgt] : cases) {
            for (float th : {0.5f, 0.7f, 0.8f, 0.9f}) {
                float b = baselineBestSubstring(rec, tgt, th);
                float e = exactBestSubstringSimilarity(rec, tgt, th, scratch);
                if (std::abs(b - e) > 1e-6f) ++mismatches;
            }
        }
        auto t0 = std::chrono::steady_clock::now();
        volatile float sink = 0.0f;
        for (int it = 0; it < 200; ++it) {
            for (const auto& [rec, tgt] : cases) {
                sink = sink + baselineBestSubstring(rec, tgt, 0.8f);
            }
        }
        double baseMs = msSince(t0);
        auto t1 = std::chrono::steady_clock::now();
        for (int it = 0; it < 200; ++it) {
            for (const auto& [rec, tgt] : cases) {
                sink = sink + exactBestSubstringSimilarity(rec, tgt, 0.8f, scratch);
            }
        }
        double fastMs = msSince(t1);
        std::cout << "\n=== 6. EXACT 3-Layer Fuzzy Substring Matcher ===\n";
        std::cout << "  Parity mismatches: " << mismatches << " (MUST be 0)\n";
        std::cout << "  Baseline: " << baseMs << " ms -> Exact 3-layer: " << fastMs << " ms (" << (baseMs / fastMs) << "x faster)\n";
        assert(mismatches == 0);
    }

    // =========================================================================
    // 7. OPT-IN APPROXIMATE: Dual-Polarity Adaptive HUD Segmenter + AA Glyph Bank
    // =========================================================================
    {
        AdaptiveHudGlyphBank bank;
        int trainedCount = 0;
        for (const auto& img : images) {
            if (img.kind != "train") continue;
            auto seg = segmentAdaptiveHudLine(img.rgba.data(), static_cast<size_t>(img.width) * 4u, img.width, img.height, 4);
            if (bank.learnFromTeacher(seg, img.truth, 0.96f)) {
                ++trainedCount;
            }
        }

        int evalTotal = 0, evalCorrect = 0, evalFallback = 0, evalWrong = 0;
        int gradTotal = 0, gradCorrect = 0;
        int negTotal = 0, negFalseAccept = 0;
        int rotTotal = 0, rotRejected = 0;
        int touchTotal = 0, touchRejected = 0;
        int faintAccepted = 0;
        double evalUsTotal = 0.0;

        for (const auto& img : images) {
            auto t0 = std::chrono::steady_clock::now();
            auto seg = segmentAdaptiveHudLine(img.rgba.data(), static_cast<size_t>(img.width) * 4u, img.width, img.height, 4);
            auto m = bank.match(seg, /*requireNumber=*/(img.kind == "eval" || img.kind == "gradient" || img.kind == "neg"),
                                NumberFormat::AUTO, 0.80f, 0.05f);
            double us = std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - t0).count();

            if (img.kind == "eval") {
                ++evalTotal;
                evalUsTotal += us;
                if (m.accepted) {
                    if (m.text == img.truth) ++evalCorrect;
                    else ++evalWrong;
                } else {
                    ++evalFallback;
                }
            } else if (img.kind == "gradient") {
                ++gradTotal;
                if (m.accepted && m.text == img.truth) ++gradCorrect;
            } else if (img.kind == "neg") {
                ++negTotal;
                if (m.accepted) ++negFalseAccept;
            } else if (img.kind == "rotated") {
                ++rotTotal;
                if (!m.accepted) ++rotRejected;
            } else if (img.kind == "touching") {
                ++touchTotal;
                if (!m.accepted) ++touchRejected;
            } else if (img.kind == "faint") {
                if (m.accepted) ++faintAccepted;
            }
        }

        // Dynamic changing-frame simulation: 100 unique numeric frames (0% static-cache hit rate!)
        std::vector<const RawImage*> dynFrames;
        for (const auto& img : images) if (img.kind == "dynamic") dynFrames.push_back(&img);
        int dynHits = 0, dynCorrect = 0;
        auto td0 = std::chrono::steady_clock::now();
        for (const auto* img : dynFrames) {
            auto seg = segmentAdaptiveHudLine(img->rgba.data(), static_cast<size_t>(img->width) * 4u, img->width, img->height, 4);
            auto m = bank.match(seg, /*requireNumber=*/true, NumberFormat::AUTO, 0.80f, 0.05f);
            if (m.accepted) {
                ++dynHits;
                if (m.text == img->truth) ++dynCorrect;
            }
        }
        double dynMs = msSince(td0);

        std::cout << "\n=== 7. OPT-IN Dual-Polarity Adaptive HUD Glyph Bank ===\n";
        std::cout << "  Bootstrapped from " << trainedCount << " teacher crops -> " << bank.size() << " templates\n";
        std::cout << "  Multi-font/polarity eval: " << evalCorrect << "/" << evalTotal
                  << " exact, " << evalFallback << " conservative fallbacks, " << evalWrong << " wrong (avg "
                  << std::setprecision(1) << (evalTotal ? evalUsTotal / evalTotal : 0.0) << " us/crop)\n";
        std::cout << "  Gradient lighting eval:   " << gradCorrect << "/" << gradTotal << " exact\n";
        std::cout << "  Dynamic changing frames:  " << dynCorrect << "/" << dynFrames.size()
                  << " exact (" << dynHits << " fast-path hits, " << std::setprecision(2) << dynMs << " ms total, "
                  << std::setprecision(1) << (dynFrames.empty() ? 0.0 : (dynMs * 1000.0 / dynFrames.size())) << " us/frame)\n";
        std::cout << "  Adversarial safety:\n";
        std::cout << "    Negatives false-accepted: " << negFalseAccept << "/" << negTotal << " (MUST be 0)\n";
        std::cout << "    Rotated safely rejected:  " << rotRejected << "/" << rotTotal << "\n";
        std::cout << "    Touching safely rejected: " << touchRejected << "/" << touchTotal << "\n";
        std::cout << "    Faint text false-accepted: " << faintAccepted << "\n";
        assert(negFalseAccept == 0);
        assert(evalWrong == 0);
    }

    std::cout << "\nALL ASSERTIONS PASSED.\n";
    return 0;
}
