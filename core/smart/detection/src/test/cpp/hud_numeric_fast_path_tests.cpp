/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <png.h>

#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "hud_numeric_fast_path.hpp"

using namespace smartautoclicker;

namespace {

struct ImageRgba {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> pixels; // width * height * 4
};

ImageRgba loadPngRgba(const std::string& path) {
    FILE* fp = std::fopen(path.c_str(), "rb");
    if (!fp) {
        std::cerr << "Failed to open PNG: " << path << "\n";
        std::exit(1);
    }

    png_structp png = png_create_read_struct(PNG_LIBPNG_VER_STRING, nullptr, nullptr, nullptr);
    png_infop info = png_create_info_struct(png);
    if (setjmp(png_jmpbuf(png))) {
        std::cerr << "libpng read error: " << path << "\n";
        std::exit(1);
    }

    png_init_io(png, fp);
    png_read_info(png, info);

    const int width = static_cast<int>(png_get_image_width(png, info));
    const int height = static_cast<int>(png_get_image_height(png, info));
    const png_byte colorType = png_get_color_type(png, info);
    const png_byte bitDepth = png_get_bit_depth(png, info);

    if (bitDepth == 16) png_set_strip_16(png);
    if (colorType == PNG_COLOR_TYPE_PALETTE) png_set_palette_to_rgb(png);
    if (colorType == PNG_COLOR_TYPE_GRAY && bitDepth < 8) png_set_expand_gray_1_2_4_to_8(png);
    if (png_get_valid(png, info, PNG_INFO_tRNS)) png_set_tRNS_to_alpha(png);
    if (colorType == PNG_COLOR_TYPE_RGB || colorType == PNG_COLOR_TYPE_GRAY || colorType == PNG_COLOR_TYPE_PALETTE) {
        png_set_filler(png, 0xFF, PNG_FILLER_AFTER);
    }
    if (colorType == PNG_COLOR_TYPE_GRAY || colorType == PNG_COLOR_TYPE_GRAY_ALPHA) {
        png_set_gray_to_rgb(png);
    }
    png_read_update_info(png, info);

    ImageRgba out{width, height, std::vector<uint8_t>(static_cast<size_t>(width) * static_cast<size_t>(height) * 4u)};
    std::vector<png_bytep> rowPtrs(static_cast<size_t>(height));
    for (int y = 0; y < height; ++y) {
        rowPtrs[static_cast<size_t>(y)] = out.pixels.data() + static_cast<size_t>(y) * static_cast<size_t>(width) * 4u;
    }
    png_read_image(png, rowPtrs.data());
    png_destroy_read_struct(&png, &info, nullptr);
    std::fclose(fp);
    return out;
}

ImageRgba cropRgba(const ImageRgba& src, int x0, int y0, int x1, int y1) {
    const int cw = x1 - x0;
    const int ch = y1 - y0;
    ImageRgba dst{cw, ch, std::vector<uint8_t>(static_cast<size_t>(cw) * static_cast<size_t>(ch) * 4u)};
    for (int y = 0; y < ch; ++y) {
        const uint8_t* sRow = src.pixels.data() + (static_cast<size_t>(y0 + y) * static_cast<size_t>(src.width) + static_cast<size_t>(x0)) * 4u;
        uint8_t* dRow = dst.pixels.data() + static_cast<size_t>(y) * static_cast<size_t>(cw) * 4u;
        std::copy_n(sRow, static_cast<size_t>(cw) * 4u, dRow);
    }
    return dst;
}

double percentileUs(std::vector<double>& samples, double p) {
    std::sort(samples.begin(), samples.end());
    const size_t idx = std::min(samples.size() - 1, static_cast<size_t>(std::floor(p * (samples.size() - 1))));
    return samples[idx];
}

} // namespace

