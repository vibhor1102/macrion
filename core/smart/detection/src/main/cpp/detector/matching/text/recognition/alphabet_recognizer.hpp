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

#ifndef MACRION_ALPHABET_RECOGNIZER_HPP
#define MACRION_ALPHABET_RECOGNIZER_HPP

#include <map>
#include <memory>
#include <net.h>
#include <string>
#include <vector>

namespace smartautoclicker {

    class AlphabetRecognizer {
    public:
        /** Loads the recognition model and dictionary. */
        bool loadModel(const std::string& modelId, const std::string &modelPath);

        /**
         * Lazily loads patched dynamic-width SVTR bucket nets (W in {64, 96, 128, 160, 192, 256})
         * from the exact same untouched rec.ncnn.bin weights via load_param_mem().
         * Returns true if at least one smaller bucket loaded cleanly.
         */
        bool ensureDynamicWidthBucketsLoaded();

        [[nodiscard]] ncnn::Extractor create_extractor() const;

        /**
         * Creates an extractor for the smallest loaded bucket >= width (or the 320px baseline net).
         * Writes the actually selected bucket width into outBucketWidth.
         */
        [[nodiscard]] ncnn::Extractor create_extractor_for_width(int width, int& outBucketWidth) const;

        [[nodiscard]] bool hasDynamicWidthBuckets() const noexcept { return !dynamicBucketNets.empty(); }

        [[nodiscard]] const std::vector<std::string>& getDictionary() const;

        [[nodiscard]] bool isRtlAlphabet() const;

    private:
        /** Unique identifier for the recognition model. */
        std::string modelIdentifier;
        std::string modelDirectory;
        std::string baseParamContent;
        bool dynamicBucketsAttempted = false;
        /** NCNN text recognizer network (baseline 320x48). */
        std::unique_ptr<ncnn::Net> ncnnRecognizer = std::make_unique<ncnn::Net>();
        /** Opt-in patched dynamic-width bucket nets keyed by width (64..256). */
        std::map<int, std::unique_ptr<ncnn::Net>> dynamicBucketNets;
        /** Character dictionary used to map model indices to characters. */
        std::vector<std::string> dictionary;

        /** Loads the NCNN model parameters and weights. */
        bool loadModelParams(const std::string &modelPath);

        /** Loads the character dictionary file. */
        bool loadDictionary(const std::string &dictionaryPath);
    };
}


#endif //MACRION_ALPHABET_RECOGNIZER_HPP
