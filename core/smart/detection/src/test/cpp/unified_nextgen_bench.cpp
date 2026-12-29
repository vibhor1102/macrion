#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <numeric>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "../../main/cpp/detector/matching/template/flat_sqdiff_search.hpp"
#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"
#include "../../main/cpp/detector/matching/template/spatial_halo_cache.hpp"
#include "../../main/cpp/detector/matching/text/fuzzy_substring.hpp"
#include "../../main/cpp/detector/matching/text/ocr_roi_skip.hpp"

using namespace smartautoclicker;
using Clock = std::chrono::steady_clock;

static double msSince(Clock::time_point t0, Clock::time_point t1) {
    return std::chrono::duration<double, std::milli>(t1 - t0).count();
}

static double percentile(std::vector<double> vals, double p) {
    if (vals.empty()) return 0.0;
    std::sort(vals.begin(), vals.end());
    const size_t idx = std::min(vals.size() - 1, static_cast<size_t>(std::floor(p * (vals.size() - 1))));
    return vals[idx];
}

// Baseline fuzzy substring DP oracle copied verbatim from 83bce70ba TextMatcher.
static char baselineNormalizeChar(char c) {
    return (c >= 'A' && c <= 'Z') ? static_cast<char>(c + 32) : c;
}

static float baselineSimilarity(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;
    const int n = static_cast<int>(recognized.size());
    const int m = static_cast<int>(target.size());
    const int maxLen = std::max(n, m);
    const int maxAllowed = static_cast<int>(std::ceil((1.f - minSimilarity) * maxLen));
    if (std::abs(n - m) > maxAllowed) return 0.f;
    std::vector<int> prevPrev(m + 1), prev(m + 1), curr(m + 1);
    for (int j = 0; j <= m; ++j) prev[j] = j;
    for (int i = 1; i <= n; ++i) {
        curr[0] = i;
        int rowMin = curr[0];
        const char ca = baselineNormalizeChar(recognized[i - 1]);
        for (int j = 1; j <= m; ++j) {
            const char cb = baselineNormalizeChar(target[j - 1]);
            const int cost = (ca == cb) ? 0 : 1;
            int val = std::min({prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost});
            if (i > 1 && j > 1 && ca == baselineNormalizeChar(target[j - 2]) &&
                baselineNormalizeChar(recognized[i - 2]) == cb) {
                val = std::min(val, prevPrev[j - 2] + 1);
            }
            curr[j] = val;
            rowMin = std::min(rowMin, val);
        }
        if (rowMin > maxAllowed) return 0.f;
        std::swap(prevPrev, prev);
        std::swap(prev, curr);
    }
    return std::max(0.f, 1.f - static_cast<float>(prev[m]) / static_cast<float>(maxLen));
}

static float baselineBestSubstring(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;
    if (recognized.find(target) != std::string::npos) return 1.f;
    const int tLen = static_cast<int>(target.size());
    const int rLen = static_cast<int>(recognized.size());
    if (rLen <= tLen) return baselineSimilarity(recognized, target, minSimilarity);
    float best = 0.f;
    const int minW = std::max(1, tLen - 2);
    const int maxW = std::min(rLen, tLen + 4);
    std::string window;
    for (int ws = minW; ws <= maxW; ++ws) {
        for (int st = 0; st <= rLen - ws; ++st) {
            window.assign(recognized.data() + st, ws);
            const float s = baselineSimilarity(window, target, minSimilarity);
            if (s > best) {
                best = s;
                if (best == 1.f) return best;
            }
        }
    }
    return best;
}

static std::array<double, 3> computeHsvMean(const cv::Mat& rgba) {
    cv::Mat rgb, hsv;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const auto m = cv::mean(hsv);
    return {m[0], m[1], m[2]};
}

