#include "session_sparse_cache.h"
#include "session_cache_budget.h"

#include <limits>
#include <utility>
#if defined(PLAYBACK_DIAGNOSTICS) && defined(PLAYBACK_CACHE_TRACE_ANDROID)
#include <android/log.h>
#include <cstdlib>
#endif

SessionSparseCache::SessionSparseCache(size_t capacityBytes, std::shared_ptr<SessionCacheInvalidation> invalidation)
    : capacityBytes_(capacityBytes), invalidation_(std::move(invalidation)) {}

bool SessionSparseCache::attach(int fd) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (cache_ || closed_ || fd < 0) return false;
    const auto budget = SessionCacheBudget::forFile(fd, capacityBytes_);
    if (!budget) return false;
    auto cache = std::make_unique<SessionByteCache>(fd, budget, kBlockBytes, invalidation_);
    if (!cache->valid()) return false;
    cache_ = std::move(cache);
    return true;
}

bool SessionSparseCache::protectRead(uint64_t offset) {
    const auto previous = protectedRead_.exchange(offset);
#if defined(PLAYBACK_DIAGNOSTICS) && defined(PLAYBACK_CACHE_TRACE_ANDROID)
    if (std::getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
        (previous == UINT64_MAX || offset == UINT64_MAX || previous / kBlockBytes != offset / kBlockBytes))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_read_block previous=%llu current=%llu",
            static_cast<unsigned long long>(previous), static_cast<unsigned long long>(offset));
#endif
    return previous == UINT64_MAX || offset == UINT64_MAX
        ? previous != offset : previous / kBlockBytes != offset / kBlockBytes;
}

SessionSparseCache::Result SessionSparseCache::write(uint64_t offset, const void* data,
                                                     size_t size, size_t* available, bool* blocked,
                                                     SessionByteCache::Range pendingRange) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (blocked) *blocked = false;
    if (!cache_ || !data || !size || size > std::numeric_limits<uint64_t>::max() - offset)
        return Result::Invalid;
    if (available) *available = 0;
    const auto read = protectedRead_.load();
    const SessionByteCache::Range protectedRange = read == UINT64_MAX
        ? SessionByteCache::Range{0, 0} : SessionByteCache::Range{read, read + 1};
    const auto result = cache_->write(offset, data, size, protectedRange, pendingRange);
    if (blocked) *blocked = result.blocked;
    if (result.ioError) return Result::IoError;
    if (result.stored != size) return Result::Capacity;
    if (available) {
        const auto end = offset + size;
        SessionByteCache::Range range{};
        if (cache_->rangeAfter(end, range) && range.start <= end)
            *available = static_cast<size_t>(range.end - end);
    }
    return Result::Ok;
}

SessionSparseCache::Result SessionSparseCache::read(uint64_t offset, void* data,
                                                    size_t size, size_t* remaining) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!cache_ || !data || !size || size > std::numeric_limits<uint64_t>::max() - offset)
        return Result::Invalid;
    if (remaining) *remaining = 0;
    SessionByteCache::Range range{};
    if (!cache_->rangeAfter(offset, range) || range.start > offset || range.end < offset + size)
        return Result::Missing;
    if (!cache_->read(offset, data, size)) return Result::IoError;
    if (remaining) *remaining = static_cast<size_t>(range.end - offset - size);
    return Result::Ok;
}

bool SessionSparseCache::tryReadResident(uint64_t offset, void* data, size_t size) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && cache_ && cache_->tryReadResident(offset, data, size);
}

bool SessionSparseCache::tryCapacityBytes(size_t& result) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || !cache_) return false;
    result = cache_->capacityBytes();
    return true;
}

SessionByteCache::ProtectResult SessionSparseCache::tryProtectRanges(
        std::vector<SessionByteCache::Range> ranges, size_t reserveSlots, bool* changed) {
    if (changed) *changed = false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return SessionByteCache::ProtectResult::Busy;
    if (!cache_) return SessionByteCache::ProtectResult::Invalid;
    return cache_->protectRanges(std::move(ranges), reserveSlots, changed);
}

bool SessionSparseCache::tryClearProtection(bool* changed) {
    if (changed) *changed = false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return false;
    // All access to this private byte cache is serialized by mutex_.
    if (cache_) {
        const bool released = cache_->clearProtection();
        if (changed) *changed = released;
    }
    return true;
}

#ifdef PLAYBACK_DIAGNOSTICS
SessionByteCache::ProtectResult SessionSparseCache::tryReserveFutureForTest(
        std::vector<SessionByteCache::Range> ranges, size_t reserveSlots, bool* changed) {
    if (changed) *changed = false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return SessionByteCache::ProtectResult::Busy;
    if (!cache_) return SessionByteCache::ProtectResult::Invalid;
    return cache_->reserveFutureRangesForTest(std::move(ranges), reserveSlots, changed);
}
#endif

SessionByteCache::ProtectResult SessionSparseCache::tryReserveFutureUnion(
        std::vector<SessionByteCache::Range> ranges, size_t reserveSlots, bool* changed) {
    if (changed) *changed = false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return SessionByteCache::ProtectResult::Busy;
    if (!cache_) return SessionByteCache::ProtectResult::Invalid;
    return cache_->reserveFutureUnion(std::move(ranges), reserveSlots, changed);
}

#ifdef PLAYBACK_DIAGNOSTICS
bool SessionSparseCache::omitForTest(uint64_t offset, size_t size) {
    std::lock_guard<std::mutex> lock(mutex_);
    return cache_ && cache_->omitForTest(offset, size);
}
#endif

bool SessionSparseCache::rangeBefore(uint64_t offset, SessionByteCache::Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return cache_ && cache_->rangeBefore(offset, result);
}

bool SessionSparseCache::rangeAfter(uint64_t offset, SessionByteCache::Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return cache_ && cache_->rangeAfter(offset, result);
}

bool SessionSparseCache::snapshot(SessionByteCache::Snapshot& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!cache_) return false;
    result = cache_->snapshot();
    return true;
}

bool SessionSparseCache::revision(uint64_t& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!cache_) return false;
    result = cache_->revision();
    return true;
}

bool SessionSparseCache::coversSnapshot(const SessionByteCache::Snapshot& snapshot) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return cache_ && cache_->coversSnapshot(snapshot);
}

bool SessionSparseCache::hasEvicted() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return cache_ && cache_->hasEvicted();
}

void SessionSparseCache::clear() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (cache_) cache_->clear();
    protectedRead_ = UINT64_MAX;
}

void SessionSparseCache::close() {
    std::lock_guard<std::mutex> lock(mutex_);
    closed_ = true;
    if (cache_ && invalidation_) invalidation_->notify();
    cache_.reset();
    protectedRead_ = UINT64_MAX;
}
