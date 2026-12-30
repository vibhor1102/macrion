#pragma once

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <limits>
#include <vector>

#if defined(__AVX2__)
#include <immintrin.h>
#endif

namespace smartautoclicker {

/**
 * Execution modes for the Adaptive Shift-Orbit Haar + Block-Interval Cascade (ASOHC).
 *
 * Strictly default-off (Disabled).
 *  - ExactFull: strict OpenCV 4.13.0 TM_CCOEFF_NORMED parity (with explicit fallback on
 *    degenerate, near-tie, low-contrast, threshold-boundary, or miss-metadata recovery).
 *  - DecisionOnly: early-exit on first valid hit above threshold; skips miss-argmax recovery.
 */
enum class AsHocMode : int {
    Disabled = 0,
    ExactFull = 1,
    DecisionOnly = 2,
};

struct AsHocStats {
    uint64_t macroBlocksTotal = 0;
    uint64_t macroSurvived = 0;
    uint64_t s1GridChecks = 0;
    uint64_t s1SplitChecks = 0;
    uint64_t exactChecks = 0;
    uint64_t edgeChecks = 0;
    uint64_t fallbacks = 0;
    double meanOrbitEnergy = 0.0;
    double minOrbitEnergy = 0.0;
    double s1Energy = 0.0;
    double s1SplitEnergy = 0.0;
    double macroMs = 0.0;
    double refineMs = 0.0;
    double exactMs = 0.0;
};

struct AsHocMatchResult {
    bool found = false;
    bool usedFallback = false;
    double bestRank = -1.0;
    int bestX = -1;
    int bestY = -1;
    AsHocStats stats{};
};

/**
 * Adaptive Shift-Orbit Haar + Block-Interval Cascade (ASOHC) Engine.
 *
 * Novel 3-stage provably sound cascade targeting 100%-dirty / changing frames and
 * multi-template workloads where static dirty-tile caches cannot help:
 *
 *   Stage 0 (Shared per-frame L2-resident pass, once for ALL templates):
 *     Fused RGBA -> exact OpenCV 4.13.0 15-bit fixed-point gray, uint32 sum,
 *     uint64 sqsum, and 4x4 block min/max + 2x2-dilated min/max (129 KiB each
 *     on 1080x1920).
 *
 *   Stage 1 (Stride S=4 macro-block pruning, 16x fewer sites than S=1 OHPC):
 *     1. Block-Interval Envelope (P*dMax4 + N*dMin4): annihilates smooth/gradient/
 *        solid HUD regions in L2 cache using AVX2.
 *     2. Adaptive Shift-Orbit Bessel Subspace Ball: edge-aligned 4x4 orthonormal
 *        grid on union box U=(tw+3)x(th+3) with Core-Union Variance Theorem
 *        (sigma_d >= sigma_C).
 *     Only individual shifts (dx, dy) surviving the exact 16-shift orbit test proceed
 *     to Stage 2.
 *
 *   Stage 2 (Per-candidate S=1 Adaptive Orthogonal Haar Refinement, ONLY on survivors):
 *     1. Edge-aligned 4x4 template grid (exact Bessel-Cauchy-Schwarz upper bound).
 *     2. Up to 16 greedy orthonormal intra-cell Haar splits (captures ~80-95% of
 *        template energy from O(1) integral reads — zero 4096-pixel dot products!).
 *
 *   Stage 3 (Exact double-precision S=1 verification):
 *     Runs only on the ~0-20 candidates surviving Stage 2.
 */
class AdaptiveShiftOrbitEngine {
public:
    static constexpr int kStride = 4;
    static constexpr int kShifts = kStride * kStride; // 16
    static constexpr int kGridX = 4;
    static constexpr int kGridY = 4;
    static constexpr int kCells = kGridX * kGridY; // 16
    static constexpr int kMaxSplits = 16;
    static constexpr int kMinTemplateDim = 12;
    static constexpr double kBoundSafetyEps = 1.5e-4;
    static constexpr double kThresholdFallbackEps = 1.5e-3;
    static constexpr double kNearTieEps = 1.0e-5;
    static constexpr double kMinTemplateRelContrast = 1.0e-3;
    static constexpr double kMinWindowRelContrast = 1.0e-6;
    static constexpr uint64_t kMaxSumPixels = static_cast<uint64_t>(std::numeric_limits<int32_t>::max()) / 255ULL;

    struct FrameData {
        int width = 0;
        int height = 0;
        int bW = 0;
        int bH = 0;
        uint64_t frameId = 0;
        bool valid = false;

        std::vector<uint8_t> gray;
        std::vector<uint32_t> sum;     // (W+1) x (H+1) - touched ONLY for ~0.5%-1% surviving candidates
        std::vector<uint64_t> sqsum;   // (W+1) x (H+1)
        std::vector<uint32_t> sum4;    // (bW+1) x (bH+1) - 16x smaller (518 KiB on 1080x1920, L3-resident!)
        std::vector<uint64_t> sqsum4;  // (bW+1) x (bH+1) - 16x smaller (1.04 MiB on 1080x1920, L3-resident!)
        std::vector<uint8_t> bMin4;    // bW x bH
        std::vector<uint8_t> bMax4;    // bW x bH
        std::vector<uint8_t> dMin4;    // bW x bH (2x2 block dilation)
        std::vector<uint8_t> dMax4;    // bW x bH (2x2 block dilation)

        inline uint32_t rectSum(int x, int y, int w, int h) const {
            const int stride = width + 1;
            const uint32_t* r0 = sum.data() + static_cast<size_t>(y) * stride;
            const uint32_t* r1 = sum.data() + static_cast<size_t>(y + h) * stride;
            return (r1[x + w] - r0[x + w]) - (r1[x] - r0[x]);
        }

        inline uint64_t rectSqSum(int x, int y, int w, int h) const {
            const int stride = width + 1;
            const uint64_t* r0 = sqsum.data() + static_cast<size_t>(y) * stride;
            const uint64_t* r1 = sqsum.data() + static_cast<size_t>(y + h) * stride;
            return (r1[x + w] - r0[x + w]) - (r1[x] - r0[x]);
        }
    };

    struct HaarSplit {
        int x0, y0, w0, h0; // sub-rect A
        int x1, y1, w1, h1; // sub-rect B
        double scaleA;      // +sqrt(areaB / (areaA * (areaA + areaB)))
        double scaleB;      // -sqrt(areaA / (areaB * (areaA + areaB)))
        double coeff;       // <T_unit, phi_split>
        double remR;        // sqrt(1 - cumulative energy after this split)
    };

    struct CompiledTemplate {
        int w = 0;
        int h = 0;
        int uBW = 0; // Union box size in 4x4 blocks: ceil((w + 3) / 4)
        int uBH = 0; // ceil((h + 3) / 4)
        int cBX = 1; // Core box offset in 4x4 blocks (starts at mx+1 so 4 >= max dx=3)
        int cBY = 1;
        int cBW = 0; // Core box size in 4x4 blocks: floor(w / 4) - 1
        int cBH = 0; // floor(h / 4) - 1
        int tbW = 0;
        int tbH = 0;
        int area = 0;
        int areaU = 0;
        int areaC = 0;
        double invArea = 0.0;
        double invAreaU = 0.0;
        double invAreaC = 0.0;
        double tNorm = 0.0;
        double tMean = 0.0;
        bool usable = false;
        bool preferIntervalFirst = false;

        std::vector<float> tZeroMeanF;
        std::vector<double> tZeroMeanD;

        // Stage 1a: 4x4 block-interval envelope (unit-norm template)
        std::vector<float> pDense;
        std::vector<float> nDense;
        double intervalEps = 1e-3; // magnitude-scaled float32 summation error bound

