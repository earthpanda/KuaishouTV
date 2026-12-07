#pragma once

#include "session_byte_cache.h"

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>

// One instance belongs to one download element and one source generation.
// The owner must stop its streaming callbacks before destroying the instance.
// attach duplicates the descriptor; its caller retains ownership of the input fd.
class SessionSparseCache {
public:
    static constexpr size_t kBlockBytes = 256 * 1024;
    enum class Result { Ok, Invalid, Missing, Capacity, IoError };
    explicit SessionSparseCache(size_t capacityBytes, std::shared_ptr<SessionCacheInvalidation> invalidation = {});
    bool attach(int fd);
    bool protectRead(uint64_t offset);
    Result write(uint64_t offset, const void* data, size_t size, size_t* available, bool* blocked = nullptr,
                 SessionByteCache::Range pendingRange = {0, 0});
    Result read(uint64_t offset, void* data, size_t size, size_t* remaining);
    bool tryReadResident(uint64_t offset, void* data, size_t size);
    // No blocking on an active reader/writer; false means unavailable or busy.
    bool tryCapacityBytes(size_t& result) const;
    // The evidence belongs to this attached session. Busy never waits for I/O.
    SessionByteCache::ProtectResult tryProtectRanges(std::vector<SessionByteCache::Range> ranges, size_t reserveSlots, bool* changed = nullptr);
    bool tryClearProtection(bool* changed = nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
    SessionByteCache::ProtectResult tryReserveFutureForTest(std::vector<SessionByteCache::Range> ranges,
                                                            size_t reserveSlots, bool* changed = nullptr);
    bool omitForTest(uint64_t offset, size_t size);
#endif
    SessionByteCache::ProtectResult tryReserveFutureUnion(std::vector<SessionByteCache::Range> ranges,
                                                          size_t reserveSlots, bool* changed = nullptr);
    bool rangeBefore(uint64_t offset, SessionByteCache::Range& result) const;
    bool rangeAfter(uint64_t offset, SessionByteCache::Range& result) const;
    bool snapshot(SessionByteCache::Snapshot& result) const;
    bool coversSnapshot(const SessionByteCache::Snapshot& snapshot) const;
    bool revision(uint64_t& result) const;
    bool hasEvicted() const;
    void clear();
    // Terminal: releases the duplicated fd immediately and forbids reattach.
    void close();

private:
    const size_t capacityBytes_;
    std::shared_ptr<SessionCacheInvalidation> invalidation_;
    std::atomic<uint64_t> protectedRead_{UINT64_MAX};
    mutable std::mutex mutex_;
    std::unique_ptr<SessionByteCache> cache_;
    bool closed_ = false;
};
