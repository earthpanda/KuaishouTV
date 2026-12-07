#include "session_byte_cache.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <iterator>
#include <limits>
#include <utility>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#if defined(PLAYBACK_DIAGNOSTICS) && defined(PLAYBACK_CACHE_TRACE_ANDROID)
#include <android/log.h>
#include <atomic>
#include <cstdlib>
#endif
#ifndef RWF_NOWAIT
#define RWF_NOWAIT 0x00000008
#endif

namespace {
bool validRange(uint64_t offset, size_t length) {
    return length <= std::numeric_limits<uint64_t>::max() - offset;
}

bool transfer(int fd, bool writing, size_t offset, void* data, size_t size) {
    auto* bytes = static_cast<unsigned char*>(data);
    size_t done = 0;
    while (done < size) {
        const auto result = writing
            ? pwrite(fd, bytes + done, size - done, static_cast<off_t>(offset + done))
            : pread(fd, bytes + done, size - done, static_cast<off_t>(offset + done));
        if (result < 0 && errno == EINTR) continue;
        if (result <= 0) return false;
        done += static_cast<size_t>(result);
    }
    return true;
}
}

SessionByteCache::SessionByteCache(int fd, size_t capacityBytes, size_t blockBytes,
                                   std::shared_ptr<SessionCacheInvalidation> invalidation)
    : invalidation_(std::move(invalidation)) {
    struct stat info{};
    if (fd < 0 || fstat(fd, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size != 0 ||
        blockBytes == 0 || capacityBytes < blockBytes ||
        capacityBytes > static_cast<uint64_t>(std::numeric_limits<off_t>::max())) return;
    auto slots = capacityBytes / blockBytes;
    // The filesystem can account metadata in st_blocks in addition to the
    // payload. Keep at least one whole slot, or roughly one percent, as headroom
    // for realistic disk budgets. Tiny capacities are useful for unit fixtures.
    if (capacityBytes >= 1024 * 1024) {
        const size_t reserve = std::max(blockBytes, capacityBytes / 100);
        const size_t reserveSlots = reserve / blockBytes + (reserve % blockBytes != 0);
        if (reserveSlots >= slots) return;
        slots -= reserveSlots;
    }
    if (slots > 65536) return; // Limit both metadata and slot scanning independently of input.
    const int owned = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (owned < 0) return;
    try {
        freeSlots_.reserve(slots);
        for (size_t i = slots; i > 0; --i) freeSlots_.push_back(i - 1);
    } catch (...) {
        close(owned);
        throw;
    }
    fd_ = owned;
    blockBytes_ = blockBytes;
    slotCount_ = slots;
}

SessionByteCache::~SessionByteCache() { if (fd_ >= 0) close(fd_); }

bool SessionByteCache::valid() const { return fd_ >= 0; }

SessionByteCache::ProtectResult SessionByteCache::protectRanges(std::vector<Range> requested,
                                                               size_t reserveSlots, bool* changed) {
    return setProtection(std::move(requested), reserveSlots, true, changed);
}

#ifdef PLAYBACK_DIAGNOSTICS
SessionByteCache::ProtectResult SessionByteCache::reserveFutureRangesForTest(std::vector<Range> requested,
                                                                            size_t reserveSlots, bool* changed) {
    return setProtection(std::move(requested), reserveSlots, false, changed);
}
#endif

SessionByteCache::ProtectResult SessionByteCache::reserveFutureUnion(std::vector<Range> requested,
                                                                    size_t reserveSlots, bool* changed) {
    return setProtection(std::move(requested), reserveSlots, false, changed, true);
}

SessionByteCache::ProtectResult SessionByteCache::setProtection(std::vector<Range> requested,
        size_t reserveSlots, bool requirePresent, bool* changed, bool preserveExisting) {
    if (changed) *changed = false;
    // Bound work and allocation even when a media index is malformed.
    if (requested.empty() || requested.size() > 8192) return ProtectResult::Invalid;
    for (const auto& range : requested)
        if (range.start >= range.end) return ProtectResult::Invalid;
    std::sort(requested.begin(), requested.end(), [](const Range& a, const Range& b) {
        return a.start < b.start || (a.start == b.start && a.end < b.end);
    });
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return ProtectResult::Busy;
    if (!valid() || !blockBytes_ || reserveSlots > slotCount_) return ProtectResult::Invalid;
    std::vector<Range> blocks;
    blocks.reserve(requested.size());
    size_t used = 0;
    for (const auto& range : requested) {
        if (requirePresent) {
            auto after = ranges_.upper_bound(range.start);
            if (after == ranges_.begin()) return ProtectResult::Missing;
            const auto before = std::prev(after);
            if (before->first > range.start || before->second < range.end) return ProtectResult::Missing;
        }
        const uint64_t first = range.start / blockBytes_;
        const uint64_t last = (range.end - 1) / blockBytes_ + 1;
        if (!blocks.empty() && first <= blocks.back().end) {
            const auto added = last > blocks.back().end ? last - blocks.back().end : 0;
            if (added > slotCount_ - reserveSlots - used) return ProtectResult::TooLarge;
            used += static_cast<size_t>(added);
            blocks.back().end = std::max(blocks.back().end, last);
        } else {
            const auto added = last - first;
            if (added > slotCount_ - reserveSlots - used) return ProtectResult::TooLarge;
            used += static_cast<size_t>(added);
            blocks.push_back({first, last});
        }
    }
    if (preserveExisting && !protectedBlocks_.empty()) {
        // Both lists are already sorted and measured in block indices. Merge
        // under the same lock that protects eviction and retain the old list
        // if the combined demand does not fit the real slot budget.
        std::vector<Range> combined;
        combined.reserve(blocks.size() + protectedBlocks_.size());
        std::merge(blocks.begin(), blocks.end(), protectedBlocks_.begin(), protectedBlocks_.end(),
                   std::back_inserter(combined), [](const Range& a, const Range& b) {
                       return a.start < b.start || (a.start == b.start && a.end < b.end);
                   });
        blocks.clear();
        used = 0;
        for (const auto& range : combined) {
            if (!blocks.empty() && range.start <= blocks.back().end) {
                const auto added = range.end > blocks.back().end ? range.end - blocks.back().end : 0;
                if (added > slotCount_ - reserveSlots - used) return ProtectResult::TooLarge;
                used += static_cast<size_t>(added);
                blocks.back().end = std::max(blocks.back().end, range.end);
            } else {
                const auto added = range.end - range.start;
                if (added > slotCount_ - reserveSlots - used) return ProtectResult::TooLarge;
                used += static_cast<size_t>(added);
                blocks.push_back(range);
            }
        }
    }
    const bool differs = blocks.size() != protectedBlocks_.size() ||
        !std::equal(blocks.begin(), blocks.end(), protectedBlocks_.begin(),
            [](const Range& a, const Range& b) { return a.start == b.start && a.end == b.end; });
    if (differs) protectedBlocks_ = std::move(blocks);
    if (changed) *changed = differs;
    return ProtectResult::Protected;
}

bool SessionByteCache::clearProtection() {
    std::lock_guard<std::mutex> lock(mutex_);
    const bool changed = !protectedBlocks_.empty();
    protectedBlocks_.clear();
    return changed;
}

bool SessionByteCache::covers(const Block& block, size_t begin, size_t end) const {
    return std::any_of(block.valid.begin(), block.valid.end(), [begin, end](const Interval& part) {
        return part.begin <= begin && part.end >= end;
    });
}

bool SessionByteCache::isProtectedBlock(uint64_t key) const {
    const auto after = std::upper_bound(protectedBlocks_.begin(), protectedBlocks_.end(), key,
        [](uint64_t block, const Range& range) { return block < range.start; });
    return after != protectedBlocks_.begin() && key < std::prev(after)->end;
}

void SessionByteCache::mark(Block& block, size_t begin, size_t end) {
    auto it = block.valid.begin();
    while (it != block.valid.end() && it->end < begin) ++it;
    while (it != block.valid.end() && it->begin <= end) {
        begin = std::min(begin, it->begin);
        end = std::max(end, it->end);
        it = block.valid.erase(it);
    }
    block.valid.insert(it, {begin, end});
}

void SessionByteCache::discard(uint64_t key) {
    const auto it = blocks_.find(key);
    if (it == blocks_.end()) return;
    if (!it->second.valid.empty() && invalidation_) invalidation_->notify();
    const uint64_t start = key * blockBytes_;
    const uint64_t end = start > UINT64_MAX - blockBytes_ ? UINT64_MAX : start + blockBytes_;
    try { removeRange(start, end); }
    catch (...) { resetLocked(); throw; }
    freeSlots_.push_back(it->second.slot);
    blocks_.erase(it);
}

void SessionByteCache::addRange(uint64_t start, uint64_t end) {
    auto next = ranges_.lower_bound(start);
    if (next != ranges_.begin()) {
        auto previous = std::prev(next);
        if (previous->second >= start) {
            previous->second = std::max(previous->second, end);
            while (next != ranges_.end() && next->first <= previous->second) {
                previous->second = std::max(previous->second, next->second);
                next = ranges_.erase(next);
            }
            return;
        }
    }
    auto inserted = ranges_.emplace_hint(next, start, end);
    inserted->second = std::max(inserted->second, end);
    next = std::next(inserted);
    while (next != ranges_.end() && next->first <= inserted->second) {
        inserted->second = std::max(inserted->second, next->second);
        next = ranges_.erase(next);
    }
}

void SessionByteCache::removeRange(uint64_t start, uint64_t end) {
    auto it = ranges_.upper_bound(start);
    if (it != ranges_.begin()) --it;
    while (it != ranges_.end() && it->first < end) {
        if (it->second <= start) { ++it; continue; }
        if (it->first < start) {
            if (it->second > end) {
                ranges_.emplace(end, it->second); // allocate before changing the original interval
                it->second = start;
                return;
            }
            it->second = start;
            ++it;
        } else if (it->second > end) {
            auto tail = ranges_.extract(it);
            tail.key() = end;
            ranges_.insert(std::move(tail));
            return;
        } else {
            it = ranges_.erase(it);
        }
    }
}

void SessionByteCache::resetLocked() {
    if (!ranges_.empty() && invalidation_) invalidation_->notify();
    blocks_.clear();
    ranges_.clear();
    protectedBlocks_.clear();
    freeSlots_.clear();
    for (size_t i = slotCount_; i > 0; --i) freeSlots_.push_back(i - 1);
    evicted_ = false;
    ++revision_;
}

bool SessionByteCache::acquire(uint64_t key, Range protectedRange, Range writeRange, Range pendingRange, size_t& slot) {
    auto it = blocks_.find(key);
    if (it != blocks_.end()) { slot = it->second.slot; return true; }
    if (freeSlots_.empty()) {
        auto oldest = blocks_.end();
        for (auto candidate = blocks_.begin(); candidate != blocks_.end(); ++candidate) {
            if (isProtectedBlock(candidate->first)) continue;
            const uint64_t start = candidate->first * blockBytes_;
            const uint64_t end = start > std::numeric_limits<uint64_t>::max() - blockBytes_
                ? std::numeric_limits<uint64_t>::max() : start + blockBytes_;
            if (protectedRange.start < protectedRange.end &&
                start < protectedRange.end && protectedRange.start < end) continue;
            if (writeRange.start < writeRange.end &&
                start < writeRange.end && writeRange.start < end) continue;
            if (pendingRange.start < pendingRange.end &&
                start < pendingRange.end && pendingRange.start < end) continue;
            if (oldest == blocks_.end() || candidate->second.access < oldest->second.access) oldest = candidate;
        }
        if (oldest == blocks_.end()) return false;
#if defined(PLAYBACK_DIAGNOSTICS) && defined(PLAYBACK_CACHE_TRACE_ANDROID)
        // Bounded, opt-in evidence for correlating cache eviction and demux reads.
        static std::atomic<unsigned> evictionTraceCount{0};
        if (std::getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") && evictionTraceCount.fetch_add(1) < 256)
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=test_block_evicted start=%llu end=%llu incoming=%llu read=%llu pending_start=%llu pending_end=%llu",
                static_cast<unsigned long long>(oldest->first * blockBytes_),
                static_cast<unsigned long long>((oldest->first + 1) * blockBytes_),
                static_cast<unsigned long long>(key * blockBytes_),
                static_cast<unsigned long long>(protectedRange.start),
                static_cast<unsigned long long>(pendingRange.start),
                static_cast<unsigned long long>(pendingRange.end));
#endif
        discard(oldest->first);
        evicted_ = true;
        ++revision_;
    }
    slot = freeSlots_.back();
    Block fresh;
    fresh.slot = slot;
    fresh.access = ++access_;
    blocks_.emplace(key, std::move(fresh));
    freeSlots_.pop_back();
    return true;
}

SessionByteCache::WriteResult SessionByteCache::write(uint64_t offset, const void* data,
                                                      size_t length, Range protectedRange, Range pendingRange) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!valid() || (!data && length) || !validRange(offset, length)) return {0, true};
    const auto* bytes = static_cast<const unsigned char*>(data);
    size_t done = 0;
    while (done < length) {
        const uint64_t position = offset + done;
        const uint64_t key = position / blockBytes_;
        const size_t within = static_cast<size_t>(position % blockBytes_);
        const size_t count = std::min(length - done, blockBytes_ - within);
        size_t slot = 0;
        if (!acquire(key, protectedRange, {offset, offset + length}, pendingRange, slot)) return {done, false, true};
        auto& block = blocks_.at(key);
        if (isProtectedBlock(key) && block.valid.size() >= 128) {
            size_t merged = 0;
            for (const auto& interval : block.valid)
                if (interval.end >= within && interval.begin <= within + count) ++merged;
            // Do not write a new disjoint fragment that would force the
            // metadata limit to discard currently protected evidence.
            if (block.valid.size() - merged + 1 > 128) return {done, false};
        }
        if (!transfer(fd_, true, slot * blockBytes_ + within,
                      const_cast<unsigned char*>(bytes + done), count)) {
            discard(key); // A partial overwrite cannot be reported as previously valid.
            ++revision_;
            return {done, true};
        }
        try { mark(block, within, within + count); addRange(position, position + count); }
        catch (...) { discard(key); ++revision_; throw; }
        if (block.valid.size() > 128) {
            // A hostile fragmented stream must not make metadata grow without bound.
            discard(key);
            ++revision_;
            return {done, false};
        }
        block.access = ++access_;
        ++revision_;
        done += count;
    }
    return {done, false};
}

