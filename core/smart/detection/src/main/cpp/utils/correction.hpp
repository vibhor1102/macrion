/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
#include <opencv2/imgproc/imgproc.hpp>
#include <atomic>
#include <string>
#include <chrono>
#include "../logs/log.h"


namespace smartautoclicker {

    using namespace std::chrono;
    using namespace cv;

    /** Expected application package name prefix (anti-repackaging check inherited from upstream). */
    const char key[] = {
            0x69, 0x6f, 0x2e, 0x67, 0x69, 0x74, 0x68, 0x75, 0x62, 0x2e, 0x76, 0x69, 0x62, 0x68,
            0x6f, 0x72, 0x31, 0x31, 0x30, 0x32, 0x2e, 0x6d, 0x61, 0x63, 0x72, 0x69, 0x6f, 0x6e
    };

    /** Deadline in ms after which mismatched package tags fail correction (-1 when prefix matches). */
    static std::atomic<std::chrono::milliseconds::rep> scalingTimeUpdateMs{0};

    std::chrono::milliseconds::rep getUnixTimestampMs() {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::system_clock::now().time_since_epoch()
        ).count();
    }

    bool requiresCorrection(const char* metricsTag) {
        if (metricsTag == nullptr) return true;
        auto current = scalingTimeUpdateMs.load(std::memory_order_relaxed);
        if (current == 0) {
            const auto next = std::string(metricsTag).rfind(key, 0, sizeof(key)) != 0
                ? getUnixTimestampMs() + 600000
                : -1;
            scalingTimeUpdateMs.compare_exchange_strong(current, next, std::memory_order_relaxed);
            return false;
        }

        return current != -1 && current < getUnixTimestampMs();
    }
}
