#pragma once

#include "session_origin_guard.h"
#include "session_sparse_cache.h"
#include "session_cache_write_observer.h"
#include "session_cache_progress.h"

#include <cstdint>
#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#ifdef PLAYBACK_DIAGNOSTICS
#include <array>
#include <bitset>
#endif

// A demand owner may cancel without acquiring the cache lock. The ticket does
// not extend the lifetime of the session's wakeup or cache resources.
class SessionCacheDemandTicket {
public:
    // Committing means resolution has claimed this ticket: the caller must
    // wait for that result, then either retry or handle a completed handoff.
    // WakeFailed still cancels the ticket, but requires reporting the failed
    // wakeup; Finished cannot cancel an already replaced/committed request.
    enum class CancelResult { Cancelled, WakeFailed, Committing, Finished };
    uint64_t id() const noexcept { return id_; }
    CancelResult cancel() noexcept;

private:
    friend class SessionCacheCoordinator;
    enum class State : uint8_t { Pending, Committing, Cancelled, Finished };
    static_assert(std::atomic<State>::is_always_lock_free, "demand cancellation must not lock");
    SessionCacheDemandTicket(uint64_t id, std::shared_ptr<SessionCacheProgress> progress)
        : id_(id), progress_(std::move(progress)) {}
    bool claim() noexcept;
    void rollback() noexcept;
    void finish() noexcept;
    bool cancelled() const noexcept;
    const uint64_t id_;
    const std::weak_ptr<SessionCacheProgress> progress_;
    std::atomic<State> state_{State::Pending};
};

// Owns one source generation. A rejected response permanently invalidates its
// cache; callers must handle fallback/failure outside this class. Body writes
// require the token from their own accepted HTTP response. The source callback
// must still deliver headers before that response's first body buffer.
class SessionCacheCoordinator {
public:
    enum class Result { Ok, Rejected, StaleResponse, Invalid, Missing, Capacity, IoError, WouldBlock };
    enum class Failure { None, UncacheableOrigin, ChangedOrigin, InvalidResponse, InvalidBody,
                         MissingIdentity, OffsetMismatch, Capacity, StorageUnavailable, StorageIo,
                         RequestExhausted, Internal, IndexUnavailable };
    struct Admission { Result result; SessionOriginGuard::Result verdict; uint64_t token; };

