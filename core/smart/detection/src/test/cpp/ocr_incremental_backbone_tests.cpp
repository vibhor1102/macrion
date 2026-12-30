/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include <net.h>
#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/text/detection/ocr_temporal_box_lock.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_crop.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_input.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_lines.hpp"
#include "../../main/cpp/detector/matching/text/detection/paddle_db_padding.hpp"
#include "../../main/cpp/detector/matching/text/recognition/ocr_incremental_backbone.hpp"
#include "../../main/cpp/detector/matching/text/recognition/paddle_ctc_dictionary.hpp"
#include "../../main/cpp/detector/matching/text/recognition/paddle_ctc_input.hpp"

using namespace smartautoclicker;
using Clock = std::chrono::steady_clock;

namespace {

constexpr const char* kDetParam = "core/smart/detection/src/androidTest/assets/models/text/detect/det.ncnn.param";
constexpr const char* kDetBin   = "core/smart/detection/src/androidTest/assets/models/text/detect/det.ncnn.bin";
constexpr const char* kRecParam = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.param";
constexpr const char* kRecBin   = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.bin";
constexpr const char* kRecDict  = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin/dict.txt";

double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

struct Decoded {
    std::string text;
    float confidence = 0.f;
};

Decoded decodeCtc(const std::vector<std::string>& dict, const ncnn::Mat& out, int winStart, int winW, bool isRtl) {
    const int nc = out.w;
    const int seq = out.h;
    int prev = 0;
    std::vector<PaddleCtcToken> tokens;
    tokens.reserve(static_cast<size_t>(seq));
    for (int t = 0; t < seq; ++t) {
        const float* row = out.row(t);
        int bi = 0;
        float bs = -1.f;
        for (int c = 0; c < nc; ++c) {
            if (row[c] > bs) {
                bs = row[c];
                bi = c;
            }
        }
        if (bi == 0) {
            prev = 0;
            continue;
        }
        if (bi == prev) continue;
        prev = bi;
        tokens.push_back({dict[bi], bs, paddleCtcTokenStripX(winStart, winW, t, seq, isRtl)});
    }
    std::string text;
    float sum = 0.f;
    for (const auto& tk : tokens) {
        text += tk.text;
        sum += tk.confidence;
    }
    return {text, tokens.empty() ? 0.f : sum / static_cast<float>(tokens.size())};
}

float maxAbsDiff(const ncnn::Mat& a, const ncnn::Mat& b) {
    if (a.w != b.w || a.h != b.h || a.c != b.c) return 1e9f;
    float md = 0.f;
    for (int c = 0; c < a.c; ++c) {
        const float* pa = a.channel(c);
        const float* pb = b.channel(c);
        const int n = a.w * a.h;
        for (int i = 0; i < n; ++i) {
            md = std::max(md, std::fabs(pa[i] - pb[i]));
        }
    }
    return md;
}

ncnn::Mat preprocessSlice(const cv::Mat& slice, bool isRtl) {
    constexpr int targetH = PADDLE_CTC_INPUT_HEIGHT;
    constexpr int maxW = PADDLE_CTC_INPUT_WIDTH;
    const int sliceW = slice.cols;
    cv::Mat padded = cv::Mat::zeros(targetH, maxW, CV_8UC3);
    const int xOff = isRtl ? (maxW - sliceW) : 0;
    slice.copyTo(padded(cv::Rect(xOff, 0, sliceW, targetH)));
    const float mean[3] = {127.5f, 127.5f, 127.5f};
    const float norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
    ncnn::Mat in = ncnn::Mat::from_pixels(padded.data, ncnn::Mat::PIXEL_RGB, maxW, targetH);
    in.substract_mean_normalize(mean, norm);
    for (int c = 0; c < in.c; ++c) {
        clearPaddleCtcPadding(in.channel(c).row(0), sliceW, isRtl);
    }
    return in;
}

std::vector<cv::Rect> runDbDetector(ncnn::Net& detNet, const cv::Mat& rgb) {
    const auto layout = paddleDbCenteredInputLayout(rgb.cols, rgb.rows);
    const cv::Size resizedSize(layout.resizedWidth, layout.resizedHeight);
    cv::Mat resized;
    cv::resize(rgb, resized, resizedSize);

    const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
            resized.cols, resized.rows,
            [&](int x, int y) -> RgbSample {
                const cv::Vec3b& px = resized.at<cv::Vec3b>(y, x);
                return {px[0], px[1], px[2]};
            });
    auto toSc = [](const RgbSample& s) { return cv::Scalar(s.r, s.g, s.b); };
    cv::Mat padded(layout.paddedHeight, layout.paddedWidth, CV_8UC3, toSc(edgeColors.fallback));
    const int cl = layout.contentX, ct = layout.contentY;
    const int cr = cl + resizedSize.width, cb = ct + resizedSize.height;
    if (ct > 0) padded(cv::Rect(cl, 0, resizedSize.width, ct)).setTo(toSc(edgeColors.top));
    if (cb < layout.paddedHeight) padded(cv::Rect(cl, cb, resizedSize.width, layout.paddedHeight - cb)).setTo(toSc(edgeColors.bottom));
    if (cl > 0) padded(cv::Rect(0, ct, cl, resizedSize.height)).setTo(toSc(edgeColors.left));
    if (cr < layout.paddedWidth) padded(cv::Rect(cr, ct, layout.paddedWidth - cr, resizedSize.height)).setTo(toSc(edgeColors.right));
    cv::Rect contentRect(cl, ct, resizedSize.width, resizedSize.height);
    resized.copyTo(padded(contentRect));

