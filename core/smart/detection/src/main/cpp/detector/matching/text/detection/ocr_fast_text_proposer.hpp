/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_FAST_TEXT_PROPOSER_HPP
#define MACRION_OCR_FAST_TEXT_PROPOSER_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

namespace smartautoclicker {

enum class FastTextProposerStatus {
    Ok,
    EmptyFallback,
    ClutteredFallback,
};

struct FastTextProposerConfig {
    /** Maximum working-image dimension (preserves sharpness while bounding work to <= 960 px). */
    int maxWorkingSide = 960;
    /** Minimum horizontal gradient (|I(x+1)-I(x-1)|) to mark a vertical stroke edge. */
    int edgeThreshold = 42;
    /**
     * Maximum horizontal gap (in working pixels) bridged inside a single text line.
     * When <= 0, scales automatically with working width (clamped to [22, 36]).
     */
    int horizontalGapPx = 0;
    /** Minimum horizontal stroke-edge count required to reject solid borders/single bars. */
    int minHorizontalEdges = 6;
    /** Minimum edge density (edgePixels / (boxW * boxH)) to reject huge sparse frames. */
    float minEdgeDensity = 0.025f;
    /** Minimum component height in working pixels. */
    int minLineHeight = 5;
    /** Maximum component height in working pixels (before stacked-line splitting). */
    int maxLineHeight = 140;
    /** Minimum component width in working pixels. */
    int minLineWidth = 10;
    /** Outward crop padding added in working pixels (clamped to image bounds). */
    int padX = 6;
    int padY = 4;
    /** If more than this many raw candidate boxes survive, signal ClutteredFallback. */
    size_t maxCandidatesBeforeFallback = 48;
    /** If the total proposed box area exceeds this fraction of the screen, signal ClutteredFallback. */
    float maxAreaFractionBeforeFallback = 0.55f;
};

struct FastTextProposerOutput {
    std::vector<cv::Rect> boxes;
    FastTextProposerStatus status = FastTextProposerStatus::Ok;
    size_t rawComponentCount = 0;
};

/**
 * Reusable zero-ncnn scratch buffers for FastTextLineProposer.
 */
struct FastTextProposerWorkspace {
    std::vector<uint8_t> gray;
    std::vector<uint8_t> edgeMask;
    cv::Mat smearedMask;
    cv::Mat labels;
    cv::Mat stats;
    cv::Mat centroids;
    std::vector<int> rowEdges;
    std::vector<cv::Rect> splitBoxes;
};

/**
 * Detector-free single-pass horizontal gradient-energy & stroke-transition text-line proposer.
 *
 * Targets the ~108 ms DBNet neural inference bottleneck on completely fresh, changing UI/game
 * frames where static caches cannot hit. Fuses RGB->luma downsampling, horizontal stroke edge
 * detection, and 1D row-wise run-length smearing into one cache-friendly pass with reusable
 * buffers, then uses connected components + stroke-transition density + vertical valley splitting
 * to propose tight text-line bounding boxes in ~1-2 ms on 1080p frames.
 *
 * Returns a FastTextProposerStatus so hybrid callers can transparently fall back to DBNet
 * on empty, low-contrast, photographic, or heavily textured scenes.
 */
inline FastTextProposerOutput proposeFastTextLines(
        const cv::Mat& rgbImage,
        FastTextProposerWorkspace& ws,
        const FastTextProposerConfig& cfg = {}) {
    FastTextProposerOutput out;
    if (rgbImage.empty() || rgbImage.type() != CV_8UC3 || rgbImage.cols < 4 || rgbImage.rows < 4) {
        out.status = FastTextProposerStatus::EmptyFallback;
        return out;
    }

    const int srcW = rgbImage.cols;
    const int srcH = rgbImage.rows;
    const int longest = std::max(srcW, srcH);
    const int maxSide = std::max(4, cfg.maxWorkingSide);

    // Choose integer stride when possible for fast fused sampling; otherwise compute target size.
    int workW = srcW;
    int workH = srcH;
    int stride = 1;
    if (longest > maxSide) {
        stride = (longest + maxSide - 1) / maxSide;
        workW = std::max(4, srcW / stride);
        workH = std::max(4, srcH / stride);
    }

    const float scaleX = static_cast<float>(srcW) / static_cast<float>(workW);
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(workH);
    const size_t nPix = static_cast<size_t>(workW) * static_cast<size_t>(workH);

    ws.gray.resize(static_cast<size_t>(workW));
    ws.edgeMask.resize(nPix);
    ws.smearedMask.create(workH, workW, CV_8UC1);

    // Fused Pass 1+2: per-row RGB -> integer luma (L1-resident single row), horizontal
    // stroke-edge detection (works for both dark-on-light and light-on-dark themes while
    // ignoring horizontal borders/gradients), and 1D row-wise run-length smearing.
    const int thr = cfg.edgeThreshold;
    const int gap = (cfg.horizontalGapPx > 0)
            ? cfg.horizontalGapPx
            : std::clamp(workW / 28, 22, 36);
    int64_t totalEdges = 0;

    for (int y = 0; y < workH; ++y) {
        const int sy = std::min(srcH - 1, y * stride);
        const uint8_t* srcRow = rgbImage.ptr<uint8_t>(sy);
        uint8_t* gRow = ws.gray.data();
        if (stride == 1) {
            for (int x = 0; x < workW; ++x) {
                const uint8_t* p = srcRow + x * 3;
                gRow[x] = static_cast<uint8_t>((p[0] * 77u + p[1] * 150u + p[2] * 29u) >> 8);
            }
        } else {
            for (int x = 0; x < workW; ++x) {
                const int sx = std::min(srcW - 1, x * stride);
                const uint8_t* p = srcRow + sx * 3;
                gRow[x] = static_cast<uint8_t>((p[0] * 77u + p[1] * 150u + p[2] * 29u) >> 8);
            }
        }

        uint8_t* eRow = ws.edgeMask.data() + static_cast<size_t>(y) * workW;
        uint8_t* sRow = ws.smearedMask.ptr<uint8_t>(y);
        eRow[0] = 0;
        eRow[workW - 1] = 0;
        sRow[0] = 0;
        sRow[workW - 1] = 0;

        bool hasLastEdge = false;
        int lastEdgeX = 0;
        for (int x = 1; x < workW - 1; ++x) {
            const int dx = std::abs(static_cast<int>(gRow[x + 1]) - static_cast<int>(gRow[x - 1]));
            if (dx >= thr) {
                eRow[x] = 1;
                ++totalEdges;
                if (hasLastEdge && x - lastEdgeX <= gap) {
                    const int fillStart = std::max(0, lastEdgeX);
                    std::fill(sRow + fillStart, sRow + x + 1, static_cast<uint8_t>(255));
                } else {
                    sRow[x] = 255;
                }
                lastEdgeX = x;
                hasLastEdge = true;
            } else {
                eRow[x] = 0;
                sRow[x] = 0;
            }
        }
    }

    if (totalEdges < cfg.minHorizontalEdges) {
        out.status = FastTextProposerStatus::EmptyFallback;
        return out;
    }
    // Early-reject heavily textured / noisy photographic frames before connected components.
    if (totalEdges * 100 > static_cast<int64_t>(nPix) * 28) {
        out.status = FastTextProposerStatus::ClutteredFallback;
        return out;
    }

    // Pass 3: connected components on compact uint8 smeared mask.
    const int numLabels = cv::connectedComponentsWithStats(
            ws.smearedMask, ws.labels, ws.stats, ws.centroids, 8, CV_32S);
    out.rawComponentCount = (numLabels > 1) ? static_cast<size_t>(numLabels - 1) : 0;

    auto splitStackedComponent = [&](int bx, int by, int bw, int bh,
                                     std::vector<cv::Rect>& emitted) {
        if (bh < 20) {
            emitted.emplace_back(bx, by, bw, bh);
            return;
        }
        // Compute horizontal edge projection inside the component bounding box.
        ws.rowEdges.assign(static_cast<size_t>(bh), 0);
        int maxRow = 0;
        for (int ry = 0; ry < bh; ++ry) {
            const uint8_t* eRow = ws.edgeMask.data() + static_cast<size_t>(by + ry) * workW;
            int cnt = 0;
            for (int rx = 0; rx < bw; ++rx) cnt += eRow[bx + rx];
            ws.rowEdges[static_cast<size_t>(ry)] = cnt;
            if (cnt > maxRow) maxRow = cnt;
        }
        const int valleyThr = std::max(1, maxRow / 10);
        int start = -1;
        int subCount = 0;
        for (int ry = 0; ry <= bh; ++ry) {
            const bool active = (ry < bh) && (ws.rowEdges[static_cast<size_t>(ry)] > valleyThr);
            if (active && start < 0) {
                start = ry;
            } else if (!active && start >= 0) {
                const int subH = ry - start;
                if (subH >= cfg.minLineHeight) {
                    int subMinX = bx + bw;
                    int subMaxX = bx - 1;
                    for (int sy = by + start; sy < by + ry; ++sy) {
                        const uint8_t* eRow = ws.edgeMask.data() + static_cast<size_t>(sy) * workW;
                        for (int sx = bx; sx < bx + bw; ++sx) {
                            if (eRow[sx]) {
                                if (sx < subMinX) subMinX = sx;
                                if (sx > subMaxX) subMaxX = sx;
                            }
                        }
                    }
                    if (subMaxX >= subMinX) {
                        emitted.emplace_back(subMinX, by + start, subMaxX - subMinX + 1, subH);
                        ++subCount;
                    }
                }
                start = -1;
            }
        }
        if (subCount == 0) {
            emitted.emplace_back(bx, by, bw, bh);
        }
    };

    std::vector<cv::Rect> workBoxes;
    workBoxes.reserve(std::min<size_t>(out.rawComponentCount, 64));

    int64_t totalProposedArea = 0;
    const int64_t workArea = static_cast<int64_t>(workW) * static_cast<int64_t>(workH);
    bool hadOversizedBlob = false;

    for (int label = 1; label < numLabels; ++label) {
        const int bx = ws.stats.at<int>(label, cv::CC_STAT_LEFT);
        const int by = ws.stats.at<int>(label, cv::CC_STAT_TOP);
        const int bw = ws.stats.at<int>(label, cv::CC_STAT_WIDTH);
        const int bh = ws.stats.at<int>(label, cv::CC_STAT_HEIGHT);

        if (bh > cfg.maxLineHeight && bw > cfg.minLineWidth * 2 &&
            ws.stats.at<int>(label, cv::CC_STAT_AREA) > workArea / 10) {
            hadOversizedBlob = true;
            continue;
        }
        if (bh < cfg.minLineHeight || bh > cfg.maxLineHeight || bw < cfg.minLineWidth) {
            continue;
        }

        // Count actual stroke edges inside this box to reject hollow borders / single bars.
        int edgeCount = 0;
        int minEx = bx + bw, maxEx = bx - 1;
        int minEy = by + bh, maxEy = by - 1;
        for (int y = by; y < by + bh; ++y) {
            const uint8_t* eRow = ws.edgeMask.data() + static_cast<size_t>(y) * workW;
            const int* lRow = ws.labels.ptr<int>(y);
            for (int x = bx; x < bx + bw; ++x) {
                if (eRow[x] && lRow[x] == label) {
                    ++edgeCount;
                    if (x < minEx) minEx = x;
                    if (x > maxEx) maxEx = x;
                    if (y < minEy) minEy = y;
                    if (y > maxEy) maxEy = y;
                }
            }
        }
        if (edgeCount < cfg.minHorizontalEdges || maxEx < minEx || maxEy < minEy) {
            continue;
        }

        const int tx = minEx;
        const int ty = minEy;
        const int tw = maxEx - minEx + 1;
        const int th = maxEy - minEy + 1;
        const float density = static_cast<float>(edgeCount) / static_cast<float>(std::max(1, tw * th));
        if (density < cfg.minEdgeDensity) {
            continue;
        }
        // Reject extreme vertical pillars (e.g. scrollbars / tall divider bars).
        if (th > tw * 3 && th > 24) {
            continue;
        }

        ws.splitBoxes.clear();
        splitStackedComponent(tx, ty, tw, th, ws.splitBoxes);
        for (const auto& sb : ws.splitBoxes) {
            if (sb.height < cfg.minLineHeight || sb.width < cfg.minLineWidth) continue;
            totalProposedArea += static_cast<int64_t>(sb.width) * static_cast<int64_t>(sb.height);
            workBoxes.push_back(sb);
        }
    }

    if (hadOversizedBlob) {
        out.status = FastTextProposerStatus::ClutteredFallback;
        return out;
    }

    if (workBoxes.empty()) {
        out.status = FastTextProposerStatus::EmptyFallback;
        return out;
    }

    if (workBoxes.size() > cfg.maxCandidatesBeforeFallback ||
        static_cast<float>(totalProposedArea) > static_cast<float>(workArea) * cfg.maxAreaFractionBeforeFallback) {
        out.status = FastTextProposerStatus::ClutteredFallback;
        return out;
    }

    // Map working-space boxes outward to original ROI coordinates with slight glyph margin.
    out.boxes.reserve(workBoxes.size());
    for (const auto& wb : workBoxes) {
        const int left = std::clamp(static_cast<int>(std::floor((wb.x - cfg.padX) * scaleX)), 0, srcW);
        const int top = std::clamp(static_cast<int>(std::floor((wb.y - cfg.padY) * scaleY)), 0, srcH);
        const int right = std::clamp(static_cast<int>(std::ceil((wb.x + wb.width + cfg.padX) * scaleX)), 0, srcW);
        const int bottom = std::clamp(static_cast<int>(std::ceil((wb.y + wb.height + cfg.padY) * scaleY)), 0, srcH);
        if (right > left && bottom > top) {
            out.boxes.emplace_back(left, top, right - left, bottom - top);
        }
    }

    // Sort top-to-bottom, left-to-right for deterministic reading order.
    std::sort(out.boxes.begin(), out.boxes.end(), [](const cv::Rect& a, const cv::Rect& b) {
        if (std::abs(a.y - b.y) > std::min(a.height, b.height) / 2) return a.y < b.y;
        return a.x < b.x;
    });

    out.status = out.boxes.empty() ? FastTextProposerStatus::EmptyFallback : FastTextProposerStatus::Ok;
    return out;
}

} // namespace smartautoclicker

#endif // MACRION_OCR_FAST_TEXT_PROPOSER_HPP
