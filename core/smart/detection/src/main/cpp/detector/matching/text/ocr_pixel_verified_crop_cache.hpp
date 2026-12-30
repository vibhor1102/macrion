#ifndef MACRION_OCR_PIXEL_VERIFIED_CROP_CACHE_HPP
#define MACRION_OCR_PIXEL_VERIFIED_CROP_CACHE_HPP

#include <cstdint>
#include <cstring>
#include <list>
#include <string>
#include <unordered_map>
#include <vector>

namespace smartautoclicker {

    /**
     * Exact, byte-budgeted per-line OCR crop cache.
     *
     * Keyed by (modelId, width, height, channels, FNV-1a digest), with MANDATORY
     * bytewise pixel verification on every cache hit to guarantee 0% hash-collision risk.
     * Enables unchanged text lines inside an otherwise dirty ROI to skip SVTR recognition.
     */
    class OcrPixelVerifiedCropCache {
    public:
        static constexpr size_t kDefaultMaxEntries = 128;
        static constexpr size_t kDefaultMaxTotalBytes = 4ULL * 1024ULL * 1024ULL;
        static constexpr size_t kDefaultMaxSingleCropBytes = 256ULL * 1024ULL;

        struct CachedLine {
            std::string text;
            float confidence = 0.0f;
            bool valid = false;
        };

        OcrPixelVerifiedCropCache(
                size_t maxEntries = kDefaultMaxEntries,
                size_t maxTotalBytes = kDefaultMaxTotalBytes,
                size_t maxSingleCropBytes = kDefaultMaxSingleCropBytes)
                : maxEntries_(maxEntries),
                  maxTotalBytes_(maxTotalBytes),
                  maxSingleCropBytes_(maxSingleCropBytes) {}

        void clear() {
            lru_.clear();
            index_.clear();
            totalBytes_ = 0;
        }

        [[nodiscard]] size_t size() const { return lru_.size(); }
        [[nodiscard]] size_t totalBytes() const { return totalBytes_; }

        [[nodiscard]] bool canCache(int width, int height, int channels, size_t strideBytes) const {
            if (width <= 0 || height <= 0 || channels <= 0 ||
                maxEntries_ == 0 || maxTotalBytes_ == 0 || maxSingleCropBytes_ == 0) {
                return false;
            }
            if (static_cast<size_t>(width) > maxSingleCropBytes_ / static_cast<size_t>(channels)) {
                return false;
            }
            const size_t rowBytes = static_cast<size_t>(width) * static_cast<size_t>(channels);
            if (strideBytes < rowBytes || rowBytes == 0 ||
                static_cast<size_t>(height) > maxSingleCropBytes_ / rowBytes) {
                return false;
            }
            return (rowBytes * static_cast<size_t>(height)) <= maxTotalBytes_;
        }

        static uint64_t computeDigest(
                const std::string& modelId,
                const uint8_t* data,
                int width,
                int height,
                int channels,
                size_t strideBytes
        ) {
            uint64_t h = 1469598103934665603ULL;
            auto mixByte = [&h](uint8_t b) {
                h ^= b;
                h *= 1099511628211ULL;
            };
            for (unsigned char c : modelId) mixByte(c);
            auto mixInt = [&mixByte](int v) {
                const uint32_t u = static_cast<uint32_t>(v);
                mixByte(static_cast<uint8_t>(u & 0xFF));
                mixByte(static_cast<uint8_t>((u >> 8) & 0xFF));
                mixByte(static_cast<uint8_t>((u >> 16) & 0xFF));
                mixByte(static_cast<uint8_t>((u >> 24) & 0xFF));
            };
            mixInt(width);
            mixInt(height);
            mixInt(channels);
            if (!data || width <= 0 || height <= 0 || channels <= 0) return h;
            if (static_cast<size_t>(width) > (static_cast<size_t>(-1) / static_cast<size_t>(channels))) return h;
            const size_t rowBytes = static_cast<size_t>(width) * static_cast<size_t>(channels);
            if (strideBytes < rowBytes) return h;
            for (int y = 0; y < height; ++y) {
                const uint8_t* row = data + static_cast<size_t>(y) * strideBytes;
                for (size_t i = 0; i < rowBytes; ++i) {
                    mixByte(row[i]);
                }
            }
            return h;
        }

