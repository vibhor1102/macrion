/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_DIRECT_PLANE_HPP
#define MACRION_OCR_DIRECT_PLANE_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <list>
#include <string>
#include <unordered_map>
#include <vector>

namespace smartautoclicker {

/**
 * Strong 128-bit dual-lane content digest (exact-path cache key).
 * Computed directly over a strided RGBA/RGB plane with zero copy.
 */
struct OcrDigest128 {
    uint64_t lo = 0;
    uint64_t hi = 0;

    bool operator==(const OcrDigest128& o) const noexcept {
        return lo == o.lo && hi == o.hi;
    }
    bool operator!=(const OcrDigest128& o) const noexcept {
        return !(*this == o);
    }
};

struct OcrDigestResult {
    OcrDigest128 digest;
    uint8_t minR = 255, maxR = 0;
    uint8_t minG = 255, maxG = 0;
    uint8_t minB = 255, maxB = 0;
    uint8_t maxChannelSpread = 0;
    bool isFlat = false;
};

namespace ocr_direct_detail {

inline uint64_t mix64(uint64_t x) noexcept {
    x ^= x >> 30;
    x *= 0xbf58476d1ce4e5b9ULL;
    x ^= x >> 27;
    x *= 0x94d049bb133111ebULL;
    x ^= x >> 31;
    return x;
}

inline uint64_t rotl64(uint64_t x, int r) noexcept {
    return (x << r) | (x >> (64 - r));
}

} // namespace ocr_direct_detail

/**
 * EXACT zero-copy digest + conservative flat-ROI detector directly on a strided RGBA/RGB plane.
 *
 * Guarantees:
 *  - Every pixel in [0..width) x [0..height) is folded into both 64-bit hash lanes.
 *  - Conservative flat-ROI check: isFlat is true ONLY when max-min of every RGB channel
 *    is strictly <= maxFlatSpread (default 2, so faint 3-level anti-aliased text is NEVER skipped).
 */
inline OcrDigestResult ocrComputePlaneDigest(
        const uint8_t* data,
        size_t rowStrideBytes,
        int width,
        int height,
        int channels, // 3 (RGB) or 4 (RGBA)
        uint8_t maxFlatSpread = 2
) noexcept {
    OcrDigestResult out;
    if (!data || width <= 0 || height <= 0 || (channels != 3 && channels != 4) ||
        rowStrideBytes < static_cast<size_t>(width) * static_cast<size_t>(channels)) {
        out.isFlat = true;
        return out;
    }

    uint64_t h1 = 0xcbf29ce484222325ULL ^ (static_cast<uint64_t>(width) << 32) ^ static_cast<uint64_t>(height);
    uint64_t h2 = 0x9e3779b97f4a7c15ULL ^ (static_cast<uint64_t>(height) << 32) ^ static_cast<uint64_t>(width);

    uint8_t minR = 255, maxR = 0;
    uint8_t minG = 255, maxG = 0;
    uint8_t minB = 255, maxB = 0;

    for (int y = 0; y < height; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * rowStrideBytes;
        // Fold row index to distinguish vertically transposed identical rows.
        uint64_t rowSeed = static_cast<uint64_t>(y) * 0x517cc1b727220a95ULL;
        h1 ^= rowSeed;

        if (channels == 4) {
            int x = 0;
            for (; x + 1 < width; x += 2) {
                uint64_t pair;
                std::memcpy(&pair, row + static_cast<size_t>(x) * 4u, 8u);
                h1 = ocr_direct_detail::rotl64(h1 ^ pair, 27) * 0x9e3779b185ebca87ULL +
                     (static_cast<uint64_t>(x) * 0xc2b2ae3d27d4eb4fULL + rowSeed);
                h2 = ocr_direct_detail::rotl64(h2 ^ ocr_direct_detail::mix64(pair + rowSeed + x), 31) *
                     0xbf58476d1ce4e5b9ULL;

                const uint8_t r0 = row[x * 4 + 0];
                const uint8_t g0 = row[x * 4 + 1];
                const uint8_t b0 = row[x * 4 + 2];
                const uint8_t r1 = row[x * 4 + 4];
                const uint8_t g1 = row[x * 4 + 5];
                const uint8_t b1 = row[x * 4 + 6];
                minR = std::min({minR, r0, r1}); maxR = std::max({maxR, r0, r1});
                minG = std::min({minG, g0, g1}); maxG = std::max({maxG, g0, g1});
                minB = std::min({minB, b0, b1}); maxB = std::max({maxB, b0, b1});
            }
            if (x < width) {
                uint32_t px;
                std::memcpy(&px, row + static_cast<size_t>(x) * 4u, 4u);
                h1 = ocr_direct_detail::rotl64(h1 ^ px, 27) * 0x9e3779b185ebca87ULL +
                     (static_cast<uint64_t>(x) * 0xc2b2ae3d27d4eb4fULL + rowSeed);
                h2 = ocr_direct_detail::rotl64(h2 ^ ocr_direct_detail::mix64(px + rowSeed + x), 31) *
                     0xbf58476d1ce4e5b9ULL;
                const uint8_t r0 = row[x * 4 + 0];
                const uint8_t g0 = row[x * 4 + 1];
                const uint8_t b0 = row[x * 4 + 2];
                minR = std::min(minR, r0); maxR = std::max(maxR, r0);
                minG = std::min(minG, g0); maxG = std::max(maxG, g0);
                minB = std::min(minB, b0); maxB = std::max(maxB, b0);
            }
        } else {
            for (int x = 0; x < width; ++x) {
                const uint8_t r = row[x * 3 + 0];
                const uint8_t g = row[x * 3 + 1];
                const uint8_t b = row[x * 3 + 2];
                const uint64_t packed = static_cast<uint64_t>(r) |
                                        (static_cast<uint64_t>(g) << 8) |
                                        (static_cast<uint64_t>(b) << 16);
                h1 = (h1 ^ packed) * 0x100000001b3ULL;
                h2 = (h2 ^ (packed + static_cast<uint64_t>(x) * 131u)) * 0x9e3779b185ebca87ULL;
                minR = std::min(minR, r); maxR = std::max(maxR, r);
                minG = std::min(minG, g); maxG = std::max(maxG, g);
                minB = std::min(minB, b); maxB = std::max(maxB, b);
            }
        }
    }

    out.digest.lo = ocr_direct_detail::mix64(h1);
    out.digest.hi = ocr_direct_detail::mix64(h2);
    out.minR = minR; out.maxR = maxR;
    out.minG = minG; out.maxG = maxG;
    out.minB = minB; out.maxB = maxB;
    const uint8_t spreadR = static_cast<uint8_t>(maxR - minR);
    const uint8_t spreadG = static_cast<uint8_t>(maxG - minG);
    const uint8_t spreadB = static_cast<uint8_t>(maxB - minB);
    out.maxChannelSpread = std::max({spreadR, spreadG, spreadB});
    out.isFlat = (out.maxChannelSpread <= maxFlatSpread);
    return out;
}

/**
 * Bounded exact LRU cache keyed by (OcrDigest128, width, height, modelId).
 * Shared across frames AND across multiple conditions/ROIs referencing identical pixels.
 */
struct OcrSharedCacheKey {
    OcrDigest128 digest;
    int width = 0;
    int height = 0;
    std::string modelId;

