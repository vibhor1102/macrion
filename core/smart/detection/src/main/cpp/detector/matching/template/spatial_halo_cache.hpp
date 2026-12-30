#pragma once

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

#include "../../../../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "hsv_window_search.hpp"

namespace smartautoclicker::exp {

/**
 * Exact spatial dirty-tile halo cache (Hunter 2) + Color-First HSV pre-pass (Hunter 1 Scheme B).
 *
 * For a condition with ROI R and template size (tw, th), a changed source tile of size T=64
 * can ONLY affect output coordinates (x, y) in the dilated rectangle:
 *   X in [px0 - tw + 1, px1 - 1], Y in [py0 - th + 1, py1 - 1].
 *
 * By storing a 16-byte OutputTileSummary per 64x64 output tile (~10.1 KiB per full-screen
 * condition on 1080x2400), moving content only recomputes the tiny affected halo (~1.8-3.4%)
 * instead of the whole screen — working equally well for absent/negative, tiny, flat, and
 * decoy conditions with canonical row-major tie-breaking.
 */
struct OutputTileSummary {
    float bestScore = -std::numeric_limits<float>::infinity();
    uint16_t bestX = 0;  // relative to ROI
    uint16_t bestY = 0;  // relative to ROI
    uint8_t hasEligible = 0;
    uint8_t pad[3] = {0, 0, 0};
};

struct HaloMatchResult {
    bool found = false;
    int x = 0;  // screen space
    int y = 0;  // screen space
    double score = 0.0;
    size_t scratchMatrixBytes = 0;
    int dirtyOutputTiles = 0;
    int totalOutputTiles = 0;
    bool colorPrePassRejected = false;
    bool fullRecompute = false;
};

struct SpatialHaloCache {
    static constexpr int kOutTileSize = 64;

    uint64_t cachedGen = 0;
    cv::Rect roi;
    int tw = 0;
    int th = 0;
    int outW = 0;
    int outH = 0;
    int outGridW = 0;
    int outGridH = 0;
    int threshold = 0;
    bool flatTemplate = false;
    std::vector<OutputTileSummary> tiles;

    void reset() {
        cachedGen = 0;
        roi = cv::Rect();
        tw = th = outW = outH = outGridW = outGridH = threshold = 0;
        flatTemplate = false;
        tiles.clear();
    }

    size_t metadataBytes() const {
        return tiles.size() * sizeof(OutputTileSummary);
    }

    static bool isBetterCandidate(
            float candScore, int candX, int candY,
            float bestScore, int bestX, int bestY,
            bool hasBest
    ) {
        if (!hasBest) return true;
        if (candScore > bestScore) return true;
        if (candScore < bestScore) return false;
        if (candY < bestY) return true;
        if (candY > bestY) return false;
        return candX < bestX;
    }

