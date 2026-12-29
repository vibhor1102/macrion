#ifndef MACRION_ORTHOGONAL_HAAR_ENGINE_HPP
#define MACRION_ORTHOGONAL_HAAR_ENGINE_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define MACRION_OHPC_HAS_NEON 1
#else
#define MACRION_OHPC_HAS_NEON 0
#endif

#if defined(__AVX2__) && defined(__FMA__)
#include <immintrin.h>
#define MACRION_OHPC_HAS_AVX2 1
#else
#define MACRION_OHPC_HAS_AVX2 0
#endif

#include "hsv_window_search.hpp"

namespace smartautoclicker::ohpc_exp {

    /**
     * Opt-in mode selection for the experimental Adaptive Orthogonal Haar Projection Cascade
     * (OHPC) template matcher.
     *
     * - Disabled (0):     Default. Uses the unchanged baseline OpenCV matchTemplate path.
     * - ExactParity (1):  Uses OHPC for textured TM_CCOEFF_NORMED hits (with exact HSV gating,
     *                     near-tie OpenCV fallback, and exact global-max verification) and falls
     *                     back to OpenCV on misses so miss metadata matches baseline bit-for-bit.
     * - FastRuntime (2):  Retains template conditioning, threshold-boundary, HSV, and near-tie
     *                     fallbacks, but skips the per-window ill-conditioned cancellation fallback
     *                     (using exact double-precision correlation instead, which may diverge from
     *                     OpenCV's float32 rounding on extreme low-contrast windows) and skips the
     *                     fallback OpenCV scan when OHPC proves no position exceeds the threshold
     *                     (maximum speedup on 100%-dirty scrolling/gaming frames).
     */
    enum class OhpcSearchMode : int {
        Disabled = 0,
        ExactParity = 1,
        FastRuntime = 2
    };

    inline OhpcSearchMode sanitizeOhpcSearchMode(int rawMode) {
        switch (rawMode) {
            case static_cast<int>(OhpcSearchMode::ExactParity):
                return OhpcSearchMode::ExactParity;
            case static_cast<int>(OhpcSearchMode::FastRuntime):
                return OhpcSearchMode::FastRuntime;
            default:
                return OhpcSearchMode::Disabled;
        }
    }

    /**
     * Exact fixed-point RGBA -> GRAY conversion matching OpenCV 4.13.0 COLOR_RGBA2GRAY
     * (15-bit integer coefficients: R=9798, G=19235, B=3735, rounding bias=16384).
     */
    inline uint8_t rgbaToGrayOpenCV(uint8_t r, uint8_t g, uint8_t b) {
        return static_cast<uint8_t>(
                (static_cast<uint32_t>(r) * 9798u +
                 static_cast<uint32_t>(g) * 19235u +
                 static_cast<uint32_t>(b) * 3735u + 16384u) >> 15);
    }

    struct OhpcSearchStats {
        uint64_t totalPositions = 0;
        uint64_t stage1Survivors = 0;
        uint64_t exactChecks = 0;
        bool builtIntegral = false;
        bool usedRoiIntegral = false;
        bool usedFallback = false;
        const char* fallbackReason = nullptr;
    };

    enum class OhpcOutcome : int {
        Detected = 0,
        Miss = 1,
        FallbackRequired = 2
    };

    struct OhpcResult {
        OhpcOutcome outcome = OhpcOutcome::FallbackRequired;
        int bestX = 0;          // Frame-relative coordinates
        int bestY = 0;
        double bestScore = -1.0;
        double secondBestScore = -1.0;
        OhpcSearchStats stats;
    };

    /**
     * Reusable single-pass fused RGBA -> (gray, uint32 sum, uint64 sqsum) frame/ROI transform.
     * Supports lazy ROI-only construction when a single small ROI is queried, upgrading cleanly
     * to a shared full-frame integral if a subsequent query on the same frame falls outside.
     */
    class FrameIntegrals {
    public:
        static bool canRepresentIntegral(int width, int height) {
            if (width <= 0 || height <= 0) return false;
            const uint64_t pixels = static_cast<uint64_t>(width) * static_cast<uint64_t>(height);
            // Keep max prefix sum <= INT32_MAX so AVX2 signed int32->float32 conversion never overflows.
            return pixels > 0 && pixels <= (static_cast<uint64_t>(std::numeric_limits<int32_t>::max()) / 255u);
        }

        void reset() {
            hasFrame_ = false;
            frameId_ = 0;
            builtRoi_ = {};
            fullFrame_ = false;
            width_ = 0;
            height_ = 0;
        }

        /**
         * Ensures the integral covering `roi` is ready for `(frameId, rgba)`.
         * Returns false if the image format or dimensions cannot be safely represented.
         */
        bool ensureForRoi(uint64_t frameId, const cv::Mat& rgba, const cv::Rect& roi, OhpcSearchStats* stats = nullptr) {
            if (rgba.empty() || rgba.type() != CV_8UC4) return false;
            const cv::Rect frameBounds(0, 0, rgba.cols, rgba.rows);
            const cv::Rect validRoi = roi & frameBounds;
            if (validRoi.width <= 0 || validRoi.height <= 0) return false;

            if (hasFrame_ && frameId_ == frameId) {
                if (fullFrame_ ||
                    (validRoi.x >= builtRoi_.x &&
                     validRoi.y >= builtRoi_.y &&
                     validRoi.x + validRoi.width <= builtRoi_.x + builtRoi_.width &&
                     validRoi.y + validRoi.height <= builtRoi_.y + builtRoi_.height)) {
                    return true;
                }
                // A second query on the same frame needs pixels outside the lazy ROI integral:
                // promote once to a shared full-frame integral.
                if (!canRepresentIntegral(rgba.cols, rgba.rows)) return false;
                buildFromRgba(rgba, frameBounds, true);
                frameId_ = frameId;
                if (stats) {
                    stats->builtIntegral = true;
                    stats->usedRoiIntegral = false;
                }
                return true;
            }

            const uint64_t roiArea = static_cast<uint64_t>(validRoi.width) * static_cast<uint64_t>(validRoi.height);
            const uint64_t frameArea = static_cast<uint64_t>(rgba.cols) * static_cast<uint64_t>(rgba.rows);
            const bool useRoiOnly = (roiArea * 2u < frameArea);
            const cv::Rect targetRoi = useRoiOnly ? validRoi : frameBounds;

            if (!canRepresentIntegral(targetRoi.width, targetRoi.height)) return false;
            buildFromRgba(rgba, targetRoi, !useRoiOnly);
            frameId_ = frameId;
            if (stats) {
                stats->builtIntegral = true;
                stats->usedRoiIntegral = useRoiOnly;
            }
            return true;
        }

