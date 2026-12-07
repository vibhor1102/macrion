/*
 * Copyright (C) 2026 Kevin Buzeau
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

#ifndef MACRION_TEXT_MATCHING_RESULT_HPP
#define MACRION_TEXT_MATCHING_RESULT_HPP

#include <opencv2/core/types.hpp>
#include <string>
#include <vector>
#include "../../detection_result.hpp"

namespace smartautoclicker {

    struct TextCandidate {
        cv::Rect boundingBox;
        std::string text;
        float recognitionConfidence = 0.0f;
        float matchScore = 0.0f;
    };

    class TextMatchingResult: public DetectionResult {
    private:
        static constexpr double invalidNumber = std::numeric_limits<double>::lowest();

        bool detected = false;
        int centerX = 0;
        int centerY = 0;
        cv::Rect area;
        float recognizerConfidence = 0.0f;
        double recognizedNumber = invalidNumber;
        std::string recognizedText;
        std::vector<TextCandidate> candidates;

    public:
        void updateResults(
                const cv::Rect& detectionArea,
                const cv::Rect& boundingBox,
                float confidence,
                double numberRecognized = invalidNumber,
                const std::string& textRecognized = "");
        void setRecognizedText(const std::string& textRecognized);
        void setCandidates(std::vector<TextCandidate>&& newCandidates);
        void markResultAsDetected();
        void reset();

        [[nodiscard]] bool isDetected() const override;
        [[nodiscard]] double getResultConfidence() const override;
        [[nodiscard]] cv::Rect getResultArea() const override;
        [[nodiscard]] int getResultAreaCenterX() const override;
        [[nodiscard]] int getResultAreaCenterY() const override;
        [[nodiscard]] int getResultAreaWidth() const override;
        [[nodiscard]] int getResultAreaHeight() const override;
        [[nodiscard]] double getRecognizedNumber() const;
        [[nodiscard]] const std::string& getRecognizedText() const;
        [[nodiscard]] const std::vector<TextCandidate>& getCandidates() const;
    };
} // smartautoclicker

#endif //MACRION_TEXT_MATCHING_RESULT_HPP
