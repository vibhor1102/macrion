#include <cassert>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <random>
#include <vector>

#include "../../main/cpp/detector/images/prepared_template_cache.hpp"
#include "../../main/cpp/detector/matching/template/census_gradient_matcher.hpp"

using namespace smartautoclicker;
using namespace smartautoclicker::census_detail;

namespace {

std::vector<uint8_t> makeTexturedIcon(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> byteDist(0, 255);
    std::vector<uint8_t> img(static_cast<size_t>(w) * h * 4, 255);
    // Structured geometric blocks + crisp diagonals so L4/L2/L1 gradients are strong
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            uint8_t r = 30, g = 40, b = 60;
            if ((x / 8 + y / 8) % 2 == 0) { r = 210; g = 180; b = 90; }
            if (x > w / 4 && x < 3 * w / 4 && y > h / 4 && y < 3 * h / 4) {
                r = static_cast<uint8_t>((x * 5 + y * 3) & 255);
                g = static_cast<uint8_t>((x * 2 + y * 7) & 255);
                b = static_cast<uint8_t>(byteDist(rng) / 4 + 80);
            }
            if (std::abs(x - y) < 3) { r = 250; g = 250; b = 250; }
            const size_t idx = (static_cast<size_t>(y) * w + x) * 4;
            img[idx + 0] = r;
            img[idx + 1] = g;
            img[idx + 2] = b;
            img[idx + 3] = 255;
        }
    }
    return img;
}

std::vector<uint8_t> makeBackground(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> jitter(-6, 6);
    std::vector<uint8_t> bg(static_cast<size_t>(w) * h * 4, 255);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int base = 24 + (x / 32) % 3 * 12 + (y / 48) % 2 * 10;
            const size_t idx = (static_cast<size_t>(y) * w + x) * 4;
            bg[idx + 0] = static_cast<uint8_t>(std::clamp(base + jitter(rng), 0, 255));
            bg[idx + 1] = static_cast<uint8_t>(std::clamp(base + 8 + jitter(rng), 0, 255));
            bg[idx + 2] = static_cast<uint8_t>(std::clamp(base + 16 + jitter(rng), 0, 255));
            bg[idx + 3] = 255;
        }
    }
    return bg;
}

void stamp(std::vector<uint8_t>& bg, int bgW, const std::vector<uint8_t>& patch, int pw, int ph, int dx, int dy) {
    for (int y = 0; y < ph; ++y) {
        for (int x = 0; x < pw; ++x) {
            const size_t dst = (static_cast<size_t>(dy + y) * bgW + (dx + x)) * 4;
            const size_t src = (static_cast<size_t>(y) * pw + x) * 4;
            bg[dst + 0] = patch[src + 0];
            bg[dst + 1] = patch[src + 1];
            bg[dst + 2] = patch[src + 2];
            bg[dst + 3] = patch[src + 3];
        }
    }
}