        void buildFromRgba(const cv::Mat& rgba, const cv::Rect& roi, bool isFullFrame = false) {
            width_ = roi.width;
            height_ = roi.height;
            builtRoi_ = roi;
            fullFrame_ = isFullFrame;
            hasFrame_ = true;

            const size_t stride = static_cast<size_t>(width_) + 1u;
            const size_t rows1 = static_cast<size_t>(height_) + 1u;
            gray_.resize(static_cast<size_t>(width_) * static_cast<size_t>(height_));
            sum_.resize(stride * rows1);
            sqsum_.resize(stride * rows1);

            std::memset(sum_.data(), 0, stride * sizeof(uint32_t));
            std::memset(sqsum_.data(), 0, stride * sizeof(uint64_t));

            for (int y = 0; y < height_; ++y) {
                const uint8_t* src = rgba.ptr<uint8_t>(roi.y + y) + static_cast<size_t>(roi.x) * 4u;
                uint8_t* gDst = gray_.data() + static_cast<size_t>(y) * static_cast<size_t>(width_);
                const uint32_t* sPrev = sum_.data() + static_cast<size_t>(y) * stride;
                uint32_t* sCur = sum_.data() + static_cast<size_t>(y + 1) * stride;
                const uint64_t* qPrev = sqsum_.data() + static_cast<size_t>(y) * stride;
                uint64_t* qCur = sqsum_.data() + static_cast<size_t>(y + 1) * stride;

                sCur[0] = 0u;
                qCur[0] = 0u;
                uint32_t rowS = 0u;
                uint64_t rowQ = 0u;
                for (int x = 0; x < width_; ++x) {
                    const uint8_t g = rgbaToGrayOpenCV(src[0], src[1], src[2]);
                    src += 4;
                    gDst[x] = g;
                    rowS += g;
                    rowQ += static_cast<uint64_t>(g) * static_cast<uint64_t>(g);
                    sCur[x + 1] = sPrev[x + 1] + rowS;
                    qCur[x + 1] = qPrev[x + 1] + rowQ;
                }
            }
        }

        [[nodiscard]] int width() const { return width_; }
        [[nodiscard]] int height() const { return height_; }
        [[nodiscard]] size_t stride() const { return static_cast<size_t>(width_) + 1u; }
        [[nodiscard]] const cv::Rect& builtRoi() const { return builtRoi_; }
        [[nodiscard]] const uint8_t* grayData() const { return gray_.data(); }
        [[nodiscard]] const uint32_t* sumData() const { return sum_.data(); }
        [[nodiscard]] const uint64_t* sqsumData() const { return sqsum_.data(); }
        [[nodiscard]] size_t allocatedBytes() const {
            return gray_.capacity() * sizeof(uint8_t) +
                   sum_.capacity() * sizeof(uint32_t) +
                   sqsum_.capacity() * sizeof(uint64_t);
        }

    private:
        bool hasFrame_ = false;
        uint64_t frameId_ = 0;
        cv::Rect builtRoi_;
        bool fullFrame_ = false;
        int width_ = 0;
        int height_ = 0;
        std::vector<uint8_t> gray_;
        std::vector<uint32_t> sum_;
        std::vector<uint64_t> sqsum_;
    };

    /**
     * Orthogonal intra-cell Haar refinement node for Stage 2.
     * Splits a disjoint cell from the Stage 1 adaptive 4x4 grid (or a previous Haar child)
     * into two disjoint rectangles A and B, forming a zero-mean unit-norm basis vector
     * strictly orthogonal to all other grid cells and Haar nodes.
     */
    struct HaarNode {
        int x0 = 0, y0 = 0, x1 = 0, y1 = 0;
        int mx = 0, my = 0;
        bool horizontal = false;
        double wA = 0.0;
        double wB = 0.0;
        double coeff = 0.0;
        double energy = 0.0;
        double remResidual = 0.0;
    };

    /**
     * Precomputed Adaptive Orthogonal Haar Projection template descriptor.
     * Stored alongside PreparedConditionData in PreparedTemplateLru so preparation runs once.
     */
    struct PreparedOhpcTemplate {
        static constexpr int kGrid = 4;
        static constexpr int kCells = kGrid * kGrid;
        static constexpr int kMaxStage2Nodes = 12;
        static constexpr double kMinGridEnergyFraction = 0.10;

        int w = 0;
        int h = 0;
        int area = 0;
        std::array<int, kGrid + 1> xs{};
        std::array<int, kGrid + 1> ys{};
        std::array<float, kCells> projCoeff{};
        std::array<float, kCells> unitScale{};
        std::array<double, kCells> projCoeffD{};
        std::array<double, kCells> unitScaleD{};
        float projCoeffAbsMax = 0.0f;
        double templateNorm = 0.0;
        double templateNormSq = 0.0;
        double gridEnergy = 0.0;
        double gridResNorm = 0.0;
        double gridResNormSq = 0.0;
        double gridEnergyFraction = 0.0;
        std::vector<HaarNode> stage2Nodes;
        std::vector<float> centeredF;
        bool usable = false;
        size_t byteSize = 0;

        static void chooseInitialCuts(
                int len,
                const std::vector<double>& lineEnergy,
                std::array<int, kGrid + 1>& outCuts) {
            outCuts[0] = 0;
            outCuts[kGrid] = len;
            if (len < kGrid) {
                for (int i = 1; i < kGrid; ++i) outCuts[i] = std::min(len, i);
                return;
            }
            std::vector<double> cum(static_cast<size_t>(len) + 1u, 0.0);
            for (int i = 0; i < len; ++i) cum[static_cast<size_t>(i) + 1u] = cum[i] + lineEnergy[i];
            const double total = cum[len];
            if (total <= 1e-9) {
                for (int i = 1; i < kGrid; ++i) outCuts[i] = (i * len) / kGrid;
                return;
            }
            for (int k = 1; k < kGrid; ++k) {
                const double target = total * (static_cast<double>(k) / static_cast<double>(kGrid));
                int pos = outCuts[k - 1] + 1;
                const int maxPos = len - (kGrid - k);
                while (pos < maxPos && cum[pos] < target) ++pos;
                outCuts[k] = std::clamp(pos, outCuts[k - 1] + 1, maxPos);
            }
        }

        static double evalGridEnergy(
                const std::vector<double>& tSum,
                int stride,
                const std::array<int, kGrid + 1>& cxs,
                const std::array<int, kGrid + 1>& cys) {
            double e = 0.0;
            for (int gy = 0; gy < kGrid; ++gy) {
                const int y0 = cys[gy];
                const int y1 = cys[gy + 1];
                const int ch = y1 - y0;
                if (ch <= 0) continue;
                const double* r0 = tSum.data() + static_cast<size_t>(y0) * stride;
                const double* r1 = tSum.data() + static_cast<size_t>(y1) * stride;
                for (int gx = 0; gx < kGrid; ++gx) {
                    const int x0 = cxs[gx];
                    const int x1 = cxs[gx + 1];
                    const int a = (x1 - x0) * ch;
                    if (a <= 0) continue;
                    const double s = r1[x1] - r1[x0] - r0[x1] + r0[x0];
                    e += (s * s) / static_cast<double>(a);
                }
            }
            return e;
        }

