#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <new>
#include <vector>

namespace macrion::sustained {

struct ArenaStats {
    uint64_t allocations = 0;
    uint64_t arenaHits = 0;
    uint64_t overflowAllocs = 0;
    uint64_t resets = 0;
    size_t capacityBytes = 0;
    size_t currentUsedBytes = 0;
    size_t highWaterBytes = 0;
    size_t overflowBytes = 0;
};

/**
 * Per-frame linear bump-pointer scratch arena for native detection temporaries.
 *
 * Call reset() once per frame boundary to reclaim all frame-scoped scratch memory
 * in O(1) without calling malloc/free. Any request larger than remaining arena
 * space falls back to aligned heap allocation tracked explicitly in overflow stats,
 * and is freed on reset().
 */
class ScratchArena {
public:
    explicit ScratchArena(size_t capacityBytes = 4 * 1024 * 1024, size_t alignment = 64)
        : capacityBytes_(capacityBytes), alignment_(normalizeAlignment(alignment)) {
        if (capacityBytes_ > 0) {
            base_ = static_cast<uint8_t*>(alignedAlloc(capacityBytes_, alignment_));
        }
        stats_.capacityBytes = base_ ? capacityBytes_ : 0;
    }

    ~ScratchArena() {
        freeOverflows();
        if (base_) {
            std::free(base_);
            base_ = nullptr;
        }
    }

    ScratchArena(const ScratchArena&) = delete;
    ScratchArena& operator=(const ScratchArena&) = delete;

    ScratchArena(ScratchArena&& other) noexcept
        : base_(other.base_),
          capacityBytes_(other.capacityBytes_),
          offset_(other.offset_),
          alignment_(other.alignment_),
          overflows_(std::move(other.overflows_)),
          stats_(other.stats_) {
        other.base_ = nullptr;
        other.capacityBytes_ = 0;
        other.offset_ = 0;
        other.stats_ = {};
    }

    void* allocate(size_t bytes, size_t alignment = 0) {
        if (bytes == 0) return nullptr;
        const size_t align = alignment == 0 ? alignment_ : normalizeAlignment(alignment);
        ++stats_.allocations;

        if (base_) {
            const size_t alignedOffset = alignUp(offset_, align);
            if (alignedOffset <= capacityBytes_ && bytes <= capacityBytes_ - alignedOffset) {
                void* ptr = base_ + alignedOffset;
                offset_ = alignedOffset + bytes;
                ++stats_.arenaHits;
                stats_.currentUsedBytes = offset_;
                if (offset_ > stats_.highWaterBytes) {
                    stats_.highWaterBytes = offset_;
                }
                return ptr;
            }
        }

        void* ptr = alignedAlloc(bytes, align);
        if (!ptr) {
            throw std::bad_alloc();
        }
        overflows_.push_back({ptr, bytes});
        ++stats_.overflowAllocs;
        stats_.overflowBytes += bytes;
        if (offset_ + stats_.overflowBytes > stats_.highWaterBytes) {
            stats_.highWaterBytes = offset_ + stats_.overflowBytes;
        }
        return ptr;
    }

    template <typename T>
    T* allocateArray(size_t count) {
        if (count == 0) return nullptr;
        if (count > std::numeric_limits<size_t>::max() / sizeof(T)) {
            throw std::bad_alloc();
        }
        return static_cast<T*>(allocate(count * sizeof(T), alignof(T) > alignment_ ? alignof(T) : alignment_));
    }

    void reset() noexcept {
        offset_ = 0;
        stats_.currentUsedBytes = 0;
        stats_.overflowBytes = 0;
        ++stats_.resets;
        freeOverflows();
    }

    const ArenaStats& stats() const noexcept { return stats_; }

    size_t remainingBytes() const noexcept {
        return base_ && offset_ <= capacityBytes_ ? capacityBytes_ - offset_ : 0;
    }

private:
    struct OverflowBlock {
        void* ptr;
        size_t bytes;
    };

    static size_t normalizeAlignment(size_t alignment) noexcept {
        size_t a = std::max(alignment, sizeof(void*));
        // Round up to power of two.
        size_t pow2 = 1;
        while (pow2 < a && pow2 < (size_t(1) << 16)) {
            pow2 <<= 1;
        }
        return pow2;
    }

    static size_t alignUp(size_t value, size_t alignment) noexcept {
        const size_t mask = alignment - 1;
        return (value + mask) & ~mask;
    }

    static void* alignedAlloc(size_t bytes, size_t alignment) noexcept {
        const size_t alignedBytes = alignUp(bytes, alignment);
#if defined(_POSIX_VERSION) && _POSIX_VERSION >= 200112L
        void* ptr = nullptr;
        if (posix_memalign(&ptr, alignment, alignedBytes) != 0) {
            return nullptr;
        }
        return ptr;
#else
        (void)alignedBytes;
        return std::malloc(bytes);
#endif
    }