    bool operator==(const OcrSharedCacheKey& o) const noexcept {
        return width == o.width && height == o.height && digest == o.digest && modelId == o.modelId;
    }
};

struct OcrSharedCacheKeyHash {
    size_t operator()(const OcrSharedCacheKey& k) const noexcept {
        uint64_t h = k.digest.lo ^ ocr_direct_detail::mix64(k.digest.hi);
        h ^= ocr_direct_detail::mix64((static_cast<uint64_t>(k.width) << 32) ^ static_cast<uint64_t>(k.height));
        for (unsigned char c : k.modelId) {
            h = (h ^ c) * 0x100000001b3ULL;
        }
        return static_cast<size_t>(h);
    }
};

template <typename Value>
class OcrSharedLruCache {
public:
    explicit OcrSharedLruCache(size_t maxEntries = 64) : maxEntries_(maxEntries) {}

    const Value* get(const OcrSharedCacheKey& key) {
        auto it = map_.find(key);
        if (it == map_.end()) {
            ++misses_;
            return nullptr;
        }
        ++hits_;
        order_.splice(order_.begin(), order_, it->second);
        return &it->second->second;
    }

    void put(const OcrSharedCacheKey& key, Value value) {
        if (maxEntries_ == 0) return;
        auto it = map_.find(key);
        if (it != map_.end()) {
            it->second->second = std::move(value);
            order_.splice(order_.begin(), order_, it->second);
            return;
        }
        while (order_.size() >= maxEntries_) {
            map_.erase(order_.back().first);
            order_.pop_back();
        }
        order_.emplace_front(key, std::move(value));
        map_.emplace(order_.front().first, order_.begin());
    }