        static std::shared_ptr<PreparedOhpcTemplate> build(const cv::Mat& tplGray) {
            auto out = std::make_shared<PreparedOhpcTemplate>();
            if (tplGray.empty() || tplGray.type() != CV_8UC1 || tplGray.cols < kGrid || tplGray.rows < kGrid) {
                return out;
            }

            out->w = tplGray.cols;
            out->h = tplGray.rows;
            out->area = out->w * out->h;

            double sumT = 0.0;
            double sumSqT = 0.0;
            for (int y = 0; y < out->h; ++y) {
                const uint8_t* row = tplGray.ptr<uint8_t>(y);
                for (int x = 0; x < out->w; ++x) {
                    const double v = static_cast<double>(row[x]);
                    sumT += v;
                    sumSqT += v * v;
                }
            }
            const double meanT = sumT / static_cast<double>(out->area);

            out->centeredF.resize(static_cast<size_t>(out->area));
            double sq = 0.0;
            for (int y = 0; y < out->h; ++y) {
                const uint8_t* row = tplGray.ptr<uint8_t>(y);
                float* dst = out->centeredF.data() + static_cast<size_t>(y) * out->w;
                for (int x = 0; x < out->w; ++x) {
                    const double d = static_cast<double>(row[x]) - meanT;
                    dst[x] = static_cast<float>(d);
                    sq += d * d;
                }
            }
            // Flat templates are handled by TM_SQDIFF. Low relative-contrast templates where
            // OpenCV's uncentered float32 correlation suffers heavy cancellation also fall back.
            if (sq <= 1e-6 || sq < 1e-3 * sumSqT) {
                out->centeredF.clear();
                out->centeredF.shrink_to_fit();
                return out;
            }

            out->templateNormSq = sq;
            out->templateNorm = std::sqrt(sq);

            const int stride = out->w + 1;
            std::vector<double> tSum(static_cast<size_t>(stride) * (static_cast<size_t>(out->h) + 1u), 0.0);
            for (int y = 0; y < out->h; ++y) {
                const uint8_t* row = tplGray.ptr<uint8_t>(y);
                double rs = 0.0;
                double* prev = tSum.data() + static_cast<size_t>(y) * stride;
                double* cur = tSum.data() + static_cast<size_t>(y + 1) * stride;
                for (int x = 0; x < out->w; ++x) {
                    rs += static_cast<double>(row[x]) - meanT;
                    cur[x + 1] = prev[x + 1] + rs;
                }
            }
            auto box = [&](int x0, int y0, int x1, int y1) {
                return tSum[static_cast<size_t>(y1) * stride + x1] -
                       tSum[static_cast<size_t>(y1) * stride + x0] -
                       tSum[static_cast<size_t>(y0) * stride + x1] +
                       tSum[static_cast<size_t>(y0) * stride + x0];
            };

            // Initialize cuts from 1D gradient energy along X and Y, then refine via coordinate ascent.
            std::vector<double> ex(static_cast<size_t>(out->w), 0.0);
            std::vector<double> ey(static_cast<size_t>(out->h), 0.0);
            for (int y = 0; y < out->h; ++y) {
                const float* row = out->centeredF.data() + static_cast<size_t>(y) * out->w;
                for (int x = 0; x < out->w; ++x) {
                    if (x + 1 < out->w) ex[x] += std::abs(row[x + 1] - row[x]);
                    if (y + 1 < out->h) ey[y] += std::abs(row[x + out->w] - row[x]);
                }
            }
            chooseInitialCuts(out->w, ex, out->xs);
            chooseInitialCuts(out->h, ey, out->ys);

            double bestE = evalGridEnergy(tSum, stride, out->xs, out->ys);
            for (int iter = 0; iter < 4; ++iter) {
                bool improved = false;
                for (int k = 1; k < kGrid; ++k) {
                    const int lo = out->xs[k - 1] + 1;
                    const int hi = out->xs[k + 1] - 1;
                    const int stepX = std::max(1, (hi - lo + 1) / 48);
                    int bestX = out->xs[k];
                    for (int cx = lo; cx <= hi; cx += stepX) {
                        out->xs[k] = cx;
                        const double e = evalGridEnergy(tSum, stride, out->xs, out->ys);
                        if (e > bestE + 1e-6) {
                            bestE = e;
                            bestX = cx;
                            improved = true;
                        }
                    }
                    out->xs[k] = bestX;
                }
                for (int k = 1; k < kGrid; ++k) {
                    const int lo = out->ys[k - 1] + 1;
                    const int hi = out->ys[k + 1] - 1;
                    const int stepY = std::max(1, (hi - lo + 1) / 48);
                    int bestY = out->ys[k];
                    for (int cy = lo; cy <= hi; cy += stepY) {
                        out->ys[k] = cy;
                        const double e = evalGridEnergy(tSum, stride, out->xs, out->ys);
                        if (e > bestE + 1e-6) {
                            bestE = e;
                            bestY = cy;
                            improved = true;
                        }
                    }
                    out->ys[k] = bestY;
                }
                if (!improved) break;
            }

            out->gridEnergy = 0.0;
            double absMax = 0.0;
            for (int gy = 0; gy < kGrid; ++gy) {
                for (int gx = 0; gx < kGrid; ++gx) {
                    const int idx = gy * kGrid + gx;
                    const int cArea = (out->xs[gx + 1] - out->xs[gx]) * (out->ys[gy + 1] - out->ys[gy]);
                    const double cSum = box(out->xs[gx], out->ys[gy], out->xs[gx + 1], out->ys[gy + 1]);
                    const double cMean = cSum / static_cast<double>(cArea);
                    out->projCoeffD[idx] = cMean;
                    out->unitScaleD[idx] = 1.0 / static_cast<double>(cArea);
                    out->projCoeff[idx] = static_cast<float>(cMean);
                    out->unitScale[idx] = static_cast<float>(out->unitScaleD[idx]);
                    out->gridEnergy += cSum * cMean;
                    absMax = std::max(absMax, std::abs(cMean));
                }
            }
            out->projCoeffAbsMax = static_cast<float>(absMax);
            out->gridEnergyFraction = out->gridEnergy / out->templateNormSq;
            out->gridResNormSq = std::max(0.0, out->templateNormSq - out->gridEnergy);
            out->gridResNorm = std::sqrt(out->gridResNormSq);

            if (out->gridEnergyFraction < kMinGridEnergyFraction) {
                out->centeredF.clear();
                out->centeredF.shrink_to_fit();
                out->usable = false;
                out->byteSize = sizeof(PreparedOhpcTemplate);
                return out;
            }

            // Stage 2: greedy orthonormal Haar refinement strictly inside the 4x4 cells.
            struct Region { int x0, y0, x1, y1; };
            std::vector<Region> frontier;
            frontier.reserve(kCells + kMaxStage2Nodes);
            for (int gy = 0; gy < kGrid; ++gy) {
                for (int gx = 0; gx < kGrid; ++gx) {
                    frontier.push_back({out->xs[gx], out->ys[gy], out->xs[gx + 1], out->ys[gy + 1]});
                }
            }

            out->stage2Nodes.reserve(kMaxStage2Nodes);
            for (int step = 0; step < kMaxStage2Nodes && !frontier.empty(); ++step) {
                int bestIdx = -1;
                HaarNode bestNode;
                bestNode.energy = -1.0;

                for (size_t i = 0; i < frontier.size(); ++i) {
                    const Region& r = frontier[i];
                    const int rw = r.x1 - r.x0;
                    const int rh = r.y1 - r.y0;
                    if (rw < 2 && rh < 2) continue;

                    const double totalBox = box(r.x0, r.y0, r.x1, r.y1);
                    if (rh >= 2) {
                        const int stepY = std::max(1, rh / 8);
                        for (int my = r.y0 + 1; my < r.y1; my += stepY) {
                            const double nA = static_cast<double>(rw) * static_cast<double>(my - r.y0);
                            const double nB = static_cast<double>(rw) * static_cast<double>(r.y1 - my);
                            const double sA = box(r.x0, r.y0, r.x1, my);
                            const double sB = totalBox - sA;
                            const double inv = 1.0 / std::sqrt(nA * nB * (nA + nB));
                            const double c = (nB * sA - nA * sB) * inv;
                            const double e = c * c;
                            if (e > bestNode.energy) {
                                bestIdx = static_cast<int>(i);
                                bestNode = {r.x0, r.y0, r.x1, r.y1, r.x0, my, true, nB * inv, nA * inv, c, e, 0.0};
                            }
                        }
                    }
                    if (rw >= 2) {
                        const int stepX = std::max(1, rw / 8);
                        for (int mx = r.x0 + 1; mx < r.x1; mx += stepX) {
                            const double nA = static_cast<double>(mx - r.x0) * static_cast<double>(rh);
                            const double nB = static_cast<double>(r.x1 - mx) * static_cast<double>(rh);
                            const double sA = box(r.x0, r.y0, mx, r.y1);
                            const double sB = totalBox - sA;
                            const double inv = 1.0 / std::sqrt(nA * nB * (nA + nB));
                            const double c = (nB * sA - nA * sB) * inv;
                            const double e = c * c;
                            if (e > bestNode.energy) {
                                bestIdx = static_cast<int>(i);
                                bestNode = {r.x0, r.y0, r.x1, r.y1, mx, r.y0, false, nB * inv, nA * inv, c, e, 0.0};
                            }
                        }
                    }
                }
                if (bestIdx < 0 || bestNode.energy <= 1e-6) break;
                out->stage2Nodes.push_back(bestNode);
                const Region split = frontier[bestIdx];
                frontier.erase(frontier.begin() + bestIdx);
                if (bestNode.horizontal) {
                    frontier.push_back({split.x0, split.y0, split.x1, bestNode.my});
                    frontier.push_back({split.x0, bestNode.my, split.x1, split.y1});
                } else {
                    frontier.push_back({split.x0, split.y0, bestNode.mx, split.y1});
                    frontier.push_back({bestNode.mx, split.y0, split.x1, split.y1});
                }
            }

            double cumE = out->gridEnergy;
            for (auto& n : out->stage2Nodes) {
                cumE += n.energy;
                n.remResidual = std::sqrt(std::max(0.0, out->templateNormSq - cumE));
            }

            out->usable = true;
            out->byteSize = sizeof(PreparedOhpcTemplate) +
                            out->centeredF.capacity() * sizeof(float) +
                            out->stage2Nodes.capacity() * sizeof(HaarNode);
            return out;
        }
    };

