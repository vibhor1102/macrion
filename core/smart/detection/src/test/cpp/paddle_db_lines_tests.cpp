/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <vector>

#include "paddle_db_crop.hpp"
#include "paddle_db_lines.hpp"

using namespace smartautoclicker;

namespace {

struct TestPoint {
    int x;
    int y;
};

struct TestBox {
    int x;
    int y;
    int width;
    int height;
};

void appendRect(std::vector<TestPoint>& pts, int x0, int y0, int x1, int y1) {
    for (int y = y0; y <= y1; ++y) {
        for (int x = x0; x <= x1; ++x) {
            pts.push_back({x, y});
        }
    }
}

void testSingleLineRemainsUnsplit() {
    std::vector<TestPoint> pts;
    appendRect(pts, 10, 10, 180, 32);
    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 1);
    assert(groups[0].size() == pts.size());
}

void testZeroGapStackedLinesSplitCleanly() {
    std::vector<TestPoint> pts;
    appendRect(pts, 20, 10, 220, 28);
    appendRect(pts, 20, 32, 190, 48);
    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 2);
    assert(groups[0].front().y >= 10 && groups[0].back().y <= 28);
    assert(groups[1].front().y >= 32 && groups[1].back().y <= 48);
}

void testThreeParagraphLinesWithTouchingDescenderBridgeSplitRecursively() {
    std::vector<TestPoint> pts;
    appendRect(pts, 10, 10, 210, 24);
    // Thin descender bridge (3 px out of 201 px line width) connecting line 1 and line 2
    appendRect(pts, 75, 25, 77, 25);
    appendRect(pts, 10, 26, 200, 40);
    // Line 3 separated by clean blank gap
    appendRect(pts, 10, 44, 150, 58);

    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 3);
}

void testVaryingLineHeightsSplitHeaderFromSubline() {
    std::vector<TestPoint> pts;
    // Tall 34 px header + compact 9 px subline right below
    appendRect(pts, 30, 10, 320, 43);
    appendRect(pts, 30, 46, 260, 54);
    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 2);
}

void testAccentDotDoesNotSplitFromWord() {
    std::vector<TestPoint> pts;
    // 2 px tall accent mark above a 16 px tall line
    appendRect(pts, 60, 8, 68, 9);
    appendRect(pts, 20, 12, 180, 27);
    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 1);
}

void testSlantedDisjointWordsDoNotSplitDiagonally() {
    std::vector<TestPoint> pts;
    // Word 1 top-left, Word 2 bottom-right with zero horizontal overlap
    appendRect(pts, 10, 10, 80, 24);
    appendRect(pts, 100, 28, 170, 42);
    const auto groups = paddleDbSplitStackedLinePoints(pts);
    assert(groups.size() == 1);
}

void testVerticalNeighborCropSeparationClampsOverlapAtMidpoint() {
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
    testSingleLineRemainsUnsplit();
    testZeroGapStackedLinesSplitCleanly();
    testThreeParagraphLinesWithTouchingDescenderBridgeSplitRecursively();
    testVaryingLineHeightsSplitHeaderFromSubline();
    testAccentDotDoesNotSplitFromWord();
    testSlantedDisjointWordsDoNotSplitDiagonally();
    testVerticalNeighborCropSeparationClampsOverlapAtMidpoint();
    return 0;
}
