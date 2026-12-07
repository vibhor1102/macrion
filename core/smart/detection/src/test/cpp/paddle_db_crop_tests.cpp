/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <cmath>
#include <stdexcept>
#include <vector>

#include "paddle_db_crop.hpp"

using namespace smartautoclicker;

namespace {

struct TestBox {
    int x;
    int y;
    int width;
    int height;
};

void testExpandedCropPreservesLeadingPunctuationWithoutBloatingHeight() {
    // Wide horizontal strip (~200x20): reading-axis margin gets >= 1.5x stroke height,
    // while vertical margin follows unclip distance clamped nicely.
    const auto crop = paddleDbExpandedCrop(TestBox{50, 40, 200, 20}, 800, 200, 200.0, 20.0);
    // distance = ceil(20 * 1.5 / (2 * 1.1)) = ceil(13.63) = 14; readingMargin = ceil(30) = 30
    assert(crop.x == 50 - 30);
    assert(crop.x + crop.width == 50 + 200 + 30);
    assert(crop.y == 40 - 14);
    assert(crop.y + crop.height == 40 + 20 + 14);

    // Clamps cleanly at content boundaries when text sits close to top-left origin.
    const auto clamped = paddleDbExpandedCrop(TestBox{4, 3, 120, 18}, 300, 100, 120.0, 18.0);
    assert(clamped.x == 0);
    assert(clamped.y == 0);
    assert(clamped.x + clamped.width <= 300);
    assert(clamped.y + clamped.height <= 100);
}

void testExpandedCropValidatesInputsAndEmptyBoxes() {
    const auto empty = paddleDbExpandedCrop(TestBox{10, 10, 0, 12}, 200, 100, 10.0, 10.0);
    assert(empty.width == 0 && empty.height == 0);

    bool threw = false;
    try {
        (void) paddleDbExpandedCrop(TestBox{10, 10, 20, 10}, 0, 100, 20.0, 10.0);
    } catch (const std::invalid_argument&) {
        threw = true;
    }
    assert(threw);
}

void testHorizontalNeighborSeparationTrimsAtWordGapMidpoint() {
    // Two horizontally adjacent words with a 10 px gap; expanded crops collide inside the gap.
    const std::vector<TestBox> raw = {
        {20, 50, 100, 24},   // right edge = 120
        {130, 50, 90, 24},   // left edge = 130 -> boundary = 125
        {280, 50, 80, 24},   // gap = 60 > shortHeight(24) -> untouched
    };
    const std::vector<TestBox> expanded = {
        {4, 38, 136, 48},    // extends to x = 140
        {110, 38, 130, 48},  // extends left to x = 110
        {264, 38, 112, 48},  // extends left to x = 264 (leaves third word untouched wrt word 2)
    };
    const auto separated = paddleDbSeparateNeighborCrops(raw, expanded);
    assert(separated.size() == 3);
    assert(separated[0].x == 4 && separated[0].x + separated[0].width == 125);
    assert(separated[1].x == 125 && separated[1].x + separated[1].width == 240);
    assert(separated[2].x == 264 && separated[2].width == 112);
    // Vertical coordinates remain unchanged by horizontal neighbor trimming.
    assert(separated[0].y == 38 && separated[0].height == 48);
    assert(separated[1].y == 38 && separated[1].height == 48);
}

void testVerticalNeighborSeparationTrimsStackedLinesAtMidpoint() {
    const std::vector<TestBox> raw = {
        {20, 20, 200, 20},  // top line bottom = 40
        {20, 50, 180, 20},  // gapY = 10 -> boundaryY = 45
        {300, 42, 80, 20},  // horizontally disjoint box should not clip top line vertically
    };
    const std::vector<TestBox> expanded = {
        {8, 6, 224, 48},    // extends down to 54 (collides into line 2)
        {8, 36, 204, 48},   // extends up to 36 (collides into line 1)
        {288, 30, 104, 44},
    };
    const auto separated = paddleDbSeparateNeighborCrops(raw, expanded);
    assert(separated.size() == 3);
    assert(separated[0].y == 6 && separated[0].y + separated[0].height == 45);
    assert(separated[1].y == 45 && separated[1].y + separated[1].height == 84);
    assert(separated[2].y == 30 && separated[2].height == 44);
}

} // namespace

int main() {
    testExpandedCropPreservesLeadingPunctuationWithoutBloatingHeight();
    testExpandedCropValidatesInputsAndEmptyBoxes();
    testHorizontalNeighborSeparationTrimsAtWordGapMidpoint();
    testVerticalNeighborSeparationTrimsStackedLinesAtMidpoint();
    return 0;
}