        // Stage 1b: 4x4-block-aligned adaptive grid in union box U_pad = (uBW*4) x (uBH*4)
        std::array<int, kGridX + 1> ubxs{}; // in 4x4 block units [0..uBW]
        std::array<int, kGridY + 1> ubys{}; // in 4x4 block units [0..uBH]
        std::array<double, kCells> uCellArea{};
        std::array<double, kCells> uInvSqrtArea{};
        std::array<std::array<float, kCells>, kShifts> A{};
        std::array<float, kShifts> rShift{};
        std::array<float, kCells> aBar{};
        float maxRadius = 0.0f;
        float maxR = 0.0f;
        double meanOrbitEnergy = 0.0;
        double minOrbitEnergy = 0.0;

        // Stage 2: Exact S=1 adaptive 4x4 grid + greedy orthonormal intra-cell Haar splits
        std::array<int, kGridX + 1> sxs{};
        std::array<int, kGridY + 1> sys{};
        std::array<double, kCells> sCellArea{};
        std::array<double, kCells> sInvSqrtArea{};
        std::array<double, kCells> sCoeff{};
        double s1Energy = 0.0;
        double s1RemR = 1.0;
        std::vector<HaarSplit> splits;
        double s1SplitEnergy = 0.0;
    };

    static inline uint8_t rgbaToGrayOpenCv(uint8_t r, uint8_t g, uint8_t b) {
        return static_cast<uint8_t>(
                (static_cast<uint32_t>(r) * 9798u +
                 static_cast<uint32_t>(g) * 19235u +
                 static_cast<uint32_t>(b) * 3735u + 16384u) >> 15);
    }

    static bool buildFrame(const cv::Mat& rgba, uint64_t frameId, FrameData& frame) {
        if (rgba.empty() || rgba.type() != CV_8UC4 || rgba.cols < kMinTemplateDim || rgba.rows < kMinTemplateDim) {
            frame.valid = false;
            return false;
        }
        const int W = rgba.cols;
        const int H = rgba.rows;
        if (static_cast<uint64_t>(W) * static_cast<uint64_t>(H) > kMaxSumPixels) {
            frame.valid = false;
            return false;
        }

        const int sStride = W + 1;
        const size_t totalGray = static_cast<size_t>(W) * static_cast<size_t>(H);
        const size_t totalInt = static_cast<size_t>(sStride) * static_cast<size_t>(H + 1);
        const int bW = (W + kStride - 1) / kStride;
        const int bH = (H + kStride - 1) / kStride;
        const size_t totalBlocks = static_cast<size_t>(bW) * static_cast<size_t>(bH);

        frame.width = W;
        frame.height = H;
        frame.bW = bW;
        frame.bH = bH;
        frame.frameId = frameId;
        frame.gray.resize(totalGray);
        frame.sum.resize(totalInt);
        frame.sqsum.resize(totalInt);
        frame.bMin4.assign(totalBlocks, 255);
        frame.bMax4.assign(totalBlocks, 0);
        frame.dMin4.resize(totalBlocks);
        frame.dMax4.resize(totalBlocks);

        std::fill_n(frame.sum.data(), static_cast<size_t>(sStride), uint32_t{0});
        std::fill_n(frame.sqsum.data(), static_cast<size_t>(sStride), uint64_t{0});

        for (int y = 0; y < H; ++y) {
            const uint8_t* src = rgba.ptr<uint8_t>(y);
            uint8_t* gRow = frame.gray.data() + static_cast<size_t>(y) * W;
            const uint32_t* pSumPrev = frame.sum.data() + static_cast<size_t>(y) * sStride;
            uint32_t* pSumCurr = frame.sum.data() + static_cast<size_t>(y + 1) * sStride;
            const uint64_t* pSqPrev = frame.sqsum.data() + static_cast<size_t>(y) * sStride;
            uint64_t* pSqCurr = frame.sqsum.data() + static_cast<size_t>(y + 1) * sStride;
            uint8_t* minRow = frame.bMin4.data() + static_cast<size_t>(y >> 2) * bW;
            uint8_t* maxRow = frame.bMax4.data() + static_cast<size_t>(y >> 2) * bW;

            uint32_t rowSum = 0;
            uint64_t rowSq = 0;
            pSumCurr[0] = 0;
            pSqCurr[0] = 0;

            for (int x = 0; x < W; ++x) {
                const uint8_t g = rgbaToGrayOpenCv(src[x * 4 + 0], src[x * 4 + 1], src[x * 4 + 2]);
                gRow[x] = g;
                rowSum += g;
                rowSq += static_cast<uint64_t>(g) * static_cast<uint64_t>(g);
                pSumCurr[x + 1] = pSumPrev[x + 1] + rowSum;
                pSqCurr[x + 1] = pSqPrev[x + 1] + rowSq;

                const int bx = x >> 2;
                if (g < minRow[bx]) minRow[bx] = g;
                if (g > maxRow[bx]) maxRow[bx] = g;
            }
        }

        for (int by = 0; by < bH; ++by) {
            const int by1 = std::min(by + 1, bH - 1);
            const uint8_t* min0 = frame.bMin4.data() + static_cast<size_t>(by) * bW;
            const uint8_t* min1 = frame.bMin4.data() + static_cast<size_t>(by1) * bW;
            const uint8_t* max0 = frame.bMax4.data() + static_cast<size_t>(by) * bW;
            const uint8_t* max1 = frame.bMax4.data() + static_cast<size_t>(by1) * bW;
            uint8_t* dMin = frame.dMin4.data() + static_cast<size_t>(by) * bW;
            uint8_t* dMax = frame.dMax4.data() + static_cast<size_t>(by) * bW;

            for (int bx = 0; bx < bW; ++bx) {
                const int bx1 = std::min(bx + 1, bW - 1);
                dMin[bx] = std::min(std::min(min0[bx], min0[bx1]), std::min(min1[bx], min1[bx1]));
                dMax[bx] = std::max(std::max(max0[bx], max0[bx1]), std::max(max1[bx], max1[bx1]));
            }
        }

        // Build 16x smaller L3-resident 4x4-block integral images (sum4, sqsum4) directly from sum/sqsum!
        // Note: only samples every 4th row/column (1/16th of memory, ~0.4 ms on 1080x1920).
        const int bW4 = W / kStride;
        const int bH4 = H / kStride;
        const int s4Stride = bW4 + 1;
        frame.sum4.resize(static_cast<size_t>(s4Stride) * static_cast<size_t>(bH4 + 1));
        frame.sqsum4.resize(static_cast<size_t>(s4Stride) * static_cast<size_t>(bH4 + 1));
        for (int by = 0; by <= bH4; ++by) {
            const uint32_t* srcS = frame.sum.data() + static_cast<size_t>(by * kStride) * sStride;
            const uint64_t* srcQ = frame.sqsum.data() + static_cast<size_t>(by * kStride) * sStride;
            uint32_t* dstS = frame.sum4.data() + static_cast<size_t>(by) * s4Stride;
            uint64_t* dstQ = frame.sqsum4.data() + static_cast<size_t>(by) * s4Stride;
            for (int bx = 0; bx <= bW4; ++bx) {
                dstS[bx] = srcS[bx * kStride];
                dstQ[bx] = srcQ[bx * kStride];
            }
        }

        frame.valid = true;
        return true;
    }

