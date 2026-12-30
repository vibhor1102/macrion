#ifndef MACRION_SHARED_TEXTURED_ENGINE_HPP
#define MACRION_SHARED_TEXTURED_ENGINE_HPP

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <numeric>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define MACRION_HAS_NEON 1
#else
#define MACRION_HAS_NEON 0
#endif

#if defined(__AVX2__)
#include <immintrin.h>
#define MACRION_HAS_AVX2 1
#else
#define MACRION_HAS_AVX2 0
#endif

#include "hsv_window_search.hpp"

namespace smartautoclicker::shared_exp {

/**
 * Explicit mode selection separating provably exact search from opt-in fast heuristic pyramid.
 *
 * - Disabled (0):        Original baseline OpenCV matchTemplate + HSV search.
 * - ExactIntegral (1):   Provably exact zero-downsampling search using shared 1x sum/sqsum
 *                        integrals and energy-sorted Cauchy-Schwarz early rejection with
 *                        conservative rounding margin and exact OpenCV fallback on degenerate inputs.
 * - FastPyramid4Tier (2): Opt-in 8x->4x->2x->exact-1x register-tiled pyramid (NEON/AVX2/scalar).
 *                        Automatically routes tiny, low-retention, high-frequency, or extreme-threshold
 *                        templates to exact 1x fallback, and verifies every surviving coarse peak at
 *                        exact 1x resolution with exact HSV gating and raster argmax tie-breaking.
 *                        Exposed separately as opt-in because sub-pixel aliasing on adversarial inputs
 *                        is not mathematically zero-FN without full-resolution verification.
 */
enum class TexturedSearchMode : int {
    Disabled = 0,
    ExactIntegral = 1,
    FastPyramid4Tier = 2,
};

struct ExactMatchResult {
    bool found = false;
    int x = 0;
    int y = 0;
    double score = -std::numeric_limits<double>::infinity();
    bool hasBestIneligible = false;
    int bestIneligibleX = 0;
    int bestIneligibleY = 0;
    double bestIneligibleScore = -std::numeric_limits<double>::infinity();
    uint64_t coarseCellsEvaluated = 0;
    uint64_t coarsePeaks = 0;
    uint64_t stage2Survived = 0;
    uint64_t fineCandidatesChecked = 0;
    uint64_t hsvChecks = 0;
    int pathUsed = 0; // 0=disabled/baseline, 1=4x->2x->1x, 2=2x->1x, 3=exact-1x-opencv-fallback, 4=static-tile-cache, 5=8x->4x->2x->1x, 6=exact-1x-integral
};

struct FramePerfBreakdown {
    double tileGridMs = 0.0;
    double ensure4xMs = 0.0;
    double ensure2xMs = 0.0;
    double ensure1xMs = 0.0;
    double coarseScanMs = 0.0;
    double stage2Ms = 0.0;
    double refine1xMs = 0.0;
    double fallbackMs = 0.0;
    void reset() { *this = {}; }
};

inline std::array<double, 3> computeExactHsvMean(
        const cv::Mat& rgba,
        const cv::Rect& rect,
        cv::Mat& scratchRgb,
        cv::Mat& scratchHsv
) {
    cv::cvtColor(rgba(rect), scratchRgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(scratchRgb, scratchHsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(scratchHsv);
    return {m[0], m[1], m[2]};
}

/**
 * Self-contained 64x64 dirty-tile version grid for exact static ROI reuse.
 */
struct SimpleTileGrid {
    static constexpr int kTileSize = 64;
    int width = 0;
    int height = 0;
    int gridW = 0;
    int gridH = 0;
    uint64_t currentGen = 0;
    std::vector<uint64_t> hashes;
    std::vector<uint64_t> tileVersion;
    std::vector<uint64_t> rowMaxVersion;

    void reset() {
        width = 0;
        height = 0;
        gridW = 0;
        gridH = 0;
        currentGen = 0;
        hashes.clear();
        tileVersion.clear();
        rowMaxVersion.clear();
    }

    void update(const cv::Mat& rgba, bool forceReset = false) {
        if (rgba.empty() || rgba.type() != CV_8UC4) {
            reset();
            return;
        }
        const int W = rgba.cols;
        const int H = rgba.rows;
        const int gw = (W + kTileSize - 1) / kTileSize;
        const int gh = (H + kTileSize - 1) / kTileSize;
        const size_t n = static_cast<size_t>(gw) * gh;
        const bool doReset = forceReset || W != width || H != height || hashes.size() != n;
        if (doReset) {
            width = W;
            height = H;
            gridW = gw;
            gridH = gh;
            currentGen = 1;
            hashes.assign(n, 0);
            tileVersion.assign(n, 1);
            rowMaxVersion.assign(gh, 1);
        } else {
            ++currentGen;
        }
        for (int ty = 0; ty < gh; ++ty) {
            const int y0 = ty * kTileSize;
            const int y1 = std::min(H, y0 + kTileSize);
            uint64_t rMax = rowMaxVersion[ty];
            for (int tx = 0; tx < gw; ++tx) {
                const int x0 = tx * kTileSize;
                const int x1 = std::min(W, x0 + kTileSize);
                const size_t bytes = static_cast<size_t>(x1 - x0) * 4;
                uint64_t h = 0xcbf29ce484222325ULL;
                for (int y = y0; y < y1; ++y) {
                    const uint8_t* row = rgba.ptr<uint8_t>(y) + static_cast<size_t>(x0) * 4;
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
                const size_t idx = static_cast<size_t>(ty) * gw + tx;
                if (doReset || hashes[idx] != h) {
                    hashes[idx] = h;
                    tileVersion[idx] = currentGen;
                    rMax = currentGen;
                }
            }
            rowMaxVersion[ty] = rMax;
        }
    }

    bool isRectDirtySince(const cv::Rect& rect, uint64_t lastGen) const {
        if (lastGen == 0 || lastGen > currentGen || width <= 0 || height <= 0) return true;
        if (lastGen == currentGen) return false;
        const int tx0 = std::max(0, rect.x / kTileSize);
        const int ty0 = std::max(0, rect.y / kTileSize);
        const int tx1 = std::min(gridW - 1, (rect.x + rect.width - 1) / kTileSize);
        const int ty1 = std::min(gridH - 1, (rect.y + rect.height - 1) / kTileSize);
        for (int ty = ty0; ty <= ty1; ++ty) {
            if (rowMaxVersion[ty] <= lastGen) continue;
            const size_t base = static_cast<size_t>(ty) * gridW;
            for (int tx = tx0; tx <= tx1; ++tx) {
                if (tileVersion[base + tx] > lastGen) return true;
            }
        }
        return false;
    }
};

struct CoarseLevelData {
    bool valid = false;
    int scale = 0;                  // 8, 4, or 2
    int w = 0, h = 0, area = 0;
    float norm = 0.0f;
    float std = 0.0f;
    double retention = 0.0;
    double selfMinCorr = 0.0;
    cv::Mat tplU8;
    std::vector<int> rowOrder;
    std::vector<float> zmData;      // row-reordered zero-mean float32 data
    std::vector<float> zmRowMajor;  // natural row-major zero-mean float32 data
    std::vector<float> prefSumT;
    std::vector<float> remNorm;
    int k1 = 0, k2 = 0;
    float remNormK1 = 0.0f, remNormK2 = 0.0f;
    float recommendedMargin = 0.25f;

    size_t byteSize() const {
        return (tplU8.empty() ? 0 : tplU8.total() * tplU8.elemSize())
                + rowOrder.size() * sizeof(int)
                + zmData.size() * sizeof(float)
                + zmRowMajor.size() * sizeof(float)
                + prefSumT.size() * sizeof(float)
                + remNorm.size() * sizeof(float);
    }
};

struct SharedFrameContext {
    uint64_t frameGen = 0;
    int lastWidth = 0;
    int lastHeight = 0;
    cv::Mat rgba;
    cv::Mat gray;
    const SimpleTileGrid* tileGrid = nullptr;
    SimpleTileGrid ownedTileGrid;
    bool ownedTileGridUpdated = false;

    // Shared 8x pyramid (135x240 = 32 KB U8, 129 KB F32 on 1080x1920 -> L1/L2 resident)
    bool has8x = false;
    int w8 = 0, h8 = 0;
    cv::Mat gray8x;
    cv::Mat gray8xF32;
    std::vector<uint32_t> sum8x;
    std::vector<uint64_t> sqsum8x;

    // Shared 4x pyramid (270x480 = 130 KB U8, 518 KB F32 -> L2/L3 resident)
    bool has4x = false;
    int w4 = 0, h4 = 0;
    cv::Mat gray4x;
    cv::Mat gray4xF32;
    std::vector<uint32_t> sum4x;
    std::vector<uint64_t> sqsum4x;

    // Shared 2x pyramid (540x960 -> Stage-2 peak filtering & small templates)
    bool has2x = false;
    int w2 = 0, h2 = 0;
    cv::Mat gray2x;
    cv::Mat gray2xF32;
    std::vector<uint32_t> sum2x;
    std::vector<uint64_t> sqsum2x;

    // Shared 1x exact integrals + float32 buffer (for provably exact ExactIntegral mode)
    bool has1x = false;
    int w1 = 0, h1 = 0;
    cv::Mat gray1xF32;
    std::vector<uint32_t> sum1x;
    std::vector<uint64_t> sqsum1x;

    // Reusable scratch buffers (zero steady-state heap allocation)
    cv::Mat scratchRgb;
    cv::Mat scratchHsv;
    cv::Mat scratchFallbackRes;
    cv::Mat scratchRowRgb;
    struct CoarsePeak { int u, v; float score; };
    std::vector<CoarsePeak> peaks;

    FramePerfBreakdown* perf = nullptr;

    void invalidate() {
        frameGen = 0;
        rgba.release();
        gray.release();
        has8x = false;
        has4x = false;
        has2x = false;
        has1x = false;
        ownedTileGridUpdated = false;
        tileGrid = nullptr;
        peaks.clear();
    }

    void beginFrame(uint64_t gen, const cv::Mat& screenRgba, const cv::Mat& screenGray,
                    const SimpleTileGrid* externalGrid = nullptr, FramePerfBreakdown* p = nullptr) {
        if (gen == frameGen && frameGen != 0 && !rgba.empty() && !gray.empty() &&
                rgba.cols == screenRgba.cols && rgba.rows == screenRgba.rows &&
                rgba.data == screenRgba.data) {
            perf = p;
            if (externalGrid != nullptr) tileGrid = externalGrid;
            return;
        }
        const bool dimsChanged = (screenGray.cols != lastWidth || screenGray.rows != lastHeight);
        if (dimsChanged) {
            ownedTileGrid.reset();
            lastWidth = screenGray.cols;
            lastHeight = screenGray.rows;
        }
        frameGen = gen;
        rgba = screenRgba;
        gray = screenGray;
        tileGrid = externalGrid;
        ownedTileGridUpdated = false;
        perf = p;
        has8x = false;
        has4x = false;
        has2x = false;
        has1x = false;
    }

    const SimpleTileGrid* ensureTileGrid() {
        if (tileGrid != nullptr) return tileGrid;
        if (!ownedTileGridUpdated && !rgba.empty()) {
            ownedTileGrid.update(rgba, ownedTileGrid.currentGen == 0);
            ownedTileGridUpdated = true;
        }
        return ownedTileGridUpdated ? &ownedTileGrid : nullptr;
    }

    static void buildIntegrals(const cv::Mat& img, std::vector<uint32_t>& sumV, std::vector<uint64_t>& sqV) {
        const int W = img.cols, H = img.rows, intW = W + 1;
        const size_t total = static_cast<size_t>(H + 1) * intW;
        sumV.resize(total);
        sqV.resize(total);
        std::fill(sumV.begin(), sumV.begin() + intW, 0u);
        std::fill(sqV.begin(), sqV.begin() + intW, 0ull);
        for (int y = 0; y < H; ++y) {
            const uint8_t* src = img.ptr<uint8_t>(y);
            uint32_t* sR = sumV.data() + static_cast<size_t>(y + 1) * intW;
            const uint32_t* sP = sumV.data() + static_cast<size_t>(y) * intW;
            uint64_t* qR = sqV.data() + static_cast<size_t>(y + 1) * intW;
            const uint64_t* qP = sqV.data() + static_cast<size_t>(y) * intW;
            sR[0] = 0u; qR[0] = 0ull;
            uint32_t rs = 0u; uint64_t rq = 0ull;
            for (int x = 0; x < W; ++x) {
                const uint32_t v = src[x];
                rs += v; rq += static_cast<uint64_t>(v) * v;
                sR[x + 1] = sP[x + 1] + rs;
                qR[x + 1] = qP[x + 1] + rq;
            }
        }
    }

    void ensure8x() {
        if (has8x) return;
        ensure4x();
        w8 = std::max(1, w4 / 2);
        h8 = std::max(1, h4 / 2);
        cv::resize(gray4x, gray8x, cv::Size(w8, h8), 0.0, 0.0, cv::INTER_AREA);
        gray8x.convertTo(gray8xF32, CV_32F);
        buildIntegrals(gray8x, sum8x, sqsum8x);
        has8x = true;
    }

    void ensure4x() {
        if (has4x) return;
        if (has2x) {
            w4 = std::max(1, w2 / 2);
            h4 = std::max(1, h2 / 2);
            cv::resize(gray2x, gray4x, cv::Size(w4, h4), 0.0, 0.0, cv::INTER_AREA);
        } else {
            w4 = std::max(1, gray.cols / 4);
            h4 = std::max(1, gray.rows / 4);
            cv::resize(gray, gray4x, cv::Size(w4, h4), 0.0, 0.0, cv::INTER_AREA);
        }
        gray4x.convertTo(gray4xF32, CV_32F);
        buildIntegrals(gray4x, sum4x, sqsum4x);
        has4x = true;
    }

    void ensure2x() {
        if (has2x) return;
        w2 = std::max(1, gray.cols / 2);
        h2 = std::max(1, gray.rows / 2);
        cv::resize(gray, gray2x, cv::Size(w2, h2), 0.0, 0.0, cv::INTER_AREA);
        gray2x.convertTo(gray2xF32, CV_32F);
        buildIntegrals(gray2x, sum2x, sqsum2x);
        has2x = true;
    }

    void ensure1x() {
        if (has1x) return;
        w1 = gray.cols;
        h1 = gray.rows;
        gray.convertTo(gray1xF32, CV_32F);
        buildIntegrals(gray, sum1x, sqsum1x);
        has1x = true;
    }
};

struct PreparedTemplate {
    int width = 0;
    int height = 0;
    int area = 0;
    cv::Mat grayU8;
    double mean1x = 0.0;
    double std1x = 0.0;
    double norm1x = 0.0;
    std::array<double, 3> hsvMean{};

    // Exact 1x energy-sorted representation (for provably exact ExactIntegral mode)
    bool hasExact1x = false;
    std::vector<int> rowOrder1x;
    std::vector<float> zm1xData;
    std::vector<double> prefSumT1x;
    std::vector<double> remNorm1x;
    int k1_1x = 0;
    int k2_1x = 0;

    // Reusable coarse levels (for opt-in FastPyramid4Tier mode)
    CoarseLevelData lvl8x;
    CoarseLevelData lvl4x;
    CoarseLevelData lvl2x;

    size_t byteSize() const {
        return sizeof(PreparedTemplate)
                + (grayU8.empty() ? 0 : grayU8.total() * grayU8.elemSize())
                + rowOrder1x.size() * sizeof(int)
                + zm1xData.size() * sizeof(float)
                + prefSumT1x.size() * sizeof(double)
                + remNorm1x.size() * sizeof(double)
                + lvl8x.byteSize()
                + lvl4x.byteSize()
                + lvl2x.byteSize();
    }

    static CoarseLevelData buildCoarseLevel(const cv::Mat& gray1x, double mean1x, double std1x, int scale) {
        CoarseLevelData lv;
        lv.scale = scale;
        const int tw = gray1x.cols;
        const int th = gray1x.rows;
        const int minSide = (scale == 8) ? 88 : ((scale == 4) ? 32 : 24);
        if (std::min(tw, th) < minSide || std1x <= 1.0) return lv;

        lv.w = std::max(1, tw / scale);
        lv.h = std::max(1, th / scale);
        lv.area = lv.w * lv.h;
        cv::resize(gray1x, lv.tplU8, cv::Size(lv.w, lv.h), 0.0, 0.0, cv::INTER_AREA);
        cv::Scalar mC, sdC;
        cv::meanStdDev(lv.tplU8, mC, sdC);
        lv.std = static_cast<float>(sdC[0]);
        lv.retention = sdC[0] / std::max(1e-6, std1x);

        const double minRet = (scale == 8) ? 0.42 : 0.25;
        if (lv.std <= (scale == 8 ? 2.0f : 1.5f) || lv.retention < minRet) return lv;

        cv::Mat fC;
        lv.tplU8.convertTo(fC, CV_32F);
        cv::Mat zm = fC - static_cast<float>(mC[0]);
        lv.zmRowMajor.resize(lv.area);
        std::vector<double> rowE(lv.h, 0.0);
        double totE = 0.0;
        for (int r = 0; r < lv.h; ++r) {
            const float* p = zm.ptr<float>(r);
            std::memcpy(lv.zmRowMajor.data() + static_cast<size_t>(r) * lv.w, p, static_cast<size_t>(lv.w) * sizeof(float));
            for (int c = 0; c < lv.w; ++c) rowE[r] += static_cast<double>(p[c]) * p[c];
            totE += rowE[r];
        }
        lv.norm = static_cast<float>(std::sqrt(totE));

        const int pad = scale;
        const int step = (scale == 8) ? 2 : 1;
        cv::Mat padded(th + pad * 2, tw + pad * 2, CV_8U, cv::Scalar(static_cast<int>(std::lround(mean1x))));
        gray1x.copyTo(padded(cv::Rect(pad, pad, tw, th)));
        cv::Mat shiftRes, shiftC;
        double minSelf = 1.0;
        for (int dy = 0; dy < scale; dy += step) {
            for (int dx = 0; dx < scale; dx += step) {
                cv::Mat sub = padded(cv::Rect(pad - dx, pad - dy, tw, th));
                cv::resize(sub, shiftC, cv::Size(lv.w, lv.h), 0.0, 0.0, cv::INTER_AREA);
                cv::matchTemplate(shiftC, lv.tplU8, shiftRes, cv::TM_CCOEFF_NORMED);
                const double sc = static_cast<double>(shiftRes.at<float>(0, 0));
                if (std::isfinite(sc)) minSelf = std::min(minSelf, sc);
                else minSelf = 0.0;
            }
        }
        lv.selfMinCorr = minSelf;

        lv.rowOrder.resize(lv.h);
        std::iota(lv.rowOrder.begin(), lv.rowOrder.end(), 0);
        std::sort(lv.rowOrder.begin(), lv.rowOrder.end(), [&](int a, int b) { return rowE[a] > rowE[b]; });

        lv.zmData.resize(lv.area);
        lv.prefSumT.resize(lv.h);
        lv.remNorm.resize(lv.h);
        double cumE = 0.0, cumS = 0.0;
        for (int k = 0; k < lv.h; ++k) {
            const int r = lv.rowOrder[k];
            const float* p = zm.ptr<float>(r);
            for (int c = 0; c < lv.w; ++c) {
                lv.zmData[static_cast<size_t>(k) * lv.w + c] = p[c];
                cumS += p[c];
            }
            cumE += rowE[r];
            lv.prefSumT[k] = static_cast<float>(cumS);
            lv.remNorm[k] = static_cast<float>(std::sqrt(std::max(0.0, totE - cumE)));
        }
        lv.k1 = 0;
        while (lv.k1 + 1 < lv.h && lv.remNorm[lv.k1] > 0.78f * lv.norm) ++lv.k1;
        lv.k2 = lv.k1;
        while (lv.k2 + 1 < lv.h && lv.remNorm[lv.k2] > 0.48f * lv.norm) ++lv.k2;
        lv.remNormK1 = lv.remNorm[lv.k1];
        lv.remNormK2 = lv.remNorm[lv.k2];

        const double slope = (scale == 8) ? 0.65 : (scale == 4 ? 0.65 : 0.85);
        lv.recommendedMargin = static_cast<float>(
                std::clamp((1.0 - minSelf) * slope + 0.14, 0.22, 0.50));
        lv.valid = (minSelf >= (scale == 8 ? 0.35 : (scale == 4 ? 0.30 : 0.45)));
        return lv;
    }

    static PreparedTemplate prepareFromGrayAndHsv(const cv::Mat& gray, const std::array<double, 3>& hsvMeanVal) {
        PreparedTemplate t;
        t.width = gray.cols;
        t.height = gray.rows;
        t.area = t.width * t.height;
        t.grayU8 = gray.clone();
        t.hsvMean = hsvMeanVal;

        cv::Scalar m1, sd1;
        cv::meanStdDev(gray, m1, sd1);
        t.mean1x = m1[0];
        t.std1x = sd1[0];

        if (t.width > 0 && t.height > 0 && t.std1x > 0.0) {
            cv::Mat f1;
            gray.convertTo(f1, CV_32F);
            cv::Mat zm1 = f1 - static_cast<float>(t.mean1x);
            std::vector<double> rowE(t.height, 0.0);
            double totE = 0.0;
            for (int r = 0; r < t.height; ++r) {
                const float* p = zm1.ptr<float>(r);
                for (int c = 0; c < t.width; ++c) rowE[r] += static_cast<double>(p[c]) * p[c];
                totE += rowE[r];
            }
            if (totE > 0.0 && std::isfinite(totE)) {
                t.norm1x = std::sqrt(totE);
                t.rowOrder1x.resize(t.height);
                std::iota(t.rowOrder1x.begin(), t.rowOrder1x.end(), 0);
                std::sort(t.rowOrder1x.begin(), t.rowOrder1x.end(), [&](int a, int b) { return rowE[a] > rowE[b]; });
                t.zm1xData.resize(t.area);
                t.prefSumT1x.resize(t.height);
                t.remNorm1x.resize(t.height);
                double cumE = 0.0, cumS = 0.0;
                for (int k = 0; k < t.height; ++k) {
                    const int r = t.rowOrder1x[k];
                    const float* p = zm1.ptr<float>(r);
                    for (int c = 0; c < t.width; ++c) {
                        t.zm1xData[static_cast<size_t>(k) * t.width + c] = p[c];
                        cumS += static_cast<double>(p[c]);
                    }
                    cumE += rowE[r];
                    t.prefSumT1x[k] = cumS;
                    t.remNorm1x[k] = std::sqrt(std::max(0.0, totE - cumE));
                }
                t.k1_1x = 0;
                while (t.k1_1x + 1 < t.height && t.remNorm1x[t.k1_1x] > 0.80 * t.norm1x) ++t.k1_1x;
                t.k2_1x = t.k1_1x;
                while (t.k2_1x + 1 < t.height && t.remNorm1x[t.k2_1x] > 0.45 * t.norm1x) ++t.k2_1x;
                t.hasExact1x = true;
            }
        }

        t.lvl2x = buildCoarseLevel(gray, t.mean1x, t.std1x, 2);
        t.lvl4x = buildCoarseLevel(gray, t.mean1x, t.std1x, 4);
        t.lvl8x = buildCoarseLevel(gray, t.mean1x, t.std1x, 8);
        return t;
    }

    static PreparedTemplate prepare(const cv::Mat& rgba, const cv::Mat& gray) {
        cv::Mat rgb, hsv;
        cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
        const cv::Scalar mHsv = cv::mean(hsv);
        return prepareFromGrayAndHsv(gray, {mHsv[0], mHsv[1], mHsv[2]});
    }
};

struct QueryCacheState {
    uint64_t lastFrameGen = 0;
    cv::Rect lastRoi;
    int lastThreshold = -1;
    ExactMatchResult lastResult;
    bool valid = false;
    void invalidate() { valid = false; lastFrameGen = 0; }
};

/**
 * Portable float32 dot product accelerated with ARM64 NEON or x86_64 AVX2/FMA.
 */
inline float dotF32(const float* a, const float* b, int n) {
#if MACRION_HAS_NEON
    float32x4_t acc = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 4 <= n; i += 4) {
        const float32x4_t va = vld1q_f32(a + i);
        const float32x4_t vb = vld1q_f32(b + i);
#if defined(__aarch64__)
        acc = vfmaq_f32(acc, va, vb);
#else
        acc = vmlaq_f32(acc, va, vb);
#endif
    }
#if defined(__aarch64__)
    float sum = vaddvq_f32(acc);
#else
    float32x2_t sum2 = vadd_f32(vget_low_f32(acc), vget_high_f32(acc));
    sum2 = vpadd_f32(sum2, sum2);
    float sum = vget_lane_f32(sum2, 0);
#endif
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
#elif MACRION_HAS_AVX2
    __m256 acc = _mm256_setzero_ps();
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        const __m256 va = _mm256_loadu_ps(a + i);
        const __m256 vb = _mm256_loadu_ps(b + i);
#if defined(__FMA__)
        acc = _mm256_fmadd_ps(va, vb, acc);
#else
        acc = _mm256_add_ps(acc, _mm256_mul_ps(va, vb));
#endif
    }
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    lo = _mm_add_ps(lo, hi);
    lo = _mm_add_ps(lo, _mm_movehl_ps(lo, lo));
    lo = _mm_add_ss(lo, _mm_shuffle_ps(lo, lo, 1));
    float sum = _mm_cvtss_f32(lo);
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
#else
    float sum = 0.0f;
    for (int i = 0; i < n; ++i) sum += a[i] * b[i];
    return sum;
#endif
}

inline float maxLocalCoarseNcc(
        const cv::Mat& screenF32,
        const std::vector<uint32_t>& sumInt,
        const std::vector<uint64_t>& sqInt,
        const CoarseLevelData& lv,
        int x0, int y0, int x1, int y1
) {
    const int intW = screenF32.cols + 1;
    const size_t sStride = screenF32.step / sizeof(float);
    const float* sBase = screenF32.ptr<float>(0);
    const float invArea = 1.0f / static_cast<float>(lv.area);
    const float norm = lv.norm;
    const int tw = lv.w;
    const int th = lv.h;
    float best = -1.0f;

    for (int y = y0; y <= y1; ++y) {
        const uint32_t* st = sumInt.data() + static_cast<size_t>(y) * intW;
        const uint32_t* sb = sumInt.data() + static_cast<size_t>(y + th) * intW;
        const uint64_t* qt = sqInt.data() + static_cast<size_t>(y) * intW;
        const uint64_t* qb = sqInt.data() + static_cast<size_t>(y + th) * intW;
        for (int x = x0; x <= x1; ++x) {
            const uint32_t s = sb[x + tw] - sb[x] - st[x + tw] + st[x];
            const uint64_t q = qb[x + tw] - qb[x] - qt[x + tw] + qt[x];
            const double eS = static_cast<double>(q) - (static_cast<double>(s) * s) * invArea;
            if (eS <= 1.0) continue;
            float dot = 0.0f;
            for (int r = 0; r < th; ++r) {
                dot += dotF32(sBase + static_cast<size_t>(y + r) * sStride + x,
                              lv.zmRowMajor.data() + static_cast<size_t>(r) * tw,
                              tw);
            }
            const float sc = dot / (norm * static_cast<float>(std::sqrt(eS)));
            if (sc > best) best = sc;
        }
    }
    return best;
}

/**
 * Exact full-resolution OpenCV baseline fallback matching Macrion's exact semantics:
 * - effectiveThreshold = max(threshold, 1)
 * - minimumConfidence = (100.0 - effectiveThreshold) / 100.0
 * - strict rank > minimumConfidence, std::isfinite(rank)
 * - HSV mean diff <= effectiveThreshold
 * - first-in-raster tie-breaking on equal rank
 */
inline ExactMatchResult runExactOpenCvFallback(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold
) {
    ExactMatchResult out;
    out.pathUsed = 3;
    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const cv::Mat grayCrop = ctx.gray(roi);
    const cv::Mat colorCrop = ctx.rgba(roi);
    if (tpl.width <= 0 || tpl.height <= 0 || tpl.width > grayCrop.cols || tpl.height > grayCrop.rows) return out;

    const int resRows = grayCrop.rows - tpl.height + 1;
    const int resCols = grayCrop.cols - tpl.width + 1;
    ctx.scratchFallbackRes.create(resRows, resCols, CV_32F);
    cv::matchTemplate(grayCrop, tpl.grayU8, ctx.scratchFallbackRes, cv::TM_CCOEFF_NORMED);

    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(ctx.scratchFallbackRes, nullptr, &maxVal, nullptr, &maxLoc);
    if (std::isfinite(maxVal)) {
        if (maxVal <= minConf) {
            out.hasBestIneligible = true;
            out.bestIneligibleX = roi.x + maxLoc.x;
            out.bestIneligibleY = roi.y + maxLoc.y;
            out.bestIneligibleScore = maxVal;
            out.score = maxVal;
            return out;
        }
        ++out.hsvChecks;
        const auto m = computeExactHsvMean(
                colorCrop, cv::Rect(maxLoc, tpl.grayU8.size()), ctx.scratchRgb, ctx.scratchHsv);
        if (computeHsvColorDiff(m, tpl.hsvMean) <= effThresh) {
            out.found = true;
            out.x = roi.x + maxLoc.x;
            out.y = roi.y + maxLoc.y;
            out.score = maxVal;
            return out;
        }
    }

    const HsvWindowSearchResult hs = findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const cv::Mat srcRow = colorCrop.row(y);
                cv::cvtColor(srcRow, ctx.scratchRowRgb, cv::COLOR_RGBA2RGB);
                cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                cv::cvtColor(ctx.scratchRowRgb, dstHsv, cv::COLOR_RGB2HSV);
            },
            colorCrop.cols, colorCrop.rows,
            tpl.width, tpl.height,
            ctx.scratchFallbackRes.ptr<float>(0),
            ctx.scratchFallbackRes.step / sizeof(float),
            resRows, resCols,
            tpl.hsvMean, effThresh, false, minConf);
    if (hs.found) {
        out.found = true;
        out.x = roi.x + hs.bestX;
        out.y = roi.y + hs.bestY;
        out.score = hs.bestRank;
    }
    return out;
}

