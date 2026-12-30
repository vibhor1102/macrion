#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"
#include "../../main/cpp/detector/matching/template/spatial_halo_cache.hpp"

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

double percentile(std::vector<double> values, double p) {
    if (values.empty()) return 0.0;
    std::sort(values.begin(), values.end());
    const size_t idx = std::min(values.size() - 1, static_cast<size_t>(std::floor(p * (values.size() - 1))));
    return values[idx];
}

cv::Mat makeIcon(int w, int h, cv::Scalar bg, cv::Scalar fg, int ringThickness = 6) {
    cv::Mat m(h, w, CV_8UC4, bg);
    cv::rectangle(m, cv::Rect(4, 4, w - 8, h - 8), fg, ringThickness);
    cv::circle(m, cv::Point(w / 2, h / 2), std::min(w, h) / 4, fg, -1);
    return m;
}

cv::Mat makeSyntheticScreen(int w, int h, cv::Scalar base = cv::Scalar(28, 32, 42, 255)) {
    cv::Mat screen(h, w, CV_8UC4, base);
    const cv::Scalar lineCol(base[0] + 10, base[1] + 10, base[2] + 12, 255);
    for (int y = 0; y < h; y += 96) {
        cv::line(screen, cv::Point(0, y), cv::Point(w, y), lineCol, 1);
    }
    for (int x = 0; x < w; x += 96) {
        cv::line(screen, cv::Point(x, 0), cv::Point(x, h), lineCol, 1);
    }
    return screen;
}

void blit(cv::Mat& dst, const cv::Mat& src, int x, int y) {
    if (x < 0 || y < 0 || x + src.cols > dst.cols || y + src.rows > dst.rows) return;
    src.copyTo(dst(cv::Rect(x, y, src.cols, src.rows)));
}

std::array<double, 3> computeHsvMean(const cv::Mat& rgba) {
    cv::Mat rgb, hsv;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    return {m[0], m[1], m[2]};
}

struct ExactMatch {
    bool found = false;
    int x = 0;
    int y = 0;
    double score = 0.0;
};

struct ConditionSpec {
    std::string id;
    cv::Mat rgba;
    cv::Mat gray;
    std::array<double, 3> hsvMean{};
    int threshold = 10;
    cv::Rect roi;
    bool isFlat = false;
};

ConditionSpec makeCond(const std::string& id, const cv::Mat& rgba, int threshold, cv::Rect roi, bool isFlat = false) {
    ConditionSpec c;
    c.id = id;
    c.rgba = rgba;
    cv::cvtColor(rgba, c.gray, cv::COLOR_RGBA2GRAY);
    c.hsvMean = computeHsvMean(rgba);
    c.threshold = threshold;
    c.roi = roi;
    c.isFlat = isFlat;
    return c;
}

