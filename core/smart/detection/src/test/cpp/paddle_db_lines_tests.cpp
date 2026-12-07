/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <vector>

#include "paddle_db_lines.hpp"

using namespace smartautoclicker;

namespace {

struct TestPoint {
    int x;
    int y;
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

} // namespace

int main() {
    testSingleLineRemainsUnsplit();
    testZeroGapStackedLinesSplitCleanly();
    testThreeParagraphLinesWithTouchingDescenderBridgeSplitRecursively();
    testVaryingLineHeightsSplitHeaderFromSubline();
    testAccentDotDoesNotSplitFromWord();
    testSlantedDisjointWordsDoNotSplitDiagonally();
    return 0;
}
