/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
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
#include "../../main/cpp/detector/matching/text/ocr_number_parser.hpp"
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

void testFallbackOnUnsupportedGraph(ncnn::Net& detNet) {
    OcrIncrementalBackbone inc;
    ncnn::Mat dummy(320, 48, 3);
    dummy.fill(0.f);
    ncnn::Mat out;
    bool ok = inc.run([&]() { return detNet.create_extractor(); },
                      {"DET_AS_UNSUPPORTED", 0, 0, 0, 0, 320, 48, 0, false},
                      dummy, 100, false, out);
    assert(!ok);
    assert(inc.getStats().fullFallbacks == 1);
    std::printf("[PASS] Unsupported model graph cleanly falls back to full inference\n");
}

void testIncrementalEdgeCases(ncnn::Net& recNet) {
    OcrIncrementalBackbone inc;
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
    auto checkParity = [&](const OcrIncrementalBackbone::CacheKey& key, const ncnn::Mat& in, int sliceW) {
        ncnn::Mat refOut, gotOut;
        {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
        }
        assert(inc.run([&]() { return recNet.create_extractor(); }, key, in, sliceW, false, gotOut));
        assert(maxAbsDiff(refOut, gotOut) < 1e-4f);
    };

    const OcrIncrementalBackbone::CacheKey k{"LATIN", 10, 20, 0, 0, 120, 32, 0, false};
    // 1. Short -> longer -> full 320 -> shorter warm transitions
    ncnn::Mat m80 = makeRandomMat(80, 1);
    checkParity(k, m80, 80);
    // 2. Identical frame hits exactFullSkips
    checkParity(k, m80, 80);
    assert(inc.getStats().exactFullSkips == 1);
    // 3. Single-pixel mutations at edges x=0, 1, 318, 319
    for (int edgeX : {0, 1, 318, 319}) {
        ncnn::Mat mutated = m80.clone();
        mutated.channel(0).row(12)[edgeX] = 0.99f;
        checkParity(k, mutated, 320);
        m80 = std::move(mutated);
    }
    checkParity(k, makeRandomMat(200, 2), 200);
    checkParity(k, makeRandomMat(320, 3), 320);
    checkParity(k, makeRandomMat(64, 4), 64);

    // 4. LRU eviction beyond kDefaultMaxEntries (4)
    for (int i = 0; i < 6; ++i) {
        const OcrIncrementalBackbone::CacheKey ek{"LATIN", i * 50, 0, 0, 0, 100, 30, 0, false};
        checkParity(ek, makeRandomMat(96, 10u + static_cast<unsigned>(i)), 96);
    }
    std::printf("[PASS] Incremental edge cases (exactFullSkip, x=0/1/318/319, 320px, short->long->short, LRU eviction)\n");
}