    void freeOverflows() noexcept {
        for (const auto& block : overflows_) {
            std::free(block.ptr);
        }
        overflows_.clear();
    }

    uint8_t* base_ = nullptr;
    size_t capacityBytes_ = 0;
    size_t offset_ = 0;
    size_t alignment_ = 64;
    std::vector<OverflowBlock> overflows_;
    ArenaStats stats_{};
};

struct ImageBufferDesc {
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t channels = 4;
    uint32_t elemSize = 1;

    size_t byteSize() const noexcept {
        return static_cast<size_t>(width) *
               static_cast<size_t>(height) *
               static_cast<size_t>(channels) *
               static_cast<size_t>(elemSize);
    }

    bool operator==(const ImageBufferDesc& other) const noexcept {
        return width == other.width &&
               height == other.height &&
               channels == other.channels &&
               elemSize == other.elemSize;
    }
};

struct PoolStats {
    uint64_t acquires = 0;
    uint64_t exactHits = 0;
    uint64_t capacityReuseHits = 0;
    uint64_t misses = 0;
    uint64_t evictions = 0;
    uint64_t trims = 0;
    size_t liveSlots = 0;
    size_t retainedBytes = 0;
    size_t peakRetainedBytes = 0;
    size_t budgetBytes = 0;
};

/**
 * Bounded LRU pool of reusable image pixel buffers.
 *
 * Designed for long-running automation across steady frames, burst traffic,
 * and orientation/rotation flips. Supports exact-shape reuse first, then
 * same-or-larger capacity reuse (within maxWasteRatio) to avoid churn when
 * ROIs or orientations vary slightly, plus trimToBytes() for Android
 * onTrimMemory / ComponentCallbacks2 pressure events.
 */
class ReusableImagePool {
public:
    struct Handle {
        int32_t slotIndex = -1;
        uint8_t* data = nullptr;
        size_t capacityBytes = 0;
        ImageBufferDesc desc{};

        bool valid() const noexcept { return slotIndex >= 0 && data != nullptr; }
    };

    explicit ReusableImagePool(size_t maxBytes = 32 * 1024 * 1024, size_t maxSlots = 16)
        : maxBytes_(maxBytes), maxSlots_(std::max<size_t>(1, maxSlots)) {
        stats_.budgetBytes = maxBytes_;
        slots_.reserve(maxSlots_);
    }

    ~ReusableImagePool() {
        clear();
    }

    ReusableImagePool(const ReusableImagePool&) = delete;
    ReusableImagePool& operator=(const ReusableImagePool&) = delete;

    Handle acquire(const ImageBufferDesc& desc) {
        const size_t requiredBytes = desc.byteSize();
        if (requiredBytes == 0) {
            return {};
        }

        ++stats_.acquires;
        ++tick_;

        // 1. Exact descriptor match on an idle slot.
        int32_t bestExact = -1;
        for (size_t i = 0; i < slots_.size(); ++i) {
            if (!slots_[i].inUse && slots_[i].desc == desc && slots_[i].capacityBytes >= requiredBytes) {
                bestExact = static_cast<int32_t>(i);
                break;
            }
        }
        if (bestExact >= 0) {
            auto& slot = slots_[bestExact];
            slot.inUse = true;
            slot.lastUsedTick = tick_;
            ++stats_.exactHits;
            return {bestExact, slot.data, slot.capacityBytes, slot.desc};
        }

        // 2. Smallest idle slot that fits without excessive memory waste (<= 2x required).
        int32_t bestReuse = -1;
        size_t bestCap = std::numeric_limits<size_t>::max();
        for (size_t i = 0; i < slots_.size(); ++i) {
            const auto& slot = slots_[i];
            if (!slot.inUse && slot.capacityBytes >= requiredBytes && slot.capacityBytes <= requiredBytes * 2) {
                if (slot.capacityBytes < bestCap) {
                    bestCap = slot.capacityBytes;
                    bestReuse = static_cast<int32_t>(i);
                }
            }
        }
        if (bestReuse >= 0) {
            auto& slot = slots_[bestReuse];
            slot.inUse = true;
            slot.desc = desc;
            slot.lastUsedTick = tick_;
            ++stats_.capacityReuseHits;
            return {bestReuse, slot.data, slot.capacityBytes, slot.desc};
        }

        // 3. Allocate a new slot, evicting LRU idle slots if over budget or slot cap.
        ++stats_.misses;
        ensureBudgetFor(requiredBytes);

        uint8_t* mem = nullptr;
#if defined(_POSIX_VERSION) && _POSIX_VERSION >= 200112L
        if (posix_memalign(reinterpret_cast<void**>(&mem), 64, requiredBytes) != 0) {
            mem = nullptr;
        }
#else
        mem = static_cast<uint8_t*>(std::malloc(requiredBytes));
#endif
        if (!mem) {
            throw std::bad_alloc();
        }

        Slot newSlot;
        newSlot.data = mem;
        newSlot.capacityBytes = requiredBytes;
        newSlot.desc = desc;
        newSlot.inUse = true;
        newSlot.lastUsedTick = tick_;

        const int32_t idx = static_cast<int32_t>(slots_.size());
        slots_.push_back(newSlot);
        stats_.retainedBytes += requiredBytes;
        stats_.liveSlots = slots_.size();
        if (stats_.retainedBytes > stats_.peakRetainedBytes) {
            stats_.peakRetainedBytes = stats_.retainedBytes;
        }
        return {idx, mem, requiredBytes, desc};
    }

