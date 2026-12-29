#ifndef MACRION_SHARED_TEXTURED_ENGINE_HPP
#define MACRION_SHARED_TEXTURED_ENGINE_HPP

#include <algorithm>
#include <array>
#include <atomic>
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
 * Explicit mode selection for the experimental shared textured template engine.
 *
 * - Disabled (0):        Original baseline OpenCV matchTemplate + HSV search.
 * - ExactIntegral (1):   Provably exact zero-downsampling search using shared 1x sum/sqsum
 *                        integrals and energy-sorted Cauchy-Schwarz early rejection with
 *                        conservative rounding margin, full miss metadata, and exact OpenCV
 *                        fallback on low-contrast, near-tie, or degenerate inputs.
 * - FastPyramid4Tier (2): Provably exact shift-grouped hierarchical cell-bound search
 *                        (4x cell -> 2x sub-cell -> exact 1x verification) built canonically
 *                        from 1x integral sums with NEON/AVX2/scalar register tiling, exact
 *                        HSV gating, first-in-raster tie-breaking, strict ROI containment,
 *                        full miss metadata, and static dirty-tile cache keyed by monotonic
 *                        geometry epoch + template revision.
 *
 * Mathematical soundness guarantee for every s x s cell (u, v):
 *   For all shifts (dx, dy) in [0, s)^2, define T_shift(i,j) = T~(i - dx, j - dy) inside the
 *   outer box W_out(u, v) = [u*s, u*s + bw*s) x [v*s, v*s + bh*s).
 *   Let T_ref be the block-average on the fixed (0, 0) grid of the mean of all s^2 shifts.
 *   Then sum(T_ref) = 0, and letting R_max = max_{dx,dy} ||T_shift - T_ref||_2:
 *     <S~_shift, T~> = <W_out, T_ref> + <W_out - mu_out, T_shift - T_ref>
 *                   <= <B_s(u,v), t_ref> + R_max * ||W_out~||_2.
 *   Since W_in = [u*s + s - 1, u*s + tw) x [v*s + s - 1, v*s + th) is a subset of EVERY
 *   shifted window S_shift, ||W_in~||_2 <= ||S~_shift||_2 always holds. Therefore if:
 *     <B_s(u,v), t_ref> + R_max * ||W_out~||_2 <= (tau - eps) * ||T~||_2 * ||W_in~||_2,
 *   NO position (u*s + dx, v*s + dy) in the entire s x s cell can exceed tau.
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
    int pathUsed = 0; // 0=disabled/baseline, 1=exact-cell-4x, 2=exact-cell-2x, 3=exact-1x-opencv-fallback, 4=static-tile-cache, 5=reserved, 6=exact-1x-integral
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

inline uint64_t nextMonotonicId() {
    static std::atomic<uint64_t> counter{1};
    return counter.fetch_add(1, std::memory_order_relaxed);
}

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
 * Self-contained 64x64 exact dirty-tile version grid for static ROI reuse.
 * `geometryEpoch` is strictly monotonic across resets / dimension changes so a cached
 * result from an earlier geometry can never alias a new grid whose `currentGen` restarted at 1.
 * Tile equality compares exact RGBA bytes against `prevRgba` (zero hash collision risk).
 */
struct SimpleTileGrid {
    static constexpr int kTileSize = 64;
    int width = 0;
    int height = 0;
    int gridW = 0;
    int gridH = 0;
    uint64_t geometryEpoch = 0;
    uint64_t currentGen = 0;
    std::vector<uint8_t> prevRgba;
    std::vector<uint64_t> tileVersion;
    std::vector<uint64_t> rowMaxVersion;

    void reset() {
        width = 0;
        height = 0;
        gridW = 0;
        gridH = 0;
        geometryEpoch = nextMonotonicId();
        currentGen = 0;
        prevRgba.clear();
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
        const size_t rowStride = static_cast<size_t>(W) * 4;
        const size_t frameBytes = rowStride * static_cast<size_t>(H);
        const bool doReset = forceReset || W != width || H != height ||
                tileVersion.size() != n || prevRgba.size() != frameBytes;
        if (doReset) {
            width = W;
            height = H;
            gridW = gw;
            gridH = gh;
            geometryEpoch = nextMonotonicId();
            currentGen = 1;
            prevRgba.resize(frameBytes);
            for (int y = 0; y < H; ++y) {
                std::memcpy(prevRgba.data() + static_cast<size_t>(y) * rowStride,
                            rgba.ptr<uint8_t>(y), rowStride);
            }
            tileVersion.assign(n, 1);
            rowMaxVersion.assign(gh, 1);
            return;
        }

        ++currentGen;
        for (int ty = 0; ty < gh; ++ty) {
            const int y0 = ty * kTileSize;
            const int y1 = std::min(H, y0 + kTileSize);
            uint64_t rMax = rowMaxVersion[ty];
            for (int tx = 0; tx < gw; ++tx) {
                const int x0 = tx * kTileSize;
                const int x1 = std::min(W, x0 + kTileSize);
                const size_t bytes = static_cast<size_t>(x1 - x0) * 4;
                const size_t xByteOff = static_cast<size_t>(x0) * 4;
                bool dirty = false;
                for (int y = y0; y < y1; ++y) {
                    const uint8_t* srcRow = rgba.ptr<uint8_t>(y) + xByteOff;
                    uint8_t* prevRow = prevRgba.data() + static_cast<size_t>(y) * rowStride + xByteOff;
                    if (!dirty && std::memcmp(srcRow, prevRow, bytes) != 0) {
                        dirty = true;
                        // Copy current and remaining rows of this dirty tile.
                        std::memcpy(prevRow, srcRow, bytes);
                    } else if (dirty) {
                        std::memcpy(prevRow, srcRow, bytes);
                    }
                }
                if (dirty) {
                    const size_t idx = static_cast<size_t>(ty) * gw + tx;
                    tileVersion[idx] = currentGen;
                    rMax = currentGen;
                }
            }
            rowMaxVersion[ty] = rMax;
        }
    }