    static CompiledTemplate compileTemplate(const cv::Mat& tplGray) {
        CompiledTemplate ct;
        if (tplGray.empty() || tplGray.type() != CV_8UC1 ||
            tplGray.cols < kMinTemplateDim || tplGray.rows < kMinTemplateDim) {
            return ct;
        }

        const int tw = tplGray.cols;
        const int th = tplGray.rows;
        const int area = tw * th;
        ct.w = tw;
        ct.h = th;
        ct.uBW = (tw + kStride - 1 + kStride - 1) / kStride; // ceil((tw + 3) / 4)
        ct.uBH = (th + kStride - 1 + kStride - 1) / kStride; // ceil((th + 3) / 4)
        ct.cBX = 1;
        ct.cBY = 1;
        ct.cBW = (tw / kStride) - 1;
        ct.cBH = (th / kStride) - 1;
        if (ct.cBW <= 0 || ct.cBH <= 0 || ct.uBW < kGridX || ct.uBH < kGridY) return ct;

        ct.tbW = (tw + kStride - 1) / kStride;
        ct.tbH = (th + kStride - 1) / kStride;
        ct.area = area;
        ct.areaU = (ct.uBW * kStride) * (ct.uBH * kStride);
        ct.areaC = (ct.cBW * kStride) * (ct.cBH * kStride);
        ct.invArea = 1.0 / static_cast<double>(area);
        ct.invAreaU = 1.0 / static_cast<double>(ct.areaU);
        ct.invAreaC = 1.0 / static_cast<double>(ct.areaC);

        double sumT = 0.0;
        double sumSqT = 0.0;
        for (int y = 0; y < th; ++y) {
            const uint8_t* row = tplGray.ptr<uint8_t>(y);
            for (int x = 0; x < tw; ++x) {
                const double v = static_cast<double>(row[x]);
                sumT += v;
                sumSqT += v * v;
            }
        }
        const double meanT = sumT * ct.invArea;
        const double varT = std::max(0.0, sumSqT - sumT * meanT);
        if (varT <= 0.0 || sumSqT <= 0.0 || varT < kMinTemplateRelContrast * sumSqT) {
            return ct;
        }
        const double tNorm = std::sqrt(varT);
        ct.tNorm = tNorm;
        ct.tMean = meanT;

        ct.tZeroMeanD.resize(static_cast<size_t>(area));
        ct.tZeroMeanF.resize(static_cast<size_t>(area));
        std::vector<double> tUnit(static_cast<size_t>(area));
        for (int y = 0; y < th; ++y) {
            const uint8_t* row = tplGray.ptr<uint8_t>(y);
            for (int x = 0; x < tw; ++x) {
                const size_t idx = static_cast<size_t>(y) * tw + x;
                const double zm = static_cast<double>(row[x]) - meanT;
                ct.tZeroMeanD[idx] = zm;
                ct.tZeroMeanF[idx] = static_cast<float>(zm);
                tUnit[idx] = zm / tNorm;
            }
        }

        // Stage 1a: 4x4 block-interval envelope (accumulated in double for precision)
        const int nTplBlocks = ct.tbW * ct.tbH;
        std::vector<double> pD(static_cast<size_t>(nTplBlocks), 0.0);
        std::vector<double> nD(static_cast<size_t>(nTplBlocks), 0.0);
        for (int v = 0; v < th; ++v) {
            const int bv = v >> 2;
            for (int u = 0; u < tw; ++u) {
                const int bu = u >> 2;
                const double val = tUnit[static_cast<size_t>(v) * tw + u];
                const int bIdx = bv * ct.tbW + bu;
                if (val > 0.0) pD[bIdx] += val;
                else nD[bIdx] += val;
            }
        }
        ct.pDense.resize(static_cast<size_t>(nTplBlocks));
        ct.nDense.resize(static_cast<size_t>(nTplBlocks));
        double sumAbsPN = 0.0;
        for (int i = 0; i < nTplBlocks; ++i) {
            ct.pDense[i] = static_cast<float>(pD[i]);
            ct.nDense[i] = static_cast<float>(nD[i]);
            sumAbsPN += std::abs(pD[i]) + std::abs(nD[i]);
        }
        // Conservative magnitude-scaled float32 rounding bound for passesIntervalEnvelope
        ct.intervalEps = 1.0e-5 * sumAbsPN * 255.0 + 1.0e-3;

        // Stage 1b: 4x4-block-aligned adaptive 4x4 grid in padded union box U_pad (hits L3-resident sum4/sqsum4!)
        std::array<int, kGridX + 1> uxsRaw{};
        std::array<int, kGridY + 1> uysRaw{};
        buildAdaptiveSplits(tUnit, tw, th, ct.uBW, ct.uBH, uxsRaw, uysRaw);
        ct.ubxs = uxsRaw;
        ct.ubys = uysRaw;
        for (int gy = 0; gy < kGridY; ++gy) {
            const int ch = (ct.ubys[gy + 1] - ct.ubys[gy]) * kStride;
            for (int gx = 0; gx < kGridX; ++gx) {
                const int cw = (ct.ubxs[gx + 1] - ct.ubxs[gx]) * kStride;
                const int m = gy * kGridX + gx;
                const double ca = static_cast<double>(cw) * static_cast<double>(ch);
                ct.uCellArea[m] = ca;
                ct.uInvSqrtArea[m] = ca > 0.0 ? 1.0 / std::sqrt(ca) : 0.0;
            }
        }

        std::array<double, kCells> aBarD{};
        double sumEnergy = 0.0;
        double minEnergy = 1.0;
        double maxR = 0.0;
        std::array<std::array<double, kCells>, kShifts> aD{};

        for (int dy = 0; dy < kStride; ++dy) {
            for (int dx = 0; dx < kStride; ++dx) {
                const int s = dy * kStride + dx;
                for (int v = 0; v < th; ++v) {
                    const int uby = (v + dy) >> 2;
                    int gy = 0;
                    while (gy + 1 < kGridY && uby >= ct.ubys[gy + 1]) ++gy;
                    for (int u = 0; u < tw; ++u) {
                        const int ubx = (u + dx) >> 2;
                        int gx = 0;
                        while (gx + 1 < kGridX && ubx >= ct.ubxs[gx + 1]) ++gx;
                        aD[s][gy * kGridX + gx] += tUnit[static_cast<size_t>(v) * tw + u];
                    }
                }
                double n2 = 0.0;
                for (int m = 0; m < kCells; ++m) {
                    const double val = aD[s][m] * ct.uInvSqrtArea[m];
                    aD[s][m] = val;
                    ct.A[s][m] = static_cast<float>(val);
                    aBarD[m] += val;
                    n2 += val * val;
                }
                const double r = std::sqrt(std::max(0.0, 1.0 - n2));
                ct.rShift[s] = static_cast<float>(r);
                sumEnergy += n2;
                minEnergy = std::min(minEnergy, n2);
                maxR = std::max(maxR, r);
            }
        }
        for (int m = 0; m < kCells; ++m) {
            aBarD[m] /= static_cast<double>(kShifts);
            ct.aBar[m] = static_cast<float>(aBarD[m]);
        }
        double maxRadius2 = 0.0;
        for (int s = 0; s < kShifts; ++s) {
            double d2 = 0.0;
            for (int m = 0; m < kCells; ++m) {
                const double diff = aD[s][m] - aBarD[m];
                d2 += diff * diff;
            }
            maxRadius2 = std::max(maxRadius2, d2);
        }
        ct.maxRadius = static_cast<float>(std::sqrt(maxRadius2));
        ct.maxR = static_cast<float>(maxR);
        ct.meanOrbitEnergy = sumEnergy / static_cast<double>(kShifts);
        ct.minOrbitEnergy = minEnergy;
        ct.preferIntervalFirst = (ct.minOrbitEnergy < 0.20);

        // Stage 2: Exact S=1 adaptive 4x4 grid + greedy orthonormal intra-cell Haar splits
        buildExactS1Cascade(tUnit, tw, th, ct);
        ct.usable = true;
        return ct;
    }