bool SessionByteCache::read(uint64_t offset, void* data, size_t length) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!valid() || (!data && length) || !validRange(offset, length)) return false;
    size_t done = 0;
    while (done < length) {
        const uint64_t position = offset + done;
        const auto it = blocks_.find(position / blockBytes_);
        const size_t within = static_cast<size_t>(position % blockBytes_);
        const size_t count = std::min(length - done, blockBytes_ - within);
        if (it == blocks_.end() || !covers(it->second, within, within + count)) return false;
        done += count;
    }
    done = 0;
    auto* bytes = static_cast<unsigned char*>(data);
    while (done < length) {
        const uint64_t position = offset + done;
        auto it = blocks_.find(position / blockBytes_);
        const size_t within = static_cast<size_t>(position % blockBytes_);
        const size_t count = std::min(length - done, blockBytes_ - within);
        if (!transfer(fd_, false, it->second.slot * blockBytes_ + within, bytes + done, count)) {
            discard(it->first);
            ++revision_;
            return false;
        }
        it->second.access = ++access_;
        done += count;
    }
    return true;
}

#ifdef PLAYBACK_DIAGNOSTICS
bool SessionByteCache::omitForTest(uint64_t offset, size_t length) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!valid() || !length || !validRange(offset, length)) return false;
    const uint64_t key = offset / blockBytes_;
    const size_t begin = static_cast<size_t>(offset % blockBytes_);
    if (length > blockBytes_ - begin) return false;
    auto it = blocks_.find(key);
    if (it == blocks_.end() || !covers(it->second, begin, begin + length)) return false;
    try {
        std::vector<Interval> retained;
        retained.reserve(it->second.valid.size() + 1);
        for (const auto& part : it->second.valid) {
            if (part.end <= begin || part.begin >= begin + length) retained.push_back(part);
            else {
                if (part.begin < begin) retained.push_back({part.begin, begin});
                if (part.end > begin + length) retained.push_back({begin + length, part.end});
            }
        }
        removeRange(offset, offset + length);
        it->second.valid = std::move(retained);
        ++revision_;
        if (invalidation_) invalidation_->notify();
        return true;
    } catch (...) {
        resetLocked(); // Never leave contradictory validity metadata in a diagnostic run.
        return false;
    }
}
#endif

