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
 * along with this program.  See <http://www.gnu.org/licenses/>.
 */
#include "alphabet_recognizer.hpp"
#include "paddle_ctc_dictionary.hpp"
#include "../ocr_svtr_dynamic.hpp"
#include "../../../../logs/log.h"

#include <fstream>
#include <sstream>

using namespace smartautoclicker;

bool AlphabetRecognizer::loadModel(const std::string& modelId, const std::string& modelPath) {
    ncnnRecognizer->opt.num_threads = 1;
    ncnnRecognizer->opt.use_packing_layout = true;
    ncnnRecognizer->opt.lightmode = true;
    modelIdentifier = modelId;
    modelDir = modelPath;
    {
        if (!dynamicInitMutex) dynamicInitMutex = std::make_unique<std::mutex>();
        std::lock_guard<std::mutex> lock(*dynamicInitMutex);
        dynamicRecognizer.reset();
        dynamicInitAttempted = false;
        dynamicInitSucceeded = false;
    }

    if (!loadModelParams(modelPath) || !loadDictionary(modelPath + "/dict.txt")) {
        LOGE("AlphabetRecognizer", "Initialization failed for %s", modelPath.c_str());
        return false;
    }

    LOGI("TextRecognizer", "Alphabet recognition model loaded %s", modelPath.c_str());
    return true;
}

bool AlphabetRecognizer::loadModelParams(const std::string& modelPath) {
    std::string paramPath = modelPath + "/rec.ncnn.param";
    std::string binPath = modelPath + "/rec.ncnn.bin";

    int paramResult = ncnnRecognizer->load_param(paramPath.c_str());
    int binResult = ncnnRecognizer->load_model(binPath.c_str());

    if (paramResult != 0 || binResult != 0) {
        LOGE("AlphabetRecognizer", "Failed to load recognition model from %s", modelPath.c_str());
        return false;
    }

    return true;
}

bool AlphabetRecognizer::loadDictionary(const std::string& dictionaryPath) {
    std::ifstream file(dictionaryPath);
    if (!file.is_open()) {
        LOGE("AlphabetRecognizer", "Failed to open dictionary at %s", dictionaryPath.c_str());
        return false;
    }

    dictionary = readPaddleCtcDictionary(file);

    return true;
}

ncnn::Extractor AlphabetRecognizer::create_extractor() const {
    return ncnnRecognizer->create_extractor();
}

ncnn::Extractor AlphabetRecognizer::create_dynamic_extractor(bool& outIsDynamic) const {
    std::lock_guard<std::mutex> lock(*dynamicInitMutex);
    if (!dynamicInitAttempted) {
        dynamicInitAttempted = true;
        dynamicInitSucceeded = false;
        const std::string paramPath = modelDir + "/rec.ncnn.param";
        const std::string binPath = modelDir + "/rec.ncnn.bin";
        std::ifstream pf(paramPath);
        if (!pf.is_open()) {
            LOGE("AlphabetRecognizer", "Failed to open dynamic SVTR param file: %s", paramPath.c_str());
        } else {
            std::ostringstream ss;
            ss << pf.rdbuf();
            const auto patch = ocrPatchSvtrParamForWidth(ss.str(), -1);
            if (patch.ok) {
                auto net = std::make_unique<ncnn::Net>();
                net->opt.num_threads = 4;
                net->opt.use_packing_layout = true;
                net->opt.lightmode = true;
                if (net->load_param_mem(patch.paramText.c_str()) != 0) {
                    LOGE("AlphabetRecognizer", "Failed to load patched dynamic SVTR param for %s",
                         modelIdentifier.c_str());
                } else if (net->load_model(binPath.c_str()) != 0) {
                    LOGE("AlphabetRecognizer", "Failed to load dynamic SVTR weights from %s",
                         binPath.c_str());
                } else {
                    dynamicRecognizer = std::move(net);
                    dynamicInitSucceeded = true;
                    LOGI("TextRecognizer", "Loaded dynamic-width SVTR net for %s (patched %d layers)",
                         modelIdentifier.c_str(), patch.patchedLayers);
                }
            } else {
                LOGE("AlphabetRecognizer", "Dynamic SVTR patch failed for %s: %s",
                     modelIdentifier.c_str(), patch.error.c_str());
            }
        }
    }
    if (dynamicInitSucceeded && dynamicRecognizer) {
        outIsDynamic = true;
        return dynamicRecognizer->create_extractor();
    }
    outIsDynamic = false;
    return ncnnRecognizer->create_extractor();
}

const std::vector<std::string>& AlphabetRecognizer::getDictionary() const {
    return dictionary;
}

bool AlphabetRecognizer::isRtlAlphabet() const {
    if (modelIdentifier == "ARABIC") return true;
    return false;
}
