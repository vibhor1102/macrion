#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <random>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/orthogonal_haar_engine.hpp"

using namespace smartautoclicker::ohpc_exp;

namespace {

cv::Mat makeRealisticFrame(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    cv::Mat frame(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = frame.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>(25 + (y * 60) / h + ((x ^ y) & 7));
            row[x * 4 + 1] = static_cast<uint8_t>(35 + (x * 45) / w);
            row[x * 4 + 2] = static_cast<uint8_t>(65 + (y * 80) / h);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 40; ++i) {
        const int cw = 80 + static_cast<int>(rng() % 220);
        const int ch = 48 + static_cast<int>(rng() % 140);
        const int cx = static_cast<int>(rng() % static_cast<uint32_t>(w - cw));
        const int cy = static_cast<int>(rng() % static_cast<uint32_t>(h - ch));
        cv::Scalar col(rng() % 256, rng() % 256, rng() % 256, 255);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), col, cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), cv::Scalar(255, 255, 255, 255), 2);
        cv::circle(frame, cv::Point(cx + cw / 3, cy + ch / 2), std::min(cw, ch) / 4,
                   cv::Scalar(240, 220, 60, 255), cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx + cw / 2, cy + ch / 3, cw / 3, std::max(6, ch / 6)),
                      cv::Scalar(20, 20, 30, 255), cv::FILLED);
    }
    return frame;
}

cv::Mat makeUiTemplate(int w, int h) {
    cv::Mat tpl(h, w, CV_8UC4, cv::Scalar(35, 110, 220, 255));
    cv::rectangle(tpl, cv::Rect(0, 0, w, h), cv::Scalar(250, 250, 255, 255), 3);
    cv::circle(tpl, cv::Point(w / 2, h / 2), std::min(w, h) / 3, cv::Scalar(255, 210, 40, 255), cv::FILLED);
    cv::circle(tpl, cv::Point(w / 2, h / 2), std::min(w, h) / 6, cv::Scalar(40, 40, 70, 255), cv::FILLED);
    cv::rectangle(tpl, cv::Rect(w / 6, h / 6, w / 3, std::max(4, h / 12)), cv::Scalar(255, 255, 255, 255), cv::FILLED);
    return tpl;
}

double msSince(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

} // namespace

int main() {
    cv::setNumThreads(1);
    constexpr int W = 1080, H = 1920;
    const cv::Rect fullRoi(0, 0, W, H);
    const cv::Rect smallRoi(380, 1200, 320, 240);

    cv::Mat frame = makeRealisticFrame(W, H, 12345);
    const std::array<cv::Size, 10> sizes = {{
        {64, 64}, {80, 56}, {96, 96}, {64, 48}, {72, 72},
        {128, 64}, {48, 48}, {88, 64}, {112, 80}, {64, 96}
    }};

    std::vector<cv::Mat> tplsGray;
    std::vector<std::shared_ptr<PreparedOhpcTemplate>> tpls;
    for (size_t i = 0; i < sizes.size(); ++i) {
        cv::Mat tc = makeUiTemplate(sizes[i].width, sizes[i].height);
        cv::Mat tg;
        cv::cvtColor(tc, tg, cv::COLOR_RGBA2GRAY);
        tplsGray.push_back(tg);
        tpls.push_back(PreparedOhpcTemplate::build(tg));
        if (i == 0) {
            tc.copyTo(frame(cv::Rect(720, 1340, tc.cols, tc.rows)));
        }
    }

    auto benchOpenCv = [&](const cv::Rect& roi, const std::vector<int>& idxs) -> double {
        constexpr int iters = 3;
        double best = 1e9;
        for (int it = 0; it < iters; ++it) {
            const auto t0 = std::chrono::steady_clock::now();
            cv::Mat g, res;
            cv::cvtColor(frame(roi), g, cv::COLOR_RGBA2GRAY);
            for (int idx : idxs) {
                cv::matchTemplate(g, tplsGray[idx], res, cv::TM_CCOEFF_NORMED);
                double maxV;
                cv::Point maxP;
                cv::minMaxLoc(res, nullptr, &maxV, nullptr, &maxP);
            }
            best = std::min(best, msSince(t0));
        }
        return best;
    };

    FrameIntegrals fi;
    fi.ensureForRoi(1, frame, fullRoi); // warmup buffers
    auto benchOhpc = [&](const cv::Rect& roi, const std::vector<int>& idxs, OhpcSearchMode mode,
                         uint64_t& lastExactChecks, uint64_t& lastTotal, int& lastFallbacks) -> double {
        constexpr int iters = 3;
        double best = 1e9;
        uint64_t frameId = 10;
        for (int it = 0; it < iters; ++it) {
            const auto t0 = std::chrono::steady_clock::now();
            uint64_t exactSum = 0, totalSum = 0;
            int fallbacks = 0;
            fi.ensureForRoi(++frameId, frame, roi);
            for (int idx : idxs) {
                const auto r = searchTemplateOhpc(fi, *tpls[idx], roi, 0.80, mode);
                exactSum += r.stats.exactChecks;
                totalSum += r.stats.totalPositions;
                if (r.outcome == OhpcOutcome::FallbackRequired) {
                    // Honestly include baseline OpenCV fallback cost in end-to-end timing.
                    ++fallbacks;
                    cv::Mat g, res;
                    cv::cvtColor(frame(roi), g, cv::COLOR_RGBA2GRAY);
                    cv::matchTemplate(g, tplsGray[idx], res, cv::TM_CCOEFF_NORMED);
                    double maxV;
                    cv::Point maxP;
                    cv::minMaxLoc(res, nullptr, &maxV, nullptr, &maxP);
                }
            }
            best = std::min(best, msSince(t0));
            lastExactChecks = exactSum;
            lastTotal = totalSum;
            lastFallbacks = fallbacks;
        }
        return best;
    };

#if MACRION_OHPC_HAS_AVX2
    const char* backend = "AVX2";
#elif MACRION_OHPC_HAS_NEON
    const char* backend = "NEON";
#else
    const char* backend = "Scalar";
#endif
    std::printf("=== Adaptive-OHPC vs OpenCV 4.13.0 (1080x1920 RGBA, 100%%-dirty, 1 thread, %s) ===\n", backend);

    auto report = [&](const char* name, const cv::Rect& roi, const std::vector<int>& idxs) {
        uint64_t ex = 0, tot = 0;
        int fallbacks = 0;
        const double cvMs = benchOpenCv(roi, idxs);
        const double ohpcMs = benchOhpc(roi, idxs, OhpcSearchMode::FastRuntime, ex, tot, fallbacks);
        std::printf("  %-26s OpenCV: %7.2f ms | OHPC: %6.2f ms | Speedup: %5.2fx | exact: %llu / %llu | fb: %d\n",
                    name, cvMs, ohpcMs, cvMs / ohpcMs,
                    static_cast<unsigned long long>(ex),
                    static_cast<unsigned long long>(tot),
                    fallbacks);
    };

    report("1-tpl 64x64 HIT (full)", fullRoi, {0});
    report("1-tpl 80x56 MISS (full)", fullRoi, {1});
    report("5-tpl AllDirty MISS", fullRoi, {1, 2, 3, 4, 5});
    report("10-tpl AllDirty MIX", fullRoi, {0, 1, 2, 3, 4, 5, 6, 7, 8, 9});
    report("Small ROI 320x240 MISS", smallRoi, {1});
    return 0;
}