bool SessionByteCache::tryReadResident(uint64_t offset, void* data, size_t length) {
    constexpr size_t kMaxRead = 64 * 1024;
    if (!data || !length || length > kMaxRead || !validRange(offset, length)) return false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || !valid()) return false;
    size_t done = 0;
    auto* bytes = static_cast<unsigned char*>(data);
    while (done < length) {
        const uint64_t position = offset + done;
        const auto it = blocks_.find(position / blockBytes_);
        const size_t within = static_cast<size_t>(position % blockBytes_);
        const size_t count = std::min(length - done, blockBytes_ - within);
        if (it == blocks_.end() || !covers(it->second, within, within + count)) return false;
#ifdef __NR_preadv2
        struct iovec iov { bytes + done, count };
        const uint64_t fileOffset = it->second.slot * blockBytes_ + within;
        const auto result = syscall(__NR_preadv2, fd_, &iov, 1,
                                    static_cast<unsigned long>(fileOffset),
                                    static_cast<unsigned long>(fileOffset >> 32), RWF_NOWAIT);
        if (result != static_cast<ssize_t>(count)) return false;
#else
        return false;
#endif
        done += count;
    }
    return true;
}

std::vector<SessionByteCache::Range> SessionByteCache::ranges() const {
    return snapshot().ranges;
}