    inline double exactCcoeffNormed(
            const uint8_t* grayData,
            int grayStride,
            const PreparedOhpcTemplate& tpl,
            int x,
            int y,
            double normW) {
        double dot = 0.0;
        for (int j = 0; j < tpl.h; ++j) {
            const uint8_t* wRow = grayData + static_cast<size_t>(y + j) * grayStride + x;
            const float* tRow = tpl.centeredF.data() + static_cast<size_t>(j) * tpl.w;
            float acc = 0.0f;
            int i = 0;
#if MACRION_OHPC_HAS_AVX2
            __m256 vsum = _mm256_setzero_ps();
            for (; i + 8 <= tpl.w; i += 8) {
                const __m128i bytes = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(wRow + i));
                const __m256 wf = _mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(bytes));
                const __m256 tf = _mm256_loadu_ps(tRow + i);
                vsum = _mm256_fmadd_ps(wf, tf, vsum);
            }
            alignas(32) float tmp[8];
            _mm256_store_ps(tmp, vsum);
            acc = (tmp[0] + tmp[1]) + (tmp[2] + tmp[3]) + (tmp[4] + tmp[5]) + (tmp[6] + tmp[7]);
#elif MACRION_OHPC_HAS_NEON
            float32x4_t vsum = vdupq_n_f32(0.0f);
            for (; i + 8 <= tpl.w; i += 8) {
                const uint8x8_t u8 = vld1_u8(wRow + i);
                const uint16x8_t u16 = vmovl_u8(u8);
                const float32x4_t wLo = vcvtq_f32_u32(vmovl_u16(vget_low_u16(u16)));
                const float32x4_t wHi = vcvtq_f32_u32(vmovl_u16(vget_high_u16(u16)));
                vsum = vmlaq_f32(vsum, wLo, vld1q_f32(tRow + i));
                vsum = vmlaq_f32(vsum, wHi, vld1q_f32(tRow + i + 4));
            }
            float32x2_t sum2 = vadd_f32(vget_low_f32(vsum), vget_high_f32(vsum));
            acc = vget_lane_f32(vpadd_f32(sum2, sum2), 0);
#endif
            for (; i < tpl.w; ++i) {
                acc += static_cast<float>(wRow[i]) * tRow[i];
            }
            dot += static_cast<double>(acc);
        }
        return dot / (normW * tpl.templateNorm);
    }

#if MACRION_OHPC_HAS_NEON && !defined(__aarch64__)
    inline float32x4_t ohpcNeonSqrt(float32x4_t v) {
        alignas(16) float buf[4];
        vst1q_f32(buf, v);
        buf[0] = std::sqrt(buf[0]);
        buf[1] = std::sqrt(buf[1]);
        buf[2] = std::sqrt(buf[2]);
        buf[3] = std::sqrt(buf[3]);
        return vld1q_f32(buf);
    }
#elif MACRION_OHPC_HAS_NEON
    inline float32x4_t ohpcNeonSqrt(float32x4_t v) {
        return vsqrtq_f32(v);
    }
