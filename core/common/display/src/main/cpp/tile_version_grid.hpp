#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace macrion::display::exp {

/**
 * Exact, zero-hash, row-major compare-and-copy 64x64 tile-version grid.
 *
 * Uses a single 64-bit dirty bitmask register per tile row (supports up to 64
 * tile columns = 4096 px width) so both src and dst stream strictly sequentially
 * for hardware prefetching while maintaining 1-bit exactness and 0.0% collision risk.
 */
struct TileVersionGrid {
    static constexpr int kTileSize = 64;
    static constexpr int kBytesPerPixel = 4;

    int width = 0;
    int height = 0;
    int gridW = 0;
    int gridH = 0;
    uint64_t frameMaxVersion = 0;
    std::vector<uint64_t> rowMaxVersion;
    std::vector<uint64_t> tileVersion;

    void reset(int w, int h) {
        width = w;
        height = h;
        gridW = (w + kTileSize - 1) / kTileSize;
        gridH = (h + kTileSize - 1) / kTileSize;
        frameMaxVersion = 0;
        rowMaxVersion.assign(static_cast<size_t>(gridH), 0);
        tileVersion.assign(static_cast<size_t>(gridW) * static_cast<size_t>(gridH), 0);
    }

    size_t metadataBytes() const {
        return sizeof(uint64_t) +
               rowMaxVersion.size() * sizeof(uint64_t) +
               tileVersion.size() * sizeof(uint64_t);
    }

    /**
     * Compares src RGBA bytes against dst RGBA bytes row-major, writes only
     * changed tile spans to dst, and bumps monotonic version epochs.
     */
    int copyAndUpdateRowMajor(
            const uint8_t* src,
            int srcStride,
            uint8_t* dst,
            int dstStride,
            uint64_t frameGen
    ) {
        int dirtyTiles = 0;
        for (int ty = 0; ty < gridH; ++ty) {
            const int y0 = ty * kTileSize;
            const int y1 = std::min(y0 + kTileSize, height);
            uint64_t rowDirtyMask = 0;

            for (int y = y0; y < y1; ++y) {
                const uint8_t* sRow = src + static_cast<size_t>(y) * srcStride;
                uint8_t* dRow = dst + static_cast<size_t>(y) * dstStride;
                for (int tx = 0; tx < gridW; ++tx) {
                    const int x0 = tx * kTileSize;
                    const int spanPx = std::min(kTileSize, width - x0);
                    const size_t byteOff = static_cast<size_t>(x0) * kBytesPerPixel;
                    const size_t spanBytes = static_cast<size_t>(spanPx) * kBytesPerPixel;
                    if (std::memcmp(sRow + byteOff, dRow + byteOff, spanBytes) != 0) {
                        std::memcpy(dRow + byteOff, sRow + byteOff, spanBytes);
                        rowDirtyMask |= (uint64_t{1} << tx);
                    }
                }
            }

            if (rowDirtyMask != 0) {
                rowMaxVersion[static_cast<size_t>(ty)] = frameGen;
                frameMaxVersion = frameGen;
                uint64_t mask = rowDirtyMask;
                while (mask != 0) {
                    const int tx = __builtin_ctzll(mask);
                    tileVersion[static_cast<size_t>(ty) * gridW + tx] = frameGen;
                    ++dirtyTiles;
                    mask &= mask - 1;
                }
            }
        }
        return dirtyTiles;
    }

    /**
     * Exact across arbitrary skipped-frame gaps (AND/OR short-circuit, cooldown, computeRate).
     */
    bool isRoiCleanSince(int x, int y, int w, int h, uint64_t cachedGen) const {
        if (w <= 0 || h <= 0) return true;
        if (frameMaxVersion <= cachedGen) return true;
        const int ty0 = std::max(0, y / kTileSize);
        const int ty1 = std::min(gridH - 1, (y + h - 1) / kTileSize);
        const int tx0 = std::max(0, x / kTileSize);
        const int tx1 = std::min(gridW - 1, (x + w - 1) / kTileSize);
        for (int ty = ty0; ty <= ty1; ++ty) {
            if (rowMaxVersion[static_cast<size_t>(ty)] <= cachedGen) continue;
            const size_t rowBase = static_cast<size_t>(ty) * gridW;
            for (int tx = tx0; tx <= tx1; ++tx) {
                if (tileVersion[rowBase + tx] > cachedGen) return false;
            }
        }
        return true;
    }
};

}  // namespace macrion::display::exp
