/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

namespace macrion::display {

constexpr int kBytesPerPixel = 4;

/**
 * Validates bounds and strides for copying an RGBA_8888 plane into a tightly packed or
 * row-strided destination RGBA_8888 bitmap buffer.
 */
inline bool validateRgbaCopyBounds(
        int width,
        int height,
        int64_t srcCapacityBytes,
        int64_t srcOffsetBytes,
        int rowStrideBytes,
        int pixelStrideBytes,
        int dstStrideBytes
) {
    if (width <= 0 || height <= 0) return false;
    if (srcOffsetBytes < 0 || pixelStrideBytes < kBytesPerPixel) return false;

    const int64_t minRowBytes = static_cast<int64_t>(width - 1) * pixelStrideBytes + kBytesPerPixel;
    const int64_t packedRowBytes = static_cast<int64_t>(width) * kBytesPerPixel;
    if (rowStrideBytes < minRowBytes || dstStrideBytes < packedRowBytes) return false;

    const int64_t requiredBytes = static_cast<int64_t>(height - 1) * rowStrideBytes + minRowBytes;
    if (requiredBytes < 0 || srcOffsetBytes > srcCapacityBytes - requiredBytes) return false;
    return true;
}

/**
 * Copies RGBA_8888 pixel bytes directly from [src] to [dst] preserving exact byte order,
 * alpha channel, and premultiplication state without allocating or swizzling.
 *
 * Caller must validate bounds via [validateRgbaCopyBounds] first.
 */
inline void copyRgbaRowsToRgba(
        const uint8_t* src,
        int width,
        int height,
        int rowStrideBytes,
        int pixelStrideBytes,
        uint8_t* dst,
        int dstStrideBytes
) {
    const size_t rowBytes = static_cast<size_t>(width) * kBytesPerPixel;

    if (pixelStrideBytes == kBytesPerPixel &&
            rowStrideBytes == static_cast<int>(rowBytes) &&
            dstStrideBytes == static_cast<int>(rowBytes)) {
        std::memcpy(dst, src, rowBytes * static_cast<size_t>(height));
        return;
    }

    if (pixelStrideBytes == kBytesPerPixel) {
        for (int y = 0; y < height; ++y) {
            std::memcpy(
                    dst + static_cast<size_t>(y) * dstStrideBytes,
                    src + static_cast<size_t>(y) * rowStrideBytes,
                    rowBytes);
        }
        return;
    }

    for (int y = 0; y < height; ++y) {
        const uint8_t* srcRow = src + static_cast<size_t>(y) * rowStrideBytes;
        uint8_t* dstRow = dst + static_cast<size_t>(y) * dstStrideBytes;
        for (int x = 0; x < width; ++x) {
            std::memcpy(
                    dstRow + static_cast<size_t>(x) * kBytesPerPixel,
                    srcRow + static_cast<size_t>(x) * pixelStrideBytes,
                    kBytesPerPixel);
        }
    }
}

}  // namespace macrion::display
