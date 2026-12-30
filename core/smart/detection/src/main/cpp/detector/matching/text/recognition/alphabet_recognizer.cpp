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
#include "../ocr_memory_policy.hpp"
#include "../../../../logs/log.h"

#include <fstream>

using namespace smartautoclicker;

bool AlphabetRecognizer::loadModel(const std::string& modelId, const std::string& modelPath) {
    OcrMemoryConfig baselineConfig;
    return loadModel(modelId, modelPath, baselineConfig);
}

bool AlphabetRecognizer::loadModel(
        const std::string& modelId,
        const std::string& modelPath,
        const OcrMemoryConfig& config) {
    auto candidateNet = std::make_unique<ncnn::Net>();
    candidateNet->opt.use_packing_layout = true;
    candidateNet->opt.lightmode = true;

    if (config.isLowMemoryEnabled()) {
        candidateNet->opt.num_threads = config.clampedRecognizerThreads();
        candidateNet->opt.use_local_pool_allocator = false;
        candidateNet->opt.openmp_blocktime = 0;
        if (config.disableWinogradAndSgemm()) {
            candidateNet->opt.use_winograd_convolution = false;
            candidateNet->opt.use_sgemm_convolution = false;
        }
    } else {
        candidateNet->opt.num_threads = 1;
    }

    ncnnRecognizer = std::move(candidateNet);
    modelIdentifier = modelId;
    dictionary.clear();

    if (!loadModelParams(modelPath) || !loadDictionary(modelPath + "/dict.txt") ||
            dictionary.empty() || !dictionary.front().empty()) {
        LOGE("AlphabetRecognizer", "Initialization failed for %s", modelPath.c_str());
        ncnnRecognizer = std::make_unique<ncnn::Net>();
        modelIdentifier.clear();
        dictionary.clear();
        return false;
    }

    LOGI("TextRecognizer", "Alphabet recognition model loaded %s", modelPath.c_str());
    return true;
}

bool AlphabetRecognizer::loadModelParams(const std::string& modelPath) {
    std::string paramPath = modelPath + "/rec.ncnn.param";
    std::string binPath = modelPath + "/rec.ncnn.bin";

    int paramResult = ncnnRecognizer->load_param(paramPath.c_str());
    if (paramResult != 0) {
        LOGE("AlphabetRecognizer", "Failed to load recognition param from %s", modelPath.c_str());
        return false;
    }
    int binResult = ncnnRecognizer->load_model(binPath.c_str());

    if (binResult != 0) {
        LOGE("AlphabetRecognizer", "Failed to load recognition weights from %s", modelPath.c_str());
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

ncnn::Extractor AlphabetRecognizer::create_extractor(
        ncnn::Allocator* blobAllocator,
        ncnn::Allocator* workspaceAllocator) const {
    ncnn::Extractor extractor = ncnnRecognizer->create_extractor();
    extractor.set_light_mode(true);
    if (blobAllocator) {
        extractor.set_blob_allocator(blobAllocator);
    }
    if (workspaceAllocator) {
        extractor.set_workspace_allocator(workspaceAllocator);
    }
    return extractor;
}

const std::vector<std::string>& AlphabetRecognizer::getDictionary() const {
    return dictionary;
}

bool AlphabetRecognizer::isRtlAlphabet() const {
    if (modelIdentifier == "ARABIC") return true;
    return false;
}
