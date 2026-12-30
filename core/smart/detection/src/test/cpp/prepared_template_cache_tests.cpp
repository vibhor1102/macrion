#include <cassert>
#include <cstddef>
#include <iostream>
#include <string>

#include "prepared_template_cache.hpp"

using smartautoclicker::PreparedTemplateLru;

namespace {

constexpr size_t kKiB = 1024;
constexpr size_t kMiB = 1024 * kKiB;

void test_24_non_flat_templates_fit_in_8mb_and_16mb() {
    constexpr int kCount = 24;
    constexpr size_t kNonFlatBytes = 233 * 233 + 128; // ~53.1 KiB gray + metadata

    for (size_t cap : {8 * kMiB, 16 * kMiB}) {
        PreparedTemplateLru<int> cache(cap);
        for (int i = 0; i < kCount; ++i) {
            const std::string key = "Condition_" + std::to_string(i) + ".png|400x400|233x233";
            assert(cache.put(key, i, kNonFlatBytes));
        }
        assert(cache.size() == kCount);
        assert(cache.currentBytes() == kCount * kNonFlatBytes);
        assert(cache.currentBytes() <= cap);

        // 10 changing-frame passes: 100% cache hit rate, zero evictions.
        for (int frame = 0; frame < 10; ++frame) {
            for (int i = 0; i < kCount; ++i) {
                const std::string key = "Condition_" + std::to_string(i) + ".png|400x400|233x233";
                const int* hit = cache.get(key);
                assert(hit != nullptr && *hit == i);
            }
        }
        assert(cache.size() == kCount);
    }
}

void test_24_flat_templates_fit_in_16mb() {
    constexpr int kCount = 24;
    constexpr size_t kFlatBytes = 233 * 233 + 233 * 233 * 4 + 128; // gray + color + metadata

    PreparedTemplateLru<int> cache(16 * kMiB);
    for (int i = 0; i < kCount; ++i) {
        const std::string key = "Flat_" + std::to_string(i) + ".png|400x400|233x233";
        assert(cache.put(key, i, kFlatBytes));
    }
    assert(cache.size() == kCount);
    assert(cache.currentBytes() <= 16 * kMiB);
    for (int i = 0; i < kCount; ++i) {
        const std::string key = "Flat_" + std::to_string(i) + ".png|400x400|233x233";
        assert(cache.get(key) != nullptr);
    }
}

void test_lru_eviction_and_mru_promotion() {
    PreparedTemplateLru<int> cache(300);
    assert(cache.put("a", 1, 100));
    assert(cache.put("b", 2, 100));
    assert(cache.put("c", 3, 100));
    assert(cache.size() == 3);

    // Promote "a" to MRU; "b" becomes LRU.
    assert(*cache.get("a") == 1);

    // Inserting "d" must evict "b", keeping "a", "c", "d".
    assert(cache.put("d", 4, 100));
    assert(cache.size() == 3);
    assert(cache.currentBytes() == 300);
    assert(cache.get("b") == nullptr);
    assert(*cache.get("a") == 1);
    assert(*cache.get("c") == 3);
    assert(*cache.get("d") == 4);
}

void test_oversized_entry_does_not_evict_existing() {
    PreparedTemplateLru<int> cache(200);
    assert(cache.put("small", 42, 100));
    assert(!cache.put("huge", 99, 250));
    assert(cache.size() == 1);
    assert(cache.currentBytes() == 100);
    assert(*cache.get("small") == 42);
}

void test_replace_shrink_and_clear() {
    PreparedTemplateLru<int> cache(300);
    assert(cache.put("k1", 1, 100));
    assert(cache.put("k2", 2, 100));
    assert(cache.put("k1", 10, 150));
    assert(cache.size() == 2);
    assert(cache.currentBytes() == 250);
    assert(*cache.get("k1") == 10);

    // Shrinking cap evicts LRU ("k2").
    cache.setMaxBytes(160);
    assert(cache.size() == 1);
    assert(cache.currentBytes() == 150);
    assert(cache.get("k2") == nullptr);
    assert(*cache.get("k1") == 10);

    // Clear resets everything.
    cache.clear();
    assert(cache.size() == 0);
    assert(cache.currentBytes() == 0);
    assert(cache.get("k1") == nullptr);

    // Zero cap rejects insertions.
    cache.setMaxBytes(0);
    assert(!cache.put("k3", 3, 1));
    assert(cache.size() == 0);
}

} // namespace

int main() {
    test_24_non_flat_templates_fit_in_8mb_and_16mb();
    test_24_flat_templates_fit_in_16mb();
    test_lru_eviction_and_mru_promotion();
    test_oversized_entry_does_not_evict_existing();
    test_replace_shrink_and_clear();
    std::cout << "prepared_template_cache_tests: ALL PASSED\n";
    return 0;
}