    bool isRectDirtySince(const cv::Rect& rect, uint64_t lastEpoch, uint64_t lastGen) const {
        if (lastEpoch == 0 || lastEpoch != geometryEpoch) return true;
        if (lastGen == 0 || lastGen > currentGen || width <= 0 || height <= 0) return true;
        if (lastGen == currentGen) return false;
        if (rect.width <= 0 || rect.height <= 0) return true;
        const int tx0 = std::max(0, rect.x / kTileSize);
        const int ty0 = std::max(0, rect.y / kTileSize);
        const int tx1 = std::min(gridW - 1, (rect.x + rect.width - 1) / kTileSize);
        const int ty1 = std::min(gridH - 1, (rect.y + rect.height - 1) / kTileSize);
        if (tx1 < tx0 || ty1 < ty0) return true;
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

/**
 * Exact shift-grouped template representation for an s x s cell grid (s = 2 or s = 4).
 */
struct ShiftCellLevelData {
    bool valid = false;
    int scale = 0;                // 4 or 2
    int bw = 0, bh = 0;           // outer box in blocks: ceil((tw + s - 1) / s)
    int outerW = 0, outerH = 0;   // bw * s, bh * s
    int innerW = 0, innerH = 0;   // tw - s + 1, th - s + 1
    double trefNorm = 0.0;        // ||T_ref||_2
    double rMax = 0.0;            // max_{dx,dy in [0,s)^2} ||T_shift^{(dx,dy)} - T_ref||_2
    double rMaxRatio = 1.0;       // rMax / norm1x
    double dotErrBound = 0.0;     // Conservative float32 dot-product forward error bound
    std::vector<float> tRef;      // length bh * bw (row-major block means, sum == 0)

    size_t byteSize() const {
        return tRef.size() * sizeof(float);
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

    // Canonical 1x exact integrals + float32 buffer
    bool has1x = false;
    int w1 = 0, h1 = 0;
    cv::Mat gray1xF32;
    std::vector<uint32_t> sum1x;
    std::vector<uint64_t> sqsum1x;

    // Canonical single-phase (0,0) centered block-sum grids built directly from sum1x.
    // B_s(u, v) = exact_block_sum(u*s, v*s, s, s) - 128.0f * (s*s).
    // Subtracting a constant preserves <B_s, t_ref> identically since sum(t_ref) == 0,
    // while halving magnitude for better float32 precision.
    bool hasGrid2x = false;
    int gw2 = 0, gh2 = 0;
    std::vector<float> grid2x;

    bool hasGrid4x = false;
    int gw4 = 0, gh4 = 0;
    std::vector<float> grid4x;

    // Reusable scratch buffers
    cv::Mat scratchRgb;
    cv::Mat scratchHsv;
    cv::Mat scratchFallbackRes;
    cv::Mat scratchRowRgb;

    FramePerfBreakdown* perf = nullptr;

    void invalidate() {
        frameGen = 0;
        rgba.release();
        gray.release();
        has1x = false;
        hasGrid2x = false;
        hasGrid4x = false;
        ownedTileGridUpdated = false;
        tileGrid = nullptr;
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
        has1x = false;
        hasGrid2x = false;
        hasGrid4x = false;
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

    void ensure1x() {
        if (has1x) return;
        w1 = gray.cols;
        h1 = gray.rows;
        gray.convertTo(gray1xF32, CV_32F);
        buildIntegrals(gray, sum1x, sqsum1x);
        has1x = true;
    }

    void ensureGrid2x() {
        if (hasGrid2x) return;
        ensure1x();
        gw2 = w1 / 2;
        gh2 = h1 / 2;
        grid2x.resize(static_cast<size_t>(gw2) * gh2);
        const int intW = w1 + 1;
        constexpr float kBias = 128.0f * 4.0f;
        for (int v = 0; v < gh2; ++v) {
            const int y0 = v * 2;
            const uint32_t* sTop = sum1x.data() + static_cast<size_t>(y0) * intW;
            const uint32_t* sBot = sum1x.data() + static_cast<size_t>(y0 + 2) * intW;
            float* dst = grid2x.data() + static_cast<size_t>(v) * gw2;
            for (int u = 0; u < gw2; ++u) {
                const int x0 = u * 2;
                dst[u] = static_cast<float>(sBot[x0 + 2] - sBot[x0] - sTop[x0 + 2] + sTop[x0]) - kBias;
            }
        }
        hasGrid2x = true;
    }

    void ensureGrid4x() {
        if (hasGrid4x) return;
        ensure1x();
        gw4 = w1 / 4;
        gh4 = h1 / 4;
        grid4x.resize(static_cast<size_t>(gw4) * gh4);
        const int intW = w1 + 1;
        constexpr float kBias = 128.0f * 16.0f;
        for (int v = 0; v < gh4; ++v) {
            const int y0 = v * 4;
            const uint32_t* sTop = sum1x.data() + static_cast<size_t>(y0) * intW;
            const uint32_t* sBot = sum1x.data() + static_cast<size_t>(y0 + 4) * intW;
            float* dst = grid4x.data() + static_cast<size_t>(v) * gw4;
            for (int u = 0; u < gw4; ++u) {
                const int x0 = u * 4;
                dst[u] = static_cast<float>(sBot[x0 + 4] - sBot[x0] - sTop[x0 + 4] + sTop[x0]) - kBias;
            }
        }
        hasGrid4x = true;
    }
};

struct PreparedTemplate {
    uint64_t revision = 0;
    int width = 0;
    int height = 0;
    int area = 0;
    cv::Mat grayU8;
    double mean1x = 0.0;
    double std1x = 0.0;
    double norm1x = 0.0;
    bool isLowContrastRisk = false;
    std::array<double, 3> hsvMean{};

    // Exact 1x energy-sorted representation
    bool hasExact1x = false;
    std::vector<int> rowOrder1x;
    std::vector<float> zm1xData;
    std::vector<double> prefSumT1x;
    std::vector<double> remNorm1x;
    int k1_1x = 0;
    int k2_1x = 0;

    // Exact shift-grouped hierarchical cell levels (s = 4 and s = 2)
    ShiftCellLevelData cell4x;
    ShiftCellLevelData cell2x;

    size_t byteSize() const {
        return sizeof(PreparedTemplate)
                + (grayU8.empty() ? 0 : grayU8.total() * grayU8.elemSize())
                + rowOrder1x.size() * sizeof(int)
                + zm1xData.size() * sizeof(float)
                + prefSumT1x.size() * sizeof(double)
                + remNorm1x.size() * sizeof(double)
                + cell4x.byteSize()
                + cell2x.byteSize();
    }

    static ShiftCellLevelData buildShiftCellLevel(
            const cv::Mat& zm1Float,
            double norm1x,
            int s
    ) {
        ShiftCellLevelData lv;
        lv.scale = s;
        const int tw = zm1Float.cols;
        const int th = zm1Float.rows;
        if (tw < s * 4 || th < s * 4 || norm1x <= 0.0) return lv;

        const int ow = tw + s - 1;
        const int oh = th + s - 1;
        const int bw = (ow + s - 1) / s;
        const int bh = (oh + s - 1) / s;
        const int pw = bw * s;
        const int ph = bh * s;
        lv.bw = bw;
        lv.bh = bh;
        lv.outerW = pw;
        lv.outerH = ph;
        lv.innerW = tw - s + 1;
        lv.innerH = th - s + 1;

        cv::Mat zmD;
        zm1Float.convertTo(zmD, CV_64F);

        // Average all s*s shifted zero-mean copies of T~ inside [0, pw) x [0, ph).
        cv::Mat avg = cv::Mat::zeros(ph, pw, CV_64F);
        for (int dy = 0; dy < s; ++dy) {
            for (int dx = 0; dx < s; ++dx) {
                avg(cv::Rect(dx, dy, tw, th)) += zmD;
            }
        }
        avg /= static_cast<double>(s * s);

        // Project onto the fixed (0, 0) s x s block grid.
        // Because sum(avg) == 0, sum(tRef) == 0 exactly.
        cv::Mat trefImg = cv::Mat::zeros(ph, pw, CV_64F);
        lv.tRef.resize(static_cast<size_t>(bh) * bw);
        double trefEnergy = 0.0;
        double absSumTRef = 0.0;
        const double blockArea = static_cast<double>(s) * s;
        for (int by = 0; by < bh; ++by) {
            for (int bx = 0; bx < bw; ++bx) {
                const double bm = cv::mean(avg(cv::Rect(bx * s, by * s, s, s)))[0];
                trefImg(cv::Rect(bx * s, by * s, s, s)).setTo(bm);
                lv.tRef[static_cast<size_t>(by) * bw + bx] = static_cast<float>(bm);
                trefEnergy += blockArea * bm * bm;
                absSumTRef += std::abs(bm);
            }
        }
        lv.trefNorm = std::sqrt(trefEnergy);

        // Higham-style conservative float32 dot-product error bound covering accumulation length K,
        // float32 rounding of tRef, and max centered block-sum magnitude (128 * s^2).
        constexpr double kFloat32UnitRoundoff = 1.1920928955078125e-7; // 2^-23
        const size_t dotLen = static_cast<size_t>(bw) * bh;
        if (static_cast<double>(dotLen) * kFloat32UnitRoundoff >= 0.01) return lv;
        lv.dotErrBound = 2.0 * static_cast<double>(dotLen + 2u) * kFloat32UnitRoundoff *
                (128.0 * blockArea) * absSumTRef;

        // Exact worst-case residual norm over all s*s shifts.
        double rMax = 0.0;
        cv::Mat sh = cv::Mat::zeros(ph, pw, CV_64F);
        for (int dy = 0; dy < s; ++dy) {
            for (int dx = 0; dx < s; ++dx) {
                sh.setTo(0.0);
                zmD.copyTo(sh(cv::Rect(dx, dy, tw, th)));
                const double d = cv::norm(sh - trefImg, cv::NORM_L2);
                if (d > rMax) rMax = d;
            }
        }
        lv.rMax = rMax;
        lv.rMaxRatio = rMax / norm1x;
        lv.valid = (lv.rMaxRatio < 0.88);
        return lv;
    }

    static PreparedTemplate prepareFromGrayAndHsv(const cv::Mat& gray, const std::array<double, 3>& hsvMeanVal) {
        PreparedTemplate t;
        t.revision = nextMonotonicId();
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
                // Detect catastrophic cancellation risk in OpenCV's uncentered float32 matchTemplate
                // using dimensionally accurate uncentered magnitude (N * mean * 255) vs template energy.
                constexpr double kFloat32UnitRoundoff = 1.1920928955078125e-7; // 2^-23
                const double maxUncenteredCorr =
                        static_cast<double>(t.area) * std::max(std::abs(t.mean1x), 1.0) * 255.0;
                t.isLowContrastRisk = (t.std1x < 0.5) ||
                        (maxUncenteredCorr * kFloat32UnitRoundoff * 16.0 > totE * 1e-4);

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

                if (!t.isLowContrastRisk) {
                    t.cell2x = buildShiftCellLevel(zm1, t.norm1x, 2);
                    t.cell4x = buildShiftCellLevel(zm1, t.norm1x, 4);
                }
            }
        }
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
    uint64_t lastGeometryEpoch = 0;
    uint64_t lastFrameGen = 0;
    uint64_t lastTemplateRevision = 0;
    cv::Rect lastRoi;
    int lastThreshold = -1;
    ExactMatchResult lastResult;
    bool valid = false;

    void invalidate() {
        valid = false;
        lastGeometryEpoch = 0;
        lastFrameGen = 0;
        lastTemplateRevision = 0;
    }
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

/**
 * Exact integral SSE helper: ||W - mean(W)||_2^2 for rectangle [x, x+w) x [y, y+h).
 */
inline double rectEnergy(
        const uint32_t* sumInt,
        const uint64_t* sqInt,
        int intW,
        int x, int y, int w, int h,
        double invArea
) {
    const uint32_t* sTop = sumInt + static_cast<size_t>(y) * intW;
    const uint32_t* sBot = sumInt + static_cast<size_t>(y + h) * intW;
    const uint64_t* qTop = sqInt + static_cast<size_t>(y) * intW;
    const uint64_t* qBot = sqInt + static_cast<size_t>(y + h) * intW;
    const double s = static_cast<double>(sBot[x + w] - sBot[x] - sTop[x + w] + sTop[x]);
    const double q = static_cast<double>(qBot[x + w] - qBot[x] - qTop[x + w] + qTop[x]);
    return std::max(0.0, q - s * s * invArea);
}

inline bool isIntegralOverflowRisk(int tw, int th) {
    return static_cast<uint64_t>(tw) * static_cast<uint64_t>(th) * 255ULL >
            static_cast<uint64_t>(std::numeric_limits<uint32_t>::max());
}

/**
 * Exact full-resolution OpenCV baseline fallback matching Macrion's exact semantics.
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
 * Shared exact 1x verification helper for a single candidate window (x, y).
 */
inline void verifyExact1xCandidate(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        int x,
        int y,
        double sd,
        double eS,
        double minConf,
        int effThresh,
        double kEps,
        ExactMatchResult& out,
        bool& sawAboveMinConf,
        bool& sawNearTie
) {
    const int tw = tpl.width;
    const int th = tpl.height;
    const double invN = 1.0 / static_cast<double>(tpl.area);
    const double tNorm = tpl.norm1x;
    const double nS = std::sqrt(eS);
    const double mu = sd * invN;
    const double roundMargin = 1e-4 * tNorm;
    constexpr double kFloat32UnitRoundoff = 1.1920928955078125e-7; // 2^-23
    const double windowUncenteredCorr = std::max(std::abs(sd), 1.0) * std::max(std::abs(tpl.mean1x), 1.0);
    const double cvErrUnnorm = windowUncenteredCorr * kFloat32UnitRoundoff * 16.0;
    const double boundConf = std::max(0.0, minConf - kEps);
    double curNeed = boundConf * tNorm;
    if (out.found) curNeed = std::max(curNeed, (out.score - kEps) * tNorm);

    const float* gF = ctx.gray1xF32.ptr<float>(0);
    const size_t gStride = ctx.gray1xF32.step / sizeof(float);
    const float* zm = tpl.zm1xData.data();
    const int* rowOrd = tpl.rowOrder1x.data();
    const int k1 = tpl.k1_1x;
    const int k2 = tpl.k2_1x;

    double dot = 0.0;
    for (int k = 0; k <= k1; ++k) {
        dot += static_cast<double>(dotF32(
                gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                zm + static_cast<size_t>(k) * tw, tw));
    }
    if ((dot - mu * tpl.prefSumT1x[k1]) + (tpl.remNorm1x[k1] + roundMargin) * nS + cvErrUnnorm <= curNeed * nS) return;

    for (int k = k1 + 1; k <= k2; ++k) {
        dot += static_cast<double>(dotF32(
                gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                zm + static_cast<size_t>(k) * tw, tw));
    }
    if ((dot - mu * tpl.prefSumT1x[k2]) + (tpl.remNorm1x[k2] + roundMargin) * nS + cvErrUnnorm <= curNeed * nS) return;

    for (int k = k2 + 1; k < th; ++k) {
        dot += static_cast<double>(dotF32(
                gF + static_cast<size_t>(y + rowOrd[k]) * gStride + x,
                zm + static_cast<size_t>(k) * tw, tw));
    }

    ++out.fineCandidatesChecked;
    const double rawScore = (dot - mu * tpl.prefSumT1x[th - 1]) / (tNorm * nS);
    if (!std::isfinite(rawScore)) return;

    const double cvErrBound = cvErrUnnorm / (tNorm * nS);
    if (rawScore + cvErrBound <= minConf - kEps) return;

    if (cvErrBound > 1e-4 || std::abs(rawScore - minConf) <= 2e-4) {
        sawNearTie = true;
        return;
    }

    const double sc = static_cast<double>(static_cast<float>(rawScore));
    if (sc <= minConf) return;
    sawAboveMinConf = true;

    if (out.found) {
        if (std::abs(sc - out.score) <= 2e-4 && (x != out.x || y != out.y)) {
            sawNearTie = true;
        }
        if (sc < out.score || (sc == out.score && (y > out.y || (y == out.y && x >= out.x)))) {
            return;
        }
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

/**
 * Provably exact 1x Cauchy-Schwarz integral search (mode 1).
 */
inline ExactMatchResult matchExactIntegral(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold
) {
    if (!tpl.hasExact1x || tpl.isLowContrastRisk || threshold >= 100 ||
            roi.width < tpl.width || roi.height < tpl.height ||
            isIntegralOverflowRisk(tpl.width, tpl.height)) {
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

    const int64_t positions = static_cast<int64_t>(xEnd - xStart + 1) * (yEnd - yStart + 1);
    if (positions < 2048 || static_cast<int64_t>(tw) * th > 16384) {
        return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }

    ctx.ensure1x();
    const int intW = ctx.w1 + 1;
    const uint32_t* sumInt = ctx.sum1x.data();
    const uint64_t* sqInt = ctx.sqsum1x.data();
    const double invN = 1.0 / static_cast<double>(tpl.area);
    constexpr double kEps = 5e-4;

    ExactMatchResult out;
    out.pathUsed = 6;
    const int searchW = xEnd - xStart + 1;
    bool sawAboveMinConf = false;
    bool sawNearTie = false;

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
            if (eS <= 1e-3) continue;
            verifyExact1xCandidate(ctx, tpl, x, y, sd, eS, minConf, effThresh, kEps,
                                   out, sawAboveMinConf, sawNearTie);
            if (sawNearTie) return runExactOpenCvFallback(ctx, tpl, roi, threshold);
        }
    }

    if (!out.found && !sawAboveMinConf) {
        const double roiEnergy = rectEnergy(
                sumInt, sqInt, intW, roi.x, roi.y, roi.width, roi.height,
                1.0 / (static_cast<double>(roi.width) * roi.height));
        if (roiEnergy <= 1e-3) {
            out.hasBestIneligible = true;
            out.bestIneligibleX = roi.x;
            out.bestIneligibleY = roi.y;
            out.bestIneligibleScore = 0.0;
            out.score = 0.0;
            return out;
        }
        return runExactOpenCvFallback(ctx, tpl, roi, threshold);
    }
    return out;
}

/**
 * Evaluate exact shift-grouped cell upper bound on a single cell (u, v) at scale s.
 * Returns true if the cell MIGHT contain a window exceeding `curConf`, false if PROVABLY pruned.
 */
inline bool cellMayMatch(
        const float* gridBase,
        int gridW,
        int u, int v,
        const ShiftCellLevelData& lv,
        const uint32_t* sumInt,
        const uint64_t* sqInt,
        int intW,
        double invOutArea,
        double invInArea,
        double tNorm,
        double tplMeanAbs,
        int tplArea,
        double curConf,
        double kEps,
        float precomputedDot
) {
    const int s = lv.scale;
    const int x0 = u * s;
    const int y0 = v * s;
    const double eOut = rectEnergy(sumInt, sqInt, intW, x0, y0, lv.outerW, lv.outerH, invOutArea);
    if (eOut <= 1e-3) return false; // Entire outer box is flat -> all shifts are flat (score 0 <= minConf).
    const double eIn = rectEnergy(sumInt, sqInt, intW, x0 + s - 1, y0 + s - 1, lv.innerW, lv.innerH, invInArea);
    const double nOut = std::sqrt(eOut);
    const double nIn = std::sqrt(eIn);
    constexpr double kFloat32UnitRoundoff = 1.1920928955078125e-7; // 2^-23
    const double maxUncenteredErr =
            static_cast<double>(tplArea) * std::max(tplMeanAbs, 1.0) * 255.0 * kFloat32UnitRoundoff * 16.0;
    const double slack = lv.dotErrBound + maxUncenteredErr + 5e-4 * tNorm * nIn + 1e-4 * tNorm * nOut;
    const double rhs = std::max(0.0, curConf - kEps) * tNorm * nIn;
    return (static_cast<double>(precomputedDot) + lv.rMax * nOut + slack) > rhs;
}

inline float evalCellDot(
        const float* gridBase,
        int gridW,
        int u, int v,
        const ShiftCellLevelData& lv
) {
    float dot = 0.0f;
    const float* bm = lv.tRef.data();
    const int bw = lv.bw;
    for (int r = 0; r < lv.bh; ++r) {
        dot += dotF32(gridBase + static_cast<size_t>(v + r) * gridW + u,
                      bm + static_cast<size_t>(r) * bw, bw);
    }
    return dot;
}

/**
 * Provably exact shift-grouped hierarchical search:
 *   4x cell (16 pixels at once!) -> 2x sub-cell (4 pixels at once) -> exact 1x verification.
 * Also handles ROI border pixels outside the interior aligned cell grid with exact 1x checks,
 * guaranteeing ZERO pixel reads outside `roi` and 100% coverage of every valid (x, y).
 */
inline ExactMatchResult matchShiftGroupedExact(
        SharedFrameContext& ctx,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold
) {
    using Clock = std::chrono::steady_clock;
    auto ms = [](Clock::time_point a, Clock::time_point b) {
        return std::chrono::duration<double, std::milli>(b - a).count();
    };

    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const int tw = tpl.width;
    const int th = tpl.height;
    const int xStart = roi.x;
    const int yStart = roi.y;
    const int xEnd = roi.x + roi.width - tw;
    const int yEnd = roi.y + roi.height - th;
    if (xEnd < xStart || yEnd < yStart) return {};

    // Pick coarsest exact shift-grouped level with positive margin over minConf.
    const bool use4x = tpl.cell4x.valid && (minConf - tpl.cell4x.rMaxRatio > 0.08) &&
            roi.width >= tpl.cell4x.outerW + 4 && roi.height >= tpl.cell4x.outerH + 4;
    const bool use2x = !use4x && tpl.cell2x.valid && (minConf - tpl.cell2x.rMaxRatio > 0.08) &&
            roi.width >= tpl.cell2x.outerW + 2 && roi.height >= tpl.cell2x.outerH + 2;

    if (!use4x && !use2x) {
        const auto t0 = ctx.perf ? Clock::now() : Clock::time_point{};
        ExactMatchResult r = runExactOpenCvFallback(ctx, tpl, roi, threshold);
        if (ctx.perf) ctx.perf->fallbackMs += ms(t0, Clock::now());
        return r;
    }

    const ShiftCellLevelData& lv = use4x ? tpl.cell4x : tpl.cell2x;
    const int s = lv.scale;

    const auto tPrep = ctx.perf ? Clock::now() : Clock::time_point{};
    if (use4x) {
        ctx.ensureGrid4x();
    } else {
        ctx.ensureGrid2x();
    }
    const bool refine2x = use4x && tpl.cell2x.valid && (minConf - tpl.cell2x.rMaxRatio > 0.08);
    if (refine2x) ctx.ensureGrid2x();
    if (ctx.perf) {
        if (use4x) ctx.perf->ensure4xMs += ms(tPrep, Clock::now());
        else ctx.perf->ensure2xMs += ms(tPrep, Clock::now());
    }

    const float* gridBase = use4x ? ctx.grid4x.data() : ctx.grid2x.data();
    const int gridW = use4x ? ctx.gw4 : ctx.gw2;
    const int intW = ctx.w1 + 1;
    const uint32_t* sumInt = ctx.sum1x.data();
    const uint64_t* sqInt = ctx.sqsum1x.data();
    const double invN = 1.0 / static_cast<double>(tpl.area);
    const double invOutArea = 1.0 / (static_cast<double>(lv.outerW) * lv.outerH);
    const double invInArea = 1.0 / (static_cast<double>(lv.innerW) * lv.innerH);
    const double invOut2 = refine2x ? (1.0 / (static_cast<double>(tpl.cell2x.outerW) * tpl.cell2x.outerH)) : 0.0;
    const double invIn2 = refine2x ? (1.0 / (static_cast<double>(tpl.cell2x.innerW) * tpl.cell2x.innerH)) : 0.0;
    const double tNorm = tpl.norm1x;
    constexpr double kEps = 5e-4;

    // Interior cell range where W_out(u, v) = [u*s, u*s + outerW) x [v*s, v*s + outerH) <= roi.
    const int uMin = (roi.x + s - 1) / s;
    const int vMin = (roi.y + s - 1) / s;
    const int uMax = (roi.x + roi.width - lv.outerW) / s;
    const int vMax = (roi.y + roi.height - lv.outerH) / s;

    auto runFallbackTimed = [&]() {
        const auto tFb = ctx.perf ? Clock::now() : Clock::time_point{};
        ExactMatchResult fb = runExactOpenCvFallback(ctx, tpl, roi, threshold);
        if (ctx.perf) ctx.perf->fallbackMs += ms(tFb, Clock::now());
        return fb;
    };

    if (uMax < uMin || vMax < vMin) {
        return runFallbackTimed();
    }

    ExactMatchResult out;
    out.pathUsed = use4x ? 1 : 2;
    bool sawAboveMinConf = false;
    bool sawNearTie = false;

    const auto tScan = ctx.perf ? Clock::now() : Clock::time_point{};

    auto verifyRect = [&](int bx0, int by0, int bx1, int by1) {
        const int x0 = std::max(xStart, bx0);
        const int y0 = std::max(yStart, by0);
        const int x1 = std::min(xEnd, bx1);
        const int y1 = std::min(yEnd, by1);
        for (int y = y0; y <= y1; ++y) {
            const uint32_t* sTop = sumInt + static_cast<size_t>(y) * intW;
            const uint32_t* sBot = sumInt + static_cast<size_t>(y + th) * intW;
            const uint64_t* qTop = sqInt + static_cast<size_t>(y) * intW;
            const uint64_t* qBot = sqInt + static_cast<size_t>(y + th) * intW;
            for (int x = x0; x <= x1; ++x) {
                const uint32_t sum = sBot[x + tw] - sBot[x] - sTop[x + tw] + sTop[x];
                const uint64_t sq = qBot[x + tw] - qBot[x] - qTop[x + tw] + qTop[x];
                const double sd = static_cast<double>(sum);
                const double eS = static_cast<double>(sq) - sd * sd * invN;
                if (eS <= 1e-3) continue;
                verifyExact1xCandidate(ctx, tpl, x, y, sd, eS, minConf, effThresh, kEps,
                                       out, sawAboveMinConf, sawNearTie);
                if (sawNearTie) return false;
            }
        }
        return true;
    };

    const double tplMeanAbs = std::abs(tpl.mean1x);
    const int tplArea = tpl.area;

    auto handleCellSurvivor = [&](int u, int v, float dot) {
        const double curConf = out.found ? std::max(minConf, out.score) : minConf;
        if (!cellMayMatch(gridBase, gridW, u, v, lv, sumInt, sqInt, intW,
                          invOutArea, invInArea, tNorm, tplMeanAbs, tplArea, curConf, kEps, dot)) {
            return true;
        }
        ++out.coarsePeaks;

        if (refine2x) {
            const int u2Base = u * 2;
            const int v2Base = v * 2;
            for (int dy2 = 0; dy2 < 2; ++dy2) {
                for (int dx2 = 0; dx2 < 2; ++dx2) {
                    const int u2 = u2Base + dx2;
                    const int v2 = v2Base + dy2;
                    // Check if 2x outer box fits inside roi
                    if (u2 * 2 < roi.x || v2 * 2 < roi.y ||
                        u2 * 2 + tpl.cell2x.outerW > roi.x + roi.width ||
                        v2 * 2 + tpl.cell2x.outerH > roi.y + roi.height) {
                        if (!verifyRect(u2 * 2, v2 * 2, u2 * 2 + 1, v2 * 2 + 1)) return false;
                        continue;
                    }
                    const float d2 = evalCellDot(ctx.grid2x.data(), ctx.gw2, u2, v2, tpl.cell2x);
                    const double cur2 = out.found ? std::max(minConf, out.score) : minConf;
                    if (!cellMayMatch(ctx.grid2x.data(), ctx.gw2, u2, v2, tpl.cell2x, sumInt, sqInt, intW,
                                      invOut2, invIn2, tNorm, tplMeanAbs, tplArea, cur2, kEps, d2)) {
                        continue;
                    }
                    ++out.stage2Survived;
                    if (!verifyRect(u2 * 2, v2 * 2, u2 * 2 + 1, v2 * 2 + 1)) return false;
                }
            }
            return true;
        }
        ++out.stage2Survived;
        return verifyRect(u * s, v * s, u * s + s - 1, v * s + s - 1);
    };

    const int searchW = uMax - uMin + 1;
    const int bw = lv.bw;
    const int bh = lv.bh;
    const float* bm = lv.tRef.data();

    for (int v = vMin; v <= vMax; ++v) {
        out.coarseCellsEvaluated += static_cast<uint64_t>(searchW);
        int i = 0;
#if MACRION_HAS_NEON
        alignas(16) float dots[16];
        for (; i + 16 <= searchW; i += 16) {
            float32x4_t a0 = vdupq_n_f32(0.0f);
            float32x4_t a1 = vdupq_n_f32(0.0f);
            float32x4_t a2 = vdupq_n_f32(0.0f);
            float32x4_t a3 = vdupq_n_f32(0.0f);
            for (int r = 0; r < bh; ++r) {
                const float* gRow = gridBase + static_cast<size_t>(v + r) * gridW + uMin + i;
                const float* tRow = bm + static_cast<size_t>(r) * bw;
                for (int c = 0; c < bw; ++c) {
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
                if (!handleCellSurvivor(uMin + i + j, v, dots[j])) {
                    return runFallbackTimed();
                }
            }
        }
#elif MACRION_HAS_AVX2
        alignas(32) float dots[32];
        for (; i + 32 <= searchW; i += 32) {
            __m256 a0 = _mm256_setzero_ps();
            __m256 a1 = _mm256_setzero_ps();
            __m256 a2 = _mm256_setzero_ps();
            __m256 a3 = _mm256_setzero_ps();
            for (int r = 0; r < bh; ++r) {
                const float* gRow = gridBase + static_cast<size_t>(v + r) * gridW + uMin + i;
                const float* tRow = bm + static_cast<size_t>(r) * bw;
                for (int c = 0; c < bw; ++c) {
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
                if (!handleCellSurvivor(uMin + i + j, v, dots[j])) {
                    return runFallbackTimed();
                }
            }
        }
#endif
        for (; i < searchW; ++i) {
            const int u = uMin + i;
            const float dot = evalCellDot(gridBase, gridW, u, v, lv);
            if (!handleCellSurvivor(u, v, dot)) {
                return runFallbackTimed();
            }
        }
    }

    // Cover the thin border strips outside [uMin*s, (uMax+1)*s) x [vMin*s, (vMax+1)*s).
    const int covX0 = uMin * s;
    const int covY0 = vMin * s;
    const int covX1 = (uMax + 1) * s - 1;
    const int covY1 = (vMax + 1) * s - 1;
    if (yStart < covY0 && !verifyRect(xStart, yStart, xEnd, covY0 - 1)) {
        return runFallbackTimed();
    }
    if (covY1 < yEnd && !verifyRect(xStart, covY1 + 1, xEnd, yEnd)) {
        return runFallbackTimed();
    }
    if (xStart < covX0 && !verifyRect(xStart, std::max(yStart, covY0), covX0 - 1, std::min(yEnd, covY1))) {
        return runFallbackTimed();
    }
    if (covX1 < xEnd && !verifyRect(covX1 + 1, std::max(yStart, covY0), xEnd, std::min(yEnd, covY1))) {
        return runFallbackTimed();
    }

    if (ctx.perf) ctx.perf->coarseScanMs += ms(tScan, Clock::now());

    if (!out.found && !sawAboveMinConf) {
        const double roiEnergy = rectEnergy(
                sumInt, sqInt, intW, roi.x, roi.y, roi.width, roi.height,
                1.0 / (static_cast<double>(roi.width) * roi.height));
        if (roiEnergy <= 1e-3) {
            out.hasBestIneligible = true;
            out.bestIneligibleX = roi.x;
            out.bestIneligibleY = roi.y;
            out.bestIneligibleScore = 0.0;
            out.score = 0.0;
            return out;
        }
        return runFallbackTimed();
    }
    return out;
}

/**
 * Opt-in Provably Exact Shared Textured Engine with Static Dirty-Tile Cache.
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

    // Tier 0: Exact Static Dirty-Tile Cache Hit (monotonic geometry epoch + template revision)
    if (cache != nullptr && grid != nullptr && cache->valid &&
            tpl.revision != 0 && cache->lastTemplateRevision == tpl.revision &&
            cache->lastRoi == roi && cache->lastThreshold == threshold &&
            !grid->isRectDirtySince(roi, cache->lastGeometryEpoch, cache->lastFrameGen)) {
        ExactMatchResult cached = cache->lastResult;
        cached.pathUsed = 4;
        return cached;
    }

    auto storeCache = [&](const ExactMatchResult& r) {
        if (cache != nullptr && grid != nullptr && tpl.revision != 0) {
            cache->valid = true;
            cache->lastGeometryEpoch = grid->geometryEpoch;
            cache->lastFrameGen = grid->currentGen;
            cache->lastTemplateRevision = tpl.revision;
            cache->lastRoi = roi;
            cache->lastThreshold = threshold;
            cache->lastResult = r;
        }
    };

    const int effThresh = std::max(threshold, 1);
    const int tw = tpl.width;
    const int th = tpl.height;
    if (tw <= 0 || th <= 0 || tw > roi.width || th > roi.height) return {};

    if (!tpl.hasExact1x || tpl.isLowContrastRisk || effThresh >= 80 ||
            isIntegralOverflowRisk(tw, th)) {
        const auto t0 = ctx.perf ? Clock::now() : Clock::time_point{};
        ExactMatchResult r = runExactOpenCvFallback(ctx, tpl, roi, threshold);
        if (ctx.perf) ctx.perf->fallbackMs += ms(t0, Clock::now());
        storeCache(r);
        return r;
    }

    ExactMatchResult r = matchShiftGroupedExact(ctx, tpl, roi, threshold);
    storeCache(r);
    return r;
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