static void updateBorrowedTileGrid(
        const uint8_t* data,
        int width,
        int height,
        int rowStride,
        macrion::display::exp::TileVersionGrid& grid,
        std::vector<uint64_t>& hashes,
        uint64_t& gen,
        bool reset
) {
    constexpr int kTile = macrion::display::exp::TileVersionGrid::kTileSize;
    const int gridW = (width + kTile - 1) / kTile;
    const int gridH = (height + kTile - 1) / kTile;
    const size_t tileCount = static_cast<size_t>(gridW) * static_cast<size_t>(gridH);
    if (reset) {
        grid.width = width;
        grid.height = height;
        grid.gridW = gridW;
        grid.gridH = gridH;
        grid.frameMaxVersion = 1;
        grid.rowMaxVersion.assign(gridH, 1);
        grid.tileVersion.assign(tileCount, 1);
        hashes.assign(tileCount, 0);
        gen = 1;
    } else {
        ++gen;
    }
    uint64_t frameMax = grid.frameMaxVersion;
    for (int ty = 0; ty < gridH; ++ty) {
        const int y0 = ty * kTile;
        const int y1 = std::min(height, y0 + kTile);
        uint64_t rowMax = grid.rowMaxVersion[ty];
        for (int tx = 0; tx < gridW; ++tx) {
            const int x0 = tx * kTile;
            const int x1 = std::min(width, x0 + kTile);
            const size_t bytes = static_cast<size_t>(x1 - x0) * 4;
            uint64_t h = 0xcbf29ce484222325ULL;
            for (int y = y0; y < y1; ++y) {
                const uint8_t* row = data + static_cast<size_t>(y) * rowStride + static_cast<size_t>(x0) * 4;
                size_t off = 0;
                while (off + 8 <= bytes) {
                    uint64_t w = 0;
                    std::memcpy(&w, row + off, 8);
                    h ^= w;
                    h *= 0x100000001b3ULL;
                    off += 8;
                }
                while (off < bytes) {
                    h ^= row[off++];
                    h *= 0x100000001b3ULL;
                }
            }
            const size_t idx = static_cast<size_t>(ty) * gridW + tx;
            if (reset || hashes[idx] != h) {
                hashes[idx] = h;
                grid.tileVersion[idx] = gen;
                rowMax = gen;
                frameMax = gen;
            }
        }
        grid.rowMaxVersion[ty] = rowMax;
    }
    grid.frameMaxVersion = frameMax;
}

static cv::Mat makeSyntheticScreen(int w, int h, uint32_t seed) {
    cv::Mat img(h, w, CV_8UC4);
    std::mt19937 rng(seed);
    for (int y = 0; y < h; ++y) {
        auto* row = img.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            row[x][0] = static_cast<uint8_t>((x * 7 + y * 3 + rng()) & 0xFF);
            row[x][1] = static_cast<uint8_t>((x * 3 + y * 11 + rng()) & 0xFF);
            row[x][2] = static_cast<uint8_t>((x * 5 + y * 5 + rng()) & 0xFF);
            row[x][3] = 255;
        }
    }
    return img;
}