// Exact production TemplateMatcher::matchTemplate + parseMatchingResult
ExactMatch runExactProdMatcher(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const ConditionSpec& cond,
        size_t* outMatrixBytes = nullptr
) {
    ExactMatch out;
    const cv::Mat colorCrop = screenRgba(cond.roi);
    const cv::Mat grayCrop = screenGray(cond.roi);
    const int effectiveThreshold = std::max(cond.threshold, 1);
    const double minimumConfidence = (100.0 - effectiveThreshold) / 100.0;

    cv::Mat res;
    cv::matchTemplate(
            cond.isFlat ? colorCrop : grayCrop,
            cond.isFlat ? cond.rgba : cond.gray,
            res,
            cond.isFlat ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
    if (cond.isFlat) {
        const double maxError = 255.0 * 255.0 * cond.rgba.total() * cond.rgba.channels();
        res.convertTo(res, CV_32F, -1.0 / maxError, 1.0);
    }
    if (outMatrixBytes) {
        *outMatrixBytes = std::max(*outMatrixBytes, static_cast<size_t>(res.total()) * res.elemSize());
    }

    double highestRank = 0.0;
    cv::Point highestLoc;
    cv::minMaxLoc(res, nullptr, &highestRank, nullptr, &highestLoc);
    const auto size = cond.gray.size();
    const auto eligible = [&](double rank) {
        return std::isfinite(rank) && (cond.isFlat || rank > minimumConfidence);
    };

    if (std::isfinite(highestRank)) {
        if (!eligible(highestRank)) return out;
        if (smartautoclicker::exp::isColorMatch(
                colorCrop, cv::Rect(highestLoc, size), cond.hsvMean, effectiveThreshold)) {
            out.found = true;
            out.x = cond.roi.x + highestLoc.x;
            out.y = cond.roi.y + highestLoc.y;
            out.score = cond.isFlat ? 1.0 : highestRank;
            return out;
        }
    }

    cv::Mat rowRgb;
    const smartautoclicker::HsvWindowSearchResult search =
            smartautoclicker::findBestColorValidCandidateWithRowFiller(
                    [&](int y, uint8_t* dst) {
                        const cv::Mat srcRow = colorCrop.row(y);
                        cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                        cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                        cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                    },
                    colorCrop.cols,
                    colorCrop.rows,
                    size.width,
                    size.height,
                    res.ptr<float>(0),
                    res.step / sizeof(float),
                    res.rows,
                    res.cols,
                    cond.hsvMean,
                    effectiveThreshold,
                    cond.isFlat,
                    minimumConfidence);
    if (search.found) {
        out.found = true;
        out.x = cond.roi.x + search.bestX;
        out.y = cond.roi.y + search.bestY;
        out.score = cond.isFlat ? 1.0 : search.bestRank;
    }
    return out;
}

void runHaloSuite(
        const std::string& label,
        const std::vector<cv::Mat>& frames,
        const std::vector<ConditionSpec>& conditions,
        bool checkDecoyRange = false
) {
    const int kW = frames[0].cols;
    const int kH = frames[0].rows;
    const int kFrames = static_cast<int>(frames.size());

    // 1. Exact production baseline
    std::vector<double> baseMs;
    size_t basePeakMat = 0;
    std::vector<std::vector<ExactMatch>> baseRes(kFrames, std::vector<ExactMatch>(conditions.size()));
    for (int f = 0; f < kFrames; ++f) {
        const auto t0 = Clock::now();
        cv::Mat gray;
        cv::cvtColor(frames[f], gray, cv::COLOR_RGBA2GRAY);
        for (size_t i = 0; i < conditions.size(); ++i) {
            baseRes[f][i] = runExactProdMatcher(frames[f], gray, conditions[i], &basePeakMat);
        }
        baseMs.push_back(msSince(t0));
    }

    // 2. Exact SpatialHaloCache + Color-First Scheme B pre-pass (on cold/scroll boxes)
    std::vector<double> haloMs;
    std::vector<double> steadyHaloMs;
    size_t coldPeakMat = 0;
    size_t steadyPeakMat = 0;
    int colorPrePassSkips = 0;
    int totalDirtyTiles = 0;
    int totalPossibleTiles = 0;

    macrion::display::exp::TileVersionGrid grid;
    grid.reset(kW, kH);
    cv::Mat dstBuffer(kH, kW, CV_8UC4, cv::Scalar(0, 0, 0, 0));
    std::vector<smartautoclicker::exp::SpatialHaloCache> caches(conditions.size());
    std::vector<std::vector<ExactMatch>> haloRes(kFrames, std::vector<ExactMatch>(conditions.size()));

    for (int f = 0; f < kFrames; ++f) {
        const uint64_t gen = static_cast<uint64_t>(f + 1);
        const auto t0 = Clock::now();
        if (f == 0) {
            grid.copyAllAndMarkDirty(
                    frames[f].data, static_cast<int>(frames[f].step),
                    dstBuffer.data, static_cast<int>(dstBuffer.step), gen);
        } else {
            grid.copyAndUpdateRowMajor(
                    frames[f].data, static_cast<int>(frames[f].step),
                    dstBuffer.data, static_cast<int>(dstBuffer.step), gen);
        }
        cv::Mat gray;
        cv::cvtColor(dstBuffer, gray, cv::COLOR_RGBA2GRAY);
        for (size_t i = 0; i < conditions.size(); ++i) {
            const auto r = caches[i].match(
                    dstBuffer, gray,
                    conditions[i].rgba, conditions[i].gray, conditions[i].hsvMean,
                    conditions[i].roi, conditions[i].threshold, conditions[i].isFlat,
                    grid, gen, /*allowColorPrePass=*/true);
            haloRes[f][i] = {r.found, r.x, r.y, r.score};
            if (r.colorPrePassRejected) ++colorPrePassSkips;
            if (f == 0) {
                coldPeakMat = std::max(coldPeakMat, r.scratchMatrixBytes);
            } else {
                steadyPeakMat = std::max(steadyPeakMat, r.scratchMatrixBytes);
                totalDirtyTiles += r.dirtyOutputTiles;
                totalPossibleTiles += r.totalOutputTiles;
            }
        }
        const double elapsed = msSince(t0);
        haloMs.push_back(elapsed);
        if (f > 0) steadyHaloMs.push_back(elapsed);
    }

    int total = 0, exactMatch = 0, mismatches = 0;
    int decoyBase = 0, decoyHalo = 0;
    for (int f = 0; f < kFrames; ++f) {
        for (size_t i = 0; i < conditions.size(); ++i) {
            ++total;
            const auto& b = baseRes[f][i];
            const auto& o = haloRes[f][i];
            if (checkDecoyRange && i == 0 && f >= 15 && f < 25) {
                if (b.found) ++decoyBase;
                if (o.found) ++decoyHalo;
            }
            const bool same = (b.found == o.found) && (!b.found || (b.x == o.x && b.y == o.y));
            if (same) {
                ++exactMatch;
            } else {
                ++mismatches;
                if (mismatches <= 10) {
                    std::cout << "  MISMATCH [" << label << "] f=" << f << " cond=" << conditions[i].id
                              << " base=(f=" << b.found << ",x=" << b.x << ",y=" << b.y << ",s=" << b.score << ")"
                              << " halo=(f=" << o.found << ",x=" << o.x << ",y=" << o.y << ",s=" << o.score << ")\n";
                }
            }
        }
    }

    size_t metaBytes = grid.metadataBytes();
    for (const auto& c : caches) metaBytes += c.metadataBytes();

    const double baseMed = percentile(baseMs, 0.50);
    const double baseP95 = percentile(baseMs, 0.95);
    const double haloMed = percentile(haloMs, 0.50);
    const double haloP95 = percentile(haloMs, 0.95);
    const double steadyMed = percentile(steadyHaloMs, 0.50);
    const double steadyP95 = percentile(steadyHaloMs, 0.95);

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "\n=== " << label << " ===\n";
    std::cout << "Parity: " << exactMatch << "/" << total << " (mismatches=" << mismatches << ")\n";
    if (checkDecoyRange) {
        std::cout << "C0 decoy frames (15..24): base=" << decoyBase << "/10, halo=" << decoyHalo << "/10\n";
    }
    std::cout << "Baseline (exact prod):  median=" << baseMed << " ms, p95=" << baseP95
              << " ms, peakMat=" << (basePeakMat / 1024.0) << " KiB\n";
    std::cout << "Halo+ColorPrePass all:  median=" << haloMed << " ms, p95=" << haloP95
              << " ms, coldPeakMat=" << (coldPeakMat / 1024.0) << " KiB\n";
    std::cout << "Halo steady (f>=1):     median=" << steadyMed << " ms, p95=" << steadyP95
              << " ms, steadyPeakMat=" << (steadyPeakMat / 1024.0) << " KiB\n";
    std::cout << "Speedup (all frames):   median=" << (baseMed / std::max(haloMed, 0.001))
              << "x, p95=" << (baseP95 / std::max(haloP95, 0.001)) << "x\n";
    std::cout << "Speedup (steady f>=1):  median=" << (baseMed / std::max(steadyMed, 0.001))
              << "x, p95=" << (baseP95 / std::max(steadyP95, 0.001)) << "x\n";
    std::cout << "Dirty output tiles:     " << totalDirtyTiles << "/" << totalPossibleTiles
              << " (" << (100.0 * totalDirtyTiles / std::max(1, totalPossibleTiles)) << "%)"
              << ", colorPrePassSkips=" << colorPrePassSkips
              << ", metaBytes=" << (metaBytes / 1024.0) << " KiB\n";
}

// Suite C: Multi-template negative-heavy cold-start comparison on OpenCV 4.13.0
void runColdStartComparison(int w, int h) {
    const cv::Mat screen = makeSyntheticScreen(w, h);
    const std::vector<cv::Mat> tpls = {
            makeIcon(96, 96, cv::Scalar(200, 40, 60, 255), cv::Scalar(255, 255, 255, 255)),
            makeIcon(88, 88, cv::Scalar(40, 200, 80, 255), cv::Scalar(240, 255, 240, 255)),
            makeIcon(80, 80, cv::Scalar(220, 120, 40, 255), cv::Scalar(255, 255, 255, 255)),
            makeIcon(72, 72, cv::Scalar(180, 60, 200, 255), cv::Scalar(255, 255, 255, 255)),
            makeIcon(64, 64, cv::Scalar(220, 200, 40, 255), cv::Scalar(20, 20, 20, 255)),
    };
    std::vector<ConditionSpec> conds;
    for (size_t i = 0; i < tpls.size(); ++i) {
        conds.push_back(makeCond("N" + std::to_string(i), tpls[i], 10, cv::Rect(0, 0, w, h)));
    }

    // 1. Repeated cv::matchTemplate
    cv::Mat gray;
    cv::cvtColor(screen, gray, cv::COLOR_RGBA2GRAY);
    const auto t0 = Clock::now();
    for (const auto& c : conds) {
        cv::Mat res;
        cv::matchTemplate(gray, c.gray, res, cv::TM_CCOEFF_NORMED);
        double mx = 0;
        cv::minMaxLoc(res, nullptr, &mx);
        (void)mx;
    }
    const double repeatMs = msSince(t0);

    // 2. Color-First HSV Pre-Pass (Hunter 1 Scheme B)
    const auto t1 = Clock::now();
    int rejected = 0;
    for (const auto& c : conds) {
        cv::Mat rowRgb;
        const bool any = smartautoclicker::hasAnyColorValidCandidateWithRowFiller(
                [&](int y, uint8_t* dst) {
                    cv::cvtColor(screen.row(y), rowRgb, cv::COLOR_RGBA2RGB);
                    cv::Mat dstHsv(1, screen.cols, CV_8UC3, dst);
                    cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                },
                screen.cols, screen.rows, c.gray.cols, c.gray.rows, c.hsvMean, 10, 1e-6);
        if (!any) ++rejected;
    }
    const double colorPrePassMs = msSince(t1);

    // 3. Shared-screen CCS DFT + cv::integral (Hunter 4)
    const auto t2 = Clock::now();
    cv::Mat screenF, screenDft, sumI, sumSqI;
    gray.convertTo(screenF, CV_32F);
    cv::dft(screenF, screenDft, 0);
    cv::integral(gray, sumI, sumSqI, CV_32S, CV_64F);
    for (const auto& c : conds) {
        cv::Mat padded = cv::Mat::zeros(h, w, CV_32F);
        cv::Mat tplF;
        c.gray.convertTo(tplF, CV_32F);
        tplF -= cv::mean(tplF)[0];
        tplF.copyTo(padded(cv::Rect(0, 0, c.gray.cols, c.gray.rows)));
        cv::Mat tplDft, prod, inv;
        cv::dft(padded, tplDft, 0);
        cv::mulSpectrums(screenDft, tplDft, prod, 0, /*conjB=*/true);
        cv::dft(prod, inv, cv::DFT_INVERSE | cv::DFT_REAL_OUTPUT | cv::DFT_SCALE);
        (void)inv;
    }
    const double sharedDftMs = msSince(t2);

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "\n=== Suite C: 5-Condition Absent Cold Start (OpenCV 4.13.0, 1080x2400) ===\n";
    std::cout << "Repeated cv::matchTemplate:      " << repeatMs << " ms (1.00x)\n";
    std::cout << "Shared-screen CCS DFT + integral:" << sharedDftMs << " ms ("
              << (repeatMs / std::max(sharedDftMs, 0.001)) << "x)\n";
    std::cout << "Color-First HSV pre-pass:        " << colorPrePassMs << " ms ("
              << (repeatMs / std::max(colorPrePassMs, 0.001)) << "x, rejected=" << rejected << "/5)\n";
}

}  // namespace