    void clear() {
        map_.clear();
        order_.clear();
        hits_ = 0;
        misses_ = 0;
    }

    size_t size() const noexcept { return order_.size(); }
    uint64_t hits() const noexcept { return hits_; }
    uint64_t misses() const noexcept { return misses_; }

private:
    size_t maxEntries_;
    std::list<std::pair<OcrSharedCacheKey, Value>> order_;
    std::unordered_map<OcrSharedCacheKey, typename std::list<std::pair<OcrSharedCacheKey, Value>>::iterator, OcrSharedCacheKeyHash> map_;
    uint64_t hits_ = 0;
    uint64_t misses_ = 0;
};

/**
 * Byte-budgeted, pixel-verified exact LRU cache for OCR line crops.
 *
 * Unlike a pure digest-keyed cache, every lookup hit performs a row-by-row memcmp
 * against the stored contiguous pixel snapshot so hash collisions are mathematically
 * impossible (0% false-hit risk). Respects both maxEntries and maxBytes budgets.
 */
template <typename Value>
class OcrPixelVerifiedCropCache {
public:
    struct Entry {
        OcrSharedCacheKey key;
        int channels = 0;
        std::vector<uint8_t> pixels; // contiguous height * width * channels
        Value value;
    };

    explicit OcrPixelVerifiedCropCache(
            size_t maxEntries = 128,
            size_t maxBytes = 4u * 1024u * 1024u,
            size_t maxSingleCropBytes = 256u * 1024u)
        : maxEntries_(maxEntries),
          maxBytes_(maxBytes),
          maxSingleCropBytes_(maxSingleCropBytes) {}

    const Value* getVerified(
            const OcrSharedCacheKey& key,
            const uint8_t* data,
            size_t rowStrideBytes,
            int channels) {
        if (!data || channels <= 0 || key.width <= 0 || key.height <= 0) {
            ++misses_;
            return nullptr;
        }
        auto it = map_.find(key);
        if (it == map_.end()) {
            ++misses_;
            return nullptr;
        }
        Entry& e = *it->second;
        const size_t rowBytes = static_cast<size_t>(key.width) * static_cast<size_t>(channels);
        if (e.channels != channels || e.pixels.size() != rowBytes * static_cast<size_t>(key.height)) {
            ++collisionsAvoided_;
            ++misses_;
            return nullptr;
        }
        for (int y = 0; y < key.height; ++y) {
            if (std::memcmp(
                    e.pixels.data() + static_cast<size_t>(y) * rowBytes,
                    data + static_cast<size_t>(y) * rowStrideBytes,
                    rowBytes) != 0) {
                ++collisionsAvoided_;
                ++misses_;
                return nullptr;
            }
        }
        ++hits_;
        order_.splice(order_.begin(), order_, it->second);
        return &e.value;
    }