SessionByteCache::Snapshot SessionByteCache::snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    Snapshot result{revision_, {}};
    result.ranges.reserve(ranges_.size());
    for (const auto& item : ranges_) result.ranges.push_back({item.first, item.second});
    return result;
}

bool SessionByteCache::coversSnapshot(const Snapshot& snapshot) const {
    std::lock_guard<std::mutex> lock(mutex_);
    for (size_t i = 0; i < snapshot.ranges.size(); ++i) {
        const auto& range = snapshot.ranges[i];
        if (range.start >= range.end || (i && snapshot.ranges[i - 1].end >= range.start)) return false;
        auto it = ranges_.upper_bound(range.start);
        if (it == ranges_.begin()) return false;
        --it;
        if (it->first > range.start || it->second < range.end) return false;
    }
    return true;
}

bool SessionByteCache::rangeAfter(uint64_t offset, Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!valid()) return false;
    auto it = ranges_.upper_bound(offset);
    if (it != ranges_.begin()) {
        auto previous = std::prev(it);
        if (previous->second > offset) it = previous;
    }
    if (it == ranges_.end()) return false;
    result = {it->first, it->second};
    return true;
}

bool SessionByteCache::rangeBefore(uint64_t offset, Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!valid()) return false;
    auto it = ranges_.upper_bound(offset);
    if (it == ranges_.begin()) return false;
    --it;
    result = {it->first, it->second};
    return true;
}

size_t SessionByteCache::allocatedBytes() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return (slotCount_ - freeSlots_.size()) * blockBytes_;
}

void SessionByteCache::clear() {
    std::lock_guard<std::mutex> lock(mutex_);
    resetLocked();
}

bool SessionByteCache::hasEvicted() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return evicted_;
}

uint64_t SessionByteCache::revision() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return revision_;
}
