#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <list>
#include <string>
#include <vector>

namespace smartautoclicker::exp {

struct RoiSignature {
    uint64_t hash = 0;
    uint8_t maxChannelSpread = 0;
};

/**
 * Exact full-ROI 64-bit RGB hash + conservative per-channel min/max spread in one pass.
 * Never uses sparse sampling, so 1px strokes, small digits, and single-pixel edits are
 * always detected.
 */
inline RoiSignature computeRoiSignatureRgba(
        const uint8_t* data,
        int width,
        int height,
        size_t rowStride
) {
    uint64_t h = 0x9e3779b97f4a7c15ULL ^
                 (static_cast<uint64_t>(width) << 32) ^
                 static_cast<uint64_t>(height);
    uint8_t rMin = 255, rMax = 0;
    uint8_t gMin = 255, gMax = 0;
    uint8_t bMin = 255, bMax = 0;

    for (int y = 0; y < height; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * rowStride;
        for (int x = 0; x < width; ++x) {
            const uint8_t r = row[x * 4 + 0];
            const uint8_t g = row[x * 4 + 1];
            const uint8_t b = row[x * 4 + 2];
            rMin = std::min(rMin, r);
            rMax = std::max(rMax, r);
            gMin = std::min(gMin, g);
            gMax = std::max(gMax, g);
            bMin = std::min(bMin, b);
            bMax = std::max(bMax, b);
            const uint64_t v = (static_cast<uint64_t>(r) << 16) |
                               (static_cast<uint64_t>(g) << 8) |
                               b;
            h ^= v + 0x9e3779b97f4a7c15ULL + (h << 6) + (h >> 2);
        }
    }
    const int spread = std::max({
        static_cast<int>(rMax) - static_cast<int>(rMin),
        static_cast<int>(gMax) - static_cast<int>(gMin),
        static_cast<int>(bMax) - static_cast<int>(bMin),
    });
    return {h, static_cast<uint8_t>(spread)};
}

struct OcrRoiCacheKey {
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
    std::string modelId;
    uint64_t contentHash = 0;

    bool operator==(const OcrRoiCacheKey& other) const {
        return x == other.x && y == other.y &&
               width == other.width && height == other.height &&
               contentHash == other.contentHash &&
               modelId == other.modelId;
    }
};

template <typename Value>
class BoundedOcrRoiCache {
public:
    explicit BoundedOcrRoiCache(size_t maxEntries = 32) : maxEntries_(maxEntries) {}

    const Value* get(const OcrRoiCacheKey& key) {
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->first == key) {
                entries_.splice(entries_.begin(), entries_, it);
                return &it->second;
            }
        }
        return nullptr;
    }

    void put(OcrRoiCacheKey key, Value value) {
        if (maxEntries_ == 0) return;
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->first == key) {
                it->second = std::move(value);
                entries_.splice(entries_.begin(), entries_, it);
                return;
            }
        }
        if (entries_.size() >= maxEntries_) {
            entries_.pop_back();
        }
        entries_.emplace_front(std::move(key), std::move(value));
    }

    size_t size() const { return entries_.size(); }
    void clear() { entries_.clear(); }

private:
    size_t maxEntries_;
    std::list<std::pair<OcrRoiCacheKey, Value>> entries_;
};

}  // namespace smartautoclicker::exp