    void release(const Handle& handle) noexcept {
        if (handle.slotIndex < 0 || static_cast<size_t>(handle.slotIndex) >= slots_.size()) {
            return;
        }
        auto& slot = slots_[handle.slotIndex];
        if (slot.data == handle.data) {
            slot.inUse = false;
            slot.lastUsedTick = ++tick_;
        }
    }

    size_t trimToBytes(size_t targetBytes) noexcept {
        ++stats_.trims;
        size_t freed = 0;
        while (stats_.retainedBytes > targetBytes) {
            const int32_t victim = findLruIdleSlot();
            if (victim < 0) break;
            freed += slots_[victim].capacityBytes;
            evictSlot(static_cast<size_t>(victim));
        }
        return freed;
    }

    void clear() noexcept {
        for (auto& slot : slots_) {
            std::free(slot.data);
            slot.data = nullptr;
            slot.capacityBytes = 0;
        }
        slots_.clear();
        stats_.liveSlots = 0;
        stats_.retainedBytes = 0;
    }

    const PoolStats& stats() const noexcept { return stats_; }

    size_t maxBytes() const noexcept { return maxBytes_; }

private:
    struct Slot {
        uint8_t* data = nullptr;
        size_t capacityBytes = 0;
        ImageBufferDesc desc{};
        bool inUse = false;
        uint64_t lastUsedTick = 0;
    };

    int32_t findLruIdleSlot() const noexcept {
        int32_t victim = -1;
        uint64_t oldest = std::numeric_limits<uint64_t>::max();
        for (size_t i = 0; i < slots_.size(); ++i) {
            if (!slots_[i].inUse && slots_[i].lastUsedTick < oldest) {
                oldest = slots_[i].lastUsedTick;
                victim = static_cast<int32_t>(i);
            }
        }
        return victim;
    }

    void evictSlot(size_t index) noexcept {
        if (index >= slots_.size()) return;
        std::free(slots_[index].data);
        stats_.retainedBytes -= slots_[index].capacityBytes;
        ++stats_.evictions;
        // Swap with last to keep compact vector (safe only when not holding stale indices?
        // To keep external Handle::slotIndex valid while other slots are inUse, mark empty slot
        // only when evicting idle tail or compact only if no other slot is inUse).
        const bool anyInUse = std::any_of(slots_.begin(), slots_.end(), [](const Slot& s) { return s.inUse; });
        if (!anyInUse) {
            slots_.erase(slots_.begin() + static_cast<std::ptrdiff_t>(index));
        } else {
            slots_[index].data = nullptr;
            slots_[index].capacityBytes = 0;
            slots_[index].desc = {};
            slots_[index].inUse = false;
            slots_[index].lastUsedTick = std::numeric_limits<uint64_t>::max();
        }
        stats_.liveSlots = slots_.size();
    }

    void ensureBudgetFor(size_t incomingBytes) noexcept {
        while ((stats_.retainedBytes + incomingBytes > maxBytes_) || (slots_.size() >= maxSlots_)) {
            const int32_t victim = findLruIdleSlot();
            if (victim < 0) break;
            if (slots_[victim].data == nullptr) {
                // Reap tombstone if nothing is in use.
                const bool anyInUse = std::any_of(slots_.begin(), slots_.end(), [](const Slot& s) { return s.inUse; });
                if (!anyInUse) {
                    slots_.erase(slots_.begin() + victim);
                    stats_.liveSlots = slots_.size();
                    continue;
                }
                break;
            }
            evictSlot(static_cast<size_t>(victim));
        }
    }

    size_t maxBytes_;
    size_t maxSlots_;
    uint64_t tick_ = 0;
    std::vector<Slot> slots_;
    PoolStats stats_{};
};

} // namespace macrion::sustained
