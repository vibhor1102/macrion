#ifndef MACRION_PREPARED_TEMPLATE_CACHE_HPP
#define MACRION_PREPARED_TEMPLATE_CACHE_HPP

#include <cstddef>
#include <list>
#include <string>
#include <unordered_map>
#include <utility>

namespace smartautoclicker {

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
        [[nodiscard]] size_t hitCount() const { return hitCount_; }
        [[nodiscard]] size_t missCount() const { return missCount_; }
        [[nodiscard]] size_t evictionCount() const { return evictionCount_; }

        void setMaxBytes(size_t newMaxBytes) {
            maxBytes_ = newMaxBytes;
            evictToFit(0);
        }

        void clear() {
            index_.clear();
            entries_.clear();
            currentBytes_ = 0;
        }

        bool remove(const std::string& key) {
            auto it = index_.find(key);
            if (it == index_.end()) return false;
            currentBytes_ -= it->second->byteSize;
            entries_.erase(it->second);
            index_.erase(it);
            return true;
        }

        const T* get(const std::string& key) {
            auto it = index_.find(key);
            if (it == index_.end()) {
                ++missCount_;
                return nullptr;
            }
            ++hitCount_;
            entries_.splice(entries_.begin(), entries_, it->second);
            return &it->second->value;
        }

        bool put(const std::string& key, T value, size_t byteSize) {
            if (maxBytes_ == 0 || byteSize > maxBytes_) return false;

            auto existing = index_.find(key);
            if (existing != index_.end()) {
                currentBytes_ -= existing->second->byteSize;
                entries_.erase(existing->second);
                index_.erase(existing);
            }

            evictToFit(byteSize);
            if (currentBytes_ + byteSize > maxBytes_) return false;

            entries_.push_front(Entry{key, std::move(value), byteSize});
            try {
                index_.emplace(entries_.front().key, entries_.begin());
            } catch (...) {
                entries_.pop_front();
                throw;
            }
            currentBytes_ += byteSize;
            return true;
        }

    private:
        void evictToFit(size_t incomingBytes) {
            while (!entries_.empty() &&
                   (currentBytes_ > maxBytes_ || incomingBytes > maxBytes_ - currentBytes_)) {
                const auto& lru = entries_.back();
                currentBytes_ -= lru.byteSize;
                index_.erase(lru.key);
                entries_.pop_back();
                ++evictionCount_;
            }
        }

        size_t maxBytes_ = 0;
        size_t currentBytes_ = 0;
        size_t hitCount_ = 0;
        size_t missCount_ = 0;
        size_t evictionCount_ = 0;
        std::list<Entry> entries_;
        std::unordered_map<std::string, typename std::list<Entry>::iterator> index_;
    };

} // namespace smartautoclicker

#endif // MACRION_PREPARED_TEMPLATE_CACHE_HPP
