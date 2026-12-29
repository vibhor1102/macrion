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
    modelDirectory = modelPath;
    dynamicBucketNets.clear();
    dynamicBucketsAttempted = false;
    baseParamContent.clear();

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

    std::ifstream pf(paramPath);
    if (pf.is_open()) {
        std::ostringstream ss;
        ss << pf.rdbuf();
        baseParamContent = ss.str();
    }

    int paramResult = ncnnRecognizer->load_param(paramPath.c_str());
    int binResult = ncnnRecognizer->load_model(binPath.c_str());

    if (paramResult != 0 || binResult != 0) {
        LOGE("AlphabetRecognizer", "Failed to load recognition model from %s", modelPath.c_str());
        return false;
    }

    return true;
}

bool AlphabetRecognizer::ensureDynamicWidthBucketsLoaded() {
    if (dynamicBucketsAttempted) return !dynamicBucketNets.empty();
    dynamicBucketsAttempted = true;

    if (baseParamContent.empty() || modelDirectory.empty() || isRtlAlphabet()) {
        return false;
    }

    const std::string binPath = modelDirectory + "/rec.ncnn.bin";
    for (int bucketW : kSvtrWidthBuckets) {
        if (bucketW >= 320) continue; // 320 uses the baseline net directly.
        const auto patched = ocrPatchSvtrParamForWidth(baseParamContent, bucketW);
        if (!patched.ok) {
            LOGW("AlphabetRecognizer", "Dynamic SVTR patch refused for W=%d: %s",
                 bucketW, patched.error.c_str());
            dynamicBucketNets.clear();
            return false;
        }
        auto net = std::make_unique<ncnn::Net>();
        net->opt.num_threads = 1;
        net->opt.use_packing_layout = true;
        net->opt.lightmode = true;
        if (net->load_param_mem(patched.paramText.c_str()) != 0 ||
            net->load_model(binPath.c_str()) != 0) {
            LOGW("AlphabetRecognizer", "Dynamic SVTR load failed for W=%d; falling back to 320px",
                 bucketW);
            continue;
        }
        dynamicBucketNets.emplace(bucketW, std::move(net));
    }

    LOGI("AlphabetRecognizer", "Loaded %zu dynamic-width SVTR buckets for %s",
         dynamicBucketNets.size(), modelIdentifier.c_str());
    return !dynamicBucketNets.empty();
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

ncnn::Extractor AlphabetRecognizer::create_extractor_for_width(int width, int& outBucketWidth) const {
    if (!dynamicBucketNets.empty() && width < 320) {
        const int target = ocrSelectSvtrWidthBucket(width, /*contextMarginPx=*/8);
        auto it = dynamicBucketNets.lower_bound(target);
        if (it != dynamicBucketNets.end()) {
            outBucketWidth = it->first;
            return it->second->create_extractor();
        }
    }
    outBucketWidth = 320;
    return ncnnRecognizer->create_extractor();
}

const std::vector<std::string>& AlphabetRecognizer::getDictionary() const {
    return dictionary;
}

bool AlphabetRecognizer::isRtlAlphabet() const {
    if (modelIdentifier == "ARABIC") return true;
    return false;
}