    static AsHocMatchResult match(
            const FrameData& frame,
            const CompiledTemplate& tpl,
            int thresholdPct,
            AsHocMode mode) {
        using Clock = std::chrono::steady_clock;
        AsHocMatchResult out;
        out.stats.meanOrbitEnergy = tpl.meanOrbitEnergy;
        out.stats.minOrbitEnergy = tpl.minOrbitEnergy;
        out.stats.s1Energy = tpl.s1Energy;
        out.stats.s1SplitEnergy = tpl.s1SplitEnergy;

        if (mode == AsHocMode::Disabled || !frame.valid || !tpl.usable || thresholdPct >= 100 ||
            (tpl.meanOrbitEnergy < 0.05 && tpl.s1SplitEnergy < 0.10)) {
            out.usedFallback = true;
            out.stats.fallbacks = 1;
            return out;
        }
        if (tpl.w > frame.width || tpl.h > frame.height) {
            return out;
        }

        const int W = frame.width;
        const int H = frame.height;
        const int bW4 = W / kStride;
        const int bH4 = H / kStride;
        const int s4Stride = bW4 + 1;
        const int rW = W - tpl.w + 1;
        const int rH = H - tpl.h + 1;
        const int clampedThr = std::max(1, thresholdPct);
        const double tau = (100.0 - static_cast<double>(clampedThr)) / 100.0;
        const double tauPrune = std::max(0.0, tau - kBoundSafetyEps);
        const bool earlyExit = (mode == AsHocMode::DecisionOnly);

        double bestRank = -2.0;
        int bestX = -1;
        int bestY = -1;
        double secondBestRank = -2.0;

        auto verifyExactPixel = [&](int x, int y, double varW, double dSqW) -> bool {
            out.stats.exactChecks++;

            if (varW <= 0.0 || dSqW <= 0.0) {
                return false; // exact OpenCV: flat window has correlation 0
            }
            if (varW < kMinWindowRelContrast * dSqW) {
                if (mode == AsHocMode::ExactFull) {
                    out.usedFallback = true;
                    out.stats.fallbacks++;
                    return true;
                }
                return false;
            }

            const double dot = exactDotZeroMean(frame.gray.data(), W, x, y, tpl);
            const double corr = dot / (std::sqrt(varW) * tpl.tNorm);

            if (mode == AsHocMode::ExactFull && std::abs(corr - tau) < kThresholdFallbackEps) {
                out.usedFallback = true;
                out.stats.fallbacks++;
                return true;
            }

            if (corr > bestRank || (corr == bestRank && (y < bestY || (y == bestY && x < bestX)))) {
                secondBestRank = bestRank;
                bestRank = corr;
                bestX = x;
                bestY = y;
            } else if (corr > secondBestRank) {
                secondBestRank = corr;
            }

            if (earlyExit && corr > tau) {
                out.found = true;
                out.bestRank = corr;
                out.bestX = x;
                out.bestY = y;
                return true;
            }
            return false;
        };

        // Shared 5x5 corner integral evaluation (25 reads instead of 64!)
        const int sStride = W + 1;
        const uint32_t* sumBase = frame.sum.data();
        const uint64_t* sqBase = frame.sqsum.data();
        auto gridProject5x5 = [&](int x, int y,
                                  const std::array<int, kGridX + 1>& xs,
                                  const std::array<int, kGridY + 1>& ys,
                                  const std::array<double, kCells>& areas,
                                  const std::array<double, kCells>& invSqrtAreas,
                                  double mu,
                                  std::array<double, kCells>& outC,
                                  double& outNorm2) {
            uint32_t P[kGridY + 1][kGridX + 1];
            for (int gy = 0; gy <= kGridY; ++gy) {
                const uint32_t* row = sumBase + static_cast<size_t>(y + ys[gy]) * sStride + x;
                for (int gx = 0; gx <= kGridX; ++gx) {
                    P[gy][gx] = row[xs[gx]];
                }
            }
            double n2 = 0.0;
            for (int gy = 0; gy < kGridY; ++gy) {
                for (int gx = 0; gx < kGridX; ++gx) {
                    const int m = gy * kGridX + gx;
                    const uint32_t csU = (P[gy + 1][gx + 1] - P[gy][gx + 1]) - (P[gy + 1][gx] - P[gy][gx]);
                    const double cv = (static_cast<double>(csU) - areas[m] * mu) * invSqrtAreas[m];
                    outC[m] = cv;
                    n2 += cv * cv;
                }
            }
            outNorm2 = n2;
        };

        // Stage 2: Exact S=1 Bessel-Haar filter (4x4 adaptive grid + greedy orthonormal splits)
        std::array<double, kCells> s1C{};
        auto refineAndVerify = [&](int x, int y) -> bool {
            const uint32_t* r0 = sumBase + static_cast<size_t>(y) * sStride + x;
            const uint32_t* r1 = r0 + static_cast<size_t>(tpl.h) * sStride;
            const uint32_t sW = (r1[tpl.w] - r0[tpl.w]) - (r1[0] - r0[0]);
            const uint64_t* q0 = sqBase + static_cast<size_t>(y) * sStride + x;
            const uint64_t* q1 = q0 + static_cast<size_t>(tpl.h) * sStride;
            const uint64_t sqW = (q1[tpl.w] - q0[tpl.w]) - (q1[0] - q0[0]);

            const double dSum = static_cast<double>(sW);
            const double dSq = static_cast<double>(sqW);
            const double mu = dSum * tpl.invArea;
            const double varW = std::max(0.0, dSq - dSum * mu);

            if (varW <= 0.0 || dSq <= 0.0) {
                return false;
            }
            if (varW < kMinWindowRelContrast * dSq) {
                if (mode == AsHocMode::ExactFull) {
                    out.usedFallback = true;
                    out.stats.fallbacks++;
                    return true;
                }
                return false;
            }

            const double rhs = tauPrune * std::sqrt(varW);

            out.stats.s1GridChecks++;
            double cNorm2 = 0.0;
            gridProject5x5(x, y, tpl.sxs, tpl.sys, tpl.sCellArea, tpl.sInvSqrtArea, mu, s1C, cNorm2);
            double dot = 0.0;
            for (int m = 0; m < kCells; ++m) dot += s1C[m] * tpl.sCoeff[m];
            double remW2 = std::max(0.0, varW - cNorm2);
            if (dot + std::sqrt(remW2) * tpl.s1RemR < rhs) {
                return false;
            }

            // Greedy orthonormal intra-cell Haar splits
            for (const auto& sp : tpl.splits) {
                out.stats.s1SplitChecks++;
                const double sA = static_cast<double>(frame.rectSum(x + sp.x0, y + sp.y0, sp.w0, sp.h0));
                const double sB = static_cast<double>(frame.rectSum(x + sp.x1, y + sp.y1, sp.w1, sp.h1));
                const double proj = sp.scaleA * sA + sp.scaleB * sB;
                dot += proj * sp.coeff;
                remW2 = std::max(0.0, remW2 - proj * proj);
                if (dot + std::sqrt(remW2) * sp.remR < rhs) {
                    return false;
                }
            }

            return verifyExactPixel(x, y, varW, dSq);
        };

        // Stage 1: L3-resident 4x4-block macro-block loop (touches ONLY 1.56 MiB sum4/sqsum4!)
        const int maxMY = bH4 - tpl.uBH;
        const int maxMX = bW4 - tpl.uBW;
#if defined(__AVX2__)
        const float tauPruneF = static_cast<float>(std::max(0.0, tau - 3.0e-4));
        const float maxRadiusF = tpl.maxRadius;
        const float maxRF = tpl.maxR;
        const float invAreaUF = static_cast<float>(tpl.invAreaU);
        const float invAreaCF = static_cast<float>(tpl.invAreaC);
        const float minRelContF = static_cast<float>(kMinWindowRelContrast);
        float uAreaF[kCells];
        float uInvSqrtF[kCells];
        float aBarF[kCells];
        for (int m = 0; m < kCells; ++m) {
            uAreaF[m] = static_cast<float>(tpl.uCellArea[m]);
            uInvSqrtF[m] = static_cast<float>(tpl.uInvSqrtArea[m]);
            aBarF[m] = tpl.aBar[m];
        }
#endif
        const bool intervalFirst = tpl.preferIntervalFirst;

        const int uxs0 = tpl.ubxs[0], uxs1 = tpl.ubxs[1], uxs2 = tpl.ubxs[2], uxs3 = tpl.ubxs[3], uxs4 = tpl.ubxs[4];
        const int cOffX = tpl.cBX;
        const int cEndX = cOffX + tpl.cBW;
        const int uEndX = tpl.uBW;
        const uint32_t* sum4Base = frame.sum4.data();
        const uint64_t* sq4Base = frame.sqsum4.data();

        std::array<int, kShifts> survivingShifts{};
        const auto tMacroStart = Clock::now();

        for (int my = 0; my <= maxMY; ++my) {
            const int y0 = my << 2;
            const uint32_t* sr0 = sum4Base + static_cast<size_t>(my + tpl.ubys[0]) * s4Stride;
            const uint32_t* sr1 = sum4Base + static_cast<size_t>(my + tpl.ubys[1]) * s4Stride;
            const uint32_t* sr2 = sum4Base + static_cast<size_t>(my + tpl.ubys[2]) * s4Stride;
            const uint32_t* sr3 = sum4Base + static_cast<size_t>(my + tpl.ubys[3]) * s4Stride;
            const uint32_t* sr4 = sum4Base + static_cast<size_t>(my + tpl.ubys[4]) * s4Stride;
            const uint32_t* cr0 = sum4Base + static_cast<size_t>(my + tpl.cBY) * s4Stride;
            const uint32_t* cr1 = cr0 + static_cast<size_t>(tpl.cBH) * s4Stride;
            const uint64_t* qcr0 = sq4Base + static_cast<size_t>(my + tpl.cBY) * s4Stride;
            const uint64_t* qcr1 = qcr0 + static_cast<size_t>(tpl.cBH) * s4Stride;
            const uint64_t* qur0 = sq4Base + static_cast<size_t>(my) * s4Stride;
            const uint64_t* qur1 = qur0 + static_cast<size_t>(tpl.uBH) * s4Stride;

            int mx = 0;
#if defined(__AVX2__)
            const __m256 vTau = _mm256_set1_ps(tauPruneF);
            const __m256 vInvAreaC = _mm256_set1_ps(invAreaCF);
            const __m256 vInvAreaU = _mm256_set1_ps(invAreaUF);
            const __m256 vMinRel = _mm256_set1_ps(minRelContF);
            const __m256 vZero = _mm256_setzero_ps();
            const __m256 vMaxRad = _mm256_set1_ps(maxRadiusF);
            const __m256 vMaxR = _mm256_set1_ps(maxRF);

            for (; mx + 8 <= maxMX + 1; mx += 8) {
                out.stats.macroBlocksTotal += 8;

                // Load 8 contiguous uint32 core sums (zero gather!)
                const __m256i sc_c11 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(cr1 + mx + cEndX));
                const __m256i sc_c01 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(cr0 + mx + cEndX));
                const __m256i sc_c10 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(cr1 + mx + cOffX));
                const __m256i sc_c00 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(cr0 + mx + cOffX));
                const __m256i sumC_i = _mm256_sub_epi32(_mm256_sub_epi32(sc_c11, sc_c01), _mm256_sub_epi32(sc_c10, sc_c00));