int main() {
    constexpr int kW = 1080;
    constexpr int kH = 2400;
    const cv::Rect fullScreen(0, 0, kW, kH);

    // Suite A: Original PR #109 / PR #108 shared-icon + decoyC3 workload verbatim
    {
        const cv::Mat tplC0 = makeIcon(96, 96, cv::Scalar(40, 200, 80, 255), cv::Scalar(240, 255, 240, 255));
        const cv::Mat decoyC3 = makeIcon(96, 96, cv::Scalar(220, 120, 40, 255), cv::Scalar(240, 255, 240, 255));
        const cv::Mat tplC1 = makeIcon(80, 80, cv::Scalar(40, 120, 220, 255), cv::Scalar(255, 230, 80, 255));
        const cv::Mat tplC2 = makeIcon(72, 72, cv::Scalar(180, 60, 200, 255), cv::Scalar(255, 255, 255, 255));
        const cv::Mat tplC4 = makeIcon(24, 24, cv::Scalar(220, 200, 40, 255), cv::Scalar(20, 20, 20, 255), 2);
        const cv::Mat tplC5 = makeIcon(88, 88, cv::Scalar(200, 40, 60, 255), cv::Scalar(255, 255, 255, 255));

        const std::vector<ConditionSpec> conds = {
                makeCond("C0_shared_icon_green", tplC0, 10, fullScreen),
                makeCond("C1_moving", tplC1, 10, fullScreen),
                makeCond("C2_static_bottom", tplC2, 10, fullScreen),
                makeCond("C4_tiny_24x24", tplC4, 10, fullScreen),
                makeCond("C5_negative_absent", tplC5, 10, fullScreen),
        };
        std::vector<cv::Mat> frames;
        for (int f = 0; f < 50; ++f) {
            cv::Mat s = makeSyntheticScreen(kW, kH);
            if (f < 15 || f >= 25) blit(s, tplC0, 180, 320);
            blit(s, decoyC3, 120, 1900);
            const int c1x = (f < 10) ? 500 : 500 + ((f - 10) * 9) % 360;
            const int c1y = (f < 10) ? 900 : 900 + ((f - 10) * 7) % 500;
            blit(s, tplC1, c1x, c1y);
            blit(s, tplC2, 820, 1800);
            blit(s, tplC4, 900, 140);
            frames.push_back(std::move(s));
        }
        runHaloSuite("Suite A: PR #109 Original Shared-Icon / decoyC3 (50f x 5c)", frames, conds, true);
    }

    // Suite B: Hard Stress Suite (heterogeneous negatives, 12 repetitive decoys, threshold=1,
    // tiny 16x16, flat solid TM_SQDIFF, moving target, 100%-dirty scroll frame at f=10)
    {
        const cv::Mat greenIcon = makeIcon(96, 96, cv::Scalar(40, 200, 80, 255), cv::Scalar(240, 255, 240, 255));
        const cv::Mat orangeDecoy = makeIcon(96, 96, cv::Scalar(220, 120, 40, 255), cv::Scalar(240, 255, 240, 255));
        const cv::Mat grayNeg = makeIcon(96, 96, cv::Scalar(120, 120, 125, 255), cv::Scalar(240, 255, 240, 255));
        const cv::Mat moving = makeIcon(80, 80, cv::Scalar(40, 120, 220, 255), cv::Scalar(255, 230, 80, 255));
        const cv::Mat tiny16 = makeIcon(16, 16, cv::Scalar(220, 200, 40, 255), cv::Scalar(20, 20, 20, 255), 1);
        const cv::Mat flatSolid(48, 48, CV_8UC4, cv::Scalar(220, 60, 180, 255));
        const cv::Mat absentRed = makeIcon(88, 88, cv::Scalar(200, 40, 60, 255), cv::Scalar(255, 255, 255, 255));

        const std::vector<ConditionSpec> conds = {
                makeCond("H0_green_vs_12_decoys", greenIcon, 10, fullScreen),
                makeCond("H1_gray_wrong_hue", grayNeg, 10, fullScreen),
                makeCond("H2_threshold_edge_1", greenIcon, 1, fullScreen),
                makeCond("H3_tiny_16x16", tiny16, 10, fullScreen),
                makeCond("H4_flat_solid_sqdiff", flatSolid, 10, fullScreen, /*isFlat=*/true),
                makeCond("H5_absent_distinct", absentRed, 10, fullScreen),
                makeCond("H6_moving_target", moving, 10, fullScreen),
        };
        std::vector<cv::Mat> frames;
        for (int f = 0; f < 20; ++f) {
            const cv::Scalar bg = (f == 10) ? cv::Scalar(48, 52, 66, 255) : cv::Scalar(28, 32, 42, 255);
            cv::Mat s = makeSyntheticScreen(kW, kH, bg);
            // 12 repetitive orange decoys in a 3x4 grid
            for (int r = 0; r < 4; ++r) {
                for (int c = 0; c < 3; ++c) {
                    blit(s, orangeDecoy, 80 + c * 340, 180 + r * 520);
                }
            }
            if (f < 7 || f >= 13) blit(s, greenIcon, 500, 1000);
            blit(s, tiny16, 980, 60);
            blit(s, flatSolid, 60, 2260);
            blit(s, moving, 200 + (f * 13) % 400, 700 + (f * 11) % 300);
            frames.push_back(std::move(s));
        }
        runHaloSuite("Suite B: Hard Stress (12 decoys, edge t=1, 16x16, flat, scroll f=10)", frames, conds, false);
    }

    // Suite C: Negative-heavy cold-start comparison
    runColdStartComparison(kW, kH);
    return 0;
}