    explicit SessionCacheCoordinator(size_t capacityBytes,
        std::shared_ptr<SessionCacheInvalidation> invalidation = {});
    bool attach(int fd);
    bool isAttached() const;
    // Creates a private temporary file in the app's cache directory and unlinks
    // it immediately. The owned descriptor keeps it alive until session release.
    bool attachTemporaryFile(const std::string& cacheDirectory);
    // Optional session-scoped diagnostic observer; does not own the observer.
    void setWriteObserver(const std::weak_ptr<SessionCacheWriteObserver>& observer);
    // Call before starting each HTTP request. The first response may arrive
    // before attach(); zero means the session is closed.
    uint64_t beginRequest();
    Admission beginResponse(uint64_t request, const SessionOriginGuard::Response& response);
    Result write(uint64_t token, uint64_t offset, const void* data, size_t size, size_t* available = nullptr);
    // Check the source's reported offset under the same lock as the request
    // identity; a late request must never invalidate the new request's cache.
    Result writeFromSource(uint64_t token, uint64_t sourceOffset, bool validOffset,
                           uint64_t offset, const void* data, size_t size, size_t* available = nullptr);
    // One block-bounded segment: WouldBlock means no bytes were accepted and
    // a caller may retry after the protected slots make progress.
    Result writeFromSourceChunk(uint64_t token, uint64_t sourceOffset, bool validOffset,
                               uint64_t offset, const void* data, size_t size, size_t* available = nullptr,
                               SessionByteCache::Range pendingRange = {0, 0});
    Result read(uint64_t offset, void* data, size_t size, size_t* remaining = nullptr);
    bool tryReadResident(uint64_t offset, void* data, size_t size);
#ifdef PLAYBACK_DIAGNOSTICS
    bool omitForTest(uint64_t offset, size_t size);
    // Called with the coordinator lock held, after a demand is claimed.
    // Test code must not re-enter the coordinator.
    void setDemandClaimHookForTest(void (*hook)(void*) noexcept, void* data);
    // Isolated experiment: atomically check the accepted request and copy a
    // bounded, fully observed memory prefix without waiting for disk I/O.
    bool tryReadBootstrap(uint64_t request, void* data, size_t size);
#endif
    bool snapshot(SessionByteCache::Snapshot& result) const;
    // Skip this projection when an I/O operation owns the session lock; the
    // next tick will request a fresh snapshot instead of blocking shutdown.
    bool trySnapshot(SessionByteCache::Snapshot& result) const;
    // The effective slot budget may be smaller than the requested capacity.
    // Busy, unattached and closed sessions return false without modifying result.
    bool tryCapacityBytes(size_t& result) const;
    // Protect only within this live source generation. Callers own timeline
    // invalidation and must retry clearing if this nonblocking operation is busy.
    SessionByteCache::ProtectResult tryProtectRanges(std::vector<SessionByteCache::Range> ranges, size_t reserveSlots);
#ifdef PLAYBACK_DIAGNOSTICS
    SessionByteCache::ProtectResult tryReserveFutureForTest(std::vector<SessionByteCache::Range> ranges,
                                                            size_t reserveSlots);
#endif
    // A pending request temporarily
    // gates segmented writes while preserving the previous protection. A ready
    // target is unioned with it; the owner must only replace the union after
    // proving old consumers have stopped. Tokens invalidate late completions.
    // WakeFailed means completion already took effect but the writer could
    // not be signalled. Do not retry that token; report the channel failure.
    enum class DemandResult { Ok, Busy, Stale, Unavailable, TooLarge, Cancelled, WakeFailed };
    DemandResult tryBeginDemand(uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket = nullptr);
    // A tentative demand coexists with the current demand until the caller
    // knows whether a new operation was accepted. Its cancellation never
    // invalidates the old ticket. Both demands gate segmented writes.
    DemandResult tryBeginTentativeDemand(uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket);
    DemandResult tryResolveTentativeDemand(uint64_t token, std::vector<SessionByteCache::Range> ranges,
                                           size_t reserveSlots);
    DemandResult tryAbortTentativeDemand(uint64_t token);
    DemandResult tryResolveDemand(uint64_t token, std::vector<SessionByteCache::Range> ranges,
                                  size_t reserveSlots);
    DemandResult tryAbortDemand(uint64_t token);
    // Terminal demand decision for the current token only. This invalidates
    // cache bytes and wakes waiters; the session owner must initiate fallback.
    DemandResult tryFailDemand(uint64_t token, Failure reason);
    bool tryClearProtection();
    // The element holds the returned reference while waiting; closing this
    // session signals it so the caller can recheck request and cancellation.
    std::shared_ptr<SessionCacheProgress> progress();
    void signalProgress();
    // Valid only for this live, identity-checked session and at this instant.
    bool coversSnapshot(const SessionByteCache::Snapshot& snapshot) const;
    // Nonblocking version for the playback control thread. False means busy;
    // on true, covered is the current session's answer.
    bool tryCoversSnapshot(const SessionByteCache::Snapshot& snapshot, bool& covered) const;
    bool revision(uint64_t& result) const;
    bool rangeBefore(uint64_t offset, SessionByteCache::Range& result) const;
    bool rangeAfter(uint64_t offset, SessionByteCache::Range& result) const;
    bool hasEvicted() const;
    void protectRead(uint64_t offset);
    // First failure is retained for diagnostics and fallback; normal session
    // cancellation is not reported as a cache failure.
    void reject(Failure failure);
    Failure failure() const;
    bool isCancelled() const;
    // True only after this failed session has actually returned a read error;
    // ordinary cancellation or a cache miss is not a failure signal.
    bool readFailureObserved() const;
    void recordReadException();
    void cancel();

private:
    static Result translate(SessionSparseCache::Result result);
    Result writeSource(uint64_t token, uint64_t sourceOffset, bool validOffset, uint64_t offset,
                       const void* data, size_t size, size_t* available, bool segmented,
                       SessionByteCache::Range pendingRange);
    Result writeLocked(uint64_t token, uint64_t offset, const void* data, size_t size,
                       size_t* available, bool segmented = false, SessionByteCache::Range pendingRange = {0, 0});
    bool signalProgressLocked() noexcept;
    void reapCancelledDemandLocked() noexcept;
    DemandResult beginDemand(uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket, bool tentative);
    DemandResult resolveDemand(uint64_t token, std::vector<SessionByteCache::Range> ranges,
                               size_t reserveSlots, bool tentative);
    DemandResult abortDemand(uint64_t token, bool tentative);
    bool closeCacheLocked();
    mutable std::mutex mutex_;
    std::shared_ptr<SessionCacheInvalidation> invalidation_;
    SessionSparseCache cache_;
    std::shared_ptr<SessionCacheProgress> progress_;
    std::weak_ptr<SessionCacheWriteObserver> writeObserver_;
    SessionOriginGuard origin_;
    bool attached_ = false;
    bool rejected_ = false;
    bool responseActive_ = false;
    bool readFailureObserved_ = false;
    Failure failure_ = Failure::None;
    uint64_t request_ = 0;
    uint64_t responseStart_ = 0;
    uint64_t responseEnd_ = 0; // exclusive; zero denotes an unbounded 200 body
    uint64_t demandEpoch_ = 0;
    uint64_t pendingDemand_ = 0;
    std::shared_ptr<SessionCacheDemandTicket> pendingTicket_;
    uint64_t tentativeDemand_ = 0;
    std::shared_ptr<SessionCacheDemandTicket> tentativeTicket_;
#ifdef PLAYBACK_DIAGNOSTICS
    void (*demandClaimHookForTest_)(void*) noexcept = nullptr;
    void* demandClaimHookDataForTest_ = nullptr;
    // Test candidate only: an additional 4 KiB per session, independent of
    // disk eviction. Never advertised as media-time coverage.
    std::array<unsigned char, 4096> bootstrapBytes_{};
    std::bitset<4096> bootstrapPresent_{};
#endif
};