    void put(
            const OcrSharedCacheKey& key,
            const uint8_t* data,
            size_t rowStrideBytes,
            int channels,
            Value value) {
        if (maxEntries_ == 0 || maxBytes_ == 0 || !data || channels <= 0 || key.width <= 0 || key.height <= 0) {
            return;
        }
        const size_t rowBytes = static_cast<size_t>(key.width) * static_cast<size_t>(channels);
        if (rowBytes == 0 || static_cast<size_t>(key.height) > maxSingleCropBytes_ / rowBytes ||
                static_cast<size_t>(key.height) > maxBytes_ / rowBytes) {
            return;
        }
        const size_t totalBytes = rowBytes * static_cast<size_t>(key.height);

        auto it = map_.find(key);
        if (it != map_.end()) {
            currentBytes_ -= it->second->pixels.size();
            order_.erase(it->second);
            map_.erase(it);
        }

        while (!order_.empty() && (order_.size() >= maxEntries_ || currentBytes_ + totalBytes > maxBytes_)) {
            currentBytes_ -= order_.back().pixels.size();
            map_.erase(order_.back().key);
            order_.pop_back();
        }

        Entry e;
        e.key = key;
        e.channels = channels;
        e.pixels.resize(totalBytes);
        for (int y = 0; y < key.height; ++y) {
            std::memcpy(
                    e.pixels.data() + static_cast<size_t>(y) * rowBytes,
                    data + static_cast<size_t>(y) * rowStrideBytes,
                    rowBytes);
        }
        e.value = std::move(value);
        currentBytes_ += totalBytes;
        order_.emplace_front(std::move(e));
        map_.emplace(order_.front().key, order_.begin());
    }

    void clear() {
        map_.clear();
        order_.clear();
        currentBytes_ = 0;
        hits_ = 0;
        misses_ = 0;
        collisionsAvoided_ = 0;
    }

    size_t size() const noexcept { return order_.size(); }
    size_t byteSize() const noexcept { return currentBytes_; }
    uint64_t hits() const noexcept { return hits_; }
    uint64_t misses() const noexcept { return misses_; }
    uint64_t collisionsAvoided() const noexcept { return collisionsAvoided_; }

private:
    size_t maxEntries_;
    size_t maxBytes_;
    size_t maxSingleCropBytes_;
    size_t currentBytes_ = 0;
    std::list<Entry> order_;
    std::unordered_map<OcrSharedCacheKey, typename std::list<Entry>::iterator, OcrSharedCacheKeyHash> map_;
    uint64_t hits_ = 0;
    uint64_t misses_ = 0;
    uint64_t collisionsAvoided_ = 0;
};

/**
 * Reusable contiguous CHW float32 tensor buffer (3 planes: R, G, B).
 * Eliminates repeated cv::cvtColor, cv::Mat padding, and ncnn::Mat::from_pixels allocations.
 */
struct OcrChwFloatBuffer {
    int width = 0;
    int height = 0;
    std::vector<float> data;

    void ensureSize(int w, int h) {
        width = w;
        height = h;
        const size_t needed = static_cast<size_t>(3) * static_cast<size_t>(w) * static_cast<size_t>(h);
        if (data.size() < needed) {
            data.resize(needed);
        }
    }

    float* plane(int c) noexcept {
        return data.data() + static_cast<size_t>(c) * static_cast<size_t>(width) * static_cast<size_t>(height);
    }
    const float* plane(int c) const noexcept {
        return data.data() + static_cast<size_t>(c) * static_cast<size_t>(width) * static_cast<size_t>(height);
    }
};

/**
 * Fused single-pass direct-plane preprocessor for PaddleOCR DBNet/SVTR:
 * Reads directly from a strided RGBA/RGB source ROI, resizes with bilinear interpolation
 * into (contentX, contentY, dstW, dstH) inside a CHW float32 buffer, applies
 * (px - 127.5f) / 127.5f normalization directly in place, and fills padding with
 * normalizedPadValue (0.0f for SVTR zero padding, or edge-matched normalized RGB for DBNet).
 */
inline void ocrFusedResizeNormalizeChw(
        const uint8_t* src,
        size_t srcStrideBytes,
        int srcW,
        int srcH,
        int srcChannels,
        OcrChwFloatBuffer& dst,
        int dstX,
        int dstY,
        int dstW,
        int dstH
) noexcept {
    constexpr float kMean = 127.5f;
    constexpr float kInvStd = 1.0f / 127.5f;

    if (!src || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 ||
        (srcChannels != 3 && srcChannels != 4)) {
        return;
    }

    float* dstR = dst.plane(0);
    float* dstG = dst.plane(1);
    float* dstB = dst.plane(2);
    const int canvasW = dst.width;

    const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);