    const float mean[3] = {127.5f, 127.5f, 127.5f};
    const float norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
    ncnn::Mat in = ncnn::Mat::from_pixels(padded.data, ncnn::Mat::PIXEL_RGB, padded.cols, padded.rows);
    in.substract_mean_normalize(mean, norm);

    ncnn::Extractor ex = detNet.create_extractor();
    ex.set_light_mode(true);
    ncnn::Mat out;
    if (ex.input("in0", in) != 0 || ex.extract("out0", out) != 0) {
        throw std::runtime_error("det inference failed");
    }

    cv::Mat fullScore(out.h, out.w, CV_32FC1, (void*)out.data);
    cv::Mat scoreMap = fullScore(contentRect);
    cv::Mat rawBinary, binary;
    cv::threshold(scoreMap, rawBinary, 0.3f, 255.0, cv::THRESH_BINARY);
    rawBinary.convertTo(rawBinary, CV_8UC1);
    cv::Mat kernelClose = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(5, 3));
    cv::Mat kernelDilate = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(40, 3));
    cv::morphologyEx(rawBinary, binary, cv::MORPH_CLOSE, kernelClose);
    cv::dilate(binary, binary, kernelDilate);

    std::vector<std::vector<cv::Point>> contours;
    cv::findContours(binary, contours, cv::RETR_EXTERNAL, cv::CHAIN_APPROX_SIMPLE);

    const float scaleX = static_cast<float>(rgb.cols) / static_cast<float>(resizedSize.width);
    const float scaleY = static_cast<float>(rgb.rows) / static_cast<float>(resizedSize.height);
    const cv::Rect contentBounds(0, 0, resizedSize.width, resizedSize.height);

    std::vector<cv::Rect> rawBoxes, expandedBoxes;
    for (const auto& c : contours) {
        cv::Rect box = cv::boundingRect(c);
        const float w = static_cast<float>(box.width);
        const float h = static_cast<float>(box.height);
        if (std::max(w, h) / std::max(1.f, std::min(w, h)) > 50.f || std::min(w, h) < 6.f) continue;
        if (box.x >= resizedSize.width || box.y >= resizedSize.height) continue;
        cv::Rect fbox(std::max(0, box.x - 2), std::max(0, box.y - 5),
                        std::min(scoreMap.cols - std::max(0, box.x - 2), box.width + 4),
                        std::min(scoreMap.rows - std::max(0, box.y - 5), box.height + 10));
        cv::Mat mask = cv::Mat::zeros(fbox.size(), CV_8UC1);
        std::vector<cv::Point> shifted;
        for (const auto& p : c) shifted.emplace_back(p.x - fbox.x, p.y - fbox.y);
        cv::fillPoly(mask, std::vector<std::vector<cv::Point>>{shifted}, cv::Scalar(255));
        double mx = 0.0;
        cv::minMaxLoc(scoreMap(fbox), nullptr, &mx, nullptr, nullptr, mask);
        if (mx < 0.5) continue;

        cv::Rect cb = cv::boundingRect(c) & contentBounds;
        if (cb.empty()) continue;
        cv::Mat cmask = cv::Mat::zeros(cb.size(), CV_8UC1);
        std::vector<cv::Point> cshift;
        for (const auto& p : c) cshift.emplace_back(p.x - cb.x, p.y - cb.y);
        cv::fillPoly(cmask, std::vector<std::vector<cv::Point>>{cshift}, cv::Scalar(255));
        cv::Mat maskedRaw;
        cv::bitwise_and(rawBinary(cb), cmask, maskedRaw);
        std::vector<cv::Point> pts;
        cv::findNonZero(maskedRaw, pts);
        if (!pts.empty()) {
            for (auto& pt : pts) { pt.x += cb.x; pt.y += cb.y; }
            for (const auto& lp : paddleDbSplitStackedLinePoints(pts)) {
                cv::Rect lb = cv::boundingRect(lp) & contentBounds;
                if (lb.empty()) continue;
                cv::RotatedRect rr = cv::minAreaRect(lp);
                rawBoxes.push_back(lb);
                expandedBoxes.push_back(paddleDbExpandedCrop(lb, resizedSize.width, resizedSize.height,
                                                             rr.size.width, rr.size.height));
            }
        }
    }

    std::vector<cv::Rect> boxes;
    for (const auto& b : paddleDbSeparateNeighborCrops(rawBoxes, expandedBoxes)) {
        auto m = paddleDbScaleBoxOutward({b.x, b.y, b.width, b.height}, scaleX, scaleY, rgb.cols, rgb.rows);
        if (m.width > 0 && m.height > 0) boxes.emplace_back(m.x, m.y, m.width, m.height);
    }
    return boxes;
}

