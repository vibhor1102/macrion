/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <string>
#include <vector>

#include "detector/images/screen_image.hpp"
#include "detector/matching/text/text_matcher.hpp"

using namespace smartautoclicker;

namespace {

    constexpr const char* kMetricsTag = "io.github.vibhor1102.macrion.hosteval";
    constexpr const char* kLatinId = "LATIN";

    struct TimingSummary {
        double meanUs = 0.0;
        double p50Us = 0.0;
        double p95Us = 0.0;
        double p99Us = 0.0;
    };

    TimingSummary summarize(std::vector<double> samples) {
        TimingSummary out;
        if (samples.empty()) return out;
        std::sort(samples.begin(), samples.end());
        out.meanUs = std::accumulate(samples.begin(), samples.end(), 0.0) / static_cast<double>(samples.size());
        auto pct = [&](double q) {
            const size_t idx = std::min(samples.size() - 1, static_cast<size_t>(std::floor(q * (samples.size() - 1))));
            return samples[idx];
        };
        out.p50Us = pct(0.50);
        out.p95Us = pct(0.95);
        out.p99Us = pct(0.99);
        return out;
    }

    cv::Mat loadAsRgba(const std::string& path) {
        cv::Mat bgr = cv::imread(path, cv::IMREAD_COLOR);
        if (bgr.empty()) return {};
        cv::Mat rgba;
        cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
        return rgba;
    }

    void setFrame(ScreenImage& screen, const cv::Mat& rgba) {
        auto copy = std::make_unique<cv::Mat>(rgba.clone());
        screen.processNewData(std::move(copy), kMetricsTag);
    }

    cv::Mat makeTextCanvasRgba(
            const std::string& text,
            cv::Size size,
            cv::Point origin,
            double fontScale,
            int thickness,
            cv::Scalar fgRgb,
            cv::Scalar bgRgb)
    {
        cv::Mat rgba(size, CV_8UC4, cv::Scalar(bgRgb[0], bgRgb[1], bgRgb[2], 255));
        cv::putText(rgba, text, origin, cv::FONT_HERSHEY_SIMPLEX, fontScale,
                    cv::Scalar(fgRgb[0], fgRgb[1], fgRgb[2], 255), thickness, cv::LINE_AA);
        return rgba;
    }

    // Blends a continuously moving animated game-like background into the frame while keeping
    // the text strokes crisp (simulates translucent UI panel over animated scene).
    cv::Mat applyAnimatedBackgroundRgba(const cv::Mat& srcRgba, int phase, double blendAlpha, bool movingStripe) {
        cv::Mat dst = srcRgba.clone();
        const int w = dst.cols;
        const int h = dst.rows;
        const int stripeX = movingStripe ? ((phase * 17) % std::max(1, w)) : -1000;
        for (int y = 0; y < h; ++y) {
            cv::Vec4b* row = dst.ptr<cv::Vec4b>(y);
            for (int x = 0; x < w; ++x) {
                const float w1 = std::sin((x + phase * 9) * 0.045f) * 50.0f;
                const float w2 = std::cos((y - phase * 6) * 0.070f) * 40.0f;
                const int checker = (((x + phase * 5) / 16 + (y + phase * 3) / 16) & 1) ? 28 : -22;
                float r = 60.0f + w1 + w2 + checker;
                float g = 90.0f + w1 * 0.6f - w2 * 0.8f + checker * 0.8f;
                float b = 135.0f - w1 * 0.5f + w2 + checker;
                if (movingStripe && std::abs(x - stripeX) < 10) {
                    r += 70.0f;
                    g += 65.0f;
                    b += 40.0f;
                }
                const cv::Vec4b px = row[x];
                row[x][0] = static_cast<uint8_t>(std::clamp(px[0] * (1.0 - blendAlpha) + r * blendAlpha, 0.0, 255.0));
                row[x][1] = static_cast<uint8_t>(std::clamp(px[1] * (1.0 - blendAlpha) + g * blendAlpha, 0.0, 255.0));
                row[x][2] = static_cast<uint8_t>(std::clamp(px[2] * (1.0 - blendAlpha) + b * blendAlpha, 0.0, 255.0));
                row[x][3] = 255;
            }
        }
        return dst;
    }

