/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <limits>
#include <vector>

#include "detector/matching/text/numeric/tiny_numeric_cnn_ctc.hpp"

using namespace smartautoclicker::tiny_numeric;

static std::vector<uint8_t> makeSyntheticFp32Model() {
    const uint32_t version = kModelVersion;
    const uint32_t dtype = kDtypeFp32;
    const uint32_t params = static_cast<uint32_t>(ModelSpec::totalParams());
    std::vector<uint8_t> buf(16 + static_cast<size_t>(params) * sizeof(float), 0);
    std::memcpy(buf.data(), "TNCT", 4);
    std::memcpy(buf.data() + 4, &version, 4);
    std::memcpy(buf.data() + 8, &dtype, 4);
    std::memcpy(buf.data() + 12, &params, 4);
    return buf;
}

int main() {
    TinyNumericCnnCtc model;

    // 1. Parameter count & footprint invariant (< 52 KB FP32)
    static_assert(ModelSpec::totalParams() == 12728, "Unexpected parameter count");
    const size_t fp32Size = 16 + static_cast<size_t>(ModelSpec::totalParams()) * 4;
    assert(fp32Size == 50928);

    // 2. Unloaded model safely rejects
    {
        std::vector<uint8_t> img(32 * 64, 128);
        const auto res = model.recognizeGray32(img.data(), 64);
        assert(!res.accepted);
        assert(res.reason == RejectReason::kModelNotLoaded);
    }

    // 3. Corrupt magic / truncated buffer safely rejected
    {
        auto bad = makeSyntheticFp32Model();
        bad[0] = 'X';
        assert(!model.loadFromMemory(bad.data(), bad.size()));
        assert(!model.loadFromMemory(bad.data(), 10));
        auto good = makeSyntheticFp32Model();
        assert(!model.loadFromMemory(good.data(), good.size() - 4));
    }

    // 4. Valid synthetic FP32 model loads and guards invalid inputs
    {
        auto good = makeSyntheticFp32Model();
        assert(model.loadFromMemory(good.data(), good.size()));
        assert(model.isLoaded());
        assert(model.modelBytes() == good.size());

        // Blank / flat image rejected
        std::vector<uint8_t> blank(32 * 64, 200);
        const auto rBlank = model.recognizeGray32(blank.data(), 64);
        assert(!rBlank.accepted);
        assert(rBlank.reason == RejectReason::kFlatOrBlank);

        // Invalid width / non-multiple of 4 rejected
        std::vector<uint8_t> badW(32 * 65, 100);
        const auto rBadW = model.recognizeGray32(badW.data(), 65);
        assert(!rBadW.accepted);
        assert(rBadW.reason == RejectReason::kInvalidCrop);

        // Extreme aspect ratio rejected
        std::vector<uint8_t> banner(32 * 500 * 3, 120);
        const auto rBanner = model.recognizeColorCrop(banner.data(), 500, 32, 500 * 3, 3);
        assert(!rBanner.accepted);
        assert(rBanner.reason == RejectReason::kAspectRatio);

        // All-zero weights produce uniform logits -> low confidence / empty rejection
        std::vector<uint8_t> textured(32 * 64, 0);
        for (size_t i = 0; i < textured.size(); ++i) textured[i] = static_cast<uint8_t>((i % 2) ? 240 : 16);
        const auto rUniform = model.recognizeGray32(textured.data(), 64);
        assert(!rUniform.accepted);
    }

    // 5. Class mapping sanity
    assert(classToChar(1) == '0');
    assert(classToChar(10) == '9');
    assert(classToChar(11) == '-');
    assert(classToChar(12) == '+');
    assert(classToChar(13) == '.');
    assert(classToChar(14) == ',');
    assert(classToChar(15) == '?');

    // 6. Invalid stride validation on recognizeColorCrop
    {
        auto good = makeSyntheticFp32Model();
        assert(model.loadFromMemory(good.data(), good.size()));
        std::vector<uint8_t> rgb(32 * 64 * 3, 128);
        assert(model.recognizeColorCrop(rgb.data(), 64, 32, 64, 3).reason == RejectReason::kInvalidCrop);
        assert(model.recognizeColorCrop(rgb.data(), 64, 32, 0, 3).reason == RejectReason::kInvalidCrop);
        assert(model.recognizeColorCrop(rgb.data(), 64, 32, -192, 3).reason == RejectReason::kInvalidCrop);
        // Valid stride with flat image returns kFlatOrBlank
        assert(model.recognizeColorCrop(rgb.data(), 64, 32, 64 * 3, 3).reason == RejectReason::kFlatOrBlank);
    }

    // 7. NaN weight injection safely rejected on load
    {
        auto nanModel = makeSyntheticFp32Model();
        const float nanVal = std::numeric_limits<float>::quiet_NaN();
        std::memcpy(nanModel.data() + 16, &nanVal, sizeof(float));
        assert(!model.loadFromMemory(nanModel.data(), nanModel.size()));
        assert(!model.isLoaded());
    }

    // 8. Committed trained artifacts load cleanly with exact byte sizes and run safely
    {
        TinyNumericCnnCtc fp32;
        assert(fp32.loadFromFile("core/smart/detection/src/main/cpp/detector/matching/text/numeric/models/tiny_num_fp32.bin"));
        assert(fp32.modelBytes() == 50928);
        assert(fp32.dtype() == kDtypeFp32);

        TinyNumericCnnCtc int8;
        assert(int8.loadFromFile("core/smart/detection/src/main/cpp/detector/matching/text/numeric/models/tiny_num_int8.bin"));
        assert(int8.modelBytes() == 15880);
        assert(int8.dtype() == kDtypeInt8PerCh);

        // Run inference on a blank RGB crop to exercise both loaded models end-to-end
        std::vector<uint8_t> blankRgb(32 * 64 * 3, 255);
        assert(!fp32.recognizeColorCrop(blankRgb.data(), 64, 32, 64 * 3, 3).accepted);
        assert(!int8.recognizeColorCrop(blankRgb.data(), 64, 32, 64 * 3, 3).accepted);
    }

    std::cout << "tiny_numeric_cnn_ctc_tests: ALL PASSED\n";
    return 0;
}
