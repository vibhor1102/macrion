/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_PROBE_DEBUG_HPP
#define MACRION_OCR_PROBE_DEBUG_HPP

#include <opencv2/core.hpp>
#include <string>

#ifndef NDEBUG
#include <cstdlib>
#include <unistd.h>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include "../../../logs/log.h"
#endif

namespace smartautoclicker {

    inline bool isOcrProbeThread() {
#ifndef NDEBUG
        const char* threadId = std::getenv("MACRION_OCR_PROBE_TID");
        const char* directory = std::getenv("MACRION_OCR_PROBE_DIR");
        return threadId != nullptr && directory != nullptr && directory[0] != '\0' &&
            std::strtoll(threadId, nullptr, 10) == gettid();
#else
        return false;
#endif
    }

    /** Explicit generated-fixture diagnostics only; ordinary OCR never saves pixels. */
    inline void saveOcrProbeImage(const std::string& name, const cv::Mat& rgb) {
#ifndef NDEBUG
        if (!isOcrProbeThread() || rgb.empty()) return;
        const std::string path = std::string(std::getenv("MACRION_OCR_PROBE_DIR")) + "/" + name + ".png";
        try {
            cv::Mat bgr;
            cv::cvtColor(rgb, bgr, cv::COLOR_RGB2BGR);
            if (!cv::imwrite(path, bgr)) LOGW("AdvancedOcrProbe", "Unable to save %s", path.c_str());
        } catch (const cv::Exception& error) {
            LOGW("AdvancedOcrProbe", "Unable to save %s: %s", path.c_str(), error.what());
        }
#endif
    }

    inline void saveOcrProbeInput(const cv::Mat& rgb, int resizedWidth, bool rightToLeft) {
#ifndef NDEBUG
        if (!isOcrProbeThread()) return;
        cv::Mat view = rgb.clone();
        if (resizedWidth < view.cols) {
            const int left = rightToLeft ? 0 : resizedWidth;
            view(cv::Rect(left, 0, view.cols - resizedWidth, view.rows)).setTo(cv::Scalar(127, 127, 127));
        }
        saveOcrProbeImage("recognizer-input", view);
#endif
    }

}

#endif // MACRION_OCR_PROBE_DEBUG_HPP