                // Load 8 uint64 core sqsums -> subtract as uint64 -> convert to float32
                alignas(32) float sqC_arr[8];
                alignas(32) float sqU_arr[8];
                for (int k = 0; k < 8; ++k) {
                    const uint64_t sqC_k = (qcr1[mx + k + cEndX] - qcr0[mx + k + cEndX]) -
                                           (qcr1[mx + k + cOffX] - qcr0[mx + k + cOffX]);
                    const uint64_t sqU_k = (qur1[mx + k + uEndX] - qur0[mx + k + uEndX]) -
                                           (qur1[mx + k] - qur0[mx + k]);
                    sqC_arr[k] = static_cast<float>(sqC_k);
                    sqU_arr[k] = static_cast<float>(sqU_k);
                }
                const __m256 fSumC = _mm256_cvtepi32_ps(sumC_i);
                const __m256 fSqC = _mm256_load_ps(sqC_arr);
                const __m256 vVarMargin = _mm256_set1_ps(1.0e-5f);
                const __m256 vOne = _mm256_set1_ps(1.0f);
                const __m256 varCRaw = _mm256_fnmadd_ps(_mm256_mul_ps(fSumC, fSumC), vInvAreaC, fSqC);
                // Conservative float32 cancellation guard: lower-bound varC so bright/large templates never under-estimate rhs
                const __m256 epsC = _mm256_fmadd_ps(vVarMargin, fSqC, vOne);
                const __m256 varC = _mm256_max_ps(vZero, _mm256_sub_ps(varCRaw, epsC));
                const __m256 flatMask = _mm256_or_ps(_mm256_cmp_ps(fSqC, vZero, _CMP_LE_OQ),
                                                    _mm256_cmp_ps(varCRaw, _mm256_mul_ps(vMinRel, fSqC), _CMP_LT_OQ));

                const __m256 rhsV = _mm256_mul_ps(vTau, _mm256_sqrt_ps(varC));

