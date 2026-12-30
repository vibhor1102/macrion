#include "precompiled_template_store.hpp"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <dirent.h>
#include <fcntl.h>
#include <limits>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include <vector>

#include <opencv2/core/mat.hpp>
#include <opencv2/core/version.hpp>

using namespace smartautoclicker;

namespace {

    constexpr size_t kOffsetMagic = 0;
    constexpr size_t kOffsetFormatVersion = 4;
    constexpr size_t kOffsetFlags = 6;
    constexpr size_t kOffsetAlgoVersion = 8;
    constexpr size_t kOffsetCvVersionCode = 12;
    constexpr size_t kOffsetTargetWidth = 16;
    constexpr size_t kOffsetTargetHeight = 20;
    constexpr size_t kOffsetSourceWidth = 24;
    constexpr size_t kOffsetSourceHeight = 28;
    constexpr size_t kOffsetGrayByteCount = 32;
    constexpr size_t kOffsetColorByteCount = 36;
    constexpr size_t kOffsetCrc32 = 40;
    constexpr size_t kOffsetReserved0 = 44;
    constexpr size_t kOffsetHsvMean = 48;
    constexpr size_t kOffsetSha256 = 72;
    constexpr size_t kOffsetReservedTail = 104;

    constexpr char kFileExtension[] = ".mtpl";
    constexpr char kTempPrefix[] = ".tmp.";
    constexpr time_t kStaleTempAgeSeconds = 60;

    std::atomic<uint64_t> gTempCounter{1};

    template <typename T>
    inline T readLe(const uint8_t* base, size_t offset) {
        T value{};
        std::memcpy(&value, base + offset, sizeof(T));
        return value;
    }

    template <typename T>
    inline void writeLe(uint8_t* base, size_t offset, T value) {
        std::memcpy(base + offset, &value, sizeof(T));
    }

    uint32_t crc32TableEntry(uint32_t index) {
        uint32_t c = index;
        for (int k = 0; k < 8; ++k) {
            c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
        }
        return c;
    }

    const std::array<uint32_t, 256>& getCrc32Table() {
        static const std::array<uint32_t, 256> kTable = [] {
            std::array<uint32_t, 256> t{};
            for (uint32_t i = 0; i < 256; ++i) {
                t[i] = crc32TableEntry(i);
            }
            return t;
        }();
        return kTable;
    }

    struct MappedRegion {
        void* addr = nullptr;
        size_t length = 0;

        MappedRegion(void* a, size_t len) : addr(a), length(len) {}
        ~MappedRegion() {
            if (addr != nullptr && addr != MAP_FAILED && length > 0) {
                munmap(addr, length);
            }
        }

        MappedRegion(const MappedRegion&) = delete;
        MappedRegion& operator=(const MappedRegion&) = delete;
    };

    bool writeAll(int fd, const uint8_t* data, size_t length) {
        size_t written = 0;
        while (written < length) {
            const ssize_t n = ::write(fd, data + written, length - written);
            if (n < 0) {
                if (errno == EINTR) continue;
                return false;
            }
            if (n == 0) return false;
            written += static_cast<size_t>(n);
        }
        return true;
    }

    bool writeMatRows(int fd, const cv::Mat& mat) {
        if (mat.isContinuous()) {
            const size_t total = mat.total() * mat.elemSize();
            return writeAll(fd, mat.data, total);
        }
        const size_t rowBytes = static_cast<size_t>(mat.cols) * mat.elemSize();
        for (int r = 0; r < mat.rows; ++r) {
            if (!writeAll(fd, mat.ptr<uint8_t>(r), rowBytes)) {
                return false;
            }
        }
        return true;
    }