void initAllowlisted(OcrIncrementalBackbone& inc, const std::string& modelId, const std::string& paramSha) {
    inc.registerModelParamSha256(modelId, paramSha);
}

void testAllowlistAndFallback(ncnn::Net& recNet, ncnn::Net& detNet, const std::string& recSha) {
    OcrIncrementalBackbone inc;
    ncnn::Mat dummy(320, 48, 3);
    dummy.fill(0.f);
    ncnn::Mat out;

    // 1. Unregistered model fails closed!
    assert(!inc.run([&]() { return recNet.create_extractor(); },
                    {"UNREGISTERED", 0, 0, 0, 0, 320, 48, 0, false}, dummy, 100, false, out));
    assert(inc.getStats().allowlistRejects == 1);

    // 2. Wrong SHA-256 fails closed!
    inc.registerModelParamSha256("BAD_HASH", "0000000000000000000000000000000000000000000000000000000000000000");
    assert(!inc.run([&]() { return recNet.create_extractor(); },
                    {"BAD_HASH", 0, 0, 0, 0, 320, 48, 0, false}, dummy, 100, false, out));
    assert(inc.getStats().allowlistRejects == 2);

    // 3. Even an allowlisted hash on an incompatible graph falls back safely!
    inc.registerModelParamSha256("BAD_GRAPH", recSha);
    assert(!inc.run([&]() { return detNet.create_extractor(); },
                    {"BAD_GRAPH", 0, 0, 0, 0, 320, 48, 0, false}, dummy, 100, false, out));
    assert(inc.getStats().fullFallbacks == 3);
    std::printf("[PASS] SHA-256 allowlist fail-closed & incompatible graph fallback\n");
}