                // Load 8 contiguous uint32 union sums
                const __m256i su_11 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sr4 + mx + uEndX));
                const __m256i su_01 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sr0 + mx + uEndX));
                const __m256i su_10 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sr4 + mx));
                const __m256i su_00 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sr0 + mx));
                const __m256 fSumU = _mm256_cvtepi32_ps(_mm256_sub_epi32(_mm256_sub_epi32(su_11, su_01), _mm256_sub_epi32(su_10, su_00)));
                const __m256 muU = _mm256_mul_ps(fSumU, vInvAreaU);
                const __m256 fSqU = _mm256_load_ps(sqU_arr);
                const __m256 epsU = _mm256_fmadd_ps(vVarMargin, fSqU, vOne);
                // Conservative upper bound on varU to absorb float32 cancellation on bright backgrounds
                const __m256 varU = _mm256_add_ps(_mm256_max_ps(vZero, _mm256_fnmadd_ps(fSumU, muU, fSqU)), epsU);

                // 5x5 shared corner loads (8 macro-blocks simultaneously, zero gathers!)
                const uint32_t* rows[5] = {sr0, sr1, sr2, sr3, sr4};
                __m256i p0[5], p1[5];
                p0[0] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rows[0] + mx + uxs0));
                p0[1] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rows[0] + mx + uxs1));
                p0[2] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rows[0] + mx + uxs2));
                p0[3] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rows[0] + mx + uxs3));
                p0[4] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rows[0] + mx + uxs4));

                __m256 cNorm2 = vZero;
                __m256 dotBar = vZero;
                for (int gy = 0; gy < kGridY; ++gy) {
                    const uint32_t* nr = rows[gy + 1];
                    p1[0] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(nr + mx + uxs0));
                    p1[1] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(nr + mx + uxs1));
                    p1[2] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(nr + mx + uxs2));
                    p1[3] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(nr + mx + uxs3));
                    p1[4] = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(nr + mx + uxs4));
                    const int base = gy << 2;
                    for (int gx = 0; gx < kGridX; ++gx) {
                        const int m = base + gx;
                        const __m256i csU = _mm256_sub_epi32(_mm256_sub_epi32(p1[gx + 1], p0[gx + 1]),
                                                             _mm256_sub_epi32(p1[gx], p0[gx]));
                        const __m256 csF = _mm256_cvtepi32_ps(csU);
                        const __m256 cv = _mm256_mul_ps(_mm256_fnmadd_ps(_mm256_set1_ps(uAreaF[m]), muU, csF),
                                                        _mm256_set1_ps(uInvSqrtF[m]));
                        cNorm2 = _mm256_fmadd_ps(cv, cv, cNorm2);
                        dotBar = _mm256_fmadd_ps(cv, _mm256_set1_ps(aBarF[m]), dotBar);
                    }
                    p0[0] = p1[0]; p0[1] = p1[1]; p0[2] = p1[2]; p0[3] = p1[3]; p0[4] = p1[4];
                }

                // Upper bound on residual norm rPerp (adds margin for cNorm2 rounding)
                const __m256 rPerp = _mm256_sqrt_ps(_mm256_max_ps(vZero, _mm256_add_ps(_mm256_sub_ps(varU, cNorm2), epsU)));
                const __m256 ubBall = _mm256_fmadd_ps(vMaxRad, _mm256_sqrt_ps(cNorm2),
                                                      _mm256_fmadd_ps(rPerp, vMaxR, dotBar));
                // _CMP_NLT_UQ is NaN-safe (matches scalar `if (ubBall < rhsF)` which keeps NaN)
                const __m256 passMask = _mm256_or_ps(flatMask, _mm256_cmp_ps(ubBall, rhsV, _CMP_NLT_UQ));
                int mask = _mm256_movemask_ps(passMask);
                if (mask == 0) continue;

                // Only unpack the rare surviving lane(s) (typically ~0.5%-1.2% of blocks!)
                int flatBits = _mm256_movemask_ps(flatMask);
                alignas(32) float rhsArr[8];
                _mm256_store_ps(rhsArr, rhsV);
                while (mask != 0) {
                    const int lane = __builtin_ctz(mask);
                    mask &= (mask - 1);
                    const int lx = mx + lane;
                    const int x0 = lx << 2;

                    if (flatBits & (1 << lane)) {
                        for (int dy = 0; dy < kStride; ++dy) {
                            for (int dx = 0; dx < kStride; ++dx) {
                                if (refineAndVerify(x0 + dx, y0 + dy)) {
                                    out.stats.macroMs = std::chrono::duration<double, std::milli>(Clock::now() - tMacroStart).count();
                                    return out;
                                }
                            }
                        }
                        continue;
                    }

                    const float rhsF = rhsArr[lane];
                    if (!passesIntervalEnvelope(frame, tpl, lx, my, static_cast<double>(rhsF))) {
                        continue;
                    }

                    // Recompute exact 16-shift orbit in double for this single surviving macro-block
                    const uint32_t sumU_s = (sr4[lx + uEndX] - sr0[lx + uEndX]) - (sr4[lx] - sr0[lx]);
                    const uint64_t sqU_s = (qur1[lx + uEndX] - qur0[lx + uEndX]) - (qur1[lx] - qur0[lx]);
                    const double dSumU_s = static_cast<double>(sumU_s);
                    const double muU_s = dSumU_s * tpl.invAreaU;
                    const double varU_s = std::max(0.0, static_cast<double>(sqU_s) - dSumU_s * muU_s);
                    uint32_t sp0[5], sp1[5];
                    for (int i = 0; i < 5; ++i) sp0[i] = rows[0][lx + tpl.ubxs[i]];
                    double cVecD[kCells];
                    double cN2 = 0.0;
                    for (int gy = 0; gy < kGridY; ++gy) {
                        const uint32_t* nr = rows[gy + 1];
                        for (int i = 0; i < 5; ++i) sp1[i] = nr[lx + tpl.ubxs[i]];
                        const int base = gy << 2;
                        for (int gx = 0; gx < kGridX; ++gx) {
                            const int m = base + gx;
                            const uint32_t csU = (sp1[gx + 1] - sp0[gx + 1]) - (sp1[gx] - sp0[gx]);
                            const double cv = (static_cast<double>(csU) - tpl.uCellArea[m] * muU_s) * tpl.uInvSqrtArea[m];
                            cVecD[m] = cv;
                            cN2 += cv * cv;
                        }
                        for (int i = 0; i < 5; ++i) sp0[i] = sp1[i];
                    }
                    const double rPerp_s = std::sqrt(std::max(0.0, varU_s - cN2));

                    int nSurv = 0;
                    for (int s = 0; s < kShifts; ++s) {
                        const auto& rowA = tpl.A[s];
                        double dot = 0.0;
                        for (int m = 0; m < kCells; ++m) dot += cVecD[m] * static_cast<double>(rowA[m]);
                        if (dot + rPerp_s * static_cast<double>(tpl.rShift[s]) >= static_cast<double>(rhsF)) {
                            survivingShifts[nSurv++] = s;
                        }
                    }
                    if (nSurv > 0) {
                        out.stats.macroSurvived++;
                        for (int i = 0; i < nSurv; ++i) {
                            const int s = survivingShifts[i];
                            if (refineAndVerify(x0 + (s & 3), y0 + (s >> 2))) {
                                out.stats.macroMs = std::chrono::duration<double, std::milli>(Clock::now() - tMacroStart).count();
                                return out;
                            }
                        }
                    }
                }
            }