    bool ensureDirectoryExists(const std::string& dir) {
        if (dir.empty()) return false;
        std::string current;
        current.reserve(dir.size());
        for (size_t i = 0; i < dir.size(); ++i) {
            const char ch = dir[i];
            current.push_back(ch);
            if (ch == '/' && current.size() > 1) {
                if (::mkdir(current.c_str(), 0700) != 0 && errno != EEXIST) {
                    return false;
                }
            }
        }
        if (::mkdir(dir.c_str(), 0700) != 0 && errno != EEXIST) {
            return false;
        }
        struct stat st{};
        return ::lstat(dir.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
    }

    bool endsWith(const std::string& str, const char* suffix) {
        const size_t suffixLen = std::strlen(suffix);
        return str.size() >= suffixLen &&
               str.compare(str.size() - suffixLen, suffixLen, suffix) == 0;
    }

    bool startsWith(const std::string& str, const char* prefix) {
        const size_t prefixLen = std::strlen(prefix);
        return str.size() >= prefixLen &&
               str.compare(0, prefixLen, prefix) == 0;
    }

    int hexValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
        return -1;
    }

} // namespace

uint32_t PrecompiledTemplateStore::currentOpenCvVersionCode() {
    return (static_cast<uint32_t>(CV_VERSION_MAJOR) << 16) |
           (static_cast<uint32_t>(CV_VERSION_MINOR) << 8) |
           static_cast<uint32_t>(CV_VERSION_REVISION);
}

void PrecompiledTemplateStore::configure(
        const std::string& cacheDir,
        size_t maxDiskBytes,
        size_t maxEntryBytes
) {
    if (cacheDir.empty() || maxDiskBytes < kHeaderSize || maxEntryBytes < kHeaderSize) {
        disable();
        return;
    }
    if (!ensureDirectoryExists(cacheDir)) {
        disable();
        return;
    }

    cacheDir_ = cacheDir;
    while (cacheDir_.size() > 1 && cacheDir_.back() == '/') {
        cacheDir_.pop_back();
    }
    maxDiskBytes_ = maxDiskBytes;
    maxEntryBytes_ = std::min(maxEntryBytes, maxDiskBytes);
    enabled_ = true;

    sweepStaleTempFiles();
    evictIfNeeded("");
}

void PrecompiledTemplateStore::disable() {
    enabled_ = false;
    cacheDir_.clear();
    maxDiskBytes_ = 0;
    maxEntryBytes_ = 0;
}

std::string PrecompiledTemplateStore::entryPathFor(
        const std::array<uint8_t, kSha256Size>& sourceSha256,
        int targetWidth,
        int targetHeight
) const {
    if (!enabled_ || targetWidth <= 0 || targetHeight <= 0) return {};
    return cacheDir_ + "/" + toHexSha256(sourceSha256) + "_" +
           std::to_string(targetWidth) + "x" + std::to_string(targetHeight) +
           kFileExtension;
}

uint32_t PrecompiledTemplateStore::crc32Update(uint32_t crc, const uint8_t* data, size_t len) {
    const auto& table = getCrc32Table();
    uint32_t c = crc ^ 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        c = table[(c ^ data[i]) & 0xFFu] ^ (c >> 8);
    }
    return c ^ 0xFFFFFFFFu;
}

uint32_t PrecompiledTemplateStore::computeEntryCrc32(const uint8_t* fileBytes, size_t fileSize) {
    if (fileBytes == nullptr || fileSize < kHeaderSize) return 0;
    // Checksum header[0..39], skip crc32 field [40..43], then header[44..end).
    uint32_t crc = crc32Update(0u, fileBytes, kOffsetCrc32);
    crc = crc32Update(crc, fileBytes + kOffsetReserved0, fileSize - kOffsetReserved0);
    return crc;
}