int main() {
    const std::string base = "core/smart/detection/src/androidTest/";
    const ImageRgba img02 = loadPngRgba(base + "assets/fixtures/02_numbers_formats_hud.png");
    const ImageRgba img01 = loadPngRgba(base + "assets/fixtures/01_sizes_weights_fonts.png");
    const ImageRgba imgMono = loadPngRgba(base + "res/raw/screen_text_conditions.png");

    struct HudFixture {
        const char* name;
        const ImageRgba* img;
        int x0, y0, x1, y1;
        bool expectSingleLine;
    };

    const std::vector<HudFixture> fixtures = {
        {"score_12480", &img02, 70, 895, 360, 975, true},
        {"dot_1234567_89", &img02, 422, 336, 680, 396, true},
        {"neg_1250_75", &img02, 336, 532, 580, 594, true},
        {"coins_987654_32", &img02, 70, 1058, 450, 1142, true},
        {"reject_x4_25", &img02, 554, 895, 820, 975, true},
        {"reject_SCORE", &img02, 70, 860, 210, 896, true},
        {"reject_non_num", &img01, 36, 818, 535, 868, true},
    };

    std::cout << "=== Tier A: Detector-Free Tight HUD Line Finder (Real Local PNG Fixtures) ===\n";
    std::cout << std::left << std::setw(18) << "Fixture"
              << std::setw(10) << "ROI"
              << std::setw(10) << "Eligible"
              << std::setw(10) << "Bands"
              << std::setw(12) << "Active%"
              << std::setw(18) << "TightBox"
              << std::right << std::setw(10) << "p50 us"
              << std::setw(10) << "p95 us" << "\n";

    int tierAEligible = 0;
    for (const auto& f : fixtures) {
        const ImageRgba crop = cropRgba(*f.img, f.x0, f.y0, f.x1, f.y1);
        std::vector<uint8_t> mask;
        std::vector<double> timesUs;
        HudLineCropResult res;
        for (int i = 0; i < 200; ++i) {
            const auto t0 = std::chrono::steady_clock::now();
            res = findHudSingleLineCrop(crop.pixels.data(), static_cast<size_t>(crop.width) * 4u, crop.width, crop.height, &mask);
            const auto t1 = std::chrono::steady_clock::now();
            timesUs.push_back(std::chrono::duration<double, std::micro>(t1 - t0).count());
        }
        if (res.eligible) ++tierAEligible;
        const std::string roiStr = std::to_string(crop.width) + "x" + std::to_string(crop.height);
        const std::string boxStr = res.eligible
                ? (std::to_string(res.tightBox.width) + "x" + std::to_string(res.tightBox.height))
                : "BAIL";
        std::cout << std::left << std::setw(18) << f.name
                  << std::setw(10) << roiStr
                  << std::setw(10) << (res.eligible ? "YES" : "NO")
                  << std::setw(10) << res.bandCount
                  << std::setw(12) << std::fixed << std::setprecision(1) << (res.activeFraction * 100.0)
                  << std::setw(18) << boxStr
                  << std::right << std::setprecision(1) << std::setw(10) << percentileUs(timesUs, 0.50)
                  << std::setw(10) << percentileUs(timesUs, 0.95) << "\n";
    }
    std::cout << "Tier A eligible: " << tierAEligible << "/" << fixtures.size() << "\n";

    // Multi-line guard test: stack two actual single-line crops from img02 inside a 290x150 ROI.
    {
        const ImageRgba r1 = cropRgba(img02, 70, 895, 360, 960);   // 65px tall
        const ImageRgba r2 = cropRgba(img02, 422, 336, 680, 396);  // 60px tall
        const int multiW = 290, multiH = 140;
        ImageRgba multi{multiW, multiH, std::vector<uint8_t>(static_cast<size_t>(multiW) * multiH * 4u, 0)};
        // Copy background color from r1(0,0).
        for (int i = 0; i < multiW * multiH; ++i) {
            std::copy_n(r1.pixels.data(), 4, multi.pixels.data() + i * 4);
        }
        for (int y = 0; y < r1.height; ++y) {
            std::copy_n(r1.pixels.data() + y * r1.width * 4, r1.width * 4, multi.pixels.data() + y * multiW * 4);
        }
        for (int y = 0; y < r2.height; ++y) {
            std::copy_n(r2.pixels.data() + y * r2.width * 4, r2.width * 4, multi.pixels.data() + (y + 72) * multiW * 4);
        }
        const auto res = findHudSingleLineCrop(multi.pixels.data(), static_cast<size_t>(multi.width) * 4u, multi.width, multi.height);
        assert(!res.eligible && res.reason == HudFastPathReason::MULTI_LINE_DETECTED);
        std::cout << "[PASS] Multi-line guard bails to DBNet (bands=" << res.bandCount << ")\n";
    }

    // Tier B: Self-bootstrapped bit-parallel glyph bank on real local monospace fixture (screen_text_conditions.png).
    // Rows in NumberBitmapGenerator.kt: "42", "42.5", "42,5", "42.588", "42,588", "1.234.567,890", "1,234,567.890".
    const std::vector<std::pair<std::string, NumberFormat>> monoRows = {
        {"42", NumberFormat::AUTO},
        {"42.5", NumberFormat::DOT_DECIMAL},
        {"42,5", NumberFormat::COMMA_DECIMAL},
        {"42.588", NumberFormat::DOT_DECIMAL},
        {"42,588", NumberFormat::COMMA_DECIMAL},
        {"1.234.567,890", NumberFormat::COMMA_DECIMAL},
        {"1,234,567.890", NumberFormat::DOT_DECIMAL},
    };
    const int rowStridePx = (imgMono.height + 20) / static_cast<int>(monoRows.size());
    HudGlyphBank bank;

    // Bootstrap from row 5 ("1.234.567,890") which contains all digits 0-9, '.', ','.
    {
        const int y0 = 5 * rowStridePx;
        const int y1 = std::min(imgMono.height, y0 + rowStridePx - 15);
        const ImageRgba rowCrop = cropRgba(imgMono, 0, y0, imgMono.width, y1);
        std::vector<uint8_t> mask;
        const auto line = findHudSingleLineCrop(rowCrop.pixels.data(), static_cast<size_t>(rowCrop.width) * 4u, rowCrop.width, rowCrop.height, &mask);
        assert(line.eligible);
        const bool learned = bank.learnFromTeacher(mask.data(), rowCrop.width, line.tightBox, monoRows[5].first);
        assert(learned);
        std::cout << "\n=== Tier B: Bit-Parallel Glyph Bank (bootstrapped " << bank.size() << " templates from local monospace row) ===\n";
    }

    int tierBHits = 0;
    int tierBExact = 0;
    for (size_t i = 0; i < monoRows.size(); ++i) {
        const int y0 = static_cast<int>(i) * rowStridePx;
        const int y1 = std::min(imgMono.height, y0 + rowStridePx - 15);
        const ImageRgba rowCrop = cropRgba(imgMono, 0, y0, imgMono.width, y1);
        std::vector<uint8_t> mask;
        std::vector<double> timesUs;
        HudGlyphMatchResult m;
        for (int it = 0; it < 200; ++it) {
            const auto t0 = std::chrono::steady_clock::now();
            const auto line = findHudSingleLineCrop(rowCrop.pixels.data(), static_cast<size_t>(rowCrop.width) * 4u, rowCrop.width, rowCrop.height, &mask);
            m = line.eligible
                    ? bank.matchNumber(mask.data(), rowCrop.width, line.tightBox, monoRows[i].second)
                    : HudGlyphMatchResult{};
            const auto t1 = std::chrono::steady_clock::now();
            timesUs.push_back(std::chrono::duration<double, std::micro>(t1 - t0).count());
        }
        if (m.matched) {
            ++tierBHits;
            if (m.recognizedText == monoRows[i].first) ++tierBExact;
        }
        std::cout << std::left << std::setw(18) << monoRows[i].first
                  << " -> " << std::setw(16) << (m.matched ? m.recognizedText : "FALLBACK")
                  << " (maxHamming=" << std::setw(3) << m.maxGlyphHamming
                  << ", minMargin=" << std::setw(3) << m.minGlyphMargin << ")"
                  << std::right << std::fixed << std::setprecision(1)
                  << "  p50=" << std::setw(6) << percentileUs(timesUs, 0.50) << " us"
                  << "  p95=" << std::setw(6) << percentileUs(timesUs, 0.95) << " us\n";
    }
    std::cout << "Tier B matched: " << tierBHits << "/" << monoRows.size()
              << ", exact string: " << tierBExact << "/" << monoRows.size()
              << ", false accepts: " << (tierBHits - tierBExact) << "\n";

    // Reject test on non-numeric HUD fixture (must never falsely match a number).
    {
        const ImageRgba crop = cropRgba(img02, 554, 895, 820, 975); // "x4.25"
        std::vector<uint8_t> mask;
        const auto line = findHudSingleLineCrop(crop.pixels.data(), static_cast<size_t>(crop.width) * 4u, crop.width, crop.height, &mask);
        if (line.eligible) {
            const auto m = bank.matchNumber(mask.data(), crop.width, line.tightBox, NumberFormat::AUTO);
            assert(!m.matched);
        }
        std::cout << "[PASS] Tier B rejects prefixed 'x4.25' fixture (falls back to full OCR)\n";
    }

    // Reject test on real label-only "SCORE" and non-numeric sentence from 01_sizes_weights_fonts.png.
    {
        for (const auto& neg : std::vector<std::pair<const char*, HudFixture>>{
                 {"SCORE", {"SCORE", &img02, 70, 860, 210, 896, true}},
                 {"non_numeric_01", {"non_numeric_01", &img01, 36, 818, 535, 868, true}},
             }) {
            const auto& f = neg.second;
            const ImageRgba crop = cropRgba(*f.img, f.x0, f.y0, f.x1, f.y1);
            std::vector<uint8_t> mask;
            const auto line = findHudSingleLineCrop(crop.pixels.data(), static_cast<size_t>(crop.width) * 4u, crop.width, crop.height, &mask);
            if (line.eligible) {
                const auto m = bank.matchNumber(mask.data(), crop.width, line.tightBox, NumberFormat::AUTO);
                assert(!m.matched);
            }
        }
        std::cout << "[PASS] Tier B rejects real 'SCORE' label and non-numeric sentence (0 false accepts)\n";
    }

    // Isolation, geometry invalidation, polarity separation, and font-change reset tests.
    {
        HudNumericRoiCache cache;
        const ImageRgba row5 = cropRgba(imgMono, 0, 5 * rowStridePx, imgMono.width, std::min(imgMono.height, 6 * rowStridePx - 15));
        std::vector<uint8_t> mask;
        const auto line = findHudSingleLineCrop(row5.pixels.data(), static_cast<size_t>(row5.width) * 4u, row5.width, row5.height, &mask);
        assert(line.eligible);

        const HudRoiBankKey keyA{1080, 2400, 10, 20, row5.width, row5.height, false};
        const HudRoiBankKey keyB{1080, 2400, 200, 20, row5.width, row5.height, false}; // Different ROI
        const HudRoiBankKey keyDark{1080, 2400, 10, 20, row5.width, row5.height, true}; // Different polarity

        // Low-confidence teacher must NOT bootstrap.
        assert(!cache.bootstrapFromTeacher(keyA, mask.data(), row5.width, line.tightBox, "1.234.567,890", 0.50f));
        assert(cache.size() == 0);

        // High-confidence teacher bootstraps keyA only (keyB and keyDark stay isolated).
        assert(cache.bootstrapFromTeacher(keyA, mask.data(), row5.width, line.tightBox, "1.234.567,890", 0.96f));
        assert(cache.find(keyA) != nullptr);
        assert(cache.find(keyB) == nullptr);
        assert(cache.find(keyDark) == nullptr);

        // Consecutive fallbacks reset stale bank (simulates font/theme change).
        cache.recordFallback(keyA);
        cache.recordFallback(keyA);
        assert(cache.find(keyA) != nullptr);
        cache.recordHit(keyA); // Hit resets fallback counter
        cache.recordFallback(keyA);
        cache.recordFallback(keyA);
        assert(cache.find(keyA) != nullptr);
        cache.recordFallback(keyA); // 3rd consecutive fallback evicts stale bank
        assert(cache.find(keyA) == nullptr);

        // Re-bootstrap and verify screen geometry change invalidates all banks.
        assert(cache.bootstrapFromTeacher(keyA, mask.data(), row5.width, line.tightBox, "1.234.567,890", 0.99f));
        assert(cache.size() == 1);
        cache.syncScreenGeometry(2400, 1080); // Rotated screen
        assert(cache.size() == 0);

        std::cout << "[PASS] HudNumericRoiCache isolation (ROI, polarity, low-conf teacher, 3-fallback reset, rotation invalidate)\n";
    }

    return 0;
}
