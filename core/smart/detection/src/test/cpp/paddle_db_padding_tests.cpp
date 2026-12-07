/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <vector>

#include "paddle_db_padding.hpp"

using namespace smartautoclicker;

namespace {

void testCenteredPaddingPlacesContentInCenterWithMinimumBorder() {
    // Typical tight crop matching 936x180 -> 936 + 64 = 1000 -> padded 1024
    const auto layout = paddleDbCenteredInputLayout(936, 180);
    assert(layout.resizedWidth == 936);
    assert(layout.resizedHeight == 180);
    assert(layout.paddedWidth % 32 == 0);
    assert(layout.paddedHeight % 32 == 0);
    assert(layout.contentX >= 32);
    assert(layout.contentY >= 32);

    const int rightPad = layout.paddedWidth - layout.contentX - layout.resizedWidth;
    const int bottomPad = layout.paddedHeight - layout.contentY - layout.resizedHeight;
    assert(rightPad >= 32);
    assert(bottomPad >= 32);
    assert(std::abs(layout.contentX - rightPad) <= 1);
    assert(std::abs(layout.contentY - bottomPad) <= 1);

    // Longest side at 960 cap produces exact 1024 canvas
    const auto capped = paddleDbCenteredInputLayout(1920, 600);
    assert(capped.resizedWidth == 960);
    assert(capped.paddedWidth == 1024);
    assert(capped.contentX == 32);
}

void testBackgroundEstimationMatchesLightDarkAndGradientCrops() {
    // 1. Light background with dark glyph touching the left edge
    const int w = 64, h = 40;
    std::vector<RgbSample> light(w * h, {245, 247, 250});
    for (int y = 8; y < 32; ++y) {
        for (int x = 0; x < 4; ++x) {
            light[y * w + x] = {20, 24, 30};
        }
    }
    const auto lightEdges = paddleDbEstimateEdgeBackgroundColors(
        w, h, [&](int x, int y) { return light[y * w + x]; });
    assert(lightEdges.top.r == 245 && lightEdges.top.g == 247 && lightEdges.top.b == 250);
    assert(lightEdges.left.r == 245 && lightEdges.left.g == 247 && lightEdges.left.b == 250);
    assert(lightEdges.fallback.r == 245 && lightEdges.fallback.g == 247 && lightEdges.fallback.b == 250);

    // 2. Dark HUD background with white text inside
    std::vector<RgbSample> dark(w * h, {18, 22, 28});
    for (int y = 10; y < 28; ++y) {
        dark[y * w + 10] = {255, 255, 255};
    }
    const auto darkEdges = paddleDbEstimateEdgeBackgroundColors(
        w, h, [&](int x, int y) { return dark[y * w + x]; });
    assert(darkEdges.top.r == 18 && darkEdges.top.g == 22 && darkEdges.top.b == 28);
    assert(darkEdges.bottom.r == 18 && darkEdges.bottom.g == 22 && darkEdges.bottom.b == 28);

    // 3. Vertical gradient: top is blue, bottom is red
    std::vector<RgbSample> grad(w * h);
    for (int y = 0; y < h; ++y) {
        const uint8_t r = static_cast<uint8_t>((255 * y) / (h - 1));
        const uint8_t b = static_cast<uint8_t>(255 - r);
        for (int x = 0; x < w; ++x) {
            grad[y * w + x] = {r, 40, b};
        }
    }
    const auto gradEdges = paddleDbEstimateEdgeBackgroundColors(
        w, h, [&](int x, int y) { return grad[y * w + x]; });
    assert(gradEdges.top.b > 220 && gradEdges.top.r < 30);
    assert(gradEdges.bottom.r > 220 && gradEdges.bottom.b < 30);
}

void testScaleBoxOutwardClampsInsideOriginalRoi() {
    const auto box = paddleDbScaleBoxOutward({1, 2, 10, 12}, 2.0f, 2.0f, 30, 30);
    assert(box.x == 2 && box.y == 4 && box.width == 20 && box.height == 24);

    // Fractional scale rounds outward and clamps to ROI bounds
    const auto clamped = paddleDbScaleBoxOutward({1, 1, 20, 20}, 1.5f, 1.5f, 30, 28);
    assert(clamped.x == 1 && clamped.y == 1);
    assert(clamped.x + clamped.width == 30);
    assert(clamped.y + clamped.height == 28);
}

} // namespace

int main() {
    testCenteredPaddingPlacesContentInCenterWithMinimumBorder();
    testBackgroundEstimationMatchesLightDarkAndGradientCrops();
    testScaleBoxOutwardClampsInsideOriginalRoi();
    return 0;
}
