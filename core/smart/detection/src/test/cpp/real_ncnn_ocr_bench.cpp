/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <sstream>
#include <string>
#include <vector>

#include <net.h>
#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/text/detection/paddle_db_crop.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_input.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_padding.hpp"
#include "../../main/cpp/detector/matching/text/ocr_adaptive_glyph_bank.hpp"
#include "../../main/cpp/detector/matching/text/ocr_dbnet_atlas.hpp"
#include "../../main/cpp/detector/matching/text/ocr_direct_plane.hpp"
#include "../../main/cpp/detector/matching/text/ocr_fast_postproc.hpp"
#include "../../main/cpp/detector/matching/text/ocr_svtr_dynamic.hpp"
#include "../../main/cpp/detector/matching/text/ocr_svtr_pack.hpp"
#include "../../main/cpp/detector/matching/text/recognition/paddle_ctc_dictionary.hpp"
#include "../../main/cpp/detector/matching/text/recognition/paddle_ctc_input.hpp"

using namespace smartautoclicker;

namespace {

const std::string kDetParam = "core/smart/detection/src/androidTest/assets/models/text/detect/det.ncnn.param";
const std::string kDetBin   = "core/smart/detection/src/androidTest/assets/models/text/detect/det.ncnn.bin";
const std::string kRecParam = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.param";
const std::string kRecBin   = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.bin";
const std::string kRecDict  = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/dict.txt";
const std::string kFixDir   = "core/smart/detection/src/androidTest/assets/fixtures/";

constexpr float kMean[3] = {127.5f, 127.5f, 127.5f};
constexpr float kNorm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};