/**
 * Register-tiled Stage-1 horizontal coarse scanner with NEON (16-wide, 4x float32x4_t),
 * AVX2/FMA (32-wide, 4x __m256), and portable scalar fallback.
 */
inline void scanCoarseRegisterTiled(
        SharedFrameContext& ctx,
        const cv::Mat& screenF32,
        const std::vector<uint32_t>& sumInt,
        const std::vector<uint64_t>& sqInt,
        const CoarseLevelData& lv,
        const cv::Rect& roi,
        int fullW,
        int fullH,
        float coarseMin,
        uint64_t& outCellsEval
) {
    const int scale = lv.scale;
    const int twC = lv.w;
    const int thC = lv.h;
    const int sW = screenF32.cols;
    const int sH = screenF32.rows;
    const int xEnd1x = roi.x + roi.width - fullW;
    const int yEnd1x = roi.y + roi.height - fullH;

    const int uStart = std::max(0, (roi.x / scale) - 1);
    const int vStart = std::max(0, (roi.y / scale) - 1);
    const int uEnd = std::min(sW - twC, (xEnd1x + scale - 1) / scale);
    const int vEnd = std::min(sH - thC, (yEnd1x + scale - 1) / scale);
    const int searchW = uEnd - uStart + 1;
    const int searchH = vEnd - vStart + 1;
    ctx.peaks.clear();
    if (searchW <= 0 || searchH <= 0) return;

    const float norm = lv.norm;
    const float needF = coarseMin * norm;
    const float remK1 = lv.remNormK1;
    const float remK2 = lv.remNormK2;
    const float prefK1 = lv.prefSumT[lv.k1];
    const float prefK2 = lv.prefSumT[lv.k2];
    const float prefAll = lv.prefSumT[thC - 1];
    const float invArea = 1.0f / static_cast<float>(lv.area);
    const int k1 = lv.k1;
    const int k2 = lv.k2;
    const int intW = sW + 1;

    const float* gF = screenF32.ptr<float>(0);
    const size_t gStride = screenF32.step / sizeof(float);
    const float* zm = lv.zmData.data();
    const int* rowOrd = lv.rowOrder.data();

    // Keep inline NMS tight (<= 2 coarse cells) so periodic plaid / repeated-pattern peaks
    // are never merged into a neighboring decoy peak.
    const int suppressW = std::max(1, std::min(2, twC / 4));
    const int suppressH = std::max(1, std::min(2, thC / 4));

    const float diff1 = needF - remK1;
    const bool sqShort1 = (diff1 > 0.0f);
    const float sqCoeff1 = sqShort1 ? (diff1 * diff1) : 0.0f;

    const float diff2 = needF - remK2;
    const bool sqShort2 = (diff2 > 0.0f);
    const float sqCoeff2 = sqShort2 ? (diff2 * diff2) : 0.0f;

    auto handleSurvivor = [&](int u, int v, float dot, float mu, float eS) {
        if (eS <= 1.0f) return;
        const float d1 = dot - mu * prefK1;
        if (sqShort1) {
            if (d1 <= 0.0f || d1 * d1 <= sqCoeff1 * eS) return;
        } else {
            if (d1 <= diff1 * std::sqrt(eS)) return;
        }

        for (int k = k1 + 1; k <= k2; ++k) {
            dot += dotF32(gF + static_cast<size_t>(v + rowOrd[k]) * gStride + u,
                          zm + static_cast<size_t>(k) * twC, twC);
        }
        const float d2 = dot - mu * prefK2;
        if (sqShort2) {
            if (d2 <= 0.0f || d2 * d2 <= sqCoeff2 * eS) return;
        } else {
            if (d2 <= diff2 * std::sqrt(eS)) return;
        }

        for (int k = k2 + 1; k < thC; ++k) {
            dot += dotF32(gF + static_cast<size_t>(v + rowOrd[k]) * gStride + u,
                          zm + static_cast<size_t>(k) * twC, twC);
        }
        const float sc = (dot - mu * prefAll) / (norm * std::sqrt(eS));
        if (std::isfinite(sc) && sc >= coarseMin) {
            for (auto& pk : ctx.peaks) {
                if (std::abs(pk.u - u) <= suppressW && std::abs(pk.v - v) <= suppressH) {
                    if (sc > pk.score) { pk.u = u; pk.v = v; pk.score = sc; }
                    return;
                }
            }
            ctx.peaks.push_back({u, v, sc});
        }
    };

    std::array<const float*, 64> s1Ptrs{};
    const int k1Count = std::min(k1 + 1, 64);

    for (int v = vStart; v <= vEnd; ++v) {
        const uint32_t* sTop = sumInt.data() + static_cast<size_t>(v) * intW;
        const uint32_t* sBot = sumInt.data() + static_cast<size_t>(v + thC) * intW;
        const uint64_t* qTop = sqInt.data() + static_cast<size_t>(v) * intW;
        const uint64_t* qBot = sqInt.data() + static_cast<size_t>(v + thC) * intW;
        for (int k = 0; k < k1Count; ++k) {
            s1Ptrs[k] = gF + static_cast<size_t>(v + rowOrd[k]) * gStride + uStart;
        }
        outCellsEval += static_cast<uint64_t>(searchW);

        int i = 0;
#if MACRION_HAS_NEON
        // Register-tiled 16-position ARM64 NEON block (4 float32x4_t accumulators in registers).
        alignas(16) float dots[16];
        for (; i + 16 <= searchW; i += 16) {
            float32x4_t a0 = vdupq_n_f32(0.0f);
            float32x4_t a1 = vdupq_n_f32(0.0f);
            float32x4_t a2 = vdupq_n_f32(0.0f);
            float32x4_t a3 = vdupq_n_f32(0.0f);

            for (int k = 0; k < k1Count; ++k) {
                const float* gRow = s1Ptrs[k] + i;
                const float* tRow = zm + static_cast<size_t>(k) * twC;
                for (int c = 0; c < twC; ++c) {
                    const float32x4_t vw = vdupq_n_f32(tRow[c]);
                    const float* p = gRow + c;
#if defined(__aarch64__)
                    a0 = vfmaq_f32(a0, vld1q_f32(p), vw);
                    a1 = vfmaq_f32(a1, vld1q_f32(p + 4), vw);
                    a2 = vfmaq_f32(a2, vld1q_f32(p + 8), vw);
                    a3 = vfmaq_f32(a3, vld1q_f32(p + 12), vw);
#else
                    a0 = vmlaq_f32(a0, vld1q_f32(p), vw);
                    a1 = vmlaq_f32(a1, vld1q_f32(p + 4), vw);
                    a2 = vmlaq_f32(a2, vld1q_f32(p + 8), vw);
                    a3 = vmlaq_f32(a3, vld1q_f32(p + 12), vw);
#endif
                }
            }
            for (int k = k1Count; k <= k1; ++k) {
                const float* gRow = gF + static_cast<size_t>(v + rowOrd[k]) * gStride + uStart + i;
                const float* tRow = zm + static_cast<size_t>(k) * twC;
                for (int c = 0; c < twC; ++c) {
                    const float32x4_t vw = vdupq_n_f32(tRow[c]);
                    const float* p = gRow + c;
#if defined(__aarch64__)
                    a0 = vfmaq_f32(a0, vld1q_f32(p), vw);
                    a1 = vfmaq_f32(a1, vld1q_f32(p + 4), vw);
                    a2 = vfmaq_f32(a2, vld1q_f32(p + 8), vw);
                    a3 = vfmaq_f32(a3, vld1q_f32(p + 12), vw);
#else
                    a0 = vmlaq_f32(a0, vld1q_f32(p), vw);
                    a1 = vmlaq_f32(a1, vld1q_f32(p + 4), vw);
                    a2 = vmlaq_f32(a2, vld1q_f32(p + 8), vw);
                    a3 = vmlaq_f32(a3, vld1q_f32(p + 12), vw);
#endif
                }
            }

            vst1q_f32(dots, a0);
            vst1q_f32(dots + 4, a1);
            vst1q_f32(dots + 8, a2);
            vst1q_f32(dots + 12, a3);

            for (int j = 0; j < 16; ++j) {
                const int u = uStart + i + j;
                const uint32_t s = sBot[u + twC] - sBot[u] - sTop[u + twC] + sTop[u];
                const uint64_t q = qBot[u + twC] - qBot[u] - qTop[u + twC] + qTop[u];
                const float mu = static_cast<float>(s) * invArea;
                const float eS = static_cast<float>(static_cast<double>(q) - (static_cast<double>(s) * s) * invArea);
                handleSurvivor(u, v, dots[j], mu, eS);
            }
        }
#elif MACRION_HAS_AVX2
        // Register-tiled 32-position AVX2/FMA block (4 YMM accumulators in registers).
        alignas(32) float dots[32];
        for (; i + 32 <= searchW; i += 32) {
            __m256 a0 = _mm256_setzero_ps();
            __m256 a1 = _mm256_setzero_ps();
            __m256 a2 = _mm256_setzero_ps();
            __m256 a3 = _mm256_setzero_ps();

            for (int k = 0; k < k1Count; ++k) {
                const float* gRow = s1Ptrs[k] + i;
                const float* tRow = zm + static_cast<size_t>(k) * twC;
                for (int c = 0; c < twC; ++c) {
                    const __m256 vw = _mm256_set1_ps(tRow[c]);
                    const float* p = gRow + c;
#if defined(__FMA__)
                    a0 = _mm256_fmadd_ps(_mm256_loadu_ps(p), vw, a0);
                    a1 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 8), vw, a1);
                    a2 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 16), vw, a2);
                    a3 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 24), vw, a3);