        [[nodiscard]] CachedLine get(
                const std::string& modelId,
                const uint8_t* data,
                int width,
                int height,
                int channels,
                size_t strideBytes,
                uint64_t digest
        ) {
            if (!data || width <= 0 || height <= 0 || channels <= 0 || maxSingleCropBytes_ == 0) return {};
            const auto it = index_.find(digest);
            if (it == index_.end()) return {};

            if (static_cast<size_t>(width) > maxSingleCropBytes_ / static_cast<size_t>(channels)) return {};
            const size_t rowBytes = static_cast<size_t>(width) * static_cast<size_t>(channels);
            if (strideBytes < rowBytes || rowBytes == 0 || static_cast<size_t>(height) > maxSingleCropBytes_ / rowBytes) return {};
            const size_t expectedBytes = rowBytes * static_cast<size_t>(height);

            Entry& entry = *it->second;
            if (entry.modelId != modelId ||
                entry.width != width ||
                entry.height != height ||
                entry.channels != channels ||
                entry.packedPixels.size() != expectedBytes) {
                return {};
            }

            // Mandatory row-by-row bytewise comparison (0% hash collision risk).
            for (int y = 0; y < height; ++y) {
                const uint8_t* srcRow = data + static_cast<size_t>(y) * strideBytes;
                const uint8_t* cachedRow = entry.packedPixels.data() + static_cast<size_t>(y) * rowBytes;
                if (std::memcmp(srcRow, cachedRow, rowBytes) != 0) {
                    return {};
                }
            }

            // Promote to MRU.
            lru_.splice(lru_.begin(), lru_, it->second);
            return {entry.text, entry.confidence, true};
        }

        bool put(
                const std::string& modelId,
                const uint8_t* data,
                int width,
                int height,
                int channels,
                size_t strideBytes,
                uint64_t digest,
                const std::string& text,
                float confidence
        ) {
            if (!data || width <= 0 || height <= 0 || channels <= 0 ||
                maxEntries_ == 0 || maxTotalBytes_ == 0 || maxSingleCropBytes_ == 0) {
                return false;
            }
            if (static_cast<size_t>(width) > maxSingleCropBytes_ / static_cast<size_t>(channels)) {
                return false;
            }
            const size_t rowBytes = static_cast<size_t>(width) * static_cast<size_t>(channels);
            if (strideBytes < rowBytes || rowBytes == 0 || static_cast<size_t>(height) > maxSingleCropBytes_ / rowBytes) {
                return false;
            }
            const size_t pixelBytes = rowBytes * static_cast<size_t>(height);
            if (pixelBytes > maxTotalBytes_) return false;

            // Remove existing entry for same digest.
            const auto existing = index_.find(digest);
            if (existing != index_.end()) {
                totalBytes_ -= existing->second->packedPixels.size();
                lru_.erase(existing->second);
                index_.erase(existing);
            }

            while (!lru_.empty() &&
                   (lru_.size() >= maxEntries_ || totalBytes_ > maxTotalBytes_ - pixelBytes)) {
                auto& back = lru_.back();
                totalBytes_ -= back.packedPixels.size();
                index_.erase(back.digest);
                lru_.pop_back();
            }

            Entry entry{};
            entry.digest = digest;
            entry.modelId = modelId;
            entry.width = width;
            entry.height = height;
            entry.channels = channels;
            entry.text = text;
            entry.confidence = confidence;
            entry.packedPixels.resize(pixelBytes);
            for (int y = 0; y < height; ++y) {
                const uint8_t* srcRow = data + static_cast<size_t>(y) * strideBytes;
                std::memcpy(entry.packedPixels.data() + static_cast<size_t>(y) * rowBytes, srcRow, rowBytes);
            }

            totalBytes_ += pixelBytes;
            lru_.push_front(std::move(entry));
            index_[digest] = lru_.begin();
            return true;
        }

    private:
        struct Entry {
            uint64_t digest = 0;
            std::string modelId;
            int width = 0;
            int height = 0;
            int channels = 0;
            std::string text;
            float confidence = 0.0f;
            std::vector<uint8_t> packedPixels;
        };

        size_t maxEntries_;
        size_t maxTotalBytes_;
        size_t maxSingleCropBytes_;
        size_t totalBytes_ = 0;
        std::list<Entry> lru_;
        std::unordered_map<uint64_t, std::list<Entry>::iterator> index_;
    };

} // namespace smartautoclicker

#endif // MACRION_OCR_PIXEL_VERIFIED_CROP_CACHE_HPP