double msNow(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

std::string readTextFile(const std::string& p) {
    std::ifstream in(p);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

double percentile(std::vector<double> v, double p) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    size_t idx = std::min(v.size() - 1, static_cast<size_t>(std::ceil(p * v.size()) - 1));
    return v[idx];
}

double mean(const std::vector<double>& v) {
    if (v.empty()) return 0.0;
    return std::accumulate(v.begin(), v.end(), 0.0) / static_cast<double>(v.size());
}

int editDistance(const std::string& a, const std::string& b) {
    const size_t n = a.size(), m = b.size();
    std::vector<int> prev(m + 1), curr(m + 1);
    std::iota(prev.begin(), prev.end(), 0);
    for (size_t i = 1; i <= n; ++i) {
        curr[0] = static_cast<int>(i);
        for (size_t j = 1; j <= m; ++j) {
            int cost = (a[i - 1] == b[j - 1]) ? 0 : 1;
            curr[j] = std::min({prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost});
        }
        std::swap(prev, curr);
    }
    return prev[m];
}

std::pair<std::string, float> ctcGreedyDecode(
        const ncnn::Mat& out, const std::vector<std::string>& dict,
        std::vector<SvtrPackToken>* outTokens = nullptr, int effectiveW = 320) {
    std::string text;
    float confSum = 0.f;
    int count = 0, prevIdx = 0;
    const int T = out.h, C = out.w;
    for (int t = 0; t < T; ++t) {
        const float* row = out.row(t);
        int best = 0;
        float bestS = -1.f, secondS = -1.f;
        for (int c = 0; c < C; ++c) {
            float s = row[c];
            if (s > bestS) { secondS = bestS; bestS = s; best = c; }
            else if (s > secondS) secondS = s;
        }
        if (best == 0) { prevIdx = 0; continue; }
        if (best == prevIdx) continue;
        prevIdx = best;
        text += dict[best];
        confSum += bestS;
        ++count;
        if (outTokens) {
            float stepW = static_cast<float>(effectiveW) / static_cast<float>(T);
            float cx = (static_cast<float>(t) + 0.5f) * stepW;
            outTokens->push_back(SvtrPackToken{dict[best], bestS, bestS - secondS, cx});
        }
    }
    return {text, count > 0 ? confSum / count : 0.f};
}

ncnn::Mat makeRecInputChw(const cv::Mat& rgbCrop, int targetW, int& outNatW, OcrChwFloatBuffer& buf) {
    outNatW = std::min(targetW, paddleCtcNaturalWidth(rgbCrop.cols, rgbCrop.rows));
    buf.ensureSize(targetW, PADDLE_CTC_INPUT_HEIGHT);
    std::fill_n(buf.data.begin(), static_cast<size_t>(3) * targetW * PADDLE_CTC_INPUT_HEIGHT, 0.0f);
    ocrFusedResizeNormalizeChw(rgbCrop.data, rgbCrop.step, rgbCrop.cols, rgbCrop.rows, 3,
                               buf, 0, 0, outNatW, PADDLE_CTC_INPUT_HEIGHT);
    return ncnn::Mat(targetW, PADDLE_CTC_INPUT_HEIGHT, 3, buf.data.data());
}

ncnn::Mat runDet(const ncnn::Net& net, const cv::Mat& rgbCrop, bool lightMode, double* outMs = nullptr) {
    const auto layout = paddleDbCenteredInputLayout(rgbCrop.cols, rgbCrop.rows);
    cv::Mat resized;
    cv::resize(rgbCrop, resized, cv::Size(layout.resizedWidth, layout.resizedHeight));
    const auto edge = paddleDbEstimateEdgeBackgroundColors(
            resized.cols, resized.rows,
            [&](int x, int y) -> RgbSample {
                const cv::Vec3b& px = resized.at<cv::Vec3b>(y, x);
                return {px[0], px[1], px[2]};
            });
    cv::Mat padded(layout.paddedHeight, layout.paddedWidth, CV_8UC3,
                   cv::Scalar(edge.fallback.r, edge.fallback.g, edge.fallback.b));
    resized.copyTo(padded(cv::Rect(layout.contentX, layout.contentY, resized.cols, resized.rows)));
    ncnn::Mat in = ncnn::Mat::from_pixels(padded.data, ncnn::Mat::PIXEL_RGB, padded.cols, padded.rows);
    in.substract_mean_normalize(kMean, kNorm);
    auto t0 = std::chrono::steady_clock::now();
    ncnn::Extractor ex = net.create_extractor();
    ex.set_light_mode(lightMode);
    ncnn::Mat out;
    if (ex.input("in0", in) != 0 || ex.extract("out0", out) != 0) {
        throw std::runtime_error("det.ncnn failed");
    }
    if (outMs) *outMs = msNow(t0);
    return out;
}

cv::Mat renderSynthText(const std::string& text, int fontFace, double scale, int thick,
                        cv::Scalar fg, cv::Scalar bg, cv::Size sz = {220, 48}, bool gradient = false) {
    cv::Mat img(sz, CV_8UC3, bg);
    if (gradient) {
        for (int y = 0; y < sz.height; ++y) {
            double t = static_cast<double>(y) / std::max(1, sz.height - 1);
            cv::Vec3b c(
                    static_cast<uchar>(std::clamp(bg[0] + t * 55, 0.0, 255.0)),
                    static_cast<uchar>(std::clamp(bg[1] + t * 45, 0.0, 255.0)),
                    static_cast<uchar>(std::clamp(bg[2] + t * 35, 0.0, 255.0)));
            img.row(y).setTo(c);
        }
    }
    cv::putText(img, text, cv::Point(10, 34), fontFace, scale, fg, thick, cv::LINE_AA);
    return img;
}

void configureNet(ncnn::Net& net, int threads, bool pack, bool light, bool fp16 = false) {
    net.opt.num_threads = threads;
    net.opt.use_packing_layout = pack;
    net.opt.lightmode = light;
    net.opt.use_fp16_packed = fp16;
    net.opt.use_fp16_storage = fp16;
    net.opt.use_fp16_arithmetic = fp16;
}

} // namespace

