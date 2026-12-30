#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "../../main/cpp/frame_copy_kernel.hpp"

using macrion::display::copyRgbaRowsToRgba;
using macrion::display::validateRgbaCopyBounds;

namespace {

uint32_t rgbaToArgb(uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
    return (static_cast<uint32_t>(a) << 24) |
           (static_cast<uint32_t>(r) << 16) |
           (static_cast<uint32_t>(g) << 8) |
           static_cast<uint32_t>(b);
}

void testBoundsValidation() {
    assert(validateRgbaCopyBounds(2, 2, 16, 0, 8, 4, 8));
    assert(!validateRgbaCopyBounds(0, 2, 16, 0, 8, 4, 8));
    assert(!validateRgbaCopyBounds(2, -1, 16, 0, 8, 4, 8));
    assert(!validateRgbaCopyBounds(2, 2, 16, -1, 8, 4, 8));
    assert(!validateRgbaCopyBounds(2, 2, 16, 0, 8, 3, 8));
    assert(!validateRgbaCopyBounds(2, 2, 16, 0, 7, 4, 8));
    assert(!validateRgbaCopyBounds(2, 2, 16, 0, 8, 4, 7));
    assert(!validateRgbaCopyBounds(2, 2, 15, 0, 8, 4, 8));
    assert(!validateRgbaCopyBounds(2, 2, 16, 1, 8, 4, 8));
    // Strided with leading offset and trailing padding
    const int pixelStride = 8;
    const int rowStride = 2 * pixelStride + 4;  // 20
    const int offset = 3;
    const int minCap = offset + rowStride + pixelStride + 4;  // 35
    assert(validateRgbaCopyBounds(2, 2, minCap, offset, rowStride, pixelStride, 8));
    assert(!validateRgbaCopyBounds(2, 2, minCap - 1, offset, rowStride, pixelStride, 8));
}

void testParity(int width, int height, int srcOffset, int rowStride, int pixelStride, int dstStride) {
    const int64_t required = static_cast<int64_t>(srcOffset) +
            static_cast<int64_t>(height - 1) * rowStride +
            static_cast<int64_t>(width - 1) * pixelStride + 4;
    std::vector<uint8_t> src(static_cast<size_t>(required + 17), 0xCD);
    std::vector<uint8_t> dst(static_cast<size_t>(height) * dstStride, 0xEE);

    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t off = static_cast<size_t>(srcOffset) +
                    static_cast<size_t>(y) * rowStride +
                    static_cast<size_t>(x) * pixelStride;
            src[off + 0] = static_cast<uint8_t>((x * 13 + y * 7) & 0xFF);   // R
            src[off + 1] = static_cast<uint8_t>((x * 5 + y * 29) & 0xFF);   // G
            src[off + 2] = static_cast<uint8_t>((x * 19 + y * 11) & 0xFF);  // B
            src[off + 3] = static_cast<uint8_t>((x + y * 3) & 0xFF);        // A (incl. 0 and partial)
        }
    }

    assert(validateRgbaCopyBounds(width, height, static_cast<int64_t>(src.size()),
            srcOffset, rowStride, pixelStride, dstStride));
    copyRgbaRowsToRgba(src.data() + srcOffset, width, height, rowStride, pixelStride, dst.data(), dstStride);

    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t sOff = static_cast<size_t>(srcOffset) +
                    static_cast<size_t>(y) * rowStride +
                    static_cast<size_t>(x) * pixelStride;
            const size_t dOff = static_cast<size_t>(y) * dstStride + static_cast<size_t>(x) * 4;
            assert(dst[dOff + 0] == src[sOff + 0]);
            assert(dst[dOff + 1] == src[sOff + 1]);
            assert(dst[dOff + 2] == src[sOff + 2]);
            assert(dst[dOff + 3] == src[sOff + 3]);
        }
        // Verify destination padding bytes untouched
        for (int p = width * 4; p < dstStride; ++p) {
            assert(dst[static_cast<size_t>(y) * dstStride + p] == 0xEE);
        }
    }
}

void benchmarkFrame(const char* label, int width, int height, int rowStride, int pixelStride) {
    const int dstStride = width * 4;
    std::vector<uint8_t> src(static_cast<size_t>(height) * rowStride, 0x42);
    std::vector<uint8_t> dst(static_cast<size_t>(height) * dstStride, 0);
    std::vector<uint32_t> rowBuf(static_cast<size_t>(width));

    constexpr int kIters = 20;

    // Baseline simulation: per-row big-endian read + RGBA->ARGB swizzle + row copy
    auto t0 = std::chrono::steady_clock::now();
    volatile uint32_t sink = 0;
    for (int iter = 0; iter < kIters; ++iter) {
        for (int y = 0; y < height; ++y) {
            const uint8_t* srcRow = src.data() + static_cast<size_t>(y) * rowStride;
            for (int x = 0; x < width; ++x) {
                const uint8_t* p = srcRow + static_cast<size_t>(x) * pixelStride;
                rowBuf[x] = rgbaToArgb(p[0], p[1], p[2], p[3]);
            }
            std::memcpy(dst.data() + static_cast<size_t>(y) * dstStride, rowBuf.data(),
                    static_cast<size_t>(width) * 4);
        }
        sink = sink ^ rowBuf[width - 1];
    }
    const double baselineMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count() / kIters;

    // Native strided copy kernel
    t0 = std::chrono::steady_clock::now();
    for (int iter = 0; iter < kIters; ++iter) {
        copyRgbaRowsToRgba(src.data(), width, height, rowStride, pixelStride, dst.data(), dstStride);
        sink = sink ^ dst[dstStride - 1];
    }
    const double nativeMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count() / kIters;

    std::printf("%s (%dx%d rowStride=%d pixelStride=%d): swizzle+rowCopy=%.3f ms, nativeCopy=%.3f ms (%.2fx)\n",
            label, width, height, rowStride, pixelStride, baselineMs, nativeMs,
            nativeMs > 0.0 ? baselineMs / nativeMs : 0.0);
}

}  // namespace

int main() {
    testBoundsValidation();
    // Packed
    testParity(1, 1, 0, 4, 4, 4);
    testParity(17, 13, 0, 17 * 4, 4, 17 * 4);
    // Padded rows, pixelStride == 4, non-zero offset and padded dstStride
    testParity(17, 13, 3, 17 * 4 + 28, 4, 17 * 4 + 16);
    // Arbitrary pixelStride == 8 with unaligned rowStride and non-zero offset
    testParity(17, 13, 5, 17 * 8 + 3, 8, 17 * 4 + 12);
    // Odd width with pixelStride == 5
    testParity(7, 5, 2, 7 * 5 + 9, 5, 7 * 4);

    std::puts("frame_copy_kernel_tests: all parity & bounds assertions passed");

    benchmarkFrame("1080x2400 packed", 1080, 2400, 1080 * 4, 4);
    benchmarkFrame("1080x2400 padded+128B", 1080, 2400, 1080 * 4 + 128, 4);
    benchmarkFrame("1080x2400 pixelStride=8", 1080, 2400, 1080 * 8 + 64, 8);
    benchmarkFrame("720x1600 padded+64B", 720, 1600, 720 * 4 + 64, 4);
    return 0;
}
