#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <list>
#include <unordered_map>

namespace smartautoclicker::ocr_opt {

struct RoiDigest {
    uint64_t hash = 0;
    uint8_t maxChannelSpread = 255;
    bool isFlat() const { return maxChannelSpread < 4; }
};

/**
 * Computes an exact 64-bit FNV-1a-style digest across all pixels in an RGBA or RGB ROI,
 * while simultaneously tracking the maximum per-channel (max - min) spread.
 *
 * When maxChannelSpread < 4, the ROI is nearly constant across every channel and cannot
 * contain readable glyphs (conservative threshold; well below typical OCR contrast).
 */
inline RoiDigest computeRoiDigest(
        const uint8_t* data,
        size_t rowStepBytes,
        int width,
        int height,
        int channels
) {
    RoiDigest out;
    if (data == nullptr || width <= 0 || height <= 0 || (channels != 3 && channels != 4)) {
        out.maxChannelSpread = 0;
        return out;
    }

    constexpr uint64_t kFnvOffset = 14695981039346656037ULL;
    constexpr uint64_t kFnvPrime = 1099511628211ULL;
    uint64_t h = kFnvOffset;
    h ^= static_cast<uint64_t>(width); h *= kFnvPrime;
    h ^= static_cast<uint64_t>(height); h *= kFnvPrime;
    h ^= static_cast<uint64_t>(channels); h *= kFnvPrime;

    uint8_t minC[3] = {255, 255, 255};
    uint8_t maxC[3] = {0, 0, 0};

    const size_t rowBytes = static_cast<size_t>(width) * static_cast<size_t>(channels);
    for (int y = 0; y < height; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * rowStepBytes;
        for (int x = 0; x < width; ++x) {
            const uint8_t* px = row + static_cast<size_t>(x) * static_cast<size_t>(channels);
            const uint8_t r = px[0];
            const uint8_t g = px[1];
            const uint8_t b = px[2];
            if (r < minC[0]) minC[0] = r;
            if (r > maxC[0]) maxC[0] = r;
            if (g < minC[1]) minC[1] = g;
            if (g > maxC[1]) maxC[1] = g;
            if (b < minC[2]) minC[2] = b;
            if (b > maxC[2]) maxC[2] = b;
        }
        // Fast 8-byte word mixing for the row digest.
        size_t i = 0;
        for (; i + 8 <= rowBytes; i += 8) {
            uint64_t word = 0;
            __builtin_memcpy(&word, row + i, sizeof(word));
            h ^= word;
            h *= kFnvPrime;
        }
        for (; i < rowBytes; ++i) {
            h ^= row[i];
            h *= kFnvPrime;
        }
    }

    const int s0 = static_cast<int>(maxC[0]) - static_cast<int>(minC[0]);
    const int s1 = static_cast<int>(maxC[1]) - static_cast<int>(minC[1]);
    const int s2 = static_cast<int>(maxC[2]) - static_cast<int>(minC[2]);
    out.hash = h;
    out.maxChannelSpread = static_cast<uint8_t>(std::max({s0, s1, s2}));
    return out;
}

template <typename Key, typename Value>
class BoundedLruCache {
public:
    explicit BoundedLruCache(size_t maxEntries) : maxEntries_(maxEntries) {}

    const Value* get(const Key& key) {
        auto it = map_.find(key);
        if (it == map_.end()) return nullptr;
        entries_.splice(entries_.begin(), entries_, it->second);
        return &it->second->second;
    }

    void put(const Key& key, Value value) {
        if (maxEntries_ == 0) return;
        auto it = map_.find(key);
        if (it != map_.end()) {
            it->second->second = std::move(value);
            entries_.splice(entries_.begin(), entries_, it->second);
            return;
        }
        while (entries_.size() >= maxEntries_) {
            map_.erase(entries_.back().first);
            entries_.pop_back();
        }
        entries_.emplace_front(key, std::move(value));
        map_[entries_.front().first] = entries_.begin();
    }

    void clear() {
        map_.clear();
        entries_.clear();
    }

    size_t size() const { return entries_.size(); }

private:
    size_t maxEntries_;
    std::list<std::pair<Key, Value>> entries_;
    std::unordered_map<Key, typename std::list<std::pair<Key, Value>>::iterator> map_;
};

}  // namespace smartautoclicker::ocr_opt