void test_default_off_and_fallbacks() {
    CensusConfig cfg;
    assert(!cfg.enabled); // Default off!

    const int sw = 256, sh = 256;
    const auto bg = makeBackground(sw, sh, 1);
    const auto icon = makeTexturedIcon(64, 64, 2);
    ScreenCensusPyramid pyr;
    assert(pyr.build(1, bg.data(), sw, sh, sw * 4, 4, false, cfg.maxScreenCacheBytes, cfg.minScreenGrad));
    const auto pt = prepareTemplate(icon.data(), 64, 64, 64 * 4, 4, false, cfg);

    // Disabled
    {
        const auto r = match(pyr, pt, bg.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
        assert(r.fellBack);
        assert(r.fallbackReason == CensusFallbackReason::Disabled);
    }

    cfg.enabled = true;

    // Invalid ROI
    {
        const auto r = match(pyr, pt, bg.data(), sw * 4, 4, false, 10, 10, sw, sh, 20, cfg);
        assert(r.fellBack);
        assert(r.fallbackReason == CensusFallbackReason::InvalidRoi);
    }

    // Too small
    {
        const auto tiny = makeTexturedIcon(12, 12, 3);
        const auto pTiny = prepareTemplate(tiny.data(), 12, 12, 12 * 4, 4, false, cfg);
        const auto r = match(pyr, pTiny, bg.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
        assert(r.fellBack);
        assert(r.fallbackReason == CensusFallbackReason::TemplateTooSmall);
    }

    // Low texture / solid flat
    {
        std::vector<uint8_t> flat(64 * 64 * 4, 128);
        const auto pFlat = prepareTemplate(flat.data(), 64, 64, 64 * 4, 4, false, cfg);
        const auto r = match(pyr, pFlat, bg.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
        assert(r.fellBack);
        assert(r.fallbackReason == CensusFallbackReason::LowTexture);
    }

    // Cache budget exceeded
    {
        ScreenCensusPyramid tinyPyr;
        assert(!tinyPyr.build(2, bg.data(), sw, sh, sw * 4, 4, false, 1024, cfg.minScreenGrad));
        const auto r = match(tinyPyr, pt, bg.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
        assert(r.fellBack);
        assert(r.fallbackReason == CensusFallbackReason::CacheBudgetExceeded);
    }
}

void test_unaligned_detection_and_transforms() {
    CensusConfig cfg;
    cfg.enabled = true;

    const int sw = 320, sh = 240;
    const int tw = 64, th = 64;
    const auto icon = makeTexturedIcon(tw, th, 42);
    const auto pt = prepareTemplate(icon.data(), tw, th, tw * 4, 4, false, cfg);

    // Unaligned positions covering all phase offsets mod 4
    for (int dx = 0; dx < 4; ++dx) {
        for (int dy = 0; dy < 4; ++dy) {
            auto screen = makeBackground(sw, sh, 100 + dx * 4 + dy);
            const int tx = 96 + dx;
            const int ty = 80 + dy;
            stamp(screen, sw, icon, tw, th, tx, ty);

            ScreenCensusPyramid pyr;
            assert(pyr.build(1, screen.data(), sw, sh, sw * 4, 4, false, cfg.maxScreenCacheBytes, cfg.minScreenGrad));
            const auto r = match(pyr, pt, screen.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
            assert(!r.fellBack);
            assert(r.matched);
            assert(r.x == tx && r.y == ty);
            assert(r.confidence >= 0.95f);
        }
    }

    // Brightness + gamma + tint transform on target
    auto screen = makeBackground(sw, sh, 999);
    auto transformed = icon;
    for (size_t i = 0; i < transformed.size(); i += 4) {
        transformed[i + 0] = static_cast<uint8_t>(std::clamp(std::pow(transformed[i + 0] / 255.0, 1.8) * 255.0 * 1.0 + 18.0, 0.0, 255.0));
        transformed[i + 1] = static_cast<uint8_t>(std::clamp(std::pow(transformed[i + 1] / 255.0, 1.8) * 255.0 * 0.85 + 18.0, 0.0, 255.0));
        transformed[i + 2] = static_cast<uint8_t>(std::clamp(std::pow(transformed[i + 2] / 255.0, 1.8) * 255.0 * 0.65 + 18.0, 0.0, 255.0));
    }
    stamp(screen, sw, transformed, tw, th, 173, 111);
    ScreenCensusPyramid pyr;
    assert(pyr.build(2, screen.data(), sw, sh, sw * 4, 4, false, cfg.maxScreenCacheBytes, cfg.minScreenGrad));
    const auto r = match(pyr, pt, screen.data(), sw * 4, 4, false, 0, 0, sw, sh, 25, cfg);
    assert(!r.fellBack && r.matched);
    assert(r.x == 173 && r.y == 111);

    // Inverted contrast must be rejected
    auto inverted = icon;
    for (size_t i = 0; i < inverted.size(); i += 4) {
        inverted[i + 0] = static_cast<uint8_t>(255 - inverted[i + 0]);
        inverted[i + 1] = static_cast<uint8_t>(255 - inverted[i + 1]);
        inverted[i + 2] = static_cast<uint8_t>(255 - inverted[i + 2]);
    }
    auto invScreen = makeBackground(sw, sh, 555);
    stamp(invScreen, sw, inverted, tw, th, 100, 100);
    assert(pyr.build(3, invScreen.data(), sw, sh, sw * 4, 4, false, cfg.maxScreenCacheBytes, cfg.minScreenGrad));
    const auto rInv = match(pyr, pt, invScreen.data(), sw * 4, 4, false, 0, 0, sw, sh, 20, cfg);
    assert(!rInv.matched);
}

void test_ambiguity_fallback_and_lru() {
    CensusConfig cfg;
    cfg.enabled = true;
    cfg.ambiguitySkipScore = 0.99f;
    cfg.ambiguityMargin = 0.05f;

    const int sw = 320, sh = 240;
    const int tw = 64, th = 64;
    const auto icon = makeTexturedIcon(tw, th, 77);
    const auto pt = prepareTemplate(icon.data(), tw, th, tw * 4, 4, false, cfg);

    // Stamp two noisy identical copies so neither hits >= 0.99 and margin == 0 < 0.05 -> Ambiguous fallback
    auto noisy = icon;
    std::mt19937 rng(7);
    std::uniform_int_distribution<int> flip(0, 9);
    for (int y = 0; y < th; ++y) {
        for (int x = 0; x < tw; ++x) {
            if (x < 12 && flip(rng) == 0) {
                const size_t idx = (static_cast<size_t>(y) * tw + x) * 4;
                noisy[idx + 0] = 255 - noisy[idx + 0];
                noisy[idx + 1] = 255 - noisy[idx + 1];
                noisy[idx + 2] = 255 - noisy[idx + 2];
            }
        }
    }
    auto screen = makeBackground(sw, sh, 333);
    stamp(screen, sw, noisy, tw, th, 20, 20);
    stamp(screen, sw, noisy, tw, th, 200, 140);

    ScreenCensusPyramid pyr;
    assert(pyr.build(1, screen.data(), sw, sh, sw * 4, 4, false, cfg.maxScreenCacheBytes, cfg.minScreenGrad));
    const auto r = match(pyr, pt, screen.data(), sw * 4, 4, false, 0, 0, sw, sh, 35, cfg);
    assert(r.fellBack);
    assert(r.fallbackReason == CensusFallbackReason::Ambiguous);

    // Bounded LRU cache check
    PreparedTemplateLru<PreparedCensusTemplate> cache(pt.byteSize * 2);
    assert(cache.put("a", pt, pt.byteSize));
    assert(cache.put("b", pt, pt.byteSize));
    assert(cache.size() == 2);
    assert(cache.put("c", pt, pt.byteSize));
    assert(cache.size() == 2);
    assert(cache.get("a") == nullptr);
    assert(cache.get("b") != nullptr);
    assert(cache.get("c") != nullptr);
}

void test_hamming_and_shifted_word() {
    std::mt19937 rng(123);
    for (size_t len : {size_t(0), size_t(1), size_t(7), size_t(8), size_t(15), size_t(16), size_t(31), size_t(33), size_t(64)}) {
        std::vector<uint8_t> a(len), b(len), m(len);
        uint32_t expected = 0;
        for (size_t i = 0; i < len; ++i) {
            a[i] = static_cast<uint8_t>(rng() & 0xFF);
            b[i] = static_cast<uint8_t>(rng() & 0xFF);
            m[i] = static_cast<uint8_t>(rng() & 0xFF);
            expected += popcount64(static_cast<uint64_t>((a[i] ^ b[i]) & m[i]));
        }
        assert(maskedHammingBytes(a.data(), b.data(), m.data(), len) == expected);
    }

    const uint64_t row[3] = {0xFEDCBA9876543210ULL, 0x0123456789ABCDEFULL, 0ULL};
    for (int sh : {0, 1, 7, 31, 32, 63}) {
        const uint64_t got = loadShiftedWordPadded(row, 0, sh);
        const uint64_t exp = (sh == 0) ? row[0] : ((row[0] >> sh) | (row[1] << (64 - sh)));
        assert(got == exp);
    }
}

} // namespace

int main() {
    test_default_off_and_fallbacks();
    test_unaligned_detection_and_transforms();
    test_ambiguity_fallback_and_lru();
    test_hamming_and_shifted_word();
    std::cout << "census_gradient_matcher_tests: ALL PASSED\n";
    return 0;
}