void testIncrementalEdgeCasesAndBudget(ncnn::Net& recNet, const std::string& recSha) {
    OcrIncrementalBackbone inc;
    initAllowlisted(inc, "LATIN", recSha);
    auto makeRandomMat = [](int w, unsigned seed) {
        ncnn::Mat m(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3);
        m.fill(0.f);
        uint32_t s = seed;
        for (int c = 0; c < 3; ++c) {
            for (int y = 0; y < PADDLE_CTC_INPUT_HEIGHT; ++y) {
                float* row = m.channel(c).row(y);
                for (int x = 0; x < w; ++x) {
                    s = s * 1664525u + 1013904223u;
                    row[x] = (static_cast<float>((s >> 8) & 0xFFFF) / 32768.f) - 1.f;
                }
            }
        }
        return m;
    };
    auto checkParity = [&](const OcrIncrementalBackbone::CacheKey& key, const ncnn::Mat& in, int sliceW, float tol) {
        ncnn::Mat refOut, gotOut;
        {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
        }
        assert(inc.run([&]() { return recNet.create_extractor(); }, key, in, sliceW, false, gotOut));
        float err = maxAbsDiff(refOut, gotOut);
        assert(err < tol);
    };

    // High-entropy random widths with compressed tail ON (strict tolerance catches any contamination!)
    inc.setCompressedTailEnabled(true);
    const OcrIncrementalBackbone::CacheKey k{"LATIN", 10, 20, 0, 0, 120, 32, 0, false};
    ncnn::Mat m80 = makeRandomMat(80, 1);
    checkParity(k, m80, 80, 1e-4f);
    checkParity(k, m80, 80, 1e-4f);
    assert(inc.getStats().exactFullSkips == 1);
    for (int edgeX : {0, 1, 318, 319}) {
        ncnn::Mat mutated = m80.clone();
        mutated.channel(0).row(12)[edgeX] = 0.99f;
        checkParity(k, mutated, 320, 1e-4f);
        m80 = std::move(mutated);
    }
    // Includes crossings of kTailMaxActiveCols (108): sliceW=172 -> a48=108, sliceW=196 -> a48=120
    for (int w : {32, 48, 64, 120, 160, 172, 196, 172, 200, 320, 48}) {
        checkParity(k, makeRandomMat(w, 100u + static_cast<unsigned>(w)), w, 1e-4f);
    }

    // Strict byte-budget LRU eviction check
    inc.setMaxEntries(4);
    for (int i = 0; i < 6; ++i) {
        const OcrIncrementalBackbone::CacheKey ek{"LATIN", i * 50, 0, 0, 0, 100, 30, 0, false};
        checkParity(ek, makeRandomMat(96, 10u + static_cast<unsigned>(i)), 96, 1e-4f);
    }
    const auto st = inc.getStats();
    assert(st.cachedEntries <= 4);
    assert(st.cachedBytes <= OcrIncrementalBackbone::kDefaultMaxCacheBytes);
    assert(st.evictions >= 2);
    assert(st.compressedTailRuns > 0);
    std::printf("[PASS] Edge cases, high-entropy widths, compressedTail=%lu, LRU byte budget (entries=%zu, %.1f MiB, evictions=%lu)\n",
                static_cast<unsigned long>(st.compressedTailRuns),
                st.cachedEntries, static_cast<double>(st.cachedBytes) / (1024.0 * 1024.0),
                static_cast<unsigned long>(st.evictions));
}