#else
                    a0 = _mm256_add_ps(a0, _mm256_mul_ps(_mm256_loadu_ps(p), vw));
                    a1 = _mm256_add_ps(a1, _mm256_mul_ps(_mm256_loadu_ps(p + 8), vw));
                    a2 = _mm256_add_ps(a2, _mm256_mul_ps(_mm256_loadu_ps(p + 16), vw));
                    a3 = _mm256_add_ps(a3, _mm256_mul_ps(_mm256_loadu_ps(p + 24), vw));
#endif
                }
            }
            for (int k = k1Count; k <= k1; ++k) {
                const float* gRow = gF + static_cast<size_t>(v + rowOrd[k]) * gStride + uStart + i;
                const float* tRow = zm + static_cast<size_t>(k) * twC;
                for (int c = 0; c < twC; ++c) {
                    const __m256 vw = _mm256_set1_ps(tRow[c]);
                    const float* p = gRow + c;
#if defined(__FMA__)
                    a0 = _mm256_fmadd_ps(_mm256_loadu_ps(p), vw, a0);
                    a1 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 8), vw, a1);
                    a2 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 16), vw, a2);
                    a3 = _mm256_fmadd_ps(_mm256_loadu_ps(p + 24), vw, a3);
#else
                    a0 = _mm256_add_ps(a0, _mm256_mul_ps(_mm256_loadu_ps(p), vw));
                    a1 = _mm256_add_ps(a1, _mm256_mul_ps(_mm256_loadu_ps(p + 8), vw));
                    a2 = _mm256_add_ps(a2, _mm256_mul_ps(_mm256_loadu_ps(p + 16), vw));
                    a3 = _mm256_add_ps(a3, _mm256_mul_ps(_mm256_loadu_ps(p + 24), vw));
