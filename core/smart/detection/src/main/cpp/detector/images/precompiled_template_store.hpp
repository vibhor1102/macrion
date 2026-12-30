#ifndef MACRION_PRECOMPILED_TEMPLATE_STORE_HPP
#define MACRION_PRECOMPILED_TEMPLATE_STORE_HPP

#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>

#include "condition_image.hpp"

namespace smartautoclicker {

    /**
     * Content-addressed, bounded, evictable disk store for exact precompiled
     * [PreparedConditionData] blobs (.mtpl).
     *
     * Format guarantees:
     * - Fixed 128-byte little-endian header with magic, format version, flags,
     *   algorithm version, OpenCV version code, target & decoded dimensions,
     *   exact payload sizes, IEEE CRC32 over header+payload, exact IEEE-754
     *   HSV mean doubles, and full 32-byte source PNG SHA-256 digest.
     * - Non-flat templates persist only 1-channel gray pixels + scalar HSV mean.
     * - Flat templates additionally persist the 4-channel RGBA pixels needed by TM_SQDIFF.
     * - Loads use direct read-only mmap with zero heap pixel copy; munmap occurs
     *   automatically when the last PreparedConditionData / ConditionImage drops
     *   its shared_ptr backing handle.
     * - Publishes use temp file + fsync + atomic rename, never altering originals.
     */
    class PrecompiledTemplateStore {
    public:
        static constexpr uint32_t kMagic = 0x4C50544Du; // "MTPL" little-endian
        static constexpr uint16_t kFormatVersion = 1;
        static constexpr uint16_t kFlagFlatTemplate = 0x0001u;
        static constexpr uint32_t kAlgoVersion = 1u;
        static constexpr size_t kHeaderSize = 128;
        static constexpr size_t kSha256Size = 32;
        static constexpr int kMaxTargetDimension = 8192;
        static constexpr size_t kDefaultMaxDiskBytes = 32u * 1024u * 1024u;
        static constexpr size_t kDefaultMaxEntryBytes = 8u * 1024u * 1024u;

        enum class LoadStatus {
            kHit,
            kDisabled,
            kMiss,
            kCorruptOrInvalid,
            kStaleVersionOrAlgo,
            kDigestMismatch,
            kDimensionMismatch,
            kIoError,
        };

        struct LoadResult {
            LoadStatus status = LoadStatus::kMiss;
            PreparedConditionData data;
        };

        static uint32_t currentOpenCvVersionCode();

        void configure(
                const std::string& cacheDir,
                size_t maxDiskBytes = kDefaultMaxDiskBytes,
                size_t maxEntryBytes = kDefaultMaxEntryBytes);

        void disable();

        [[nodiscard]] bool isEnabled() const { return enabled_; }
        [[nodiscard]] const std::string& cacheDir() const { return cacheDir_; }
        [[nodiscard]] size_t maxDiskBytes() const { return maxDiskBytes_; }
        [[nodiscard]] size_t maxEntryBytes() const { return maxEntryBytes_; }

        [[nodiscard]] std::string entryPathFor(
                const std::array<uint8_t, kSha256Size>& sourceSha256,
                int targetWidth,
                int targetHeight) const;

        [[nodiscard]] LoadResult load(
                const std::array<uint8_t, kSha256Size>& sourceSha256,
                int targetWidth,
                int targetHeight) const;

        bool store(
                const std::array<uint8_t, kSha256Size>& sourceSha256,
                const PreparedConditionData& data) const;

        void clearAll() const;

        [[nodiscard]] size_t computeDiskUsageBytes() const;

        static bool parseHexSha256(
                const std::string& hex,
                std::array<uint8_t, kSha256Size>& outDigest);

        static std::string toHexSha256(const std::array<uint8_t, kSha256Size>& digest);

        static uint32_t crc32Update(uint32_t crc, const uint8_t* data, size_t len);

        static uint32_t computeEntryCrc32(const uint8_t* fileBytes, size_t fileSize);

    private:
        void sweepStaleTempFiles() const;
        void evictIfNeeded(const std::string& protectedPath) const;

        bool enabled_ = false;
        std::string cacheDir_;
        size_t maxDiskBytes_ = kDefaultMaxDiskBytes;
        size_t maxEntryBytes_ = kDefaultMaxEntryBytes;
    };

} // namespace smartautoclicker

#endif // MACRION_PRECOMPILED_TEMPLATE_STORE_HPP