int main() {
    std::ifstream df(kRecDict);
    const auto dict = readPaddleCtcDictionary(df);
    const std::string baseRecParam = readTextFile(kRecParam);
    std::cout << "Loaded dictionary: " << dict.size() << " entries | OpenCV " << cv::getVersionString() << "\n\n";

    // Load real PNG fixtures (BGR -> RGB).
    auto loadRgb = [](const std::string& name) {
        cv::Mat bgr = cv::imread(kFixDir + name);
        if (bgr.empty()) throw std::runtime_error("missing fixture " + name);
        cv::Mat rgb;
        cv::cvtColor(bgr, rgb, cv::COLOR_BGR2RGB);
        return rgb;
    };
    const cv::Mat fix01 = loadRgb("01_sizes_weights_fonts.png");
    const cv::Mat fix02 = loadRgb("02_numbers_formats_hud.png");
    const cv::Mat fix03 = loadRgb("03_contrast_colors_backgrounds.png");
    const cv::Mat fix04 = loadRgb("04_outlines_shadows_effects.png");

    // 6 real multi-ROI HUD / text crops across Macrion fixtures.
    struct NamedCrop { std::string name; cv::Mat rgb; };
    std::vector<NamedCrop> realRois = {
        {"f01_18px",     fix01(cv::Rect(36, 230, 284, 40)).clone()},
        {"f01_24px",     fix01(cv::Rect(36, 265, 334, 50)).clone()},
        {"f01_44px",     fix01(cv::Rect(36, 365, 564, 75)).clone()},
        {"f01_serif",    fix01(cv::Rect(27, 869, 891, 70)).clone()},
        {"f02_scorecard",fix02(cv::Rect(56, 853, 454, 130)).clone()},
        {"f04_playnow",  fix04(cv::Rect(60, 960, 440, 100)).clone()},
    };

    // Short dynamic text/number crops for dynamic-width SVTR & SVTR-Pack testing.
    std::vector<NamedCrop> shortCrops = {
        {"num_1250",  renderSynthText("1250",  cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {245,245,245}, {20,24,34}, {110,48})},
        {"num_98pct", renderSynthText("98%",   cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {245,245,245}, {20,24,34}, {90,48})},
        {"lbl_ok",    renderSynthText("OK",    cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {245,245,245}, {20,24,34}, {70,48})},
        {"lbl_ready", renderSynthText("READY", cv::FONT_HERSHEY_SIMPLEX, 0.85, 2, {245,245,245}, {20,24,34}, {120,48})},
        {"num_459",   renderSynthText("04:59", cv::FONT_HERSHEY_SIMPLEX, 0.85, 2, {245,245,245}, {20,24,34}, {115,48})},
        {"lbl_lv12",  renderSynthText("Lv.12", cv::FONT_HERSHEY_SIMPLEX, 0.85, 2, {245,245,245}, {20,24,34}, {110,48})},
        {"num_x100",  renderSynthText("x100",  cv::FONT_HERSHEY_SIMPLEX, 0.85, 2, {245,245,245}, {20,24,34}, {100,48})},
        {"lbl_wave3", renderSynthText("WAVE3", cv::FONT_HERSHEY_SIMPLEX, 0.85, 2, {245,245,245}, {20,24,34}, {120,48})},
        {"dol_7342",  renderSynthText("7342",  cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {20,22,26}, {242,242,246}, {110,48})},
        {"grad_509",  renderSynthText("5098",  cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {250,250,250}, {18,22,36}, {110,48}, true)},
    };
    std::vector<std::string> shortTruth = {
        "1250", "98%", "OK", "READY", "04:59", "Lv.12", "x100", "WAVE3", "7342", "5098"
    };

    // =========================================================================
    // 1. REAL THREAD & OPTION SWEEP (det.ncnn + rec.ncnn, threads = 1 / 2 / 4, pack, fp16)
    // =========================================================================
    std::cout << "=== 1. REAL HOST ncnn-20260113 THREAD / PACKING / FP16 SWEEP ===\n";
    std::cout << std::setw(24) << std::left << "Config"
              << std::setw(12) << std::right << "Det mean ms"
              << std::setw(12) << "Det p95 ms"
              << std::setw(12) << "Rec mean ms"
              << std::setw(12) << "Rec p95 ms" << "\n";
    struct NetCfg { std::string label; int threads; bool pack; bool light; bool fp16; };
    std::vector<NetCfg> netCfgs = {
        {"t1 pack=1 light=1 fp32", 1, true,  true,  false},
        {"t2 pack=1 light=1 fp32", 2, true,  true,  false},
        {"t4 pack=1 light=1 fp32", 4, true,  true,  false},
        {"t2 pack=0 light=0 fp32", 2, false, false, false},
        {"t2 pack=1 light=1 fp16", 2, true,  true,  true},
        {"t4 pack=1 light=1 fp16", 4, true,  true,  true},
    };
    OcrChwFloatBuffer chwBuf;
    for (const auto& c : netCfgs) {
        ncnn::Net det, rec;
        configureNet(det, c.threads, c.pack, c.light, c.fp16);
        configureNet(rec, c.threads, c.pack, c.light, c.fp16);
        det.load_param(kDetParam.c_str()); det.load_model(kDetBin.c_str());
        rec.load_param(kRecParam.c_str()); rec.load_model(kRecBin.c_str());

        // Warmup
        runDet(det, realRois[0].rgb, c.light);
        int natW = 0;
        {
            ncnn::Mat in = makeRecInputChw(shortCrops[0].rgb, 320, natW, chwBuf);
            ncnn::Extractor ex = rec.create_extractor(); ex.set_light_mode(c.light);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
        }

        std::vector<double> detTimes, recTimes;
        for (int it = 0; it < 3; ++it) {
            for (const auto& r : realRois) {
                double ms = 0; runDet(det, r.rgb, c.light, &ms); detTimes.push_back(ms);
            }
            for (const auto& sc : shortCrops) {
                ncnn::Mat in = makeRecInputChw(sc.rgb, 320, natW, chwBuf);
                auto t0 = std::chrono::steady_clock::now();
                ncnn::Extractor ex = rec.create_extractor(); ex.set_light_mode(c.light);
                ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
                recTimes.push_back(msNow(t0));
            }
        }
        std::cout << std::setw(24) << std::left << c.label
                  << std::setw(12) << std::right << std::fixed << std::setprecision(2) << mean(detTimes)
                  << std::setw(12) << percentile(detTimes, 0.95)
                  << std::setw(12) << mean(recTimes)
                  << std::setw(12) << percentile(recTimes, 0.95) << "\n";
    }

    // Use consistent matched baseline options (t=2, pack=1, light=1, fp32) for all accuracy/speed comparisons.
    ncnn::Net detBase, recBase;
    configureNet(detBase, 2, true, true, false);
    configureNet(recBase, 2, true, true, false);
    detBase.load_param(kDetParam.c_str()); detBase.load_model(kDetBin.c_str());
    recBase.load_param(kRecParam.c_str()); recBase.load_model(kRecBin.c_str());

    // Baseline isolated SVTR (W=320) outputs & timings.
    std::vector<std::string> baseTexts;
    std::vector<float> baseConfs;
    std::vector<double> baseRecMs;
    for (const auto& sc : shortCrops) {
        int natW = 0;
        ncnn::Mat in = makeRecInputChw(sc.rgb, 320, natW, chwBuf);
        auto t0 = std::chrono::steady_clock::now();
        ncnn::Extractor ex = recBase.create_extractor(); ex.set_light_mode(true);
        ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
        baseRecMs.push_back(msNow(t0));
        auto [txt, conf] = ctcGreedyDecode(out, dict);
        baseTexts.push_back(txt);
        baseConfs.push_back(conf);
    }

    // =========================================================================
    // 2. REAL DYNAMIC-WIDTH SVTR BUCKETS (W=64..320, SAME UNTOUCHED rec.ncnn.bin!)
    // =========================================================================
    std::cout << "\n=== 2. REAL DYNAMIC-WIDTH SVTR BUCKETS (actual rec.ncnn inference) ===\n";
    std::cout << std::setw(8) << "Bucket"
              << std::setw(10) << "Load"
              << std::setw(11) << "Mean ms"
              << std::setw(11) << "Speedup"
              << std::setw(12) << "vs320 Exact"
              << std::setw(10) << "Avg CER" << "\n";

    std::map<int, std::unique_ptr<ncnn::Net>> bucketNets;
    double rec320Mean = mean(baseRecMs);
    for (int W : kSvtrWidthBuckets) {
        auto net = std::make_unique<ncnn::Net>();
        configureNet(*net, 2, true, true, false);
        bool ok = false;
        if (W == 320) {
            ok = (net->load_param(kRecParam.c_str()) == 0 && net->load_model(kRecBin.c_str()) == 0);
        } else {
            auto patched = ocrPatchSvtrParamForWidth(baseRecParam, W);
            ok = patched.ok && (net->load_param_mem(patched.paramText.c_str()) == 0) &&
                 (net->load_model(kRecBin.c_str()) == 0);
        }
        if (!ok) {
            std::cout << std::setw(8) << W << std::setw(10) << "FAIL\n";
            continue;
        }
        // Test real inference latency & agreement on every crop whose naturalWidth <= W.
        std::vector<double> times;
        int eligible = 0, exactMatch = 0;
        double cerSum = 0.0;
        for (size_t i = 0; i < shortCrops.size(); ++i) {
            int natW = 0;
            ncnn::Mat in = makeRecInputChw(shortCrops[i].rgb, W, natW, chwBuf);
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Extractor ex = net->create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out;
            int rcIn = ex.input("in0", in);
            int rcOut = ex.extract("out0", out);
            double ms = msNow(t0);
            if (rcIn != 0 || rcOut != 0 || out.empty()) {
                std::cout << std::setw(8) << W << std::setw(10) << "INF_FAIL\n";
                ok = false;
                break;
            }
            times.push_back(ms);
            if (paddleCtcNaturalWidth(shortCrops[i].rgb.cols, shortCrops[i].rgb.rows) <= W) {
                ++eligible;
                auto [txt, conf] = ctcGreedyDecode(out, dict);
                if (txt == baseTexts[i]) ++exactMatch;
                cerSum += static_cast<double>(editDistance(txt, baseTexts[i])) /
                          std::max<size_t>(1, baseTexts[i].size());
            }
        }
        if (ok) {
            double m = mean(times);
            std::cout << std::setw(8) << W
                      << std::setw(10) << "OK"
                      << std::setw(11) << std::fixed << std::setprecision(2) << m
                      << std::setw(10) << (rec320Mean / m) << "x"
                      << std::setw(11) << (std::to_string(exactMatch) + "/" + std::to_string(eligible))
                      << std::setw(10) << std::setprecision(3) << (eligible ? cerSum / eligible : 0.0) << "\n";
            bucketNets.emplace(W, std::move(net));
        }
    }

    // Best-bucket isolated Dynamic-Width SVTR across all 10 short crops!
    if (!bucketNets.empty()) {
        int exactVs320 = 0, exactVsTruth = 0;
        double dynTotalMs = 0.0, baseTotalMs = 0.0;
        for (size_t i = 0; i < shortCrops.size(); ++i) {
            int natW = paddleCtcNaturalWidth(shortCrops[i].rgb.cols, shortCrops[i].rgb.rows);
            int targetW = ocrSelectSvtrWidthBucket(natW, 8);
            auto it = bucketNets.lower_bound(targetW);
            int usedW = (it != bucketNets.end()) ? it->first : 320;
            const ncnn::Net& net = (it != bucketNets.end()) ? *it->second : recBase;
            int unused = 0;
            ncnn::Mat in = makeRecInputChw(shortCrops[i].rgb, usedW, unused, chwBuf);
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Extractor ex = net.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
            dynTotalMs += msNow(t0);
            baseTotalMs += baseRecMs[i];
            auto [txt, conf] = ctcGreedyDecode(out, dict);
            if (txt == baseTexts[i]) ++exactVs320;
            if (txt == shortTruth[i]) ++exactVsTruth;
            else {
                std::cout << "  [dyn diff] " << shortCrops[i].name << " W=" << usedW
                          << " got=\"" << txt << "\" base320=\"" << baseTexts[i]
                          << "\" truth=\"" << shortTruth[i] << "\" conf=" << conf << "\n";
            }
        }
        std::cout << "  => Dynamic-Width Best-Bucket Total: " << baseTotalMs << " ms -> " << dynTotalMs
                  << " ms (" << (baseTotalMs / dynTotalMs) << "x FASTER!), "
                  << "vs320=" << exactVs320 << "/" << shortCrops.size()
                  << ", vsTruth=" << exactVsTruth << "/" << shortCrops.size() << "\n";
    }

    // =========================================================================
    // 3. REAL SVTR-PACK (MULTI-CROP GUTTER-ISOLATED 320x48 INFERENCE)
    // =========================================================================
    std::cout << "\n=== 3. REAL SVTR-PACK (gutter sweep: 16 / 24 / 32 / 48 px) ===\n";
    for (int gutter : {16, 24, 32, 48}) {
        SvtrPackConfig cfg;
        cfg.gutterPx = gutter;
        std::vector<SvtrPackCropRequest> reqs;
        for (size_t i = 0; i < shortCrops.size(); ++i) {
            reqs.push_back({static_cast<int>(i),
                            paddleCtcNaturalWidth(shortCrops[i].rgb.cols, shortCrops[i].rgb.rows), true});
        }
        const auto batches = ocrPlanSvtrBatches(reqs, cfg);
        double totalMs = 0.0;
        int accepted = 0, exactAccepted = 0, fallbacks = 0;

        for (const auto& b : batches) {
            chwBuf.ensureSize(320, 48);
            std::fill_n(chwBuf.data.begin(), 3 * 320 * 48, 0.0f);
            std::vector<bool> contrast(b.slots.size(), true);
            for (const auto& s : b.slots) {
                const cv::Mat& c = shortCrops[static_cast<size_t>(s.cropIndex)].rgb;
                ocrFusedResizeNormalizeChw(c.data, c.step, c.cols, c.rows, 3, chwBuf, s.startX, 0, s.width, 48);
            }
            ncnn::Mat in(320, 48, 3, chwBuf.data.data());
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Extractor ex = recBase.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
            totalMs += msNow(t0);

            std::vector<SvtrPackToken> toks;
            ctcGreedyDecode(out, dict, &toks, 320);
            auto demux = ocrDemuxSvtrPackedTokens(b, toks, cfg, contrast);
            for (const auto& r : demux) {
                if (r.needsIsolatedFallback) {
                    ++fallbacks;
                    totalMs += baseRecMs[static_cast<size_t>(r.cropIndex)];
                } else {
                    ++accepted;
                    if (r.text == baseTexts[static_cast<size_t>(r.cropIndex)]) ++exactAccepted;
                }
            }
        }
        double baseSum = std::accumulate(baseRecMs.begin(), baseRecMs.end(), 0.0);
        std::cout << "  gutter=" << std::setw(2) << gutter << "px: "
                  << batches.size() << " batches (vs 10), accepted=" << accepted
                  << " exact=" << exactAccepted << "/" << accepted
                  << " fallback=" << fallbacks
                  << " time(incl fb)=" << std::fixed << std::setprecision(2) << totalMs
                  << " ms (" << (baseSum / totalMs) << "x vs base " << baseSum << " ms)\n";
    }

    // =========================================================================
    // 4. REAL DBNet-ATLAS (6 real fixture ROIs: separate vs 1 packed atlas)
    // =========================================================================
    std::cout << "\n=== 4. REAL DBNet-ATLAS (6 real fixture ROIs) ===\n";
    {
        double sepDetMs = 0.0;
        std::vector<AtlasRoiRequest> reqs;
        std::vector<int> baseBoxCounts;
        for (size_t i = 0; i < realRois.size(); ++i) {
            double ms = 0;
            ncnn::Mat sm = runDet(detBase, realRois[i].rgb, true, &ms);
            sepDetMs += ms;
            const auto layout = paddleDbCenteredInputLayout(realRois[i].rgb.cols, realRois[i].rgb.rows);
            cv::Mat full(sm.h, sm.w, CV_32FC1, sm.data);
            cv::Mat inner = full(cv::Rect(layout.contentX, layout.contentY, layout.resizedWidth, layout.resizedHeight));
            auto boxes = ocrFastExtractLineBoxes(reinterpret_cast<const float*>(inner.data), inner.step / 4, inner.cols, inner.rows);
            baseBoxCounts.push_back(static_cast<int>(boxes.size()));
            reqs.push_back({static_cast<int>(i), realRois[i].rgb.cols, realRois[i].rgb.rows, -1.f, -1.f, -1.f});
        }
        auto batches = ocrPlanDbNetAtlases(reqs, 16, PADDLE_DB_MAX_SIDE, 480);
        double atlasMs = 0.0;
        int fallbacks = 0, boxCountMatch = 0;
        for (const auto& b : batches) {
            OcrChwFloatBuffer abuf;
            abuf.ensureSize(b.canvasWidth, b.canvasHeight);
            ocrFillChwRect(abuf, 0, 0, b.canvasWidth, b.canvasHeight, -1.f, -1.f, -1.f);
            for (const auto& p : b.placements) {
                const cv::Mat& c = realRois[static_cast<size_t>(p.roiIndex)].rgb;
                ocrFusedResizeNormalizeChw(c.data, c.step, c.cols, c.rows, 3, abuf, p.atlasX, p.atlasY, p.scaledW, p.scaledH);
            }
            ncnn::Mat in(b.canvasWidth, b.canvasHeight, 3, abuf.data.data());
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Extractor ex = detBase.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
            atlasMs += msNow(t0);
            auto demux = ocrDemuxAtlasScoreMap(b, reinterpret_cast<const float*>(out.data), static_cast<size_t>(out.w));
            for (const auto& rb : demux) {
                if (rb.needsIsolatedFallback) {
                    ++fallbacks;
                    double fms = 0; runDet(detBase, realRois[static_cast<size_t>(rb.roiIndex)].rgb, true, &fms);
                    atlasMs += fms;
                } else if (static_cast<int>(rb.boxes.size()) == baseBoxCounts[static_cast<size_t>(rb.roiIndex)]) {
                    ++boxCountMatch;
                }
            }
        }
        std::cout << "  6 separate DBNet calls: " << sepDetMs << " ms\n";
        std::cout << "  Atlas (" << batches.size() << " calls, " << fallbacks << " fallbacks): "
                  << atlasMs << " ms (" << (sepDetMs / atlasMs) << "x), exact box-count match="
                  << boxCountMatch << "/" << (realRois.size() - fallbacks) << "\n";
    }

    // =========================================================================
    // 5. REAL END-TO-END ADAPTIVE HUD GLYPH BANK (teacher = REAL rec.ncnn!)
    // =========================================================================
    std::cout << "\n=== 5. REAL END-TO-END HUD GLYPH BANK (teacher = actual rec.ncnn) ===\n";
    {
        AdaptiveHudGlyphBank bank;
        // Bootstrap strictly from real rec.ncnn outputs on two clean training strips!
        for (const char* t : {"01234", "56789"}) {
            cv::Mat img = renderSynthText(t, cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {245,245,245}, {20,24,34}, {180,48});
            int unused = 0;
            ncnn::Mat in = makeRecInputChw(img, 320, unused, chwBuf);
            ncnn::Extractor ex = recBase.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
            auto [teacherTxt, teacherConf] = ctcGreedyDecode(out, dict);
            auto seg = segmentAdaptiveHudLine(img.data, img.step, img.cols, img.rows, 3);
            bool learned = bank.learnFromTeacher(seg, teacherTxt, teacherConf);
            std::cout << "  Teacher \"" << t << "\" -> rec.ncnn=\"" << teacherTxt
                      << "\" (conf=" << std::setprecision(3) << teacherConf
                      << ") learned=" << (learned ? "YES" : "NO") << "\n";
        }
        // Test on 30 dynamic changing frames vs actual DBNet+SVTR!
        int hits = 0, exact = 0;
        double bankMs = 0.0, ncnnMs = 0.0;
        for (int f = 0; f < 30; ++f) {
            std::string truth = std::to_string(10000 + f * 37);
            cv::Mat img = renderSynthText(truth, cv::FONT_HERSHEY_SIMPLEX, 0.9, 2, {245,245,245}, {20,24,34}, {180,48});
            auto tb = std::chrono::steady_clock::now();
            auto seg = segmentAdaptiveHudLine(img.data, img.step, img.cols, img.rows, 3);
            auto m = bank.match(seg, true, NumberFormat::AUTO, 0.80f, 0.05f);
            bankMs += msNow(tb);
            if (m.accepted) {
                ++hits;
                if (m.text == truth) ++exact;
            }
            if (f < 5) {
                double dms = 0; runDet(detBase, img, true, &dms);
                int unused = 0;
                ncnn::Mat in = makeRecInputChw(img, 320, unused, chwBuf);
                auto tr = std::chrono::steady_clock::now();
                ncnn::Extractor ex = recBase.create_extractor(); ex.set_light_mode(true);
                ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
                ncnnMs += dms + msNow(tr);
            }
        }
        double ncnnPerFrame = ncnnMs / 5.0;
        double bankPerFrame = bankMs / 30.0;
        std::cout << "  Real DBNet+SVTR baseline: " << std::setprecision(2) << ncnnPerFrame << " ms/frame\n";
        std::cout << "  Warm HUD Glyph Bank:      " << bankPerFrame << " ms/frame ("
                  << (ncnnPerFrame / bankPerFrame) << "x FASTER!), hits=" << hits << "/30 exact=" << exact << "/30\n";
    }

    return 0;
}