#endif

    /**
     * Provably sound Adaptive Orthogonal Haar Projection Cascade search over `roi` inside `fi`.
     *
     * Soundness guarantees:
     * - Stage 1 performs exact uint32/uint64 integral corner subtraction before converting cell
     *   sums to float32, preventing cancellation from large screen coordinates.
     * - Stage 1 applies conservative relative + absolute rounding slacks on variance,
     *   projection dot product, and Bessel subspace norm so a true candidate can never be pruned.
     * - Stage 2 and Stage 3 run entirely in double precision with a correlation margin (1e-4).
     * - Any near-tie above threshold triggers FallbackRequired for exact OpenCV tie-breaking.
     */
    inline OhpcResult searchTemplateOhpc(
            const FrameIntegrals& fi,
            const PreparedOhpcTemplate& tpl,
            const cv::Rect& roi,
            double minimumConfidence,
            OhpcSearchMode mode,
            bool decisionOnly = false) {
        OhpcResult res;
        if (mode == OhpcSearchMode::Disabled || !tpl.usable) {
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "disabled_or_low_energy";
            return res;
        }
        if (minimumConfidence <= 0.05) {
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "low_threshold";
            return res;
        }

        const cv::Rect& base = fi.builtRoi();
        const int offX = roi.x - base.x;
        const int offY = roi.y - base.y;
        const int rw = roi.width - tpl.w + 1;
        const int rh = roi.height - tpl.h + 1;
        if (offX < 0 || offY < 0 || offX + roi.width > fi.width() || offY + roi.height > fi.height() ||
            rw <= 0 || rh <= 0) {
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "roi_out_of_bounds";
            return res;
        }

        const size_t stride = fi.stride();
        const uint32_t* S = fi.sumData();
        const uint64_t* Q = fi.sqsumData();
        const uint8_t* gray = fi.grayData();
        const int grayStride = fi.width();

        constexpr double kCorrEps = 1e-3;
        constexpr double kNearTieDelta = 1e-4;
        constexpr double kMinVar = 1e-6;
        // Relative variance threshold (~8.4 * FLT_EPSILON) below which OpenCV's uncentered
        // float32 variance (sum(W^2) - sum(W)^2 / N) can lose significant digits to cancellation.
        constexpr double kIllCondWindowRelVar = 1e-6;
        const double invAreaD = 1.0 / static_cast<double>(tpl.area);
        const size_t fullColOff = static_cast<size_t>(tpl.w);
        const size_t fullRowOff = static_cast<size_t>(tpl.h) * stride;
#if MACRION_OHPC_HAS_AVX2 || MACRION_OHPC_HAS_NEON
        const float invAreaF = static_cast<float>(invAreaD);
        const float resNormF = static_cast<float>(tpl.gridResNorm);
        const float minDotRelSlack = 32.0f * std::numeric_limits<float>::epsilon() * tpl.projCoeffAbsMax;
        const float varRelSlack = 16.0f * std::numeric_limits<float>::epsilon();
        const float projSqRelSlack = 32.0f * std::numeric_limits<float>::epsilon();
        const float illCondRelF = static_cast<float>(kIllCondWindowRelVar);
#endif

        // Precompute Stage 2 relative integral offsets for this frame stride.
        struct FastNode {
            size_t a00, a01, a10, a11;
            size_t b00, b01, b10, b11;
            double wA, wB, coeff, remR;
        };
        std::vector<FastNode> fn(tpl.stage2Nodes.size());
        for (size_t k = 0; k < tpl.stage2Nodes.size(); ++k) {
            const auto& n = tpl.stage2Nodes[k];
            const int ax0 = n.x0, ay0 = n.y0;
            const int ax1 = n.horizontal ? n.x1 : n.mx;
            const int ay1 = n.horizontal ? n.my : n.y1;
            const int bx0 = n.horizontal ? n.x0 : n.mx;
            const int by0 = n.horizontal ? n.my : n.y0;
            const int bx1 = n.x1, by1 = n.y1;
            fn[k] = {
                static_cast<size_t>(ay0) * stride + ax0,
                static_cast<size_t>(ay0) * stride + ax1,
                static_cast<size_t>(ay1) * stride + ax0,
                static_cast<size_t>(ay1) * stride + ax1,
                static_cast<size_t>(by0) * stride + bx0,
                static_cast<size_t>(by0) * stride + bx1,
                static_cast<size_t>(by1) * stride + bx0,
                static_cast<size_t>(by1) * stride + bx1,
                n.wA, n.wB, n.coeff, n.remResidual
            };
        }

        auto updateCandidate = [&](double score, int fx, int fy) -> bool {
            if (score > res.bestScore) {
                res.secondBestScore = res.bestScore;
                res.bestScore = score;
                res.bestX = fx;
                res.bestY = fy;
                return score > minimumConfidence;
            } else if (score > res.secondBestScore) {
                res.secondBestScore = score;
            }
            return false;
        };

        const bool checkWindowCond = (mode == OhpcSearchMode::ExactParity);
        bool illConditionedWindowSeen = false;
        auto verifyCandidate = [&](int cx, int cy) -> bool {
            ++res.stats.stage1Survivors;
            const size_t baseIdx = static_cast<size_t>(cy) * stride + cx;
            const uint64_t qW = (Q[baseIdx + fullRowOff + fullColOff] - Q[baseIdx + fullRowOff]) -
                                (Q[baseIdx + fullColOff] - Q[baseIdx]);
            const uint32_t sW = (S[baseIdx + fullRowOff + fullColOff] - S[baseIdx + fullRowOff]) -
                                (S[baseIdx + fullColOff] - S[baseIdx]);
            const double varW = static_cast<double>(qW) -
                                static_cast<double>(sW) * static_cast<double>(sW) * invAreaD;
            if (varW <= kMinVar) return false;
            if (checkWindowCond && varW < kIllCondWindowRelVar * static_cast<double>(qW)) {
                // In ExactParity mode, check window conditioning BEFORE projection pruning so
                // OpenCV's float32 cancellation drift cannot be pruned away before fallback.
                illConditionedWindowSeen = true;
                return false;
            }
            const double normW = std::sqrt(varW);

            // Keep threshold anchored to max(minimumConfidence, bestScore - kNearTieDelta)
            // so near-ties above threshold are never pruned before secondBestScore sees them.
            const double effectiveTau = (res.bestScore > minimumConfidence)
                    ? std::max(minimumConfidence, res.bestScore - kNearTieDelta)
                    : minimumConfidence;
            const double threshDot = (effectiveTau - kCorrEps) * normW * tpl.templateNorm;

            // Exact double Stage 1 projection + Stage 2 orthogonal Haar cascade.
            double projDot = 0.0;
            double projWSq = 0.0;
            for (int gy = 0; gy < PreparedOhpcTemplate::kGrid; ++gy) {
                const uint32_t* ra = S + static_cast<size_t>(cy + tpl.ys[gy]) * stride + cx;
                const uint32_t* rb = S + static_cast<size_t>(cy + tpl.ys[gy + 1]) * stride + cx;
                for (int gx = 0; gx < PreparedOhpcTemplate::kGrid; ++gx) {
                    const int idx = gy * PreparedOhpcTemplate::kGrid + gx;
                    const uint32_t cellS = (rb[tpl.xs[gx + 1]] - rb[tpl.xs[gx]]) -
                                           (ra[tpl.xs[gx + 1]] - ra[tpl.xs[gx]]);
                    const double sd = static_cast<double>(cellS);
                    projDot += tpl.projCoeffD[idx] * sd;
                    projWSq += (sd * sd) * tpl.unitScaleD[idx];
                }
            }
            projWSq -= (static_cast<double>(sW) * static_cast<double>(sW)) * invAreaD;

            // Conservative numerical slack in double precision for Bessel subtraction.
            const double projSlack = 1e-9 * (static_cast<double>(qW) + tpl.templateNormSq) + 1e-6;
            const double remW0 = std::max(0.0, varW - std::max(0.0, projWSq - projSlack));
            if (projDot + tpl.gridResNorm * std::sqrt(remW0) + projSlack <= threshDot) {
                return false;
            }

            for (size_t k = 0; k < fn.size(); ++k) {
                const auto& n = fn[k];
                const uint32_t sA = (S[baseIdx + n.a11] - S[baseIdx + n.a10]) -
                                    (S[baseIdx + n.a01] - S[baseIdx + n.a00]);
                const uint32_t sB = (S[baseIdx + n.b11] - S[baseIdx + n.b10]) -
                                    (S[baseIdx + n.b01] - S[baseIdx + n.b00]);
                const double pW = n.wA * static_cast<double>(sA) - n.wB * static_cast<double>(sB);
                projDot += n.coeff * pW;
                projWSq += pW * pW;
                const double remW = std::max(0.0, varW - std::max(0.0, projWSq - projSlack));
                if (projDot + n.remR * std::sqrt(remW) + projSlack <= threshDot) {
                    return false;
                }
            }

            ++res.stats.exactChecks;
            const double score = exactCcoeffNormed(gray, grayStride, tpl, cx, cy, normW);
            return updateCandidate(score, base.x + cx, base.y + cy);
        };

        for (int ry = 0; ry < rh; ++ry) {
            const int cy = offY + ry;
            int rx = 0;
            res.stats.totalPositions += static_cast<uint64_t>(rw);

#if MACRION_OHPC_HAS_AVX2 || MACRION_OHPC_HAS_NEON
            const uint32_t* sRows[5] = {
                S + static_cast<size_t>(cy + tpl.ys[0]) * stride,
                S + static_cast<size_t>(cy + tpl.ys[1]) * stride,
                S + static_cast<size_t>(cy + tpl.ys[2]) * stride,
                S + static_cast<size_t>(cy + tpl.ys[3]) * stride,
                S + static_cast<size_t>(cy + tpl.ys[4]) * stride
            };
            const uint64_t* qTop = Q + static_cast<size_t>(cy) * stride;
            const uint64_t* qBot = Q + static_cast<size_t>(cy + tpl.h) * stride;

            const auto currentPruneTau = [&]() -> float {
                const double effectiveTau = (res.bestScore > minimumConfidence)
                        ? std::max(minimumConfidence, res.bestScore - kNearTieDelta)
                        : minimumConfidence;
                return static_cast<float>((effectiveTau - kCorrEps) * tpl.templateNorm);
            };
#endif

#if MACRION_OHPC_HAS_AVX2
            const __m256 vInvArea = _mm256_set1_ps(invAreaF);
            const __m256 vZero = _mm256_setzero_ps();
            const __m256 vResNorm = _mm256_set1_ps(resNormF);
            const __m256 vVarEps = _mm256_set1_ps(1e-3f);
            const __m256 vVarRel = _mm256_set1_ps(varRelSlack);
            const __m256 vProjSqRel = _mm256_set1_ps(projSqRelSlack);
            const __m256 vDotRel = _mm256_set1_ps(minDotRelSlack);
            const __m256 vAbsSlack = _mm256_set1_ps(4.0f);
            __m256 vTauNorm = _mm256_set1_ps(currentPruneTau());

            for (; rx + 8 <= rw; rx += 8) {
                const int x = offX + rx;
                // Subtract uint32 corners BEFORE converting to float32 to eliminate cancellation.
                __m256i p0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sRows[0] + x + tpl.xs[0]));
                __m256i p1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sRows[0] + x + tpl.xs[1]));
                __m256i p2 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sRows[0] + x + tpl.xs[2]));
                __m256i p3 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sRows[0] + x + tpl.xs[3]));
                __m256i p4 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(sRows[0] + x + tpl.xs[4]));
                const __m256i topLeft = p0;
                const __m256i topRight = p4;

                __m256 vProjDot = vZero;
                __m256 vProjWSq = vZero;
                __m256i botLeft = p0;
                __m256i botRight = p4;

                for (int gy = 0; gy < 4; ++gy) {
                    const uint32_t* rn = sRows[gy + 1];
                    const __m256i c0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rn + x + tpl.xs[0]));
                    const __m256i c1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rn + x + tpl.xs[1]));
                    const __m256i c2 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rn + x + tpl.xs[2]));
                    const __m256i c3 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rn + x + tpl.xs[3]));
                    const __m256i c4 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rn + x + tpl.xs[4]));
                    if (gy == 3) {
                        botLeft = c0;
                        botRight = c4;
                    }

                    const __m256i d0 = _mm256_sub_epi32(c0, p0);
                    const __m256i d1 = _mm256_sub_epi32(c1, p1);
                    const __m256i d2 = _mm256_sub_epi32(c2, p2);
                    const __m256i d3 = _mm256_sub_epi32(c3, p3);
                    const __m256i d4 = _mm256_sub_epi32(c4, p4);

                    const __m256 s0 = _mm256_cvtepi32_ps(_mm256_sub_epi32(d1, d0));
                    const __m256 s1 = _mm256_cvtepi32_ps(_mm256_sub_epi32(d2, d1));
                    const __m256 s2 = _mm256_cvtepi32_ps(_mm256_sub_epi32(d3, d2));
                    const __m256 s3 = _mm256_cvtepi32_ps(_mm256_sub_epi32(d4, d3));

                    const int b = gy * 4;
                    vProjDot = _mm256_fmadd_ps(s0, _mm256_set1_ps(tpl.projCoeff[b + 0]), vProjDot);
                    vProjDot = _mm256_fmadd_ps(s1, _mm256_set1_ps(tpl.projCoeff[b + 1]), vProjDot);
                    vProjDot = _mm256_fmadd_ps(s2, _mm256_set1_ps(tpl.projCoeff[b + 2]), vProjDot);
                    vProjDot = _mm256_fmadd_ps(s3, _mm256_set1_ps(tpl.projCoeff[b + 3]), vProjDot);

                    vProjWSq = _mm256_fmadd_ps(_mm256_mul_ps(s0, s0), _mm256_set1_ps(tpl.unitScale[b + 0]), vProjWSq);
                    vProjWSq = _mm256_fmadd_ps(_mm256_mul_ps(s1, s1), _mm256_set1_ps(tpl.unitScale[b + 1]), vProjWSq);
                    vProjWSq = _mm256_fmadd_ps(_mm256_mul_ps(s2, s2), _mm256_set1_ps(tpl.unitScale[b + 2]), vProjWSq);
                    vProjWSq = _mm256_fmadd_ps(_mm256_mul_ps(s3, s3), _mm256_set1_ps(tpl.unitScale[b + 3]), vProjWSq);

                    p0 = c0; p1 = c1; p2 = c2; p3 = c3; p4 = c4;
                }

                const __m256i vSfullI = _mm256_sub_epi32(
                        _mm256_sub_epi32(botRight, botLeft),
                        _mm256_sub_epi32(topRight, topLeft));
                const __m256 vSfull = _mm256_cvtepi32_ps(vSfullI);
                const __m256 vMeanSq = _mm256_mul_ps(_mm256_mul_ps(vSfull, vSfull), vInvArea);

                alignas(32) float qBuf[8];
                for (int k = 0; k < 8; ++k) {
                    const uint64_t qW = (qBot[x + k + fullColOff] - qBot[x + k]) -
                                        (qTop[x + k + fullColOff] - qTop[x + k]);
                    qBuf[k] = static_cast<float>(qW);
                }
                const __m256 vQ = _mm256_load_ps(qBuf);
                const __m256 vVarW = _mm256_sub_ps(vQ, vMeanSq);
                const __m256 vVarSlack = _mm256_fmadd_ps(vQ, vVarRel, vAbsSlack);
                const __m256 vVarHi = _mm256_add_ps(vVarW, vVarSlack);
                const __m256 vVarLo = _mm256_max_ps(vZero, _mm256_sub_ps(vVarW, vVarSlack));

                // In ExactParity mode, flag non-flat ill-conditioned windows BEFORE pruning.
                if (checkWindowCond) {
                    const __m256 vIllMask = _mm256_and_ps(
                            _mm256_cmp_ps(vVarHi, vVarEps, _CMP_GT_OQ),
                            _mm256_cmp_ps(vVarLo, _mm256_mul_ps(vQ, _mm256_set1_ps(illCondRelF)), _CMP_LT_OQ));
                    int illMask = _mm256_movemask_ps(vIllMask);
                    if (__builtin_expect(illMask != 0, 0)) {
                        while (illMask != 0) {
                            const int lane = __builtin_ctz(illMask);
                            illMask &= (illMask - 1);
                            const int cx = x + lane;
                            const size_t bIdx = static_cast<size_t>(cy) * stride + cx;
                            const uint64_t qExact = (Q[bIdx + fullRowOff + fullColOff] - Q[bIdx + fullRowOff]) -
                                                    (Q[bIdx + fullColOff] - Q[bIdx]);
                            const uint32_t sExact = (S[bIdx + fullRowOff + fullColOff] - S[bIdx + fullRowOff]) -
                                                    (S[bIdx + fullColOff] - S[bIdx]);
                            const double varExact = static_cast<double>(qExact) -
                                                    static_cast<double>(sExact) * static_cast<double>(sExact) * invAreaD;
                            if (varExact > kMinVar && varExact < kIllCondWindowRelVar * static_cast<double>(qExact)) {
                                res.outcome = OhpcOutcome::FallbackRequired;
                                res.stats.usedFallback = true;
                                res.stats.fallbackReason = "ill_conditioned_window";
                                return res;
                            }
                        }
                    }
                }

                const __m256 vSubSlack = _mm256_fmadd_ps(_mm256_add_ps(vProjWSq, vMeanSq), vProjSqRel, vAbsSlack);
                const __m256 vSubLo = _mm256_max_ps(vZero, _mm256_sub_ps(_mm256_sub_ps(vProjWSq, vMeanSq), vSubSlack));
                const __m256 vRemHi = _mm256_max_ps(vZero, _mm256_sub_ps(vVarHi, vSubLo));

                const __m256 vDotSlack = _mm256_fmadd_ps(vSfull, vDotRel, vAbsSlack);
                const __m256 vUpper = _mm256_add_ps(
                        _mm256_fmadd_ps(vResNorm, _mm256_sqrt_ps(vRemHi), vProjDot),
                        vDotSlack);
                const __m256 vThresh = _mm256_mul_ps(vTauNorm, _mm256_sqrt_ps(vVarLo));

                const __m256 vMask = _mm256_and_ps(
                        _mm256_cmp_ps(vVarHi, vVarEps, _CMP_GT_OQ),
                        _mm256_cmp_ps(vUpper, vThresh, _CMP_GT_OQ));
                int mask = _mm256_movemask_ps(vMask);
                if (__builtin_expect(mask != 0, 0)) {
                    while (mask != 0) {
                        const int lane = __builtin_ctz(mask);
                        mask &= (mask - 1);
                        if (verifyCandidate(x + lane, cy)) {
                            vTauNorm = _mm256_set1_ps(currentPruneTau());
                        }
                    }
                }
            }