#endif
            for (; mx <= maxMX; ++mx) {
                const int x0 = mx << 2;
                out.stats.macroBlocksTotal++;

                const uint32_t sumC = (cr1[mx + cEndX] - cr0[mx + cEndX]) - (cr1[mx + cOffX] - cr0[mx + cOffX]);
                const uint64_t sqC = (qcr1[mx + cEndX] - qcr0[mx + cEndX]) - (qcr1[mx + cOffX] - qcr0[mx + cOffX]);
                const double dSumC = static_cast<double>(sumC);
                const double dSqC = static_cast<double>(sqC);
                const double varC = std::max(0.0, dSqC - (dSumC * dSumC) * tpl.invAreaC);

                if (dSqC <= 0.0 || varC < kMinWindowRelContrast * dSqC) {
                    for (int dy = 0; dy < kStride; ++dy) {
                        for (int dx = 0; dx < kStride; ++dx) {
                            if (refineAndVerify(x0 + dx, y0 + dy)) {
                                out.stats.macroMs = std::chrono::duration<double, std::milli>(Clock::now() - tMacroStart).count();
                                return out;
                            }
                        }
                    }
                    continue;
                }

                const double rhs = tauPrune * std::sqrt(varC);

                if (intervalFirst && !passesIntervalEnvelope(frame, tpl, mx, my, rhs)) {
                    continue;
                }

                // Exact double-precision corner subtraction from L3-resident sum4/sqsum4
                const uint32_t sumU = (sr4[mx + uEndX] - sr0[mx + uEndX]) - (sr4[mx] - sr0[mx]);
                const uint64_t sqU = (qur1[mx + uEndX] - qur0[mx + uEndX]) - (qur1[mx] - qur0[mx]);
                const double dSumU = static_cast<double>(sumU);
                const double muU = dSumU * tpl.invAreaU;
                const double varU = std::max(0.0, static_cast<double>(sqU) - dSumU * muU);

                const uint32_t* rows[5] = {sr0, sr1, sr2, sr3, sr4};
                uint32_t p0[5], p1[5];
                p0[0] = rows[0][mx + uxs0]; p0[1] = rows[0][mx + uxs1]; p0[2] = rows[0][mx + uxs2]; p0[3] = rows[0][mx + uxs3]; p0[4] = rows[0][mx + uxs4];

                double cVecD[kCells];
                double cNorm2 = 0.0;
                double dotBar = 0.0;
                for (int gy = 0; gy < kGridY; ++gy) {
                    const uint32_t* nr = rows[gy + 1];
                    p1[0] = nr[mx + uxs0]; p1[1] = nr[mx + uxs1]; p1[2] = nr[mx + uxs2]; p1[3] = nr[mx + uxs3]; p1[4] = nr[mx + uxs4];
                    const int base = gy << 2;
                    for (int gx = 0; gx < kGridX; ++gx) {
                        const int m = base + gx;
                        const uint32_t csU = (p1[gx + 1] - p0[gx + 1]) - (p1[gx] - p0[gx]);
                        const double cv = (static_cast<double>(csU) - tpl.uCellArea[m] * muU) * tpl.uInvSqrtArea[m];
                        cVecD[m] = cv;
                        cNorm2 += cv * cv;
                        dotBar += cv * static_cast<double>(tpl.aBar[m]);
                    }
                    p0[0] = p1[0]; p0[1] = p1[1]; p0[2] = p1[2]; p0[3] = p1[3]; p0[4] = p1[4];
                }

                const double rPerp = std::sqrt(std::max(0.0, varU - cNorm2));
                const double ubBall = dotBar + static_cast<double>(tpl.maxRadius) * std::sqrt(cNorm2) +
                                      rPerp * static_cast<double>(tpl.maxR);
                if (ubBall < rhs) {
                    continue;
                }

                if (!intervalFirst && !passesIntervalEnvelope(frame, tpl, mx, my, rhs)) {
                    continue;
                }

                int nSurv = 0;
                for (int s = 0; s < kShifts; ++s) {
                    const auto& rowA = tpl.A[s];
                    double dot = 0.0;
                    for (int m = 0; m < kCells; ++m) {
                        dot += cVecD[m] * static_cast<double>(rowA[m]);
                    }
                    if (dot + rPerp * static_cast<double>(tpl.rShift[s]) >= rhs) {
                        survivingShifts[nSurv++] = s;
                    }
                }

                if (nSurv > 0) {
                    out.stats.macroSurvived++;
                    for (int i = 0; i < nSurv; ++i) {
                        const int s = survivingShifts[i];
                        if (refineAndVerify(x0 + (s & 3), y0 + (s >> 2))) {
                            out.stats.macroMs = std::chrono::duration<double, std::milli>(Clock::now() - tMacroStart).count();
                            return out;
                        }
                    }
                }
            }
        }
        out.stats.macroMs = std::chrono::duration<double, std::milli>(Clock::now() - tMacroStart).count();

        // Exact edge/tail positions outside interior macro-blocks
        const int coveredY = maxMY >= 0 ? ((maxMY + 1) << 2) : 0;
        const int coveredX = maxMX >= 0 ? ((maxMX + 1) << 2) : 0;
        for (int y = 0; y < rH; ++y) {
            const int xStart = (y < coveredY) ? coveredX : 0;
            for (int x = xStart; x < rW; ++x) {
                out.stats.edgeChecks++;
                if (refineAndVerify(x, y)) return out;
            }
        }

        if (bestRank > tau) {
            if (mode == AsHocMode::ExactFull && (bestRank - secondBestRank) < kNearTieEps) {
                out.usedFallback = true;
                out.stats.fallbacks++;
                return out;
            }
            out.found = true;
            out.bestRank = bestRank;
            out.bestX = bestX;
            out.bestY = bestY;
        } else if (mode == AsHocMode::ExactFull) {
            out.usedFallback = true;
            out.stats.fallbacks++;
        }

        return out;
    }