    // Evaluates exact eligibility + HSV acceptance for a rectangular output region [ox0..ox1] x [oy0..oy1]
    // relative to roi, writing canonical best candidates into covered OutputTileSummary entries.
    static void computeAndPopulateBox(
            const cv::Mat& screenRgba,
            const cv::Mat& screenGray,
            const cv::Mat& tplRgba,
            const cv::Mat& tplGray,
            const std::array<double, 3>& targetHsvMean,
            const cv::Rect& roi,
            int threshold,
            bool flatTemplate,
            int bx0, int by0, int bx1, int by1,
            int outGridW,
            std::vector<OutputTileSummary>& outTiles,
            size_t& outPeakMatrixBytes,
            bool& outColorRejected,
            bool allowColorPrePass
    ) {
        const int tw = tplGray.cols;
        const int th = tplGray.rows;
        const int boxOutW = bx1 - bx0 + 1;
        const int boxOutH = by1 - by0 + 1;
        if (boxOutW <= 0 || boxOutH <= 0) return;

        const int effectiveThreshold = std::max(threshold, 1);
        const double minimumConfidence = (100.0 - effectiveThreshold) / 100.0;
        const cv::Rect inRect(roi.x + bx0, roi.y + by0, boxOutW + tw - 1, boxOutH + th - 1);
        const cv::Mat colorCrop = screenRgba(inRect);

        // Clear all tiles covered by this box (callers expand to full tile boundaries).
        const int otx0 = bx0 / kOutTileSize;
        const int otx1 = bx1 / kOutTileSize;
        const int oty0 = by0 / kOutTileSize;
        const int oty1 = by1 / kOutTileSize;
        for (int oty = oty0; oty <= oty1; ++oty) {
            const size_t base = static_cast<size_t>(oty) * outGridW;
            for (int otx = otx0; otx <= otx1; ++otx) {
                outTiles[base + otx] = OutputTileSummary{};
            }
        }

        // Exact Color-First HSV pre-pass (Hunter 1 Scheme B) on large boxes (e.g. cold start / scroll).
        if (allowColorPrePass && boxOutW * boxOutH >= 65536) {
            cv::Mat rowRgb;
            const bool anyColor = smartautoclicker::hasAnyColorValidCandidateWithRowFiller(
                    [&](int y, uint8_t* dst) {
                        const cv::Mat srcRow = colorCrop.row(y);
                        cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                        cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                        cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                    },
                    colorCrop.cols,
                    colorCrop.rows,
                    tw,
                    th,
                    targetHsvMean,
                    effectiveThreshold,
                    1e-6);
            if (!anyColor) {
                outColorRejected = true;
                return;
            }
        }

        // Run exact OpenCV matchTemplate on the input crop.
        cv::Mat res;
        cv::matchTemplate(
                flatTemplate ? colorCrop : screenGray(inRect),
                flatTemplate ? tplRgba : tplGray,
                res,
                flatTemplate ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
        if (flatTemplate) {
            const double maxError = 255.0 * 255.0 * tplRgba.total() * tplRgba.channels();
            res.convertTo(res, CV_32F, -1.0 / maxError, 1.0);
        }
        outPeakMatrixBytes = std::max(outPeakMatrixBytes, static_cast<size_t>(res.total()) * res.elemSize());

        auto eligible = [&](double rank) {
            return std::isfinite(rank) && (flatTemplate || rank > minimumConfidence);
        };

        // Fast per-tile summary scan: only invoke ring-buffered HSV check on tiles that
        // actually contain at least one eligible candidate.
        for (int oty = oty0; oty <= oty1; ++oty) {
            const int tyStart = std::max(by0, oty * kOutTileSize);
            const int tyEnd = std::min(by1, (oty + 1) * kOutTileSize - 1);
            for (int otx = otx0; otx <= otx1; ++otx) {
                const int txStart = std::max(bx0, otx * kOutTileSize);
                const int txEnd = std::min(bx1, (otx + 1) * kOutTileSize - 1);

                const cv::Rect localTileOut(txStart - bx0, tyStart - by0,
                                            txEnd - txStart + 1, tyEnd - tyStart + 1);
                const cv::Mat tileRes = res(localTileOut);

                double maxRank = 0.0;
                cv::Point maxLoc;
                cv::minMaxLoc(tileRes, nullptr, &maxRank, nullptr, &maxLoc);
                if (!std::isfinite(maxRank) || (!flatTemplate && maxRank <= minimumConfidence)) {
                    continue;
                }

                // Single-peak HSV fast check (matches production TemplateMatcher fast path).
                const int absLocalX = localTileOut.x + maxLoc.x;
                const int absLocalY = localTileOut.y + maxLoc.y;
                cv::Mat roiRgb, roiHsv;
                cv::cvtColor(colorCrop(cv::Rect(absLocalX, absLocalY, tw, th)), roiRgb, cv::COLOR_RGBA2RGB);
                cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
                const cv::Scalar m = cv::mean(roiHsv);
                if (smartautoclicker::computeHsvColorDiff({m[0], m[1], m[2]}, targetHsvMean) <= effectiveThreshold) {
                    OutputTileSummary& s = outTiles[static_cast<size_t>(oty) * outGridW + otx];
                    s.hasEligible = 1;
                    s.bestScore = static_cast<float>(maxRank);
                    s.bestX = static_cast<uint16_t>(bx0 + absLocalX);
                    s.bestY = static_cast<uint16_t>(by0 + absLocalY);
                    continue;
                }

                // Decoy fallback scoped ONLY to this single tile (ring-buffered HSV row filler).
                const cv::Rect tileIn(localTileOut.x, localTileOut.y,
                                      localTileOut.width + tw - 1, localTileOut.height + th - 1);
                const cv::Mat tileColor = colorCrop(tileIn);
                cv::Mat rowRgb;
                const auto search = smartautoclicker::findBestColorValidCandidateWithRowFiller(
                        [&](int y, uint8_t* dst) {
                            const cv::Mat srcRow = tileColor.row(y);
                            cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                            cv::Mat dstHsv(1, tileColor.cols, CV_8UC3, dst);
                            cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                        },
                        tileColor.cols,
                        tileColor.rows,
                        tw,
                        th,
                        tileRes.ptr<float>(0),
                        tileRes.step / sizeof(float),
                        tileRes.rows,
                        tileRes.cols,
                        targetHsvMean,
                        effectiveThreshold,
                        flatTemplate,
                        minimumConfidence);
                if (search.found) {
                    OutputTileSummary& s = outTiles[static_cast<size_t>(oty) * outGridW + otx];
                    s.hasEligible = 1;
                    s.bestScore = static_cast<float>(search.bestRank);
                    s.bestX = static_cast<uint16_t>(txStart + search.bestX);
                    s.bestY = static_cast<uint16_t>(tyStart + search.bestY);
                }
            }
        }
        (void)eligible;
    }

    HaloMatchResult match(
            const cv::Mat& screenRgba,
            const cv::Mat& screenGray,
            const cv::Mat& tplRgba,
            const cv::Mat& tplGray,
            const std::array<double, 3>& targetHsvMean,
            const cv::Rect& queryRoi,
            int queryThreshold,
            bool isFlat,
            const macrion::display::exp::TileVersionGrid& grid,
            uint64_t frameGen,
            bool allowColorPrePass = true
    ) {
        HaloMatchResult out;
        const int effectiveThreshold = std::max(queryThreshold, 1);
        const int qTw = tplGray.cols;
        const int qTh = tplGray.rows;
        const int qOutW = queryRoi.width - qTw + 1;
        const int qOutH = queryRoi.height - qTh + 1;
        if (qOutW <= 0 || qOutH <= 0) return out;

        const bool configMatches =
                cachedGen > 0 && cachedGen <= frameGen &&
                roi == queryRoi && tw == qTw && th == qTh &&
                threshold == effectiveThreshold && flatTemplate == isFlat;

        if (!configMatches) {
            roi = queryRoi;
            tw = qTw;
            th = qTh;
            outW = qOutW;
            outH = qOutH;
            outGridW = (outW + kOutTileSize - 1) / kOutTileSize;
            outGridH = (outH + kOutTileSize - 1) / kOutTileSize;
            threshold = effectiveThreshold;
            flatTemplate = isFlat;
            tiles.assign(static_cast<size_t>(outGridW) * static_cast<size_t>(outGridH), OutputTileSummary{});
            cachedGen = 0;
        }
        out.totalOutputTiles = outGridW * outGridH;

        if (cachedGen > 0 && grid.frameMaxVersion <= cachedGen) {
            // Entire frame unchanged since cachedGen — O(tiles) reduction only!
            return reduceGlobalBest(out);
        }

        // Collect dirty output tiles by dilating dirty source tiles by (-tw+1, -th+1)..(0, 0).
        if (cachedGen == 0) {
            out.fullRecompute = true;
            out.dirtyOutputTiles = out.totalOutputTiles;
            computeAndPopulateBox(
                    screenRgba, screenGray, tplRgba, tplGray, targetHsvMean,
                    roi, threshold, flatTemplate,
                    0, 0, outW - 1, outH - 1,
                    outGridW, tiles, out.scratchMatrixBytes, out.colorPrePassRejected,
                    allowColorPrePass);
            cachedGen = frameGen;
            return reduceGlobalBest(out);
        }

        std::vector<uint8_t> dirtyMask(tiles.size(), 0);
        int dirtyCount = 0;
        const int srcT = macrion::display::exp::TileVersionGrid::kTileSize;
        for (int ty = 0; ty < grid.gridH; ++ty) {
            if (grid.rowMaxVersion[static_cast<size_t>(ty)] <= cachedGen) continue;
            const int py0 = ty * srcT;
            const int py1 = std::min(py0 + srcT, grid.height);
            const int oy0 = std::max(0, (py0 - th + 1) - roi.y);
            const int oy1 = std::min(outH - 1, (py1 - 1) - roi.y);
            if (oy0 > oy1) continue;
            const int oty0 = oy0 / kOutTileSize;
            const int oty1 = oy1 / kOutTileSize;

            const size_t srcRowBase = static_cast<size_t>(ty) * grid.gridW;
            for (int tx = 0; tx < grid.gridW; ++tx) {
                if (grid.tileVersion[srcRowBase + tx] <= cachedGen) continue;
                const int px0 = tx * srcT;
                const int px1 = std::min(px0 + srcT, grid.width);
                const int ox0 = std::max(0, (px0 - tw + 1) - roi.x);
                const int ox1 = std::min(outW - 1, (px1 - 1) - roi.x);
                if (ox0 > ox1) continue;
                const int otx0 = ox0 / kOutTileSize;
                const int otx1 = ox1 / kOutTileSize;

                for (int oty = oty0; oty <= oty1; ++oty) {
                    const size_t dstRowBase = static_cast<size_t>(oty) * outGridW;
                    for (int otx = otx0; otx <= otx1; ++otx) {
                        if (!dirtyMask[dstRowBase + otx]) {
                            dirtyMask[dstRowBase + otx] = 1;
                            ++dirtyCount;
                        }
                    }
                }
            }
        }

        out.dirtyOutputTiles = dirtyCount;
        if (dirtyCount == 0) {
            cachedGen = frameGen;
            return reduceGlobalBest(out);
        }

        // If >= 45% of output tiles are dirty (scroll/transition), do a single full-ROI recompute.
        if (dirtyCount * 100 >= out.totalOutputTiles * 45) {
            out.fullRecompute = true;
            computeAndPopulateBox(
                    screenRgba, screenGray, tplRgba, tplGray, targetHsvMean,
                    roi, threshold, flatTemplate,
                    0, 0, outW - 1, outH - 1,
                    outGridW, tiles, out.scratchMatrixBytes, out.colorPrePassRejected,
                    allowColorPrePass);
            cachedGen = frameGen;
            return reduceGlobalBest(out);
        }

        // Incremental recompute: extract tight bounding boxes of contiguous dirty row-spans
        // (avoids merging distant changes like C0 disappearing + C1 moving into one huge box).
        std::vector<uint8_t> visited(tiles.size(), 0);
        for (int oty = 0; oty < outGridH; ++oty) {
            for (int otx = 0; otx < outGridW; ++otx) {
                const size_t idx = static_cast<size_t>(oty) * outGridW + otx;
                if (!dirtyMask[idx] || visited[idx]) continue;

                // BFS flood-fill connected component of dirty output tiles (8-connected).
                int minTx = otx, maxTx = otx, minTy = oty, maxTy = oty;
                std::vector<std::pair<int, int>> stack;
                stack.emplace_back(otx, oty);
                visited[idx] = 1;
                while (!stack.empty()) {
                    const auto [cx, cy] = stack.back();
                    stack.pop_back();
                    minTx = std::min(minTx, cx);
                    maxTx = std::max(maxTx, cx);
                    minTy = std::min(minTy, cy);
                    maxTy = std::max(maxTy, cy);
                    for (int dy = -1; dy <= 1; ++dy) {
                        const int ny = cy + dy;
                        if (ny < 0 || ny >= outGridH) continue;
                        for (int dx = -1; dx <= 1; ++dx) {
                            const int nx = cx + dx;
                            if (nx < 0 || nx >= outGridW) continue;
                            const size_t nIdx = static_cast<size_t>(ny) * outGridW + nx;
                            if (dirtyMask[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = 1;
                                stack.emplace_back(nx, ny);
                            }
                        }
                    }
                }

                // Expand box to full output-tile boundaries so summaries remain exact.
                const int bx0 = minTx * kOutTileSize;
                const int by0 = minTy * kOutTileSize;
                const int bx1 = std::min(outW - 1, (maxTx + 1) * kOutTileSize - 1);
                const int by1 = std::min(outH - 1, (maxTy + 1) * kOutTileSize - 1);
                computeAndPopulateBox(
                        screenRgba, screenGray, tplRgba, tplGray, targetHsvMean,
                        roi, threshold, flatTemplate,
                        bx0, by0, bx1, by1,
                        outGridW, tiles, out.scratchMatrixBytes, out.colorPrePassRejected,
                        /*allowColorPrePass=*/false);
            }
        }

        cachedGen = frameGen;
        return reduceGlobalBest(out);
    }

private:
    HaloMatchResult reduceGlobalBest(HaloMatchResult out) const {
        bool hasBest = false;
        float bestScore = -std::numeric_limits<float>::infinity();
        int bestX = 0;
        int bestY = 0;
        for (const OutputTileSummary& s : tiles) {
            if (!s.hasEligible) continue;
            if (isBetterCandidate(s.bestScore, s.bestX, s.bestY, bestScore, bestX, bestY, hasBest)) {
                hasBest = true;
                bestScore = s.bestScore;
                bestX = s.bestX;
                bestY = s.bestY;
            }
        }
        if (hasBest) {
            out.found = true;
            out.x = roi.x + bestX;
            out.y = roi.y + bestY;
            out.score = flatTemplate ? 1.0 : static_cast<double>(bestScore);
        }
        return out;
    }
};

}  // namespace smartautoclicker::exp
