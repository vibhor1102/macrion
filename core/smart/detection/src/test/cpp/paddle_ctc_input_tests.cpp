/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "paddle_ctc_input.hpp"

#include <iostream>
#include <string>
#include <vector>

using smartautoclicker::PADDLE_CTC_INPUT_HEIGHT;
using smartautoclicker::PADDLE_CTC_INPUT_WIDTH;
using smartautoclicker::PADDLE_CTC_WINDOW_MIN_OVERLAP;
using smartautoclicker::PADDLE_CTC_MIN_CONFIDENCE;
using smartautoclicker::PaddleCtcToken;
using smartautoclicker::PaddleCtcWindowTokens;
using smartautoclicker::paddleCtcIsNonBlankRecognition;
using smartautoclicker::paddleCtcIsPlausibleRecognition;
using smartautoclicker::paddleCtcNaturalWidth;
using smartautoclicker::paddleCtcResizedWidth;
using smartautoclicker::paddleCtcStitchWindows;
using smartautoclicker::paddleCtcTokenStripX;
using smartautoclicker::paddleCtcWindowPlan;

namespace {

bool check(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "FAIL: " << message << '\n';
        return false;
    }
    return true;
}

std::string joinTokens(const std::vector<PaddleCtcToken>& tokens) {
    std::string out;
    for (const auto& t : tokens) out += t.text;
    return out;
}

std::vector<PaddleCtcToken> makePositionedTokens(const std::string& text, float startX, float stepX) {
    std::vector<PaddleCtcToken> out;
    out.reserve(text.size());
    for (size_t i = 0; i < text.size(); ++i) {
        out.push_back(PaddleCtcToken{std::string(1, text[i]), 0.95f, startX + static_cast<float>(i) * stepX});
    }
    return out;
}

} // namespace