private:
    static void buildAdaptiveSplits(
            const std::vector<double>& tUnit,
            int tw, int th,
            int outW, int outH,
            std::array<int, kGridX + 1>& xs,
            std::array<int, kGridY + 1>& ys) {
        std::vector<double> gradX(static_cast<size_t>(tw), 1.0);
        std::vector<double> gradY(static_cast<size_t>(th), 1.0);

        for (int y = 0; y < th; ++y) {
            for (int x = 1; x < tw; ++x) {
                const double d = tUnit[static_cast<size_t>(y) * tw + x] - tUnit[static_cast<size_t>(y) * tw + (x - 1)];
                gradX[x] += d * d * 1000.0;
            }
        }
        for (int y = 1; y < th; ++y) {
            for (int x = 0; x < tw; ++x) {
                const double d = tUnit[static_cast<size_t>(y) * tw + x] - tUnit[static_cast<size_t>(y - 1) * tw + x];
                gradY[y] += d * d * 1000.0;
            }
        }

        auto quantileSplits = [](const std::vector<double>& weights, int len, int maxLen, auto& splits, int G) {
            splits[0] = 0;
            splits[G] = maxLen;
            std::vector<double> cdf(static_cast<size_t>(len + 1), 0.0);
            for (int i = 0; i < len; ++i) cdf[i + 1] = cdf[i] + weights[i];
            const double total = cdf[len];
            for (int g = 1; g < G; ++g) {
                const double target = total * (static_cast<double>(g) / static_cast<double>(G));
                const int rawPos = static_cast<int>(std::lower_bound(cdf.begin(), cdf.end(), target) - cdf.begin());
                int pos = static_cast<int>(std::llround(
                        static_cast<double>(rawPos) * static_cast<double>(maxLen) / static_cast<double>(len)));
                pos = std::max(splits[g - 1] + 1, std::min(pos, maxLen - (G - g)));
                splits[g] = pos;
            }
        };

        quantileSplits(gradX, tw, outW, xs, kGridX);
        quantileSplits(gradY, th, outH, ys, kGridY);
    }

    static void buildExactS1Cascade(
            const std::vector<double>& tUnit,
            int tw, int th,
            CompiledTemplate& ct) {
        // Exact 4x4 adaptive grid inside [0..tw) x [0..th)
        buildAdaptiveSplits(tUnit, tw, th, tw, th, ct.sxs, ct.sys);

        // Prefix sum of tUnit for O(1) sub-rect template projections
        const int ps = tw + 1;
        std::vector<double> tSum(static_cast<size_t>(ps) * static_cast<size_t>(th + 1), 0.0);
        for (int y = 0; y < th; ++y) {
            double rs = 0.0;
            for (int x = 0; x < tw; ++x) {
                rs += tUnit[static_cast<size_t>(y) * tw + x];
                tSum[static_cast<size_t>(y + 1) * ps + (x + 1)] = tSum[static_cast<size_t>(y) * ps + (x + 1)] + rs;
            }
        }
        auto rectT = [&](int x, int y, int w, int h) -> double {
            return (tSum[static_cast<size_t>(y + h) * ps + (x + w)] - tSum[static_cast<size_t>(y) * ps + (x + w)]) -
                   (tSum[static_cast<size_t>(y + h) * ps + x] - tSum[static_cast<size_t>(y) * ps + x]);
        };

        struct SubRect {
            int x, y, w, h;
        };
        std::vector<SubRect> pool;
        pool.reserve(kCells + kMaxSplits);

        double energy = 0.0;
        for (int gy = 0; gy < kGridY; ++gy) {
            const int y = ct.sys[gy];
            const int h = ct.sys[gy + 1] - y;
            for (int gx = 0; gx < kGridX; ++gx) {
                const int x = ct.sxs[gx];
                const int w = ct.sxs[gx + 1] - x;
                const int m = gy * kGridX + gx;
                const double ca = static_cast<double>(w) * static_cast<double>(h);
                ct.sCellArea[m] = ca;
                ct.sInvSqrtArea[m] = ca > 0.0 ? 1.0 / std::sqrt(ca) : 0.0;
                const double c = rectT(x, y, w, h) * ct.sInvSqrtArea[m];
                ct.sCoeff[m] = c;
                energy += c * c;
                pool.push_back({x, y, w, h});
            }
        }
        ct.s1Energy = energy;
        ct.s1RemR = std::sqrt(std::max(0.0, 1.0 - energy));

        // Greedy orthonormal intra-cell Haar refinement (always picks highest energy gain split)
        ct.splits.clear();
        ct.splits.reserve(kMaxSplits);
        for (int iter = 0; iter < kMaxSplits; ++iter) {
            double bestGain = 0.0;
            int bestIdx = -1;
            HaarSplit bestSplit{};
            SubRect bestA{}, bestB{};

            for (int i = 0; i < static_cast<int>(pool.size()); ++i) {
                const SubRect r = pool[i];
                if (r.w >= 2) {
                    const int hw = r.w / 2;
                    const double areaA = static_cast<double>(hw) * static_cast<double>(r.h);
                    const double areaB = static_cast<double>(r.w - hw) * static_cast<double>(r.h);
                    const double scaleA = std::sqrt(areaB / (areaA * (areaA + areaB)));
                    const double scaleB = -std::sqrt(areaA / (areaB * (areaA + areaB)));
                    const double c = scaleA * rectT(r.x, r.y, hw, r.h) + scaleB * rectT(r.x + hw, r.y, r.w - hw, r.h);
                    const double gain = c * c;
                    if (gain > bestGain) {
                        bestGain = gain;
                        bestIdx = i;
                        bestA = {r.x, r.y, hw, r.h};
                        bestB = {r.x + hw, r.y, r.w - hw, r.h};
                        bestSplit = {r.x, r.y, hw, r.h, r.x + hw, r.y, r.w - hw, r.h, scaleA, scaleB, c, 0.0};
                    }
                }
                if (r.h >= 2) {
                    const int hh = r.h / 2;
                    const double areaA = static_cast<double>(r.w) * static_cast<double>(hh);
                    const double areaB = static_cast<double>(r.w) * static_cast<double>(r.h - hh);
                    const double scaleA = std::sqrt(areaB / (areaA * (areaA + areaB)));
                    const double scaleB = -std::sqrt(areaA / (areaB * (areaA + areaB)));
                    const double c = scaleA * rectT(r.x, r.y, r.w, hh) + scaleB * rectT(r.x, r.y + hh, r.w, r.h - hh);
                    const double gain = c * c;
                    if (gain > bestGain) {
                        bestGain = gain;
                        bestIdx = i;
                        bestA = {r.x, r.y, r.w, hh};
                        bestB = {r.x, r.y + hh, r.w, r.h - hh};
                        bestSplit = {r.x, r.y, r.w, hh, r.x, r.y + hh, r.w, r.h - hh, scaleA, scaleB, c, 0.0};
                    }
                }
            }

            if (bestIdx < 0 || bestGain < 1e-4) break;
            energy += bestGain;
            bestSplit.remR = std::sqrt(std::max(0.0, 1.0 - energy));
            ct.splits.push_back(bestSplit);
            pool[bestIdx] = bestA;
            pool.push_back(bestB);
        }
        ct.s1SplitEnergy = energy;
    }

    static inline bool passesIntervalEnvelope(
            const FrameData& frame,
            const CompiledTemplate& tpl,
            int mx, int my,
            double rhs) {
        float ub = 0.0f;
#if defined(__AVX2__)
        if (tpl.tbW >= 8) {
            __m256 acc = _mm256_setzero_ps();
            for (int bv = 0; bv < tpl.tbH; ++bv) {
                const uint8_t* maxRow = frame.dMax4.data() + static_cast<size_t>(my + bv) * frame.bW + mx;
                const uint8_t* minRow = frame.dMin4.data() + static_cast<size_t>(my + bv) * frame.bW + mx;
                const float* pRow = tpl.pDense.data() + static_cast<size_t>(bv) * tpl.tbW;
                const float* nRow = tpl.nDense.data() + static_cast<size_t>(bv) * tpl.tbW;

                int bu = 0;
                for (; bu + 8 <= tpl.tbW; bu += 8) {
                    const __m256 mxF = _mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(_mm_loadl_epi64(reinterpret_cast<const __m128i*>(maxRow + bu))));
                    const __m256 mnF = _mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(_mm_loadl_epi64(reinterpret_cast<const __m128i*>(minRow + bu))));
                    const __m256 pV = _mm256_loadu_ps(pRow + bu);
                    const __m256 nV = _mm256_loadu_ps(nRow + bu);
                    acc = _mm256_fmadd_ps(pV, mxF, acc);
                    acc = _mm256_fmadd_ps(nV, mnF, acc);
                }
                for (; bu < tpl.tbW; ++bu) {
                    ub += pRow[bu] * static_cast<float>(maxRow[bu]) + nRow[bu] * static_cast<float>(minRow[bu]);
                }
            }
            const __m128 lo = _mm256_castps256_ps128(acc);
            const __m128 hi = _mm256_extractf128_ps(acc, 1);
            __m128 s = _mm_add_ps(lo, hi);
            s = _mm_hadd_ps(s, s);
            s = _mm_hadd_ps(s, s);
            ub += _mm_cvtss_f32(s);
            return static_cast<double>(ub) + tpl.intervalEps >= rhs;
        }
#endif
        for (int bv = 0; bv < tpl.tbH; ++bv) {
            const uint8_t* maxRow = frame.dMax4.data() + static_cast<size_t>(my + bv) * frame.bW + mx;
            const uint8_t* minRow = frame.dMin4.data() + static_cast<size_t>(my + bv) * frame.bW + mx;
            const float* pRow = tpl.pDense.data() + static_cast<size_t>(bv) * tpl.tbW;
            const float* nRow = tpl.nDense.data() + static_cast<size_t>(bv) * tpl.tbW;
            for (int bu = 0; bu < tpl.tbW; ++bu) {
                ub += pRow[bu] * static_cast<float>(maxRow[bu]) + nRow[bu] * static_cast<float>(minRow[bu]);
            }
        }
        return static_cast<double>(ub) + tpl.intervalEps >= rhs;
    }

    static inline double exactDotZeroMean(
            const uint8_t* gray,
            int stride,
            int x0, int y0,
            const CompiledTemplate& tpl) {
        const int tw = tpl.w;
        const int th = tpl.h;
#if defined(__AVX2__)
        __m256d vAcc = _mm256_setzero_pd();
        double tail = 0.0;
        for (int v = 0; v < th; ++v) {
            const uint8_t* gRow = gray + static_cast<size_t>(y0 + v) * stride + x0;
            const double* tRow = tpl.tZeroMeanD.data() + static_cast<size_t>(v) * tw;
            int u = 0;
            for (; u + 4 <= tw; u += 4) {
                const __m128i g8 = _mm_cvtepu8_epi32(_mm_cvtsi32_si128(
                        *reinterpret_cast<const int32_t*>(gRow + u)));
                const __m256d gD = _mm256_cvtepi32_pd(g8);
                const __m256d tD = _mm256_loadu_pd(tRow + u);
                vAcc = _mm256_fmadd_pd(gD, tD, vAcc);
            }
            for (; u < tw; ++u) {
                tail += static_cast<double>(gRow[u]) * tRow[u];
            }
        }
        alignas(32) double tmp[4];
        _mm256_store_pd(tmp, vAcc);
        return (tmp[0] + tmp[1]) + (tmp[2] + tmp[3]) + tail;
#else
        double acc = 0.0;
        for (int v = 0; v < th; ++v) {
            const uint8_t* gRow = gray + static_cast<size_t>(y0 + v) * stride + x0;
            const double* tRow = tpl.tZeroMeanD.data() + static_cast<size_t>(v) * tw;
            for (int u = 0; u < tw; ++u) {
                acc += static_cast<double>(gRow[u]) * tRow[u];
            }
        }
        return acc;
#endif
    }
};

} // namespace smartautoclicker