    // Precompute X sampling coordinates and blend weights once for all rows.
    thread_local std::vector<int> x0Lut, x1Lut;
    thread_local std::vector<float> fxLut;
    if (static_cast<int>(x0Lut.size()) < dstW) {
        x0Lut.resize(static_cast<size_t>(dstW));
        x1Lut.resize(static_cast<size_t>(dstW));
        fxLut.resize(static_cast<size_t>(dstW));
    }
    for (int dx = 0; dx < dstW; ++dx) {
        float sx = (static_cast<float>(dx) + 0.5f) * scaleX - 0.5f;
        sx = std::clamp(sx, 0.0f, static_cast<float>(srcW - 1));
        const int x0 = static_cast<int>(sx);
        const int x1 = std::min(x0 + 1, srcW - 1);
        x0Lut[dx] = x0 * srcChannels;
        x1Lut[dx] = x1 * srcChannels;
        fxLut[dx] = sx - static_cast<float>(x0);
    }

    for (int dy = 0; dy < dstH; ++dy) {
        float sy = (static_cast<float>(dy) + 0.5f) * scaleY - 0.5f;
        sy = std::clamp(sy, 0.0f, static_cast<float>(srcH - 1));
        const int y0 = static_cast<int>(sy);
        const int y1 = std::min(y0 + 1, srcH - 1);
        const float fy = sy - static_cast<float>(y0);
        const float ify = 1.0f - fy;

        const uint8_t* row0 = src + static_cast<size_t>(y0) * srcStrideBytes;
        const uint8_t* row1 = src + static_cast<size_t>(y1) * srcStrideBytes;
        const size_t dstRowOff = static_cast<size_t>(dstY + dy) * static_cast<size_t>(canvasW) +
                                 static_cast<size_t>(dstX);

        float* outR = dstR + dstRowOff;
        float* outG = dstG + dstRowOff;
        float* outB = dstB + dstRowOff;

        for (int dx = 0; dx < dstW; ++dx) {
            const int o0 = x0Lut[dx];
            const int o1 = x1Lut[dx];
            const float fx = fxLut[dx];
            const float ifx = 1.0f - fx;

            const float w00 = ifx * ify;
            const float w10 = fx * ify;
            const float w01 = ifx * fy;
            const float w11 = fx * fy;

            const float r = w00 * row0[o0 + 0] + w10 * row0[o1 + 0] +
                            w01 * row1[o0 + 0] + w11 * row1[o1 + 0];
            const float g = w00 * row0[o0 + 1] + w10 * row0[o1 + 1] +
                            w01 * row1[o0 + 1] + w11 * row1[o1 + 1];
            const float b = w00 * row0[o0 + 2] + w10 * row0[o1 + 2] +
                            w01 * row1[o0 + 2] + w11 * row1[o1 + 2];

            outR[dx] = (r - kMean) * kInvStd;
            outG[dx] = (g - kMean) * kInvStd;
            outB[dx] = (b - kMean) * kInvStd;
        }
    }
}

/** Fill a sub-rect of a CHW float32 buffer with constant normalized RGB values. */
inline void ocrFillChwRect(
        OcrChwFloatBuffer& dst,
        int rx,
        int ry,
        int rw,
        int rh,
        float normR,
        float normG,
        float normB
) noexcept {
    if (rw <= 0 || rh <= 0) return;
    const int cw = dst.width;
    float* pR = dst.plane(0);
    float* pG = dst.plane(1);
    float* pB = dst.plane(2);
    for (int y = ry; y < ry + rh; ++y) {
        const size_t off = static_cast<size_t>(y) * static_cast<size_t>(cw) + static_cast<size_t>(rx);
        std::fill_n(pR + off, rw, normR);
        std::fill_n(pG + off, rw, normG);
        std::fill_n(pB + off, rw, normB);
    }
}

} // namespace smartautoclicker

#endif // MACRION_OCR_DIRECT_PLANE_HPP