bool PrecompiledTemplateStore::parseHexSha256(
        const std::string& hex,
        std::array<uint8_t, kSha256Size>& outDigest
) {
    if (hex.size() != kSha256Size * 2) return false;
    for (size_t i = 0; i < kSha256Size; ++i) {
        const int hi = hexValue(hex[i * 2]);
        const int lo = hexValue(hex[i * 2 + 1]);
        if (hi < 0 || lo < 0) return false;
        outDigest[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    return true;
}

std::string PrecompiledTemplateStore::toHexSha256(
        const std::array<uint8_t, kSha256Size>& digest
) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out;
    out.resize(kSha256Size * 2);
    for (size_t i = 0; i < kSha256Size; ++i) {
        out[i * 2] = kHex[(digest[i] >> 4) & 0x0Fu];
        out[i * 2 + 1] = kHex[digest[i] & 0x0Fu];
    }
    return out;
}

PrecompiledTemplateStore::LoadResult PrecompiledTemplateStore::load(
        const std::array<uint8_t, kSha256Size>& sourceSha256,
        int targetWidth,
        int targetHeight
) const {
    LoadResult result;
    if (!enabled_) {
        result.status = LoadStatus::kDisabled;
        return result;
    }
    if (targetWidth <= 0 || targetHeight <= 0 ||
        targetWidth > kMaxTargetDimension || targetHeight > kMaxTargetDimension) {
        result.status = LoadStatus::kDimensionMismatch;
        return result;
    }

    const std::string path = entryPathFor(sourceSha256, targetWidth, targetHeight);
    if (path.empty()) {
        result.status = LoadStatus::kDisabled;
        return result;
    }

    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        result.status = (errno == ENOENT) ? LoadStatus::kMiss : LoadStatus::kIoError;
        return result;
    }

    struct stat st{};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    if (st.st_size < static_cast<off_t>(kHeaderSize) ||
        static_cast<uint64_t>(st.st_size) > static_cast<uint64_t>(maxEntryBytes_)) {
        ::close(fd);
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    const size_t fileSize = static_cast<size_t>(st.st_size);
    void* mapped = ::mmap(nullptr, fileSize, PROT_READ, MAP_PRIVATE, fd, 0);
    ::close(fd);
    if (mapped == MAP_FAILED) {
        result.status = LoadStatus::kIoError;
        return result;
    }

    auto backing = std::make_shared<MappedRegion>(mapped, fileSize);
    const auto* bytes = static_cast<const uint8_t*>(mapped);

    // Validate magic, format version, flags, algorithm, and OpenCV version.
    const uint32_t magic = readLe<uint32_t>(bytes, kOffsetMagic);
    const uint16_t formatVersion = readLe<uint16_t>(bytes, kOffsetFormatVersion);
    const uint16_t flags = readLe<uint16_t>(bytes, kOffsetFlags);
    const uint32_t algoVersion = readLe<uint32_t>(bytes, kOffsetAlgoVersion);
    const uint32_t cvVersionCode = readLe<uint32_t>(bytes, kOffsetCvVersionCode);

    if (magic != kMagic) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }
    if (formatVersion != kFormatVersion || algoVersion != kAlgoVersion ||
        cvVersionCode != currentOpenCvVersionCode()) {
        result.status = LoadStatus::kStaleVersionOrAlgo;
        return result;
    }
    if ((flags & ~kFlagFlatTemplate) != 0u) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }
    if (readLe<uint32_t>(bytes, kOffsetReserved0) != 0u) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }
    for (size_t i = kOffsetReservedTail; i < kHeaderSize; ++i) {
        if (bytes[i] != 0u) {
            result.status = LoadStatus::kCorruptOrInvalid;
            return result;
        }
    }

    // Validate dimensions & payload byte counts (overflow-safe).
    const int32_t fileTargetW = readLe<int32_t>(bytes, kOffsetTargetWidth);
    const int32_t fileTargetH = readLe<int32_t>(bytes, kOffsetTargetHeight);
    const int32_t sourceW = readLe<int32_t>(bytes, kOffsetSourceWidth);
    const int32_t sourceH = readLe<int32_t>(bytes, kOffsetSourceHeight);
    if (fileTargetW != targetWidth || fileTargetH != targetHeight) {
        result.status = LoadStatus::kDimensionMismatch;
        return result;
    }
    if (sourceW < 0 || sourceH < 0) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    const bool isFlat = (flags & kFlagFlatTemplate) != 0u;
    const uint64_t expectedGrayBytes =
            static_cast<uint64_t>(targetWidth) * static_cast<uint64_t>(targetHeight);
    const uint64_t expectedColorBytes = isFlat ? expectedGrayBytes * 4ull : 0ull;
    const uint32_t grayBytes = readLe<uint32_t>(bytes, kOffsetGrayByteCount);
    const uint32_t colorBytes = readLe<uint32_t>(bytes, kOffsetColorByteCount);
    if (static_cast<uint64_t>(grayBytes) != expectedGrayBytes ||
        static_cast<uint64_t>(colorBytes) != expectedColorBytes) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }
    if (static_cast<uint64_t>(fileSize) !=
        static_cast<uint64_t>(kHeaderSize) + expectedGrayBytes + expectedColorBytes) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    // Validate source PNG SHA-256 digest.
    if (std::memcmp(bytes + kOffsetSha256, sourceSha256.data(), kSha256Size) != 0) {
        result.status = LoadStatus::kDigestMismatch;
        return result;
    }

    // Validate CRC32 across header + payload.
    const uint32_t storedCrc = readLe<uint32_t>(bytes, kOffsetCrc32);
    const uint32_t computedCrc = computeEntryCrc32(bytes, fileSize);
    if (storedCrc != computedCrc) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    // Validate HSV mean doubles are finite.
    const double hMean = readLe<double>(bytes, kOffsetHsvMean);
    const double sMean = readLe<double>(bytes, kOffsetHsvMean + 8);
    const double vMean = readLe<double>(bytes, kOffsetHsvMean + 16);
    if (!std::isfinite(hMean) || !std::isfinite(sMean) || !std::isfinite(vMean)) {
        result.status = LoadStatus::kCorruptOrInvalid;
        return result;
    }

    // Wrap read-only mmapped payload directly in cv::Mat (zero heap pixel copy).
    uint8_t* grayPtr = const_cast<uint8_t*>(bytes + kHeaderSize);
    result.data.grayMat = cv::Mat(targetHeight, targetWidth, CV_8UC1, grayPtr);
    if (isFlat) {
        uint8_t* colorPtr = grayPtr + expectedGrayBytes;
        result.data.colorMat = cv::Mat(targetHeight, targetWidth, CV_8UC4, colorPtr);
    }
    result.data.hsvMean = cv::Scalar(hMean, sMean, vMean, 0.0);
    result.data.flatTemplate = isFlat;
    result.data.width = targetWidth;
    result.data.height = targetHeight;
    result.data.sourceWidth = sourceW;
    result.data.sourceHeight = sourceH;
    result.data.byteSize = static_cast<size_t>(expectedGrayBytes + expectedColorBytes) +
                           sizeof(PreparedConditionData);
    result.data.backingMapping = std::move(backing);
    result.status = LoadStatus::kHit;

    // Best-effort LRU touch without following symlinks; failure never invalidates a valid hit.
    ::utimensat(AT_FDCWD, path.c_str(), nullptr, AT_SYMLINK_NOFOLLOW);
    return result;
}

