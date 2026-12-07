#pragma once

#include <cstddef>
#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <vector>
#include "session_cache_invalidation.h"

// Session-owned byte cache. The caller supplies a private temporary regular file;
// this object duplicates the descriptor and never owns or removes the caller's path.
// The fixed-size slots make the disk allocation bounded even for distant seeks.
// This is a storage primitive, not a network source or a media-time mapping.
class SessionByteCache {
public:
    struct Range { uint64_t start, end; }; // half-open byte offsets
    struct Snapshot { uint64_t revision; std::vector<Range> ranges; };
    struct WriteResult { size_t stored; bool ioError; bool blocked = false; };
    enum class ProtectResult { Protected, Missing, TooLarge, Invalid, Busy };

    SessionByteCache(int fd, size_t capacityBytes, size_t blockBytes = 256 * 1024,
                     std::shared_ptr<SessionCacheInvalidation> invalidation = {});
    ~SessionByteCache();
    SessionByteCache(const SessionByteCache&) = delete;
    SessionByteCache& operator=(const SessionByteCache&) = delete;

    bool valid() const;
    // Usable slot bytes after filesystem metadata headroom and alignment.
    size_t capacityBytes() const noexcept { return slotCount_ * blockBytes_; }
    // Atomically validate and protect already-cached byte ranges from eviction.
    // The request leaves at least reserveSlots outside this protection; those
    // slots can still be held by a transient read/write. Never wait for a busy
    // cache. On failure the previous protection remains active; callers must
    // explicitly release it when its playback timeline is no longer current.
    ProtectResult protectRanges(std::vector<Range> ranges, size_t reserveSlots, bool* changed = nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
    // Experimental reservation: the ranges may include bytes not downloaded
    // yet. Success protects future slots but never asserts that bytes exist or
    // that the associated media is playable. The caller owns replacement and
    // release on seek, track/source changes, cancellation and budget failure.
    ProtectResult reserveFutureRangesForTest(std::vector<Range> ranges, size_t reserveSlots,
                                             bool* changed = nullptr);
#endif
    // Atomically add future demand to the current protection. A budget failure
    // leaves the current protection intact; it does not release an old reader.
    // Reservation does not prove that the bytes are present or decodable.
    ProtectResult reserveFutureUnion(std::vector<Range> ranges, size_t reserveSlots,
                                     bool* changed = nullptr);
    bool clearProtection();
    // The active reader may protect its current range. A write returns partial
    // progress if all remaining slots are protected; the caller must fetch any
    // omitted bytes through the ordinary source path.
    WriteResult write(uint64_t offset, const void* data, size_t length, Range protectedRange,
                      Range pendingRange = {0, 0});
    // A miss or I/O failure is never presented as a cache hit. On failure the
    // destination is unspecified; callers must discard it and read the source.
    bool read(uint64_t offset, void* data, size_t length);
    // Optional, bounded backfill read. Busy locks, cold pages, unsupported
    // filesystems and any short/error result are all treated as unavailable;
    // callers must discard the whole destination unless true is returned.
    bool tryReadResident(uint64_t offset, void* data, size_t length);
#ifdef PLAYBACK_DIAGNOSTICS
    // Test-only simulation of a missing byte interval within one cache block.
    bool omitForTest(uint64_t offset, size_t length);
#endif
    std::vector<Range> ranges() const;
    // Capture the ranges and their revision under the same lock. A consumer
    // must discard calculated results if later writes or eviction change it.
    Snapshot snapshot() const;
    // Tests whether every byte from a prior snapshot is still resident. Unlike
    // revision equality, appending unrelated bytes does not invalidate it.
    // This is an instantaneous check, not a lease against a later eviction.
    bool coversSnapshot(const Snapshot& snapshot) const;
    // Return the full contiguous range at or before/after offset, including
    // ranges spanning multiple slots. These queries do not update LRU order.
    bool rangeBefore(uint64_t offset, Range& result) const;
    bool rangeAfter(uint64_t offset, Range& result) const;
    size_t allocatedBytes() const;
    // Reset metadata only; file slots may be reused without exposing old bytes.
    void clear();
    bool hasEvicted() const;
    uint64_t revision() const;

private:
    struct Interval { size_t begin, end; };
    struct Block {
        size_t slot = 0;
        uint64_t access = 0;
        std::vector<Interval> valid;
    };
    bool covers(const Block& block, size_t begin, size_t end) const;
    ProtectResult setProtection(std::vector<Range> ranges, size_t reserveSlots, bool requirePresent,
                                bool* changed, bool preserveExisting = false);
    bool isProtectedBlock(uint64_t key) const;
    void mark(Block& block, size_t begin, size_t end);
    bool acquire(uint64_t key, Range protectedRange, Range writeRange, Range pendingRange, size_t& slot);
    void discard(uint64_t key);
    void addRange(uint64_t start, uint64_t end);
    void removeRange(uint64_t start, uint64_t end);
    void resetLocked();

    int fd_ = -1;
    size_t blockBytes_ = 0, slotCount_ = 0;
    uint64_t access_ = 0;
    uint64_t revision_ = 0;
    bool evicted_ = false;
    std::shared_ptr<SessionCacheInvalidation> invalidation_;
    mutable std::mutex mutex_;
    std::map<uint64_t, Block> blocks_;
    // A sorted, coalesced index mirrors valid bytes in blocks_. It makes media
    // sample lookups logarithmic even when a large file is fully contiguous.
    std::map<uint64_t, uint64_t> ranges_;
    // Sorted, coalesced logical block indices (half-open), protected while
    // holding mutex_. This is separate from the transient reader protection.
    std::vector<Range> protectedBlocks_;
    std::vector<size_t> freeSlots_;
};