void testRtlParity(ncnn::Net& recNet, const std::vector<std::string>& dict, const std::string& recSha) {
    OcrIncrementalBackbone inc;
    initAllowlisted(inc, "LATIN_RTL", recSha);
    float worstErr = 0.f;
    for (int i = 0; i < 6; ++i) {
        cv::Mat img(56, 200, CV_8UC3, cv::Scalar(20, 24, 30));
        char txt[32];
        std::snprintf(txt, sizeof(txt), "A%02d", 10 + i);
        cv::putText(img, txt, cv::Point(18, 40), cv::FONT_HERSHEY_SIMPLEX, 1.1, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
        const int nw = std::min(320, paddleCtcNaturalWidth(img.cols, img.rows));
        cv::Mat strip;
        cv::resize(img, strip, cv::Size(nw, 48));
        ncnn::Mat in = preprocessSlice(strip, true);

        ncnn::Mat refOut, gotOut;
        {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
        }
        assert(inc.run([&]() { return recNet.create_extractor(); },
                       {"LATIN_RTL", 0, 0, 0, 0, 200, 56, 0, true}, in, nw, true, gotOut));
        worstErr = std::max(worstErr, maxAbsDiff(refOut, gotOut));
        auto r = decodeCtc(dict, refOut, 0, nw, true);
        auto g = decodeCtc(dict, gotOut, 0, nw, true);
        assert(r.text == g.text && std::fabs(r.confidence - g.confidence) < 1e-4f);
    }
    assert(worstErr < 1e-4f);
    std::printf("[PASS] RTL right-aligned parity (6/6 exact text & conf, maxErr=%.2e)\n", worstErr);
}

void testTemporalBoxLockSafety() {
    OcrTemporalBoxLock lock;
    cv::Rect area(0, 0, 260, 64);
    cv::Mat base(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(base, "HP 412/500", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    int baseline = 0;
    cv::Size ts = cv::getTextSize("HP 412/500", cv::FONT_HERSHEY_SIMPLEX, 1.0, 2, &baseline);
    std::vector<cv::Rect> box = {cv::Rect(16, 44 - ts.height - 4, ts.width + 16, ts.height + baseline + 8)};
    lock.update(area, base, box);

    std::vector<cv::Rect> out;
    cv::Mat changed(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(changed, "HP 389/500", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(lock.tryReuse(area, changed, out) && out == box);

    cv::Mat grown(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(grown, "HP 389/500 MAX", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, grown, out));

    cv::Mat extra = changed.clone();
    cv::putText(extra, "!", cv::Point(4, 30), cv::FONT_HERSHEY_SIMPLEX, 0.8, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, extra, out));

    cv::Mat blank(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    assert(!lock.tryReuse(area, blank, out));

    cv::Mat inverted(64, 260, CV_8UC3, cv::Scalar(240, 240, 245));
    cv::putText(inverted, "HP 389/500", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(20, 20, 20), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, inverted, out));

    cv::Mat wrongSize(48, 200, CV_8UC3, cv::Scalar(20, 24, 30));
    assert(!lock.tryReuse(area, wrongSize, out));

    cv::Rect offsetArea(100, 200, 260, 64);
    lock.update(offsetArea, base, box);
    assert(lock.tryReuse(offsetArea, changed, out));
    lock.update(offsetArea, base, {});
    assert(!lock.tryReuse(offsetArea, changed, out));

    std::printf("[PASS] OcrTemporalBoxLock safety guards (change=HIT, grow/extra/blank/invert/size/empty=MISS)\n");
}

void testRealFixturesAndCold(ncnn::Net& detNet, ncnn::Net& recNet, const std::vector<std::string>& dict, const std::string& recSha) {
    const std::vector<std::string> fixtures = {
        "core/smart/detection/src/androidTest/assets/fixtures/01_sizes_weights_fonts.png",
        "core/smart/detection/src/androidTest/assets/fixtures/02_numbers_formats_hud.png",
        "core/smart/detection/src/androidTest/assets/fixtures/03_contrast_colors_backgrounds.png",
        "core/smart/detection/src/androidTest/assets/fixtures/04_outlines_shadows_effects.png",
        "core/smart/detection/src/androidTest/assets/fixtures/05_spacing_rotation_layout.png",
        "core/smart/detection/src/androidTest/assets/fixtures/06_paragraphs_medium_contrast.png",
    };

    for (bool compTail : {false, true}) {
        OcrIncrementalBackbone inc;
        initAllowlisted(inc, "LATIN", recSha);
        inc.setCompressedTailEnabled(compTail);
        int totalCrops = 0, exactText = 0, exactConf = 0;
        float worstErr = 0.f;
        double fullMs = 0.0, incMs = 0.0;
        for (const auto& path : fixtures) {
            cv::Mat bgr = cv::imread(path, cv::IMREAD_COLOR);
            if (bgr.empty()) continue;
            cv::Mat rgb;
            cv::cvtColor(bgr, rgb, cv::COLOR_BGR2RGB);
            auto boxes = runDbDetector(detNet, rgb);
            for (const auto& box : boxes) {
                cv::Mat crop = rgb(box);
                if (crop.rows > crop.cols) cv::rotate(crop, crop, cv::ROTATE_90_CLOCKWISE);
                const int nw = paddleCtcNaturalWidth(crop.cols, crop.rows);
                cv::Mat strip;
                cv::resize(crop, strip, cv::Size(nw, 48));
                for (const auto& win : paddleCtcWindowPlan(nw)) {
                    cv::Mat slice = strip(cv::Rect(win.startX, 0, win.width, 48));
                    ncnn::Mat in = preprocessSlice(slice, false);
                    ncnn::Mat refOut, gotOut;
                    auto t0 = Clock::now();
                    {
                        ncnn::Extractor ex = recNet.create_extractor();
                        ex.set_light_mode(true);
                        assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
                    }
                    fullMs += msSince(t0);
                    auto t1 = Clock::now();
                    assert(inc.run([&]() { return recNet.create_extractor(); },
                                   {"LATIN", 0, 0, box.x, box.y, box.width, box.height, win.startX, false},
                                   in, win.width, false, gotOut));
                    incMs += msSince(t1);
                    totalCrops++;
                    worstErr = std::max(worstErr, maxAbsDiff(refOut, gotOut));
                    auto r = decodeCtc(dict, refOut, win.startX, win.width, false);
                    auto g = decodeCtc(dict, gotOut, win.startX, win.width, false);
                    if (r.text == g.text) exactText++;
                    if (std::fabs(r.confidence - g.confidence) < 1e-3f) exactConf++;
                }
            }
        }
        assert(exactText == totalCrops && exactConf == totalCrops);
        assert(worstErr < (compTail ? 1e-4f : 1e-5f));
        std::printf("[PASS] Real fixtures (compTail=%d): %d/%d text, %d/%d conf, maxErr=%.2e | full=%.1fms inc=%.1fms (%.2fx)\n",
                    compTail ? 1 : 0, exactText, totalCrops, exactConf, totalCrops, worstErr, fullMs, incMs, fullMs / incMs);
    }
}

void benchWarmChangingHud(ncnn::Net& recNet, const std::vector<std::string>& dict, const std::string& recSha, int threads) {
    struct SeqDef {
        const char* name;
        int w;
        int h;
        const char* fmt;
        int baseVal;
    };
    const std::vector<SeqDef> seqs = {
        {"live_1dig",  48,  56, "%d",            0},
        {"live_Timer", 130, 56, "03:%02d",       40},
        {"live_HP",    230, 56, "HP %d/500",     412},
        {"live_Score", 270, 56, "Score 84,%03d", 210},
    };
    std::printf("\n=== Warm Changing HUD Recognizer Benchmark (fixed crop slot, 20 unique frames, t=%d) ===\n", threads);
    for (const auto& sd : seqs) {
        std::vector<ncnn::Mat> ins;
        int nw = 0;
        for (int i = 0; i < 20; ++i) {
            cv::Mat img(sd.h, sd.w, CV_8UC3, cv::Scalar(24, 28, 36));
            char txt[32];
            std::snprintf(txt, sizeof(txt), sd.fmt, sd.baseVal + i);
            cv::putText(img, txt, cv::Point(12, sd.h - 16), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(245, 245, 240), 2, cv::LINE_AA);
            nw = std::min(320, paddleCtcNaturalWidth(img.cols, img.rows));
            cv::Mat strip;
            cv::resize(img, strip, cv::Size(nw, 48));
            ins.push_back(preprocessSlice(strip, false));
        }

        // Full reference
        std::vector<Decoded> refs;
        { ncnn::Extractor ex = recNet.create_extractor(); ex.set_light_mode(true); ncnn::Mat o; ex.input("in0", ins[0]); ex.extract("out0", o); }
        auto t0 = Clock::now();
        for (const auto& in : ins) {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            ncnn::Mat o;
            assert(ex.input("in0", in) == 0 && ex.extract("out0", o) == 0);
            refs.push_back(decodeCtc(dict, o, 0, nw, false));
        }
        double fullMs = msSince(t0);

        auto runMode = [&](bool compTail, double& outMs, int& txtOk, int& confOk) {
            OcrIncrementalBackbone inc;
            initAllowlisted(inc, "LATIN", recSha);
            inc.setCompressedTailEnabled(compTail);
            txtOk = 0; confOk = 0;
            auto ts = Clock::now();
            for (size_t i = 0; i < ins.size(); ++i) {
                ncnn::Mat o;
                assert(inc.run([&]() { return recNet.create_extractor(); },
                               {"LATIN", 0, 0, 0, 0, sd.w, sd.h, 0, false}, ins[i], nw, false, o));
                auto g = decodeCtc(dict, o, 0, nw, false);
                if (g.text == refs[i].text) txtOk++;
                if (std::fabs(g.confidence - refs[i].confidence) < 1e-3f) confOk++;
            }
            outMs = msSince(ts);
            assert(txtOk == static_cast<int>(ins.size()));
            assert(confOk == static_cast<int>(ins.size()));
        };

        double v1Ms = 0, v2Ms = 0;
        int t1 = 0, c1 = 0, t2 = 0, c2 = 0;
        runMode(false, v1Ms, t1, c1);
        runMode(true,  v2Ms, t2, c2);
        std::printf("  %-11s (nw=%3d): full=%5.1fms | v1_inc=%5.1fms (%4.2fx, %d/%d) | v2_inc+compTail=%5.1fms (%4.2fx, %d/%d)\n",
                    sd.name, nw, fullMs, v1Ms, fullMs / v1Ms, t1, c1, v2Ms, fullMs / v2Ms, t2, c2);
    }
}

} // namespace

int main() {
    // NIST SHA-256 vector ("abc") and missing-file check
    const uint8_t abc[] = {'a', 'b', 'c'};
    assert(detail::ocrSha256Hex(abc, 3) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    assert(detail::ocrSha256File("does/not/exist.param").empty());

    const std::string recSha = detail::ocrSha256File(kRecParam);
    assert(OcrIncrementalBackbone::isAllowedParamSha256(recSha));
    std::printf("Verified rec.ncnn.param SHA-256: %s\n", recSha.c_str());

    std::ifstream df(kRecDict);
    auto dict = readPaddleCtcDictionary(df);

    testTemporalBoxLockSafety();

    for (int threads : {1, 4}) {
        ncnn::Net detNet, recNet;
        detNet.opt.num_threads = threads;
        detNet.opt.use_packing_layout = true;
        detNet.opt.lightmode = true;
        assert(detNet.load_param(kDetParam) == 0 && detNet.load_model(kDetBin) == 0);

        recNet.opt.num_threads = threads;
        recNet.opt.use_packing_layout = true;
        recNet.opt.lightmode = true;
        assert(recNet.load_param(kRecParam) == 0 && recNet.load_model(kRecBin) == 0);

        if (threads == 1) {
            testAllowlistAndFallback(recNet, detNet, recSha);
            testIncrementalEdgeCasesAndBudget(recNet, recSha);
            testRtlParity(recNet, dict, recSha);
            testRealFixturesAndCold(detNet, recNet, dict, recSha);
        }
        benchWarmChangingHud(recNet, dict, recSha, threads);
    }
    return 0;
}