bool PrecompiledTemplateStore::store(
        const std::array<uint8_t, kSha256Size>& sourceSha256,
        const PreparedConditionData& data
) const {
    if (!enabled_ || data.grayMat.empty() ||
        data.width <= 0 || data.height <= 0 ||
        data.width > kMaxTargetDimension || data.height > kMaxTargetDimension) {
        return false;
    }
    if (data.grayMat.type() != CV_8UC1 ||
        data.grayMat.cols != data.width || data.grayMat.rows != data.height) {
        return false;
    }
    if (data.flatTemplate) {
        if (data.colorMat.empty() || data.colorMat.type() != CV_8UC4 ||
            data.colorMat.cols != data.width || data.colorMat.rows != data.height) {
            return false;
        }
    }
    if (!std::isfinite(data.hsvMean[0]) ||
        !std::isfinite(data.hsvMean[1]) ||
        !std::isfinite(data.hsvMean[2])) {
        return false;
    }

    const uint64_t grayBytes = static_cast<uint64_t>(data.width) * static_cast<uint64_t>(data.height);
    const uint64_t colorBytes = data.flatTemplate ? grayBytes * 4ull : 0ull;
    const uint64_t totalBytes = static_cast<uint64_t>(kHeaderSize) + grayBytes + colorBytes;
    if (totalBytes > static_cast<uint64_t>(maxEntryBytes_) ||
        totalBytes > static_cast<uint64_t>(maxDiskBytes_) ||
        grayBytes > std::numeric_limits<uint32_t>::max() ||
        colorBytes > std::numeric_limits<uint32_t>::max()) {
        return false;
    }

    const std::string finalPath = entryPathFor(sourceSha256, data.width, data.height);
    if (finalPath.empty()) return false;

    uint8_t header[kHeaderSize]{};
    writeLe<uint32_t>(header, kOffsetMagic, kMagic);
    writeLe<uint16_t>(header, kOffsetFormatVersion, kFormatVersion);
    writeLe<uint16_t>(header, kOffsetFlags, data.flatTemplate ? kFlagFlatTemplate : 0u);
    writeLe<uint32_t>(header, kOffsetAlgoVersion, kAlgoVersion);
    writeLe<uint32_t>(header, kOffsetCvVersionCode, currentOpenCvVersionCode());
    writeLe<int32_t>(header, kOffsetTargetWidth, data.width);
    writeLe<int32_t>(header, kOffsetTargetHeight, data.height);
    writeLe<int32_t>(header, kOffsetSourceWidth, std::max(0, data.sourceWidth));
    writeLe<int32_t>(header, kOffsetSourceHeight, std::max(0, data.sourceHeight));
    writeLe<uint32_t>(header, kOffsetGrayByteCount, static_cast<uint32_t>(grayBytes));
    writeLe<uint32_t>(header, kOffsetColorByteCount, static_cast<uint32_t>(colorBytes));
    writeLe<uint32_t>(header, kOffsetCrc32, 0u);
    writeLe<uint32_t>(header, kOffsetReserved0, 0u);
    writeLe<double>(header, kOffsetHsvMean, data.hsvMean[0]);
    writeLe<double>(header, kOffsetHsvMean + 8, data.hsvMean[1]);
    writeLe<double>(header, kOffsetHsvMean + 16, data.hsvMean[2]);
    std::memcpy(header + kOffsetSha256, sourceSha256.data(), kSha256Size);

    // Compute CRC32 across header[0..39] + header[44..127] + gray + optional color.
    uint32_t crc = crc32Update(0u, header, kOffsetCrc32);
    crc = crc32Update(crc, header + kOffsetReserved0, kHeaderSize - kOffsetReserved0);
    if (data.grayMat.isContinuous()) {
        crc = crc32Update(crc, data.grayMat.data, static_cast<size_t>(grayBytes));
    } else {
        const size_t rowBytes = static_cast<size_t>(data.width);
        for (int r = 0; r < data.height; ++r) {
            crc = crc32Update(crc, data.grayMat.ptr<uint8_t>(r), rowBytes);
        }
    }
    if (data.flatTemplate) {
        if (data.colorMat.isContinuous()) {
            crc = crc32Update(crc, data.colorMat.data, static_cast<size_t>(colorBytes));
        } else {
            const size_t rowBytes = static_cast<size_t>(data.width) * 4u;
            for (int r = 0; r < data.height; ++r) {
                crc = crc32Update(crc, data.colorMat.ptr<uint8_t>(r), rowBytes);
            }
        }
    }
    writeLe<uint32_t>(header, kOffsetCrc32, crc);

    // Unique temp file in same directory for atomic rename.
    const uint64_t seq = gTempCounter.fetch_add(1, std::memory_order_relaxed);
    const std::string tmpPath = cacheDir_ + "/" + kTempPrefix +
                                std::to_string(static_cast<long>(::getpid())) + "." +
                                std::to_string(seq);

    const int fd = ::open(tmpPath.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) return false;

    bool ok = writeAll(fd, header, kHeaderSize) && writeMatRows(fd, data.grayMat);
    if (ok && data.flatTemplate) {
        ok = writeMatRows(fd, data.colorMat);
    }
    if (ok && ::fsync(fd) != 0) {
        ok = false;
    }
    if (::close(fd) != 0) {
        ok = false;
    }

    if (!ok) {
        ::unlink(tmpPath.c_str());
        return false;
    }

    if (::rename(tmpPath.c_str(), finalPath.c_str()) != 0) {
        ::unlink(tmpPath.c_str());
        return false;
    }

    evictIfNeeded(finalPath);
    return true;
}

