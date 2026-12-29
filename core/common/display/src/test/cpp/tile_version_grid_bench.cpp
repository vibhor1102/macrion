#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include "../../main/cpp/tile_version_grid.hpp"

using macrion::display::exp::TileVersionGrid;

namespace {

void paintRect(uint8_t* buf, int stride, int x, int y, int w, int h, uint8_t v) {
    for (int r = y; r < y + h; ++r) {
        std::memset(buf + static_cast<size_t>(r) * stride + static_cast<size_t>(x) * 4, v, static_cast<size_t>(w) * 4);
    }
}

void testExactOneBitAndSkippedFrames() {
    constexpr int W = 1080, H = 2400, STRIDE = W * 4;
    std::vector<uint8_t> src(static_cast<size_t>(STRIDE) * H, 16);
    std::vector<uint8_t> dst(static_cast<size_t>(STRIDE) * H, 16);
    TileVersionGrid grid;
    grid.reset(W, H);

    // Frame 1: completely identical
    assert(grid.copyAndUpdateRowMajor(src.data(), STRIDE, dst.data(), STRIDE, 1) == 0);
    assert(grid.isRoiCleanSince(100, 100, 200, 200, 1));

    // Frame 2: single 1-bit flip inside ROI (x=155, y=211)
    src[static_cast<size_t>(211) * STRIDE + static_cast<size_t>(155) * 4 + 2] ^= 0x01;
    assert(grid.copyAndUpdateRowMajor(src.data(), STRIDE, dst.data(), STRIDE, 2) == 1);
    assert(dst == src);
    assert(!grid.isRoiCleanSince(100, 100, 200, 200, 1));
    assert(grid.isRoiCleanSince(500, 500, 200, 200, 1));

    // Frame 3..5: no more changes, verify monotonic epoch catches skipped-frame dirt from frame 2!
    for (uint64_t f = 3; f <= 5; ++f) {
        assert(grid.copyAndUpdateRowMajor(src.data(), STRIDE, dst.data(), STRIDE, f) == 0);
    }
    assert(!grid.isRoiCleanSince(100, 100, 200, 200, 1));  // was dirty on frame 2!
    assert(grid.isRoiCleanSince(100, 100, 200, 200, 2));   // clean since frame 2!
    std::puts("testExactOneBitAndSkippedFrames: PASS");
}

void benchDirtyRatio(const char* label, int dirtyPct) {
    constexpr int W = 1080, H = 2400, STRIDE = W * 4, ITERS = 40;
    std::vector<uint8_t> src(static_cast<size_t>(STRIDE) * H, 16);
    std::vector<uint8_t> dst(static_cast<size_t>(STRIDE) * H, 16);
    TileVersionGrid grid;
    grid.reset(W, H);

    // Measure unconditional full-frame memcpy baseline
    auto t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < ITERS; ++i) {
        std::memcpy(dst.data(), src.data(), src.size());
    }
    const double memcpyMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count() / ITERS;

    // Measure row-major exact compare-and-copy
    double gridMs = 0.0;
    int totalDirty = 0;
    for (int f = 1; f <= ITERS; ++f) {
        if (dirtyPct > 0) {
            const int rows = std::max(1, H * dirtyPct / 100);
            paintRect(src.data(), STRIDE, 0, 0, W, rows, static_cast<uint8_t>(f & 0xFF));
        }
        auto g0 = std::chrono::steady_clock::now();
        totalDirty += grid.copyAndUpdateRowMajor(src.data(), STRIDE, dst.data(), STRIDE, f);
        gridMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - g0).count();
    }
    gridMs /= ITERS;

    // Measure 20 static ROI queries per frame (simulating 18 template + 2 OCR conditions)
    auto q0 = std::chrono::steady_clock::now();
    volatile int cleanCount = 0;
    for (int f = 0; f < 1000; ++f) {
        int c = 0;
        for (int i = 0; i < 20; ++i) {
            c += grid.isRoiCleanSince(60 + (i % 4) * 240, 1200 + (i / 4) * 200, 160, 100, ITERS) ? 1 : 0;
        }
        cleanCount = c;
    }
    (void)cleanCount;
    const double queryNs = std::chrono::duration<double, std::nano>(
            std::chrono::steady_clock::now() - q0).count() / 1000.0;

    std::printf("%-16s | dirty=%5.1f/%d | memcpy=%.3f ms | compareCopy=%.3f ms (%+.2f ms) | 20-ROI query=%.1f ns | meta=%zu B\n",
            label, static_cast<double>(totalDirty) / ITERS, grid.gridW * grid.gridH,
            memcpyMs, gridMs, gridMs - memcpyMs, queryNs, grid.metadataBytes());
}

}  // namespace

int main() {
    testExactOneBitAndSkippedFrames();
    std::puts("1080x2400 RGBA_8888 (64x64 tiles = 646 tiles, L1d-resident):");
    benchDirtyRatio("0% static", 0);
    benchDirtyRatio("2% clock/HUD", 2);
    benchDirtyRatio("5% spinner+bar", 5);
    benchDirtyRatio("25% animation", 25);
    benchDirtyRatio("100% scroll", 100);
    return 0;
}