    cv::Mat scaleContrastRgba(const cv::Mat& srcRgba, double contrast, double brightness) {
        cv::Mat out;
        srcRgba.convertTo(out, CV_8UC4, contrast, brightness);
        return out;
    }

    cv::Mat invertRgbKeepAlpha(const cv::Mat& srcRgba) {
        cv::Mat out = srcRgba.clone();
        for (int y = 0; y < out.rows; ++y) {
            cv::Vec4b* row = out.ptr<cv::Vec4b>(y);
            for (int x = 0; x < out.cols; ++x) {
                row[x][0] = static_cast<uint8_t>(255 - row[x][0]);
                row[x][1] = static_cast<uint8_t>(255 - row[x][1]);
                row[x][2] = static_cast<uint8_t>(255 - row[x][2]);
            }
        }
        return out;
    }

    cv::Mat shiftRgba(const cv::Mat& srcRgba, int dx, int dy) {
        cv::Mat out(srcRgba.size(), CV_8UC4, cv::Scalar(20, 30, 45, 255));
        cv::Mat M = (cv::Mat_<double>(2, 3) << 1, 0, dx, 0, 1, dy);
        cv::warpAffine(srcRgba, out, M, srcRgba.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
        return out;
    }

    cv::Mat scaleAroundCenterRgba(const cv::Mat& srcRgba, double scale) {
        cv::Mat out;
        cv::Point2f center(srcRgba.cols * 0.5f, srcRgba.rows * 0.5f);
        cv::Mat M = cv::getRotationMatrix2D(center, 0.0, scale);
        cv::warpAffine(srcRgba, out, M, srcRgba.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
        return out;
    }

    cv::Mat overlayTranslucentNoiseInBox(const cv::Mat& srcRgba, const cv::Rect& roi, int seed, double alpha) {
        cv::Mat out = srcRgba.clone();
        cv::RNG rng(seed);
        cv::Rect r = roi & cv::Rect(0, 0, out.cols, out.rows);
        if (r.empty()) return out;
        cv::Mat noise(r.size(), CV_8UC4);
        rng.fill(noise, cv::RNG::UNIFORM, 0, 255);
        cv::Mat patch = out(r);
        cv::addWeighted(patch, 1.0 - alpha, noise, alpha, 0.0, patch);
        return out;
    }

    struct Confusion {
        int tp = 0;
        int fp = 0;
        int tn = 0;
        int fn = 0;
        void add(bool pred, bool truth) {
            if (pred && truth) ++tp;
            else if (pred && !truth) ++fp;
            else if (!pred && !truth) ++tn;
            else ++fn;
        }
        void print(const std::string& label) const {
            std::cout << label << ": TP=" << tp << " FP=" << fp << " TN=" << tn << " FN=" << fn
                      << " (total=" << (tp + fp + tn + fn) << ")" << std::endl;
        }
    };

    struct FixtureCase {
        std::string name;
        std::string path;
        std::string conditionText;
        cv::Rect roi;
        int threshold;
    };

    void printUsage() {
        std::cout << "Usage: host_eval <detect_model_dir> <latin_rec_model_dir> <fixtures_dir> <raw_dir>" << std::endl;
    }

} // namespace

int main(int argc, char** argv) {
    if (argc < 5) {
        printUsage();
        return 2;
    }
    const std::string detModelDir = argv[1];
    const std::string recModelDir = argv[2];
    const std::string fixturesDir = argv[3];
    const std::string rawDir = argv[4];

    std::map<std::string, std::string> recModels{{kLatinId, recModelDir}};

    TextMatcher baselineMatcher;
    TextMatcher trackedMatcher;
    if (!baselineMatcher.init(detModelDir, recModels) || !trackedMatcher.init(detModelDir, recModels)) {
        std::cerr << "Failed to initialize production DBNet/SVTR models." << std::endl;
        return 1;
    }

    TextTemplateTrackerConfig trackerCfg;
    trackerCfg.enabled = true;
    trackerCfg.revalidateIntervalChecks = 25;
    trackerCfg.maxAgeMs = 0; // Drive revalidation deterministically by check count in benchmark
    trackedMatcher.setTemplateTrackerConfig(trackerCfg);

    ScreenImage screen;

    std::cout << "=== Section 1: Real Repository OCR Fixture Calibration & Discovery ===" << std::endl;
    std::vector<FixtureCase> fixtures = {
            {"04_play_now", fixturesDir + "/04_outlines_shadows_effects.png", "PLAY NOW", cv::Rect(40, 940, 500, 150), 90},
            {"04_claim_250", fixturesDir + "/04_outlines_shadows_effects.png", "CLAIM", cv::Rect(530, 940, 500, 150), 90},
            {"02_score_hud", fixturesDir + "/02_numbers_formats_hud.png", "SCORE", cv::Rect(56, 853, 454, 130), 90},
            {"02_coins_hud", fixturesDir + "/02_numbers_formats_hud.png", "COINS", cv::Rect(56, 1018, 454, 130), 90},
    };

    // Also inspect 03 and screen_text_conditions if present.
    {
        cv::Mat f03 = loadAsRgba(fixturesDir + "/03_contrast_colors_backgrounds.png");
        if (!f03.empty()) {
            setFrame(screen, f03);
            auto* res = baselineMatcher.matchText(screen, "START", kLatinId, cv::Rect(0, 0, f03.cols, f03.rows / 2), 85);
            if (res->isDetected()) {
                cv::Rect box = res->getResultArea();
                cv::Rect roi = cv::Rect(
                        std::max(0, box.x - 40),
                        std::max(0, box.y - 30),
                        std::min(f03.cols - std::max(0, box.x - 40), box.width + 80),
                        std::min(f03.rows - std::max(0, box.y - 30), box.height + 60));
                fixtures.push_back({"03_auto_start", fixturesDir + "/03_contrast_colors_backgrounds.png", "START", roi, 85});
            } else {
                std::cout << "Note: 03_contrast_colors_backgrounds top-half 'START' not detected (top candidate='"
                          << res->getRecognizedText() << "', conf=" << res->getResultConfidence() << ")" << std::endl;
            }
        }
        cv::Mat fRaw = loadAsRgba(rawDir + "/screen_text_conditions.png");
        if (!fRaw.empty()) {
            setFrame(screen, fRaw);
            auto* res = baselineMatcher.matchText(screen, "START", kLatinId, cv::Rect(0, 0, fRaw.cols, fRaw.rows), 85);
            std::cout << "Raw screen_text_conditions.png 'START' baseline: detected=" << res->isDetected()
                      << " text='" << res->getRecognizedText() << "' conf=" << res->getResultConfidence()
                      << " candidates=" << res->getCandidates().size() << std::endl;
            if (!res->getCandidates().empty()) {
                for (size_t i = 0; i < std::min<size_t>(5, res->getCandidates().size()); ++i) {
                    const auto& c = res->getCandidates()[i];
                    std::cout << "  cand[" << i << "]: '" << c.text << "' recConf=" << c.recognitionConfidence
                              << " box=(" << c.boundingBox.x << "," << c.boundingBox.y << ","
                              << c.boundingBox.width << "," << c.boundingBox.height << ")" << std::endl;
                }
                const auto& c0 = res->getCandidates()[0];
                if (!c0.text.empty() && c0.recognitionConfidence >= 0.90f && c0.boundingBox.width >= 16) {
                    cv::Rect roi = cv::Rect(
                            std::max(0, c0.boundingBox.x - 40),
                            std::max(0, c0.boundingBox.y - 30),
                            std::min(fRaw.cols - std::max(0, c0.boundingBox.x - 40), c0.boundingBox.width + 80),
                            std::min(fRaw.rows - std::max(0, c0.boundingBox.y - 30), c0.boundingBox.height + 60));
                    fixtures.push_back({"raw_cand0", rawDir + "/screen_text_conditions.png", c0.text, roi, 90});
                }
            }
        }
    }

    // Calibrate and evaluate on held-out modified frames derived from real repo screenshots.
    std::vector<double> realBaselineUs;
    std::vector<double> realFastUs;
    std::vector<double> realTrackerAllUs;
    Confusion realVsTruth;
    Confusion realVsBaseline;
    int realCalibratedCount = 0;
    int realFastHits = 0;
    int realHeldOutChecks = 0;

    for (const auto& fc : fixtures) {
        cv::Mat img = loadAsRgba(fc.path);
        if (img.empty()) {
            std::cout << "SKIP missing fixture: " << fc.path << std::endl;
            continue;
        }
        cv::Rect roi = fc.roi & cv::Rect(0, 0, img.cols, img.rows);
        if (roi.empty()) continue;

        // Teacher baseline check on calibration frame.
        setFrame(screen, img);
        auto* baseCal = baselineMatcher.matchText(screen, fc.conditionText, kLatinId, roi, fc.threshold);
        std::cout << "Fixture [" << fc.name << "] '" << fc.conditionText << "' cal: detected="
                  << baseCal->isDetected() << " text='" << baseCal->getRecognizedText()
                  << "' score=" << baseCal->getResultConfidence()
                  << " box=(" << baseCal->getResultArea().x << "," << baseCal->getResultArea().y << ","
                  << baseCal->getResultArea().width << "," << baseCal->getResultArea().height << ")" << std::endl;
        if (!baseCal->isDetected()) continue;

        // Promote via real teacher inside trackedMatcher.
        setFrame(screen, img);
        auto* promoRes = trackedMatcher.matchText(screen, fc.conditionText, kLatinId, roi, fc.threshold);
        (void)promoRes;
        ++realCalibratedCount;

        // Held-out transforms (distinct from calibration frame).
        struct HeldOutFrame {
            std::string tag;
            cv::Mat frame;
            bool truthPresent;
        };
        std::vector<HeldOutFrame> heldOut;
        heldOut.push_back({"anim_a25_1", applyAnimatedBackgroundRgba(img, 1, 0.25, false), true});
        heldOut.push_back({"anim_a40_2", applyAnimatedBackgroundRgba(img, 3, 0.40, true), true});
        heldOut.push_back({"anim_a55_3", applyAnimatedBackgroundRgba(img, 7, 0.55, false), true});
        heldOut.push_back({"shift_dx4_dy2", shiftRgba(img, 4, 2), true});
        heldOut.push_back({"shift_dx-6_dy-3", shiftRgba(img, -6, -3), true});
        heldOut.push_back({"bright_0.65", scaleContrastRgba(img, 0.65, 0.0), true});
        heldOut.push_back({"bright_1.30", scaleContrastRgba(img, 1.30, 10.0), true});
        heldOut.push_back({"invert_polarity", invertRgbKeepAlpha(img), true});
        heldOut.push_back({"noise_a45", overlayTranslucentNoiseInBox(img, roi, 42, 0.45), true});
        // Negative held-out: erase ROI with solid background (absent label).
        {
            cv::Mat absent = img.clone();
            absent(roi).setTo(cv::Scalar(35, 45, 60, 255));
            heldOut.push_back({"absent_solid", absent, false});
        }
        // Negative held-out: wrong condition text on same ROI.
        // Tested separately below.

        for (const auto& ho : heldOut) {
            ++realHeldOutChecks;
            // Baseline timing & result
            setFrame(screen, ho.frame);
            const auto t0 = std::chrono::steady_clock::now();
            auto* bRes = baselineMatcher.matchText(screen, fc.conditionText, kLatinId, roi, fc.threshold);
            const auto t1 = std::chrono::steady_clock::now();
            const bool bDet = bRes->isDetected();
            const double bUs = std::chrono::duration<double, std::micro>(t1 - t0).count();

            // Tracked timing & result
            setFrame(screen, ho.frame);
            const auto t2 = std::chrono::steady_clock::now();
            auto* tRes = trackedMatcher.matchText(screen, fc.conditionText, kLatinId, roi, fc.threshold);
            const auto t3 = std::chrono::steady_clock::now();
            const bool tDet = tRes->isDetected();
            const bool usedFast = trackedMatcher.didLastMatchUseTemplateFastPath();
            const double tUs = std::chrono::duration<double, std::micro>(t3 - t2).count();

            realBaselineUs.push_back(bUs);
            realTrackerAllUs.push_back(tUs);
            if (usedFast) {
                ++realFastHits;
                realFastUs.push_back(tUs);
            }
            realVsTruth.add(tDet, ho.truthPresent);
            realVsBaseline.add(tDet, bDet);

            if (tDet != ho.truthPresent || usedFast) {
                std::cout << "  [" << fc.name << "/" << ho.tag << "] truth=" << ho.truthPresent
                          << " base=" << bDet << " (" << std::fixed << std::setprecision(0) << bUs << "us)"
                          << " tracked=" << tDet << " fast=" << usedFast
                          << " (" << std::setprecision(0) << tUs << "us)"
                          << " conf=" << std::setprecision(1) << tRes->getResultConfidence() << std::endl;
            }
        }
    }

    std::cout << "\nReal fixture summary: calibrated=" << realCalibratedCount
              << " heldOutChecks=" << realHeldOutChecks
              << " fastHits=" << realFastHits << " ("
              << std::fixed << std::setprecision(1)
              << (realHeldOutChecks > 0 ? 100.0 * realFastHits / realHeldOutChecks : 0.0) << "%)" << std::endl;
    realVsTruth.print("  Real vs ground truth");
    realVsBaseline.print("  Real vs baseline OCR");
    const auto rBase = summarize(realBaselineUs);
    const auto rFast = summarize(realFastUs);
    const auto rAll = summarize(realTrackerAllUs);
    std::cout << "  Real baseline OCR (us): mean=" << rBase.meanUs << " p50=" << rBase.p50Us << " p95=" << rBase.p95Us << std::endl;
    std::cout << "  Real fast-path    (us): mean=" << rFast.meanUs << " p50=" << rFast.p50Us << " p95=" << rFast.p95Us
              << " speedup(mean)=" << (rFast.meanUs > 0 ? rBase.meanUs / rFast.meanUs : 0.0) << "x"
              << " speedup(p50)=" << (rFast.p50Us > 0 ? rBase.p50Us / rFast.p50Us : 0.0) << "x" << std::endl;
    std::cout << "  Real tracker all  (us): mean=" << rAll.meanUs << " p50=" << rAll.p50Us << " p95=" << rAll.p95Us << std::endl;

    std::cout << "\n=== Section 2: Repeated Game-UI Label Stream (Animated / Moving / Translucent) ===" << std::endl;
    trackedMatcher.clearTemplateTracker();
    trackedMatcher.resetTemplateTrackerStats();

    const cv::Rect streamRoi(0, 0, 320, 96);
    const std::vector<std::pair<std::string, std::vector<std::string>>> advGroups = {
            {"START", {"STAGE", "STARE", "STARK", "SMART", "SPORT", "CHART"}},
            {"PLAY", {"PRAY", "PLAN", "PLANS", "CLAY", "SLAY"}},
            {"CLAIM", {"CLIMB", "CLANG", "CALM", "CLEAN"}},
            {"OK", {"0K", "ON", "OR", "OX"}},
            {"RETRY", {"ENTRY", "REPLY", "READY"}},
            {"CANCEL", {"CANCELED", "CANDLE", "CANCER"}},
            {"BUY", {"BY", "GUY", "BUN"}},
            {"100", {"108", "109", "101", "180"}},
    };

    std::vector<double> streamBaseUs;
    std::vector<double> streamFastUs;
    std::vector<double> streamMixedUs;
    Confusion advFastOnlyVsTruth;
    Confusion advTrackerVsTruth;
    Confusion advBaselineVsTruth;
    int streamTotal = 0;
    int streamFastHits = 0;
    int streamRevalChecks = 0;
    int advTotal = 0;
    int advFastFalsePositives = 0;

    for (const auto& [label, distractors] : advGroups) {
        trackedMatcher.clearTemplateTracker();
        cv::Mat calFrame = makeTextCanvasRgba(label, streamRoi.size(), cv::Point(52, 62), 1.1, 2, {250, 250, 250}, {18, 28, 46});
        // Warmup/calibrate
        setFrame(screen, calFrame);
        auto* calBase = baselineMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
        setFrame(screen, calFrame);
        trackedMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
        if (!calBase->isDetected()) {
            std::cout << "SKIP stream label '" << label << "' (baseline OCR missed calibration frame)" << std::endl;
            continue;
        }

        // 30 repeated held-out frames per label with continuously changing animated background + slight motion.
        for (int f = 1; f <= 30; ++f) {
            const int dx = (f % 5) - 2;
            const int dy = ((f / 3) % 3) - 1;
            const double alpha = 0.20 + 0.01 * (f % 20); // 0.20..0.39 translucent moving BG
            cv::Mat base = makeTextCanvasRgba(label, streamRoi.size(), cv::Point(52 + dx, 62 + dy), 1.1, 2, {250, 250, 250}, {18, 28, 46});
            cv::Mat anim = applyAnimatedBackgroundRgba(base, f * 2, alpha, (f % 4 == 0));

            ++streamTotal;
            setFrame(screen, anim);
            const auto t0 = std::chrono::steady_clock::now();
            auto* bRes = baselineMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
            const auto t1 = std::chrono::steady_clock::now();
            const double bUs = std::chrono::duration<double, std::micro>(t1 - t0).count();

            setFrame(screen, anim);
            const auto t2 = std::chrono::steady_clock::now();
            auto* tRes = trackedMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
            const auto t3 = std::chrono::steady_clock::now();
            const double tUs = std::chrono::duration<double, std::micro>(t3 - t2).count();
            const bool usedFast = trackedMatcher.didLastMatchUseTemplateFastPath();

            streamBaseUs.push_back(bUs);
            streamMixedUs.push_back(tUs);
            if (usedFast) {
                ++streamFastHits;
                streamFastUs.push_back(tUs);
            }
            (void)bRes;
            (void)tRes;
        }
        streamRevalChecks += 1;

        // Adversarial distractors against the LIVE promoted template!
        for (const auto& dist : distractors) {
            ++advTotal;
            cv::Mat dFrame = makeTextCanvasRgba(dist, streamRoi.size(), cv::Point(52, 62), 1.1, 2, {250, 250, 250}, {18, 28, 46});
            setFrame(screen, dFrame);
            auto* bRes = baselineMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
            if (bRes->isDetected()) {
                std::cout << "  ADV BASE FP: target='" << label << "' distractor='" << dist
                          << "' text='" << bRes->getRecognizedText() << "' score=" << bRes->getResultConfidence() << std::endl;
            }
            advBaselineVsTruth.add(bRes->isDetected(), false);

            // Re-ensure template is calibrated before each distractor so we test the template gate directly.
            setFrame(screen, calFrame);
            trackedMatcher.matchText(screen, label, kLatinId, streamRoi, 90);

            setFrame(screen, dFrame);
            auto* tRes = trackedMatcher.matchText(screen, label, kLatinId, streamRoi, 90);
            const bool fastFP = trackedMatcher.didLastMatchUseTemplateFastPath() && tRes->isDetected();
            if (fastFP) {
                ++advFastFalsePositives;
                std::cout << "  ADV FAST FP: target='" << label << "' distractor='" << dist
                          << "' score=" << tRes->getResultConfidence() << std::endl;
            }
            advFastOnlyVsTruth.add(fastFP, false);
            advTrackerVsTruth.add(tRes->isDetected(), false);
        }
    }

    const auto sBase = summarize(streamBaseUs);
    const auto sFast = summarize(streamFastUs);
    const auto sMixed = summarize(streamMixedUs);
    std::cout << "Stream checks: total=" << streamTotal
              << " fastHits=" << streamFastHits << " ("
              << std::fixed << std::setprecision(1)
              << (streamTotal > 0 ? 100.0 * streamFastHits / streamTotal : 0.0) << "%)" << std::endl;
    std::cout << "  Baseline OCR      (us): mean=" << sBase.meanUs << " p50=" << sBase.p50Us << " p95=" << sBase.p95Us << " p99=" << sBase.p99Us << std::endl;
    std::cout << "  Fast-path hit     (us): mean=" << sFast.meanUs << " p50=" << sFast.p50Us << " p95=" << sFast.p95Us << " p99=" << sFast.p99Us << std::endl;
    std::cout << "  Mixed (w/ reval)  (us): mean=" << sMixed.meanUs << " p50=" << sMixed.p50Us << " p95=" << sMixed.p95Us << " p99=" << sMixed.p99Us << std::endl;
    std::cout << "  Speedup fast-only:  mean=" << std::setprecision(1) << (sFast.meanUs > 0 ? sBase.meanUs / sFast.meanUs : 0.0)
              << "x  p50=" << (sFast.p50Us > 0 ? sBase.p50Us / sFast.p50Us : 0.0) << "x" << std::endl;
    std::cout << "  Speedup end-to-end: mean=" << (sMixed.meanUs > 0 ? sBase.meanUs / sMixed.meanUs : 0.0)
              << "x  p50=" << (sMixed.p50Us > 0 ? sBase.p50Us / sMixed.p50Us : 0.0) << "x" << std::endl;
    advBaselineVsTruth.print("  Adversarial baseline OCR");
    advFastOnlyVsTruth.print("  Adversarial fast-path ONLY");
    advTrackerVsTruth.print("  Adversarial full tracker (with fallback)");

    std::cout << "\n=== Section 3: Multi-label Same-ROI & Scale Pulse ===" << std::endl;
    trackedMatcher.clearTemplateTracker();
    const cv::Rect multiRoi(0, 0, 520, 120);
    auto makeMultiFrame = [&](int phase, double scaleOffset) {
        cv::Mat f(multiRoi.size(), CV_8UC4, cv::Scalar(22, 32, 48, 255));
        const double sc = 0.95 + scaleOffset;
        cv::putText(f, "PLAY", cv::Point(30, 72), cv::FONT_HERSHEY_SIMPLEX, sc, {245, 245, 245, 255}, 2, cv::LINE_AA);
        cv::putText(f, "SHOP", cv::Point(195, 72), cv::FONT_HERSHEY_SIMPLEX, sc, {245, 225, 130, 255}, 2, cv::LINE_AA);
        cv::putText(f, "QUIT", cv::Point(375, 72), cv::FONT_HERSHEY_SIMPLEX, sc, {240, 140, 140, 255}, 2, cv::LINE_AA);
        return applyAnimatedBackgroundRgba(f, phase, 0.30, false);
    };
    cv::Mat mCal = makeMultiFrame(0, 0.0);
    setFrame(screen, mCal);
    for (const char* lbl : {"PLAY", "SHOP", "QUIT"}) {
        trackedMatcher.matchText(screen, lbl, kLatinId, multiRoi, 90);
    }
    int multiHits = 0;
    int multiChecks = 0;
    for (int f = 1; f <= 10; ++f) {
        cv::Mat mf = makeMultiFrame(f * 3, (f % 3 == 0) ? 0.08 : 0.0);
        setFrame(screen, mf);
        for (const char* lbl : {"PLAY", "SHOP", "QUIT"}) {
            ++multiChecks;
            auto* r = trackedMatcher.matchText(screen, lbl, kLatinId, multiRoi, 90);
            if (r->isDetected() && trackedMatcher.didLastMatchUseTemplateFastPath()) ++multiHits;
        }
    }
    std::cout << "Multi-label ROI: hits=" << multiHits << "/" << multiChecks
              << " cacheEntries=" << trackedMatcher.getTemplateTrackerSize()
              << " cacheBytes=" << trackedMatcher.getTemplateTrackerBytes() << std::endl;

    const auto& st = trackedMatcher.getTemplateTrackerStats();
    std::cout << "\nTracker telemetry (post Section 2+3): attempts=" << st.attempts
              << " hits=" << st.hits
              << " scaleHits=" << st.scaleHits
              << " polarityFlipHits=" << st.polarityFlipHits
              << " reval=" << st.fallbacksRevalidation
              << " noEntry=" << st.fallbacksNoEntry
              << " lowScore=" << st.fallbacksLowScore
              << " gateReject=" << st.fallbacksGate
              << " promotions=" << st.promotions
              << " promoReject=" << st.promotionsRejected
              << " evictDisagree=" << st.evictionsDisagreement
              << " evictCap=" << st.evictionsCapacity << std::endl;

    return 0;
}