#endif
                }
            }

            _mm256_store_ps(dots, a0);
            _mm256_store_ps(dots + 8, a1);
            _mm256_store_ps(dots + 16, a2);
            _mm256_store_ps(dots + 24, a3);

            for (int j = 0; j < 32; ++j) {
                const int u = uStart + i + j;
                const uint32_t s = sBot[u + twC] - sBot[u] - sTop[u + twC] + sTop[u];
                const uint64_t q = qBot[u + twC] - qBot[u] - qTop[u + twC] + qTop[u];
                const float mu = static_cast<float>(s) * invArea;
                const float eS = static_cast<float>(static_cast<double>(q) - (static_cast<double>(s) * s) * invArea);
                handleSurvivor(u, v, dots[j], mu, eS);
            }
        }
#endif
        // Portable scalar tail
        for (; i < searchW; ++i) {
            const int u = uStart + i;
            float dot = 0.0f;
            for (int k = 0; k <= k1; ++k) {
                dot += dotF32(gF + static_cast<size_t>(v + rowOrd[k]) * gStride + u,
                              zm + static_cast<size_t>(k) * twC, twC);
            }
            const uint32_t s = sBot[u + twC] - sBot[u] - sTop[u + twC] + sTop[u];
            const uint64_t q = qBot[u + twC] - qBot[u] - qTop[u + twC] + qTop[u];
            const float mu = static_cast<float>(s) * invArea;
            const float eS = static_cast<float>(static_cast<double>(q) - (static_cast<double>(s) * s) * invArea);
            handleSurvivor(u, v, dot, mu, eS);
        }
    }
}