int main() {
    bool ok = true;

    ok &= check(paddleCtcNaturalWidth(600, 48) == 600, "natural width preserves 1:1 height=48 width");
    ok &= check(paddleCtcNaturalWidth(565, 46) == 590, "natural width rounds up proportionally");
    ok &= check(paddleCtcResizedWidth(565, 46) == PADDLE_CTC_INPUT_WIDTH, "resized width clamps to 320");

    // Window planning invariants across widths
    const auto single = paddleCtcWindowPlan(180);
    ok &= check(single.size() == 1 && single[0].startX == 0 && single[0].width == 180, "narrow crop stays 1 window");

    for (int width : {321, 412, 544, 590, 768, 960}) {
        const auto plan = paddleCtcWindowPlan(width);
        ok &= check(plan.size() >= 2, "wide strip requires multiple windows");
        ok &= check(plan.front().startX == 0, "first window starts at 0");
        ok &= check(plan.back().startX + plan.back().width == width, "last window reaches naturalWidth");
        for (size_t i = 0; i < plan.size(); ++i) {
            ok &= check(plan[i].width == PADDLE_CTC_INPUT_WIDTH, "every multi-window slice is 320px");
            if (i > 0) {
                const int overlap = (plan[i - 1].startX + plan[i - 1].width) - plan[i].startX;
                ok &= check(overlap >= PADDLE_CTC_WINDOW_MIN_OVERLAP, "adjacent windows overlap by >= 96px");
            }
        }
    }

    // Exact 3-window stitch across "Serif Regular: Chapter IV - Victory" (naturalWidth = 590)
    // Full phrase indices i=0..34 sit at x = 10 + i * 15 ([10 .. 520]).
    // Windows for 590: [0..320], [135..455], [270..590]
    {
        std::vector<PaddleCtcWindowTokens> windows = {
                // index 0..19 ("Serif Regular: Chapt") at x=10..295, plus edge glitch '#' at 310 (> 304)
                {0, 320, makePositionedTokens("Serif Regular: Chapt#", 10.f, 15.f)},
                // index 9..28: glitch '!' at 145 (< 151), then "ar: Chapter IV - V" at x=160..430
                {135, 320, makePositionedTokens("!ar: Chapter IV - V", 145.f, 15.f)},
                // index 17..34: glitch '?' at 265 (< 286), glitch '!' at 280 (< 286), then "ter IV - Victory" at x=295..520
                {270, 320, makePositionedTokens("?!ter IV - Victory", 265.f, 15.f)},
        };
        const auto stitched = paddleCtcStitchWindows(windows, false);
        ok &= check(joinTokens(stitched) == "Serif Regular: Chapter IV - Victory",
                    "3-window stitch trims edge glitches and recovers exact full phrase");
    }

    // Fallback cut at seamX when windows disagree in overlap
    {
        std::vector<PaddleCtcWindowTokens> windows = {
                {0, 320, makePositionedTokens("ABCDEF", 40.f, 45.f)},
                {224, 320, makePositionedTokens("WXYZ", 250.f, 45.f)},
        };
        const auto stitched = paddleCtcStitchWindows(windows, false);
        ok &= check(joinTokens(stitched) == "ABCDEFXYZ", "fallback splits cleanly at seamX");
    }

    // RTL stitching preserves visual seam order and reverses final output
    {
        ok &= check(paddleCtcTokenStripX(0, 200, 39, 40, true) < 200.f, "RTL short window maps offset");
        std::vector<PaddleCtcWindowTokens> rtlVisual = {
                {0, 320, makePositionedTokens("HGFED", 140.f, 35.f)},
                {160, 320, makePositionedTokens("FEDCBA", 210.f, 35.f)},
        };
        const auto stitchedRtl = paddleCtcStitchWindows(rtlVisual, true);
        ok &= check(joinTokens(stitchedRtl) == "ABCDEFGH", "RTL stitches visually then reverses tokens");
    }

    // Leading/trailing blank margin space tokens are trimmed without affecting internal spaces
    {
        std::vector<PaddleCtcWindowTokens> paddedSpaces = {
                {0, 200, makePositionedTokens("  PLAY NOW  ", 10.f, 15.f)},
        };
        const auto trimmed = paddleCtcStitchWindows(paddedSpaces, false);
        ok &= check(joinTokens(trimmed) == "PLAY NOW", "leading/trailing whitespace tokens trimmed cleanly");
    }

    // Repeated digits across overlap prefer positional agreement over shifted longer run
    {
        std::vector<PaddleCtcWindowTokens> repeatedDigits = {
                {0, 320, makePositionedTokens("11111111", 230.f, 12.f)},
                {224, 320, makePositionedTokens("11111111", 230.f, 12.f)},
        };
        const auto stitched = paddleCtcStitchWindows(repeatedDigits, false);
        ok &= check(joinTokens(stitched) == "11111111", "repeated digits preserve exact count across overlap");
    }

    // Blank second window must not trim trailing tokens from the previous window
    {
        std::vector<PaddleCtcWindowTokens> blankSecond = {
                {0, 320, makePositionedTokens("HELLO", 200.f, 28.f)},
                {224, 320, {}},
        };
        const auto stitched = paddleCtcStitchWindows(blankSecond, false);
        ok &= check(joinTokens(stitched) == "HELLO", "blank second window preserves previous window tokens");
    }

    // Nonblank readout preservation vs text-matching plausibility threshold
    {
        ok &= check(!paddleCtcIsNonBlankRecognition("", 0.99f), "reject empty string");
        ok &= check(!paddleCtcIsNonBlankRecognition("   ", 0.99f), "reject whitespace-only string");
        ok &= check(paddleCtcIsNonBlankRecognition("123", 0.35f), "preserve low-confidence nonblank number for readout/threshold");
        ok &= check(!paddleCtcIsPlausibleRecognition("F", 0.168f), "reject stray 'F' noise at 16.8% in text matching");
        ok &= check(!paddleCtcIsPlausibleRecognition("T", 0.121f), "reject stray 'T' noise at 12.1% in text matching");
        ok &= check(!paddleCtcIsPlausibleRecognition("EH", 0.158f), "reject stray 'EH' noise at 15.8% in text matching");
        ok &= check(paddleCtcIsPlausibleRecognition("8", PADDLE_CTC_MIN_CONFIDENCE), "accept valid glyph at threshold");
        ok &= check(paddleCtcIsPlausibleRecognition("NOISY BACKGROUND TAP HERE", 0.957f), "accept normal text");
    }

    return ok ? 0 : 1;
}