void testRtlParity(ncnn::Net& recNet, const std::vector<std::string>& dict) {
    OcrIncrementalBackbone inc;
    float worstErr = 0.f;
    for (int i = 0; i < 6; ++i) {
        cv::Mat img(56, 200, CV_8UC3, cv::Scalar(20, 24, 30));
        char txt[32];
        std::snprintf(txt, sizeof(txt), "A%02d", 10 + i);
        cv::putText(img, txt, cv::Point(18, 40), cv::FONT_HERSHEY_SIMPLEX, 1.1, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
        const int nw = std::min(320, paddleCtcNaturalWidth(img.cols, img.rows));
        cv::Mat strip;
        cv::resize(img, strip, cv::Size(nw, 48));
        ncnn::Mat in = preprocessSlice(strip, /*isRtl=*/true);

        ncnn::Mat refOut, gotOut;
        {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
        }
        bool ok = inc.run([&]() { return recNet.create_extractor(); },
                          {"LATIN_RTL", 0, 0, 0, 0, 200, 56, 0, true}, in, nw, true, gotOut);
        assert(ok);
        worstErr = std::max(worstErr, maxAbsDiff(refOut, gotOut));
        auto r = decodeCtc(dict, refOut, 0, nw, true);
        auto g = decodeCtc(dict, gotOut, 0, nw, true);
        assert(r.text == g.text);
        assert(std::fabs(r.confidence - g.confidence) < 1e-4f);
    }
    assert(worstErr < 1e-3f);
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
    // 1. Changing digits inside same box -> HIT!
    cv::Mat changed(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(changed, "HP 389/500", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(lock.tryReuse(area, changed, out));
    assert(out == box);

    // 2. Growing text outside box -> MISS (forces det.ncnn)!
    cv::Mat grown(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(grown, "HP 389/500 MAX", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, grown, out));

    // 3. New word outside box -> MISS!
    cv::Mat extra = changed.clone();
    cv::putText(extra, "!", cv::Point(4, 30), cv::FONT_HERSHEY_SIMPLEX, 0.8, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, extra, out));

    // 4. Blanked ROI -> MISS!
    cv::Mat blank(64, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    assert(!lock.tryReuse(area, blank, out));

    // 5. Inverted background polarity -> MISS!
    cv::Mat inverted(64, 260, CV_8UC3, cv::Scalar(240, 240, 245));
    cv::putText(inverted, "HP 389/500", cv::Point(20, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(20, 20, 20), 2, cv::LINE_AA);
    assert(!lock.tryReuse(area, inverted, out));

    // 6. Periodic refresh cap triggers fallback!
    OcrTemporalBoxLock::Config cfg;
    cfg.maxConsecutiveHits = 3;
    OcrTemporalBoxLock capped(cfg);
    capped.update(area, base, box);
    assert(capped.tryReuse(area, changed, out));
    assert(capped.tryReuse(area, changed, out));
    assert(capped.tryReuse(area, changed, out));
    assert(!capped.tryReuse(area, changed, out));

    // 7. Mismatched rgbCrop size vs detectionArea -> MISS (never returns unclamped boxes!)
    cv::Mat wrongSize(48, 200, CV_8UC3, cv::Scalar(20, 24, 30));
    assert(!lock.tryReuse(area, wrongSize, out));

    // 8. Non-zero detectionArea offset works, and empty update() clears existing lock
    cv::Rect offsetArea(100, 200, 260, 64);
    lock.update(offsetArea, base, box);
    assert(lock.tryReuse(offsetArea, changed, out));
    lock.update(offsetArea, base, {});
    assert(!lock.tryReuse(offsetArea, changed, out));

    // 9. Multi-box partial blanking -> MISS
    cv::Mat twoLine(120, 260, CV_8UC3, cv::Scalar(20, 24, 30));
    cv::putText(twoLine, "HP 412", cv::Point(20, 40), cv::FONT_HERSHEY_SIMPLEX, 0.9, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    cv::putText(twoLine, "MP 120", cv::Point(20, 96), cv::FONT_HERSHEY_SIMPLEX, 0.9, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    cv::Rect twoArea(0, 0, 260, 120);
    std::vector<cv::Rect> twoBoxes = {cv::Rect(16, 12, 130, 36), cv::Rect(16, 68, 130, 36)};
    lock.update(twoArea, twoLine, twoBoxes);
    assert(lock.tryReuse(twoArea, twoLine, out));
    cv::Mat oneBlank = twoLine.clone();
    oneBlank(cv::Rect(16, 68, 130, 36)).setTo(cv::Scalar(20, 24, 30));
    assert(!lock.tryReuse(twoArea, oneBlank, out));
    std::printf("[PASS] OcrTemporalBoxLock safety guards (change=HIT, grow/extra/blank/invert/cap/size/empty/partial=MISS)\n");
}

void benchEndToEndSequence(
        ncnn::Net& detNet,
        ncnn::Net& recNet,
        const std::vector<std::string>& dict,
        const std::string& name,
        const std::vector<cv::Mat>& frames,
        int threads)
{
    // Baseline: full DBNet + full W=320 rec.ncnn every frame
    std::vector<std::string> baseTexts;
    std::vector<std::vector<float>> baseConfs;
    std::vector<std::vector<cv::Rect>> baseBoxes;
    double baseDetMs = 0.0, baseRecMs = 0.0;

    // Warmup
    {
        auto b = runDbDetector(detNet, frames[0]);
        if (!b.empty()) {
            cv::Mat c = frames[0](b[0]);
            int nw = std::min(320, paddleCtcNaturalWidth(c.cols, c.rows));
            cv::Mat s; cv::resize(c, s, cv::Size(nw, 48));
            ncnn::Mat in = preprocessSlice(s, false);
            ncnn::Extractor ex = recNet.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat o; ex.input("in0", in); ex.extract("out0", o);
        }
    }

    for (const auto& rgb : frames) {
        auto td0 = Clock::now();
        auto boxes = runDbDetector(detNet, rgb);
        baseDetMs += msSince(td0);
        baseBoxes.push_back(boxes);

        std::string txt; std::vector<float> confs;
        auto tr0 = Clock::now();
        for (const auto& box : boxes) {
            cv::Mat crop = rgb(box);
            if (crop.rows > crop.cols) cv::rotate(crop, crop, cv::ROTATE_90_CLOCKWISE);
            const int nw = std::min(320, paddleCtcNaturalWidth(crop.cols, crop.rows));
            cv::Mat strip; cv::resize(crop, strip, cv::Size(nw, 48));
            ncnn::Mat in = preprocessSlice(strip, false);
            ncnn::Extractor ex = recNet.create_extractor(); ex.set_light_mode(true);
            ncnn::Mat out; ex.input("in0", in); ex.extract("out0", out);
            auto d = decodeCtc(dict, out, 0, nw, false);
            if (!txt.empty()) txt += "|";
            txt += d.text;
            confs.push_back(d.confidence);
        }
        baseRecMs += msSince(tr0);
        baseTexts.push_back(txt);
        baseConfs.push_back(std::move(confs));
    }

    // Mode A: Exact Incremental Split-Backbone ONLY (full DBNet every frame)
    OcrIncrementalBackbone incOnly;
    double incADetMs = 0.0, incARecMs = 0.0;
    int incATextOk = 0, incAConfOk = 0;
    for (size_t i = 0; i < frames.size(); ++i) {
        const auto& rgb = frames[i];
        auto td0 = Clock::now();
        auto boxes = runDbDetector(detNet, rgb);
        incADetMs += msSince(td0);

        std::string txt; std::vector<float> confs;
        auto tr0 = Clock::now();
        for (const auto& box : boxes) {
            cv::Mat crop = rgb(box);
            if (crop.rows > crop.cols) cv::rotate(crop, crop, cv::ROTATE_90_CLOCKWISE);
            const int nw = std::min(320, paddleCtcNaturalWidth(crop.cols, crop.rows));
            cv::Mat strip; cv::resize(crop, strip, cv::Size(nw, 48));
            ncnn::Mat in = preprocessSlice(strip, false);
            ncnn::Mat out;
            bool ok = incOnly.run([&]() { return recNet.create_extractor(); },
                                  {"LATIN", 0, 0, box.x, box.y, box.width, box.height, 0, false},
                                  in, nw, false, out);
            assert(ok);
            assert(incOnly.getStats().fullFallbacks == 0);
            auto d = decodeCtc(dict, out, 0, nw, false);
            if (!txt.empty()) txt += "|";
            txt += d.text;
            confs.push_back(d.confidence);
        }
        incARecMs += msSince(tr0);
        if (txt == baseTexts[i]) incATextOk++;
        bool allConfsMatch = (confs.size() == baseConfs[i].size());
        for (size_t ci = 0; ci < confs.size() && allConfsMatch; ++ci) {
            if (std::fabs(confs[ci] - baseConfs[i][ci]) >= 1e-4f) allConfsMatch = false;
        }
        if (allConfsMatch) incAConfOk++;
    }

    // Mode B: Exact Incremental Split-Backbone + Opt-In Temporal Box Lock
    OcrIncrementalBackbone incLock;
    OcrTemporalBoxLock boxLock;
    double incBDetMs = 0.0, incBRecMs = 0.0;
    int incBTextOk = 0, incBConfOk = 0;
    for (size_t i = 0; i < frames.size(); ++i) {
        const auto& rgb = frames[i];
        cv::Rect area(0, 0, rgb.cols, rgb.rows);
        auto td0 = Clock::now();
        std::vector<cv::Rect> boxes;
        if (!boxLock.tryReuse(area, rgb, boxes)) {
            boxes = runDbDetector(detNet, rgb);
            boxLock.update(area, rgb, boxes);
        }
        incBDetMs += msSince(td0);

        std::string txt; std::vector<float> confs;
        auto tr0 = Clock::now();
        for (const auto& box : boxes) {
            cv::Mat crop = rgb(box);
            if (crop.rows > crop.cols) cv::rotate(crop, crop, cv::ROTATE_90_CLOCKWISE);
            const int nw = std::min(320, paddleCtcNaturalWidth(crop.cols, crop.rows));
            cv::Mat strip; cv::resize(crop, strip, cv::Size(nw, 48));
            ncnn::Mat in = preprocessSlice(strip, false);
            ncnn::Mat out;
            bool ok = incLock.run([&]() { return recNet.create_extractor(); },
                                  {"LATIN", 0, 0, box.x, box.y, box.width, box.height, 0, false},
                                  in, nw, false, out);
            assert(ok);
            assert(incLock.getStats().fullFallbacks == 0);
            auto d = decodeCtc(dict, out, 0, nw, false);
            if (!txt.empty()) txt += "|";
            txt += d.text;
            confs.push_back(d.confidence);
        }
        incBRecMs += msSince(tr0);
        if (txt == baseTexts[i]) incBTextOk++;
        bool allConfsMatch = (confs.size() == baseConfs[i].size());
        for (size_t ci = 0; ci < confs.size() && allConfsMatch; ++ci) {
            if (std::fabs(confs[ci] - baseConfs[i][ci]) >= 1e-4f) allConfsMatch = false;
        }
        if (allConfsMatch) incBConfOk++;
    }

    assert(incATextOk == static_cast<int>(frames.size()));
    assert(incAConfOk == static_cast<int>(frames.size()));
    const double baseTot = baseDetMs + baseRecMs;
    const double incATot = incADetMs + incARecMs;
    const double incBTot = incBDetMs + incBRecMs;
    std::printf("t=%d %-14s | base=%6.1fms (det=%5.1f rec=%5.1f) | incExact=%6.1fms (rec=%5.1f, %4.2fx total / %4.2fx rec, txt=%d/%zu conf=%d/%zu) | +boxLock=%6.1fms (det=%4.1f rec=%5.1f, %4.2fx total, lockHits=%lu/%zu, txt=%d/%zu conf=%d/%zu)\n",
                threads, name.c_str(),
                baseTot, baseDetMs, baseRecMs,
                incATot, incARecMs, baseTot / incATot, baseRecMs / incARecMs,
                incATextOk, frames.size(), incAConfOk, frames.size(),
                incBTot, incBDetMs, incBRecMs, baseTot / incBTot,
                static_cast<unsigned long>(boxLock.getStats().hits), frames.size(),
                incBTextOk, frames.size(), incBConfOk, frames.size());
}

void testRealFixtures(ncnn::Net& detNet, ncnn::Net& recNet, const std::vector<std::string>& dict) {
    const std::vector<std::string> fixtures = {
        "core/smart/detection/src/androidTest/assets/fixtures/01_sizes_weights_fonts.png",
        "core/smart/detection/src/androidTest/assets/fixtures/02_numbers_formats_hud.png",
        "core/smart/detection/src/androidTest/assets/fixtures/03_contrast_colors_backgrounds.png",
        "core/smart/detection/src/androidTest/assets/fixtures/04_outlines_shadows_effects.png",
        "core/smart/detection/src/androidTest/assets/fixtures/05_spacing_rotation_layout.png",
        "core/smart/detection/src/androidTest/assets/fixtures/06_paragraphs_medium_contrast.png",
    };
    OcrIncrementalBackbone inc;
    int totalCrops = 0, exactText = 0, exactConf = 0;
    float worstErr = 0.f;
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
                {
                    ncnn::Extractor ex = recNet.create_extractor();
                    ex.set_light_mode(true);
                    assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
                }
                bool ok = inc.run([&]() { return recNet.create_extractor(); },
                                  {"LATIN", 0, 0, box.x, box.y, box.width, box.height, win.startX, false},
                                  in, win.width, false, gotOut);
                assert(ok);
                totalCrops++;
                worstErr = std::max(worstErr, maxAbsDiff(refOut, gotOut));
                auto r = decodeCtc(dict, refOut, win.startX, win.width, false);
                auto g = decodeCtc(dict, gotOut, win.startX, win.width, false);
                if (r.text == g.text) exactText++;
                if (std::fabs(r.confidence - g.confidence) < 1e-4f) exactConf++;
            }
        }
    }
    assert(totalCrops > 0);
    assert(exactText == totalCrops);
    assert(exactConf == totalCrops);
    assert(worstErr < 1e-3f);
    std::printf("[PASS] Real Macrion fixture parity: %d/%d exact text, %d/%d exact conf, maxErr=%.2e\n",
                exactText, totalCrops, exactConf, totalCrops, worstErr);
}

void testDatasetParity(ncnn::Net& recNet, const std::vector<std::string>& dict) {
    std::ifstream f(".gradle/ocr-exp/dataset/manifest.csv");
    if (!f.is_open()) {
        std::printf("[SKIP] .gradle/ocr-exp/dataset/manifest.csv not present\n");
        return;
    }
    std::string line;
    std::getline(f, line);
    OcrIncrementalBackbone inc;
    int total = 0, exactText = 0, exactConf = 0;
    float worstErr = 0.f;
    double fullMs = 0.0, incMs = 0.0;
    while (std::getline(f, line)) {
        if (line.empty()) continue;
        std::stringstream ss(line);
        std::string name;
        std::getline(ss, name, ',');
        cv::Mat bgr = cv::imread(".gradle/ocr-exp/dataset/" + name + ".png", cv::IMREAD_COLOR);
        if (bgr.empty()) continue;
        cv::Mat rgb;
        cv::cvtColor(bgr, rgb, cv::COLOR_BGR2RGB);
        const int nw = std::min(320, paddleCtcNaturalWidth(rgb.cols, rgb.rows));
        cv::Mat strip;
        cv::resize(rgb, strip, cv::Size(nw, 48));
        ncnn::Mat in = preprocessSlice(strip, false);

        ncnn::Mat refOut, gotOut;
        auto tf0 = Clock::now();
        {
            ncnn::Extractor ex = recNet.create_extractor();
            ex.set_light_mode(true);
            assert(ex.input("in0", in) == 0 && ex.extract("out0", refOut) == 0);
        }
        fullMs += msSince(tf0);

        auto ti0 = Clock::now();
        bool ok = inc.run([&]() { return recNet.create_extractor(); },
                          {"LATIN", 0, 0, 0, 0, rgb.cols, rgb.rows, 0, false},
                          in, nw, false, gotOut);
        incMs += msSince(ti0);
        assert(ok);
        total++;
        worstErr = std::max(worstErr, maxAbsDiff(refOut, gotOut));
        auto r = decodeCtc(dict, refOut, 0, nw, false);
        auto g = decodeCtc(dict, gotOut, 0, nw, false);
        if (r.text == g.text) exactText++;
        if (std::fabs(r.confidence - g.confidence) < 1e-4f) exactConf++;
    }
    assert(exactText == total && exactConf == total && worstErr < 1e-3f);
    std::printf("[PASS] Cold unrelated 48-sample multi-font parity: %d/%d text, %d/%d conf, maxErr=%.2e | full=%.1fms inc=%.1fms (%.2fx)\n",
                exactText, total, exactConf, total, worstErr, fullMs, incMs, fullMs / incMs);
}

} // namespace

int main() {
    std::ifstream df(kRecDict);
    auto dict = readPaddleCtcDictionary(df);

    // Build realistic changing-text sequences (0% pixel cache hit!)
    std::vector<cv::Mat> liveHp, liveScore, liveTimer, liveMulti;
    for (int i = 0; i < 20; ++i) {
        {
            cv::Mat img(64, 260, CV_8UC3, cv::Scalar(24, 28, 36));
            char txt[32]; std::snprintf(txt, sizeof(txt), "HP %d/500", 412 + i);
            cv::putText(img, txt, cv::Point(18, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(245, 245, 240), 2, cv::LINE_AA);
            liveHp.push_back(img);
        }
        {
            cv::Mat img(64, 300, CV_8UC3, cv::Scalar(240, 240, 244));
            char txt[32]; std::snprintf(txt, sizeof(txt), "Score: 84,%03d", 210 + i);
            cv::putText(img, txt, cv::Point(14, 44), cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(20, 24, 32), 2, cv::LINE_AA);
            liveScore.push_back(img);
        }
        {
            cv::Mat img(64, 180, CV_8UC3, cv::Scalar(18, 22, 28));
            char txt[32]; std::snprintf(txt, sizeof(txt), "03:%02d", 40 + i);
            cv::putText(img, txt, cv::Point(18, 44), cv::FONT_HERSHEY_SIMPLEX, 1.15, cv::Scalar(250, 235, 120), 2, cv::LINE_AA);
            liveTimer.push_back(img);
        }
        {
            cv::Mat img(140, 300, CV_8UC3, cv::Scalar(22, 26, 34));
            char l1[32], l2[32], l3[32];
            std::snprintf(l1, sizeof(l1), "Gold: %d", 3900 + i * 7);
            std::snprintf(l2, sizeof(l2), "Wave: %02d/20", 1 + (i % 19));
            std::snprintf(l3, sizeof(l3), "Ping: %dms", 30 + (i * 3) % 40);
            cv::putText(img, l1, cv::Point(16, 36), cv::FONT_HERSHEY_SIMPLEX, 0.85, cv::Scalar(245, 220, 120), 2, cv::LINE_AA);
            cv::putText(img, l2, cv::Point(16, 80), cv::FONT_HERSHEY_SIMPLEX, 0.85, cv::Scalar(235, 240, 245), 2, cv::LINE_AA);
            cv::putText(img, l3, cv::Point(16, 124), cv::FONT_HERSHEY_SIMPLEX, 0.85, cv::Scalar(150, 240, 160), 2, cv::LINE_AA);
            liveMulti.push_back(img);
        }
    }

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

        std::printf("\n=== Host ncnn-20260113 + OpenCV 4.13.0 (threads=%d) ===\n", threads);
        if (threads == 1) {
            testFallbackOnUnsupportedGraph(detNet);
            testIncrementalEdgeCases(recNet);
            testRtlParity(recNet, dict);
            testRealFixtures(detNet, recNet, dict);
            testDatasetParity(recNet, dict);
        }
        benchEndToEndSequence(detNet, recNet, dict, "live_HP",    liveHp,    threads);
        benchEndToEndSequence(detNet, recNet, dict, "live_Score", liveScore, threads);
        benchEndToEndSequence(detNet, recNet, dict, "live_Timer", liveTimer, threads);
        benchEndToEndSequence(detNet, recNet, dict, "live_Multi", liveMulti, threads);
    }
    return 0;
}