int main() {
    constexpr int W = 1080;
    constexpr int H = 1920;
    constexpr int kFrames = 20;

    std::cout << "=== Unified Next-Gen Macrion Engine Benchmark (OpenCV "
              << CV_VERSION << ") ===\n";
    std::cout << "Resolution: " << W << "x" << H << " RGBA, Frames: " << kFrames << "\n\n";

    // Build synthetic textured and uniform flat templates
    cv::Mat baseScreen = makeSyntheticScreen(W, H, 12345);
    cv::Mat baseGray;
    cv::cvtColor(baseScreen, baseGray, cv::COLOR_RGBA2GRAY);

    const cv::Rect texturedRoi(220, 420, 64, 64);
    cv::Mat texturedTplColor = baseScreen(texturedRoi).clone();
    cv::Mat texturedTplGray;
    cv::cvtColor(texturedTplColor, texturedTplGray, cv::COLOR_RGBA2GRAY);
    const auto texturedHsv = computeHsvMean(texturedTplColor);

    const std::array<uint8_t, 4> flatRgba = {240, 80, 40, 255};
    cv::Mat flatTplColor(48, 48, CV_8UC4, cv::Scalar(flatRgba[0], flatRgba[1], flatRgba[2], flatRgba[3]));
    cv::Mat flatTplGray;
    cv::cvtColor(flatTplColor, flatTplGray, cv::COLOR_RGBA2GRAY);
    const auto flatHsv = computeHsvMean(flatTplColor);

    const cv::Rect fullRoi(0, 0, W, H);
    const cv::Rect hudRoi(40, 40, 280, 120);

    // 1. Mixed Changing-Screen Benchmark (8% moving patch + HUD flip + textured + flat)
    std::vector<double> baseMixedMs, optMixedMs;
    int mixedParityMismatches = 0;

    macrion::display::exp::TileVersionGrid tileGrid;
    std::vector<uint64_t> tileHashes;
    uint64_t tileGen = 0;
    exp::SpatialHaloCache texturedHalo;
    FlatSqdiffScratch flatScratch;
    ocr_opt::BoundedLruCache<uint64_t, std::string> ocrCache(32);

    size_t baseTrafficBytes = 0;
    size_t optTrafficBytes = 0;

    for (int f = 0; f < kFrames; ++f) {
        cv::Mat frame = baseScreen.clone();
        // Actively change ~8% of the screen every frame (moving game patch)
        const int px = 100 + (f * 37) % 600;
        const int py = 900 + (f * 29) % 500;
        cv::rectangle(frame, cv::Rect(px, py, 280, 280), cv::Scalar((f * 31) % 255, (f * 53) % 255, 180, 255), cv::FILLED);
        // Place flat template in HUD on even frames, hide on odd frames
        if (f % 2 == 0) {
            cv::rectangle(frame, cv::Rect(600, 180, 48, 48), cv::Scalar(flatRgba[0], flatRgba[1], flatRgba[2], flatRgba[3]), cv::FILLED);
        }

        // --- BASELINE: full-frame copy + full RGBA->GRAY + OpenCV matchTemplate (textured + flat) ---
        const auto bt0 = Clock::now();
        cv::Mat copiedBitmap = frame.clone(); // Bitmap copy
        baseTrafficBytes += copiedBitmap.total() * copiedBitmap.elemSize();
        cv::Mat bGray;
        cv::cvtColor(copiedBitmap, bGray, cv::COLOR_RGBA2GRAY);
        cv::Mat bResTextured(H - texturedTplGray.rows + 1, W - texturedTplGray.cols + 1, CV_32F);
        cv::matchTemplate(bGray, texturedTplGray, bResTextured, cv::TM_CCOEFF_NORMED);
        double bMax = 0;
        cv::Point bMaxLoc;
        cv::minMaxLoc(bResTextured, nullptr, &bMax, nullptr, &bMaxLoc);
        const bool bTexFound = bMax >= 0.90;

        cv::Mat bResFlat(H - flatTplColor.rows + 1, W - flatTplColor.cols + 1, CV_32F);
        cv::matchTemplate(copiedBitmap, flatTplColor, bResFlat, cv::TM_SQDIFF);
        const double maxErr = 255.0 * 255.0 * flatTplColor.total() * 4.0;
        bResFlat.convertTo(bResFlat, CV_32F, -1.0 / maxErr, 1.0);
        double bFlatMax = 0;
        cv::Point bFlatLoc;
        cv::minMaxLoc(bResFlat, nullptr, &bFlatMax, nullptr, &bFlatLoc);
        const bool bFlatFound = bFlatMax >= 0.99;
        const auto bt1 = Clock::now();
        baseMixedMs.push_back(msSince(bt0, bt1));

        // --- UNIFIED: zero-copy borrowed plane + on-plane tile diff + halo cache + flat integral ---
        const auto ot0 = Clock::now();
        updateBorrowedTileGrid(frame.data, W, H, static_cast<int>(frame.step), tileGrid, tileHashes, tileGen, f == 0);
        optTrafficBytes += tileHashes.size() * sizeof(uint64_t); // compact metadata only

        cv::Mat oGray;
        cv::cvtColor(frame, oGray, cv::COLOR_RGBA2GRAY);
        const auto haloRes = texturedHalo.match(
                frame, oGray, texturedTplColor, texturedTplGray,
                texturedHsv, fullRoi, 10, false, tileGrid, tileGen, true);

        const auto flatRes = findBestFlatTemplateMatchWithHsvFn(
                frame.data, frame.step, W, H, 48, 48, flatRgba, flatHsv, 1, flatScratch,
                [&](int mx, int my, int mw, int mh) -> std::array<double, 3> {
                    return computeHsvMean(frame(cv::Rect(mx, my, mw, mh)));
                });

        // OCR ROI skip check on HUD region
        const cv::Mat hudCrop = frame(hudRoi);
        const auto digest = ocr_opt::computeRoiDigest(hudCrop.data, hudCrop.step, hudCrop.cols, hudCrop.rows, 4);
        if (!ocrCache.get(digest.hash)) {
            ocrCache.put(digest.hash, "HP 100/100");
        }
        const auto ot1 = Clock::now();
        optMixedMs.push_back(msSince(ot0, ot1));

        if (bTexFound != haloRes.found || bFlatFound != flatRes.found) {
            mixedParityMismatches++;
        }
    }

    // 2. Fuzzy Substring Matcher Parity & Speed (baseline vs #119 exact 3-layer)
    FuzzySubstringScratch fuzzyScratch;
    const std::vector<std::pair<std::string, std::string>> ocrPairs = {
        {"PLAYER HEALTH 98/100 REMAINING IN ARENA", "REMA1NING"},
        {"Press the CONFIRM button to continue battle", "C0NFIRM"},
        {"Inventory Full - Discard common items now", "Disacrd"},
        {"No matching target string anywhere in this long line", "VICTORY"},
    };
    int fuzzyMismatches = 0;
    const auto ft0 = Clock::now();
    float bSum = 0.f;
    for (int iter = 0; iter < 500; ++iter) {
        for (const auto& [hay, needle] : ocrPairs) {
            bSum += baselineBestSubstring(hay, needle, 0.75f);
        }
    }
    const auto ft1 = Clock::now();
    float oSum = 0.f;
    const auto ft2 = Clock::now();
    for (int iter = 0; iter < 500; ++iter) {
        for (const auto& [hay, needle] : ocrPairs) {
            oSum += exactBestSubstringSimilarity(hay, needle, 0.75f, fuzzyScratch);
        }
    }
    const auto ft3 = Clock::now();
    for (const auto& [hay, needle] : ocrPairs) {
        const float b = baselineBestSubstring(hay, needle, 0.75f);
        const float o = exactBestSubstringSimilarity(hay, needle, 0.75f, fuzzyScratch);
        if (std::fabs(b - o) > 1e-6f) fuzzyMismatches++;
    }

    const double baseP50 = percentile(baseMixedMs, 0.50);
    const double baseP95 = percentile(baseMixedMs, 0.95);
    const double optP50 = percentile(optMixedMs, 0.50);
    const double optP95 = percentile(optMixedMs, 0.95);
    const double fuzzyBaseMs = msSince(ft0, ft1);
    const double fuzzyOptMs = msSince(ft2, ft3);

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "Mixed Changing-Screen (8% moving patch + flat + textured + OCR skip):\n";
    std::cout << "  Baseline  p50=" << baseP50 << " ms  p95=" << baseP95 << " ms  copy_traffic="
              << (baseTrafficBytes / (1024.0 * 1024.0)) << " MiB\n";
    std::cout << "  Unified   p50=" << optP50 << " ms  p95=" << optP95 << " ms  meta_traffic="
              << (optTrafficBytes / 1024.0) << " KiB\n";
    std::cout << "  Speedup:  " << (baseP50 / std::max(0.001, optP50)) << "x p50  |  "
              << (baseP95 / std::max(0.001, optP95)) << "x p95  |  traffic reduction: "
              << (static_cast<double>(baseTrafficBytes) / std::max<size_t>(1, optTrafficBytes)) << "x\n";
    std::cout << "  Parity mismatches: " << mixedParityMismatches << "/" << kFrames << "\n\n";

    std::cout << "Exact 3-Layer Fuzzy Substring Matcher (2,000 queries):\n";
    std::cout << "  Baseline: " << fuzzyBaseMs << " ms (sum=" << bSum << ")\n";
    std::cout << "  Unified:  " << fuzzyOptMs << " ms (sum=" << oSum << ")\n";
    std::cout << "  Speedup:  " << (fuzzyBaseMs / std::max(0.001, fuzzyOptMs)) << "x\n";
    std::cout << "  Parity mismatches: " << fuzzyMismatches << "/" << ocrPairs.size() << "\n";

    return (mixedParityMismatches == 0 && fuzzyMismatches == 0) ? 0 : 1;
}