void PrecompiledTemplateStore::clearAll() const {
    if (!enabled_) return;
    DIR* dir = ::opendir(cacheDir_.c_str());
    if (!dir) return;
    while (struct dirent* entry = ::readdir(dir)) {
        const std::string name(entry->d_name);
        if (endsWith(name, kFileExtension) || startsWith(name, kTempPrefix)) {
            const std::string full = cacheDir_ + "/" + name;
            ::unlink(full.c_str());
        }
    }
    ::closedir(dir);
}

size_t PrecompiledTemplateStore::computeDiskUsageBytes() const {
    if (!enabled_) return 0;
    DIR* dir = ::opendir(cacheDir_.c_str());
    if (!dir) return 0;
    size_t total = 0;
    while (struct dirent* entry = ::readdir(dir)) {
        const std::string name(entry->d_name);
        if (!endsWith(name, kFileExtension)) continue;
        const std::string full = cacheDir_ + "/" + name;
        struct stat st{};
        if (::lstat(full.c_str(), &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
            const size_t sz = static_cast<size_t>(st.st_size);
            total = (sz <= std::numeric_limits<size_t>::max() - total)
                    ? (total + sz)
                    : std::numeric_limits<size_t>::max();
        }
    }
    ::closedir(dir);
    return total;
}

void PrecompiledTemplateStore::sweepStaleTempFiles() const {
    DIR* dir = ::opendir(cacheDir_.c_str());
    if (!dir) return;
    const time_t now = ::time(nullptr);
    while (struct dirent* entry = ::readdir(dir)) {
        const std::string name(entry->d_name);
        if (!startsWith(name, kTempPrefix)) continue;
        const std::string full = cacheDir_ + "/" + name;
        struct stat st{};
        if (::lstat(full.c_str(), &st) == 0 && S_ISREG(st.st_mode)) {
            if (now - st.st_mtime >= kStaleTempAgeSeconds) {
                ::unlink(full.c_str());
            }
        }
    }
    ::closedir(dir);
}

void PrecompiledTemplateStore::evictIfNeeded(const std::string& protectedPath) const {
    DIR* dir = ::opendir(cacheDir_.c_str());
    if (!dir) return;

    struct DiskEntry {
        std::string path;
        size_t sizeBytes;
        struct timespec mtime;
    };

    std::vector<DiskEntry> entries;
    size_t totalBytes = 0;
    while (struct dirent* entry = ::readdir(dir)) {
        const std::string name(entry->d_name);
        if (!endsWith(name, kFileExtension)) continue;
        std::string full = cacheDir_ + "/" + name;
        struct stat st{};
        if (::lstat(full.c_str(), &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0) continue;
        const size_t sz = static_cast<size_t>(st.st_size);
        totalBytes = (sz <= std::numeric_limits<size_t>::max() - totalBytes)
                ? (totalBytes + sz)
                : std::numeric_limits<size_t>::max();
        entries.push_back(DiskEntry{std::move(full), sz, st.st_mtim});
    }
    ::closedir(dir);

    if (totalBytes <= maxDiskBytes_) return;

    std::sort(entries.begin(), entries.end(), [](const DiskEntry& a, const DiskEntry& b) {
        if (a.mtime.tv_sec != b.mtime.tv_sec) return a.mtime.tv_sec < b.mtime.tv_sec;
        if (a.mtime.tv_nsec != b.mtime.tv_nsec) return a.mtime.tv_nsec < b.mtime.tv_nsec;
        return a.path < b.path;
    });

    for (const auto& entry : entries) {
        if (totalBytes <= maxDiskBytes_) break;
        if (!protectedPath.empty() && entry.path == protectedPath) continue;
        if (::unlink(entry.path.c_str()) == 0) {
            totalBytes = (entry.sizeBytes <= totalBytes) ? (totalBytes - entry.sizeBytes) : 0;
        }
    }
}