/**
 * Provably exact 1x Cauchy-Schwarz integral search (zero downsampling, zero false negatives!).
 *
 * Proof of exactness for any window S with centered energy E_S > kMinVar and template T~:
 *   Let P be the prefix of energy-sorted rows 0..k and R be the remaining rows k+1..h-1.
 *   Then <S~, T~> = <S_P - mu, T_P> + <S_R - mu, T_R>
 *                <= dotP - mu * sum(T_P) + ||T_R||_2 * ||S_R - mu||_2
 *                <= dotP - mu * sum(T_P) + ||T_R||_2 * sqrt(E_S).
 *   Rejecting only when dotP - mu * sum(T_P) + (||T_R||_2 + roundMargin) * sqrt(E_S)
 *                        <= (minConf - kEps) * ||T~||_2 * sqrt(E_S)
 *   cannot reject any candidate with true float32 NCC > minConf.
 *
 * Falls back conservatively to OpenCV exact matchTemplate when threshold >= 100 (minConf == 0),
 * tiny ROI, or degenerate variance.
 */
inline ExactMatchResult matchExactIntegral(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold
) {
    if (!tpl.hasExact1x || threshold >= 100 || roi.width < tpl.width || roi.height < tpl.height) {
        return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }

    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const int tw = tpl.width;
    const int th = tpl.height;
    const int xStart = roi.x;
    const int yStart = roi.y;
    const int xEnd = roi.x + roi.width - tw;
    const int yEnd = roi.y + roi.height - th;
    if (xEnd < xStart || yEnd < yStart) return {};

    // For tiny search windows, OpenCV direct match is faster and avoids building full-screen 1x integrals.
    const int64_t positions = static_cast<int64_t>(xEnd - xStart + 1) * (yEnd - yStart + 1);
    if (positions < 2048 || static_cast<int64_t>(tw) * th > 16384) {
        return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }

    ctx.ensure1x();
    const int intW = ctx.w1 + 1;
    const uint32_t* sumInt = ctx.sum1x.data();
    const uint64_t* sqInt = ctx.sqsum1x.data();
    const float* gF = ctx.gray1xF32.ptr<float>(0);
    const size_t gStride = ctx.gray1xF32.step / sizeof(float);
    const float* zm = tpl.zm1xData.data();
    const int* rowOrd = tpl.rowOrder1x.data();
    const double invN = 1.0 / static_cast<double>(tpl.area);
    const double tNorm = tpl.norm1x;
    // Conservative safety margin covering float32 dot/sum rounding over arbitrary pixel values.
    constexpr double kEps = 5e-4;
    const double boundConf = std::max(0.0, minConf - kEps);
    const double needFactor = boundConf * tNorm;
    const double roundMargin = 1e-4 * tNorm;
    const int k1 = tpl.k1_1x;
    const int k2 = tpl.k2_1x;
    const double rem1 = tpl.remNorm1x[k1] + roundMargin;
    const double rem2 = tpl.remNorm1x[k2] + roundMargin;
    const double pref1 = tpl.prefSumT1x[k1];
    const double pref2 = tpl.prefSumT1x[k2];
    const double prefAll = tpl.prefSumT1x[th - 1];

    ExactMatchResult out;
    out.pathUsed = 6;
    const int searchW = xEnd - xStart + 1;

    for (int y = yStart; y <= yEnd; ++y) {
        const uint32_t* sTop = sumInt + static_cast<size_t>(y) * intW;
        const uint32_t* sBot = sumInt + static_cast<size_t>(y + th) * intW;
        const uint64_t* qTop = sqInt + static_cast<size_t>(y) * intW;
        const uint64_t* qBot = sqInt + static_cast<size_t>(y + th) * intW;
        out.coarseCellsEvaluated += static_cast<uint64_t>(searchW);

        for (int x = xStart; x <= xEnd; ++x) {
            const uint32_t s = sBot[x + tw] - sBot[x] - sTop[x + tw] + sTop[x];
            const uint64_t q = qBot[x + tw] - qBot[x] - qTop[x + tw] + qTop[x];
            const double sd = static_cast<double>(s);
            const double eS = static_cast<double>(q) - (sd * sd) * invN;
            if (eS <= 1e-3) continue; // flat/near-zero variance cannot exceed positive minConf
            const double nS = std::sqrt(eS);
            const double mu = sd * invN;

            double curNeed = needFactor;
            if (out.found) {
                curNeed = std::max(curNeed, (out.score - kEps) * tNorm);
            }

            double dot = 0.0;
            for (int k = 0; k <= k1; ++k) {
                dot += static_cast<double>(dotF32(
                        gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                        zm + static_cast<size_t>(k) * tw, tw));
            }
            if ((dot - mu * pref1) + rem1 * nS <= curNeed * nS) continue;

            for (int k = k1 + 1; k <= k2; ++k) {
                dot += static_cast<double>(dotF32(
                        gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                        zm + static_cast<size_t>(k) * tw, tw));
            }
            if ((dot - mu * pref2) + rem2 * nS <= curNeed * nS) continue;

            for (int k = k2 + 1; k < th; ++k) {
                dot += static_cast<double>(dotF32(
                        gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                        zm + static_cast<size_t>(k) * tw, tw));
            }
            ++out.fineCandidatesChecked;
            const double rawScore = (dot - mu * prefAll) / (tNorm * nS);
            if (!std::isfinite(rawScore)) continue;
            // Match OpenCV float32 precision
            const double sc = static_cast<double>(static_cast<float>(rawScore));
            if (sc <= minConf) continue;

            if (out.found && (sc < out.score || (sc == out.score && (y > out.y || (y == out.y && x >= out.x))))) {
                continue;
            }
            ++out.hsvChecks;
            const auto hm = computeExactHsvMean(
                    ctx.rgba, cv::Rect(x, y, tw, th), ctx.scratchRgb, ctx.scratchHsv);
            if (computeHsvColorDiff(hm, tpl.hsvMean) <= effThresh) {
                out.found = true;
                out.x = x;
                out.y = y;
                out.score = sc;
            }
        }
    }
    return out;
}

