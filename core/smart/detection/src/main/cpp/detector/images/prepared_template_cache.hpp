#ifndef MACRION_PREPARED_TEMPLATE_CACHE_HPP
#define MACRION_PREPARED_TEMPLATE_CACHE_HPP

#include <cstddef>
#include <functional>
#include <list>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>

namespace smartautoclicker {

    struct TransparentStringHash {
        using is_transparent = void;
        size_t operator()(std::string_view sv) const noexcept {
            return std::hash<std::string_view>{}(sv);
        }
        size_t operator()(const std::string& s) const noexcept {
            return std::hash<std::string_view>{}(s);
        }
    };

    /**
     * Bounded LRU cache for prepared condition templates, keyed by a session-scoped string.
     *
     * Entries larger than [maxBytes] are never inserted and never evict existing entries.
     * Header-only with no OpenCV/Android dependencies so it can be unit-tested on the host.
     */
    template <typename T>
    class PreparedTemplateLru {
    public:
        struct Entry {
            std::string key;
            T value;
            size_t byteSize = 0;
        };

        explicit PreparedTemplateLru(size_t maxBytes = 0) : maxBytes_(maxBytes) {}

        [[nodiscard]] size_t maxBytes() const { return maxBytes_; }
        [[nodiscard]] size_t currentBytes() const { return currentBytes_; }
        [[nodiscard]] size_t size() const { return entries_.size(); }

        void setMaxBytes(size_t newMaxBytes) {
            maxBytes_ = newMaxBytes;
            evictToFit(0);
        }

        void clear() {
            index_.clear();
            entries_.clear();
            currentBytes_ = 0;
        }

        const T* get(std::string_view key) {
            auto it = index_.find(key);
            if (it == index_.end()) return nullptr;
            entries_.splice(entries_.begin(), entries_, it->second);
            return &it->second->value;
        }

        bool put(const std::string& key, T value, size_t byteSize) {
            if (maxBytes_ == 0 || byteSize > maxBytes_) return false;

            auto existing = index_.find(std::string_view{key});
            if (existing != index_.end()) {
                currentBytes_ -= existing->second->byteSize;
                entries_.erase(existing->second);
                index_.erase(existing);
            }

            evictToFit(byteSize);
            if (currentBytes_ + byteSize > maxBytes_) return false;

            entries_.push_front(Entry{key, std::move(value), byteSize});
            index_[std::string_view{entries_.front().key}] = entries_.begin();
            currentBytes_ += byteSize;
            return true;
        }

    private:
        void evictToFit(size_t incomingBytes) {
            while (!entries_.empty() &&
                   (currentBytes_ > maxBytes_ || incomingBytes > maxBytes_ - currentBytes_)) {
                const auto& lru = entries_.back();
                currentBytes_ -= lru.byteSize;
                index_.erase(std::string_view{lru.key});
                entries_.pop_back();
            }
        }

        size_t maxBytes_ = 0;
        size_t currentBytes_ = 0;
        std::list<Entry> entries_;
        // Keys point into stable std::list<Entry>::key storage for zero-alloc C++17 lookup.
        std::unordered_map<std::string_view, typename std::list<Entry>::iterator> index_;
    };

} // namespace smartautoclicker

#endif // MACRION_PREPARED_TEMPLATE_CACHE_HPP