#elif MACRION_OHPC_HAS_NEON
            const float32x4_t vInvArea = vdupq_n_f32(invAreaF);
            const float32x4_t vZero = vdupq_n_f32(0.0f);
            const float32x4_t vResNorm = vdupq_n_f32(resNormF);
            const float32x4_t vVarEps = vdupq_n_f32(1e-3f);
            const float32x4_t vVarRel = vdupq_n_f32(varRelSlack);
            const float32x4_t vProjSqRel = vdupq_n_f32(projSqRelSlack);
            const float32x4_t vDotRel = vdupq_n_f32(minDotRelSlack);
            const float32x4_t vAbsSlack = vdupq_n_f32(4.0f);
            float32x4_t vTauNorm = vdupq_n_f32(currentPruneTau());

            for (; rx + 4 <= rw; rx += 4) {
                const int x = offX + rx;
                uint32x4_t p0 = vld1q_u32(sRows[0] + x + tpl.xs[0]);
                uint32x4_t p1 = vld1q_u32(sRows[0] + x + tpl.xs[1]);
                uint32x4_t p2 = vld1q_u32(sRows[0] + x + tpl.xs[2]);
                uint32x4_t p3 = vld1q_u32(sRows[0] + x + tpl.xs[3]);
                uint32x4_t p4 = vld1q_u32(sRows[0] + x + tpl.xs[4]);
                const uint32x4_t topLeft = p0;
                const uint32x4_t topRight = p4;

                float32x4_t vProjDot = vZero;
                float32x4_t vProjWSq = vZero;
                uint32x4_t botLeft = p0;
                uint32x4_t botRight = p4;

                for (int gy = 0; gy < 4; ++gy) {
                    const uint32_t* rn = sRows[gy + 1];
                    const uint32x4_t c0 = vld1q_u32(rn + x + tpl.xs[0]);
                    const uint32x4_t c1 = vld1q_u32(rn + x + tpl.xs[1]);
                    const uint32x4_t c2 = vld1q_u32(rn + x + tpl.xs[2]);
                    const uint32x4_t c3 = vld1q_u32(rn + x + tpl.xs[3]);
                    const uint32x4_t c4 = vld1q_u32(rn + x + tpl.xs[4]);
                    if (gy == 3) {
                        botLeft = c0;
                        botRight = c4;
                    }

                    const uint32x4_t d0 = vsubq_u32(c0, p0);
                    const uint32x4_t d1 = vsubq_u32(c1, p1);
                    const uint32x4_t d2 = vsubq_u32(c2, p2);
                    const uint32x4_t d3 = vsubq_u32(c3, p3);
                    const uint32x4_t d4 = vsubq_u32(c4, p4);

                    const float32x4_t s0 = vcvtq_f32_u32(vsubq_u32(d1, d0));
                    const float32x4_t s1 = vcvtq_f32_u32(vsubq_u32(d2, d1));
                    const float32x4_t s2 = vcvtq_f32_u32(vsubq_u32(d3, d2));
                    const float32x4_t s3 = vcvtq_f32_u32(vsubq_u32(d4, d3));

                    const int b = gy * 4;
                    vProjDot = vmlaq_n_f32(vProjDot, s0, tpl.projCoeff[b + 0]);
                    vProjDot = vmlaq_n_f32(vProjDot, s1, tpl.projCoeff[b + 1]);
                    vProjDot = vmlaq_n_f32(vProjDot, s2, tpl.projCoeff[b + 2]);
                    vProjDot = vmlaq_n_f32(vProjDot, s3, tpl.projCoeff[b + 3]);

                    vProjWSq = vmlaq_n_f32(vProjWSq, vmulq_f32(s0, s0), tpl.unitScale[b + 0]);
                    vProjWSq = vmlaq_n_f32(vProjWSq, vmulq_f32(s1, s1), tpl.unitScale[b + 1]);
                    vProjWSq = vmlaq_n_f32(vProjWSq, vmulq_f32(s2, s2), tpl.unitScale[b + 2]);
                    vProjWSq = vmlaq_n_f32(vProjWSq, vmulq_f32(s3, s3), tpl.unitScale[b + 3]);

                    p0 = c0; p1 = c1; p2 = c2; p3 = c3; p4 = c4;
                }

                const uint32x4_t vSfullU = vsubq_u32(vsubq_u32(botRight, botLeft), vsubq_u32(topRight, topLeft));
                const float32x4_t vSfull = vcvtq_f32_u32(vSfullU);
                const float32x4_t vMeanSq = vmulq_f32(vmulq_f32(vSfull, vSfull), vInvArea);

                alignas(16) float qBuf[4];
                for (int k = 0; k < 4; ++k) {
                    const uint64_t qW = (qBot[x + k + fullColOff] - qBot[x + k]) -
                                        (qTop[x + k + fullColOff] - qTop[x + k]);
                    qBuf[k] = static_cast<float>(qW);
                }
                const float32x4_t vQ = vld1q_f32(qBuf);
                const float32x4_t vVarW = vsubq_f32(vQ, vMeanSq);
                const float32x4_t vVarSlack = vmlaq_f32(vAbsSlack, vQ, vVarRel);
                const float32x4_t vVarHi = vaddq_f32(vVarW, vVarSlack);
                const float32x4_t vVarLo = vmaxq_f32(vZero, vsubq_f32(vVarW, vVarSlack));

                // In ExactParity mode, flag non-flat ill-conditioned windows BEFORE pruning.
                if (checkWindowCond) {
                    const uint32x4_t vIllMask = vandq_u32(
                            vcgtq_f32(vVarHi, vVarEps),
                            vcltq_f32(vVarLo, vmulq_f32(vQ, vdupq_n_f32(illCondRelF))));
                    const uint32_t anyIll = (vgetq_lane_u32(vIllMask, 0) | vgetq_lane_u32(vIllMask, 1) |
                                             vgetq_lane_u32(vIllMask, 2) | vgetq_lane_u32(vIllMask, 3));
                    if (__builtin_expect(anyIll != 0u, 0)) {
                        alignas(16) uint32_t illLanes[4];
                        vst1q_u32(illLanes, vIllMask);
                        for (int lane = 0; lane < 4; ++lane) {
                            if (illLanes[lane] == 0u) continue;
                            const int cx = x + lane;
                            const size_t bIdx = static_cast<size_t>(cy) * stride + cx;
                            const uint64_t qExact = (Q[bIdx + fullRowOff + fullColOff] - Q[bIdx + fullRowOff]) -
                                                    (Q[bIdx + fullColOff] - Q[bIdx]);
                            const uint32_t sExact = (S[bIdx + fullRowOff + fullColOff] - S[bIdx + fullRowOff]) -
                                                    (S[bIdx + fullColOff] - S[bIdx]);
                            const double varExact = static_cast<double>(qExact) -
                                                    static_cast<double>(sExact) * static_cast<double>(sExact) * invAreaD;
                            if (varExact > kMinVar && varExact < kIllCondWindowRelVar * static_cast<double>(qExact)) {
                                res.outcome = OhpcOutcome::FallbackRequired;
                                res.stats.usedFallback = true;
                                res.stats.fallbackReason = "ill_conditioned_window";
                                return res;
                            }
                        }
                    }
                }

                const float32x4_t vSubSlack = vmlaq_f32(vAbsSlack, vaddq_f32(vProjWSq, vMeanSq), vProjSqRel);
                const float32x4_t vSubLo = vmaxq_f32(vZero, vsubq_f32(vsubq_f32(vProjWSq, vMeanSq), vSubSlack));
                const float32x4_t vRemHi = vmaxq_f32(vZero, vsubq_f32(vVarHi, vSubLo));

                const float32x4_t vDotSlack = vmlaq_f32(vAbsSlack, vSfull, vDotRel);
                const float32x4_t vUpper = vaddq_f32(vmlaq_f32(vProjDot, vResNorm, ohpcNeonSqrt(vRemHi)), vDotSlack);
                const float32x4_t vThresh = vmulq_f32(vTauNorm, ohpcNeonSqrt(vVarLo));

                const uint32x4_t vMask = vandq_u32(vcgtq_f32(vVarHi, vVarEps), vcgtq_f32(vUpper, vThresh));
                const uint32_t any = (vgetq_lane_u32(vMask, 0) | vgetq_lane_u32(vMask, 1) |
                                      vgetq_lane_u32(vMask, 2) | vgetq_lane_u32(vMask, 3));
                if (__builtin_expect(any != 0u, 0)) {
                    alignas(16) uint32_t lanes[4];
                    vst1q_u32(lanes, vMask);
                    for (int lane = 0; lane < 4; ++lane) {
                        if (lanes[lane] != 0u && verifyCandidate(x + lane, cy)) {
                            vTauNorm = vdupq_n_f32(currentPruneTau());
                        }
                    }
                }
            }