/**
 * Opt-in Shared 4-Tier Hierarchical Engine: 8x -> 4x -> 2x -> Exact 1x (with Static Dirty-Tile Cache).
 */
inline ExactMatchResult matchSharedPyramidFast(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold,
        QueryCacheState* cache = nullptr
) {
    using Clock = std::chrono::steady_clock;
    auto ms = [](Clock::time_point a, Clock::time_point b) {
        return std::chrono::duration<double, std::milli>(b - a).count();
    };

    const SimpleTileGrid* grid = (cache != nullptr) ? ctx.ensureTileGrid() : nullptr;

    // Tier 0: Exact Static Dirty-Tile Cache Hit (0.000 ms!)
    if (cache != nullptr && grid != nullptr && cache->valid &&
            cache->lastRoi == roi && cache->lastThreshold == threshold &&
            !grid->isRectDirtySince(roi, cache->lastFrameGen)) {
        ExactMatchResult cached = cache->lastResult;
        cached.pathUsed = 4;
        return cached;
    }

    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const int tw = tpl.width;
    const int th = tpl.height;
    if (tw <= 0 || th <= 0 || tw > roi.width || th > roi.height) return {};

    // Extreme low-confidence thresholds (e.g. threshold >= 80 -> minConf <= 0.20) conservatively use exact 1x.
    if (effThresh >= 80) {
        const auto t0 = ctx.perf ? Clock::now() : Clock::time_point{};
        ExactMatchResult r = runExactOpenCvFallback(ctx, tpl, roi, threshold);
        if (ctx.perf) ctx.perf->fallbackMs += ms(t0, Clock::now());
        if (cache != nullptr && grid != nullptr) {
            cache->valid = true; cache->lastFrameGen = grid->currentGen;
            cache->lastRoi = roi; cache->lastThreshold = threshold; cache->lastResult = r;
        }
        return r;
    }

    // Select best shared coarse level: 8x for >=88px, 4x for >=48px, 2x for 24..47px, exact 1x fallback otherwise.
    const bool use8x = tpl.lvl8x.valid && roi.width >= 256 && roi.height >= 256;
    const bool use4x = !use8x && tpl.lvl4x.valid && roi.width >= 128 && roi.height >= 128;
    const bool use2x = !use8x && !use4x && tpl.lvl2x.valid && roi.width >= 64 && roi.height >= 64;

    if (!use8x && !use4x && !use2x) {
        const auto t0 = ctx.perf ? Clock::now() : Clock::time_point{};
        ExactMatchResult r = runExactOpenCvFallback(ctx, tpl, roi, threshold);
        if (ctx.perf) ctx.perf->fallbackMs += ms(t0, Clock::now());
        if (cache != nullptr && grid != nullptr) {
            cache->valid = true; cache->lastFrameGen = grid->currentGen;
            cache->lastRoi = roi; cache->lastThreshold = threshold; cache->lastResult = r;
        }
        return r;
    }

    const auto tPrep = ctx.perf ? Clock::now() : Clock::time_point{};
    if (use8x) ctx.ensure8x();
    else if (use4x) ctx.ensure4x();
    else ctx.ensure2x();
    if (ctx.perf) {
        if (use8x || use4x) ctx.perf->ensure4xMs += ms(tPrep, Clock::now());
        else ctx.perf->ensure2xMs += ms(tPrep, Clock::now());
    }

    const CoarseLevelData& lv = use8x ? tpl.lvl8x : (use4x ? tpl.lvl4x : tpl.lvl2x);
    const cv::Mat& screenF32 = use8x ? ctx.gray8xF32 : (use4x ? ctx.gray4xF32 : ctx.gray2xF32);
    const auto& sumInt = use8x ? ctx.sum8x : (use4x ? ctx.sum4x : ctx.sum2x);
    const auto& sqInt = use8x ? ctx.sqsum8x : (use4x ? ctx.sqsum4x : ctx.sqsum2x);
    const int scale = lv.scale;

    if (lv.w > screenF32.cols || lv.h > screenF32.rows) {
        return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }

    const float coarseMin = static_cast<float>(std::max(0.28, minConf - lv.recommendedMargin));
    ExactMatchResult out;
    out.pathUsed = use8x ? 5 : (use4x ? 1 : 2);

    const auto tScan = ctx.perf ? Clock::now() : Clock::time_point{};
    scanCoarseRegisterTiled(ctx, screenF32, sumInt, sqInt, lv, roi, tw, th, coarseMin, out.coarseCellsEvaluated);
    if (ctx.perf) ctx.perf->coarseScanMs += ms(tScan, Clock::now());

    std::sort(ctx.peaks.begin(), ctx.peaks.end(),
              [](const SharedFrameContext::CoarsePeak& a, const SharedFrameContext::CoarsePeak& b) {
                  return a.score > b.score;
              });
    out.coarsePeaks = ctx.peaks.size();

    if (!ctx.peaks.empty()) {
        const int xEnd1x = roi.x + roi.width - tw;
        const int yEnd1x = roi.y + roi.height - th;

        const bool gate4x = use8x && tpl.lvl4x.valid;
        float gate4xMin = 0.0f;
        if (gate4x) {
            ctx.ensure4x();
            gate4xMin = static_cast<float>(std::max(0.30, minConf - tpl.lvl4x.recommendedMargin));
        }
        const bool gate2x = (use8x || use4x) && tpl.lvl2x.valid;
        float gate2xMin = 0.0f;
        if (gate2x) {
            const auto tE2 = ctx.perf ? Clock::now() : Clock::time_point{};
            ctx.ensure2x();
            if (ctx.perf) ctx.perf->ensure2xMs += ms(tE2, Clock::now());
            gate2xMin = static_cast<float>(std::max(0.35, minConf - tpl.lvl2x.recommendedMargin));
        }

        const int refinePad = (scale == 8) ? 9 : ((scale == 4) ? 5 : 3);
        for (const auto& pk : ctx.peaks) {
            if (gate4x) {
                const auto tS2 = ctx.perf ? Clock::now() : Clock::time_point{};
                const int cx0 = std::max(0, pk.u * 2 - 2);
                const int cy0 = std::max(0, pk.v * 2 - 2);
                const int cx1 = std::min(ctx.w4 - tpl.lvl4x.w, pk.u * 2 + 2);
                const int cy1 = std::min(ctx.h4 - tpl.lvl4x.h, pk.v * 2 + 2);
                const float s4 = (cx1 >= cx0 && cy1 >= cy0)
                        ? maxLocalCoarseNcc(ctx.gray4xF32, ctx.sum4x, ctx.sqsum4x, tpl.lvl4x, cx0, cy0, cx1, cy1)
                        : -1.0f;
                if (ctx.perf) ctx.perf->stage2Ms += ms(tS2, Clock::now());
                if (s4 < gate4xMin) continue;
            }
            if (gate2x) {
                const auto tS2 = ctx.perf ? Clock::now() : Clock::time_point{};
                const int mult = scale / 2;
                const int pad2 = (scale == 8) ? 4 : 2;
                const int cx0 = std::max(0, pk.u * mult - pad2);
                const int cy0 = std::max(0, pk.v * mult - pad2);
                const int cx1 = std::min(ctx.w2 - tpl.lvl2x.w, pk.u * mult + pad2);
                const int cy1 = std::min(ctx.h2 - tpl.lvl2x.h, pk.v * mult + pad2);
                const float s2 = (cx1 >= cx0 && cy1 >= cy0)
                        ? maxLocalCoarseNcc(ctx.gray2xF32, ctx.sum2x, ctx.sqsum2x, tpl.lvl2x, cx0, cy0, cx1, cy1)
                        : -1.0f;
                if (ctx.perf) ctx.perf->stage2Ms += ms(tS2, Clock::now());
                if (s2 < gate2xMin) continue;
            }
            ++out.stage2Survived;

            const auto tR1 = ctx.perf ? Clock::now() : Clock::time_point{};
            const int rx0 = std::max(roi.x, pk.u * scale - refinePad);
            const int ry0 = std::max(roi.y, pk.v * scale - refinePad);
            const int rx1 = std::min(xEnd1x, pk.u * scale + refinePad);
            const int ry1 = std::min(yEnd1x, pk.v * scale + refinePad);
            if (rx1 < rx0 || ry1 < ry0) {
                if (ctx.perf) ctx.perf->refine1xMs += ms(tR1, Clock::now());
                continue;
            }

            const cv::Rect subRoi(rx0, ry0, rx1 - rx0 + tw, ry1 - ry0 + th);
            cv::matchTemplate(ctx.gray(subRoi), tpl.grayU8, ctx.scratchFallbackRes, cv::TM_CCOEFF_NORMED);
            out.fineCandidatesChecked += static_cast<uint64_t>((rx1 - rx0 + 1) * (ry1 - ry0 + 1));

            double maxVal = 0.0;
            cv::Point maxLoc;
            cv::minMaxLoc(ctx.scratchFallbackRes, nullptr, &maxVal, nullptr, &maxLoc);
            if (std::isfinite(maxVal) && maxVal > minConf) {
                const int ax = rx0 + maxLoc.x;
                const int ay = ry0 + maxLoc.y;
                if (!out.found || maxVal > out.score || (maxVal == out.score && (ay < out.y || (ay == out.y && ax < out.x)))) {
                    ++out.hsvChecks;
                    const auto m = computeExactHsvMean(
                            ctx.rgba, cv::Rect(ax, ay, tw, th), ctx.scratchRgb, ctx.scratchHsv);
                    if (computeHsvColorDiff(m, tpl.hsvMean) <= effThresh) {
                        out.found = true; out.x = ax; out.y = ay; out.score = maxVal;
                    } else {
                        const int pr = ctx.scratchFallbackRes.rows;
                        const int pc = ctx.scratchFallbackRes.cols;
                        for (int dy = 0; dy < pr; ++dy) {
                            const float* rptr = ctx.scratchFallbackRes.ptr<float>(dy);
                            for (int dx = 0; dx < pc; ++dx) {
                                const double v = static_cast<double>(rptr[dx]);
                                if (!std::isfinite(v) || v <= minConf) continue;
                                const int cx = rx0 + dx;
                                const int cy = ry0 + dy;
                                if (out.found && (v < out.score || (v == out.score && (cy > out.y || (cy == out.y && cx >= out.x))))) continue;
                                ++out.hsvChecks;
                                const auto hm = computeExactHsvMean(
                                        ctx.rgba, cv::Rect(cx, cy, tw, th), ctx.scratchRgb, ctx.scratchHsv);
                                if (computeHsvColorDiff(hm, tpl.hsvMean) <= effThresh) {
                                    out.found = true; out.x = cx; out.y = cy; out.score = v;
                                }
                            }
                        }
                    }
                }
            }
            if (ctx.perf) ctx.perf->refine1xMs += ms(tR1, Clock::now());
        }
    }

    if (cache != nullptr && grid != nullptr) {
        cache->valid = true; cache->lastFrameGen = grid->currentGen;
        cache->lastRoi = roi; cache->lastThreshold = threshold; cache->lastResult = out;
    }
    return out;
}

inline ExactMatchResult matchWithMode(
        TexturedSearchMode mode,
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold,
        QueryCacheState* cache = nullptr
) {
    switch (mode) {
        case TexturedSearchMode::ExactIntegral:
            return matchExactIntegral(ctx, tpl, roi, threshold);
        case TexturedSearchMode::FastPyramid4Tier:
            return matchSharedPyramidFast(ctx, tpl, roi, threshold, cache);
        case TexturedSearchMode::Disabled:
        default:
            return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }
}

} // namespace smartautoclicker::shared_exp

#endif // MACRION_SHARED_TEXTURED_ENGINE_HPP