#endif
            for (; rx < rw; ++rx) {
                verifyCandidate(offX + rx, cy);
            }
        }

        if (illConditionedWindowSeen) {
            res.outcome = OhpcOutcome::FallbackRequired;
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "ill_conditioned_window";
            return res;
        }

        if (std::abs(res.bestScore - minimumConfidence) <= kCorrEps) {
            res.outcome = OhpcOutcome::FallbackRequired;
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "threshold_boundary";
            return res;
        }

        if (res.bestScore > minimumConfidence) {
            if (!decisionOnly &&
                res.secondBestScore > minimumConfidence &&
                (res.bestScore - res.secondBestScore) <= kNearTieDelta) {
                res.outcome = OhpcOutcome::FallbackRequired;
                res.stats.usedFallback = true;
                res.stats.fallbackReason = "near_tie";
                return res;
            }
            res.outcome = OhpcOutcome::Detected;
            return res;
        }

        if (mode == OhpcSearchMode::ExactParity && !decisionOnly) {
            res.outcome = OhpcOutcome::FallbackRequired;
            res.stats.usedFallback = true;
            res.stats.fallbackReason = "exact_miss_metadata";
            return res;
        }

        res.outcome = OhpcOutcome::Miss;
        return res;
    }

} // namespace smartautoclicker::ohpc_exp

#endif // MACRION_ORTHOGONAL_HAAR_ENGINE_HPP
