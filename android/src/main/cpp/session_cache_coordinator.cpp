#include "session_cache_coordinator.h"

#include <limits>
#include <utility>
#include <cstdlib>
#include <algorithm>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include <vector>

SessionCacheDemandTicket::CancelResult SessionCacheDemandTicket::cancel() noexcept {
    auto state = state_.load(std::memory_order_acquire);
    for (;;) {
        if (state == State::Committing) return CancelResult::Committing;
        if (state == State::Finished) return CancelResult::Finished;
        // A concurrent or previous cancellation may still be signalling, or
        // its wakeup may have failed. Each caller must observe its own signal
        // result rather than interpreting the Cancelled state as a wakeup.
        if (state == State::Cancelled || state_.compare_exchange_weak(state, State::Cancelled,
                std::memory_order_acq_rel, std::memory_order_acquire)) {
            auto progress = progress_.lock();
            if (!progress) {
                auto cancelled = State::Cancelled;
                state_.compare_exchange_strong(cancelled, State::Finished,
                    std::memory_order_acq_rel, std::memory_order_acquire);
                return CancelResult::Finished;
            }
            return progress->notify() ? CancelResult::Cancelled : CancelResult::WakeFailed;
        }
    }
}

bool SessionCacheDemandTicket::claim() noexcept {
    auto expected = State::Pending;
    return state_.compare_exchange_strong(expected, State::Committing,
        std::memory_order_acq_rel, std::memory_order_acquire);
}

void SessionCacheDemandTicket::rollback() noexcept { state_.store(State::Pending, std::memory_order_release); }
void SessionCacheDemandTicket::finish() noexcept { state_.store(State::Finished, std::memory_order_release); }
bool SessionCacheDemandTicket::cancelled() const noexcept {
    return state_.load(std::memory_order_acquire) == State::Cancelled;
}

SessionCacheCoordinator::SessionCacheCoordinator(size_t capacityBytes,
    std::shared_ptr<SessionCacheInvalidation> invalidation)
    : invalidation_(std::move(invalidation)), cache_(capacityBytes, invalidation_) {}

bool SessionCacheCoordinator::signalProgressLocked() noexcept {
    return !progress_ || progress_->notify();
}

bool SessionCacheCoordinator::closeCacheLocked() {
    if (pendingTicket_) pendingTicket_->finish();
    if (tentativeTicket_) tentativeTicket_->finish();
    pendingTicket_.reset();
    pendingDemand_ = 0;
    tentativeTicket_.reset();
    tentativeDemand_ = 0;
    auto progress = std::move(progress_);
    const bool signalled = !progress || progress->notify();
    cache_.close();
    return signalled;
}

void SessionCacheCoordinator::reapCancelledDemandLocked() noexcept {
    bool changed = false;
    if (pendingTicket_ && pendingTicket_->cancelled()) {
        pendingTicket_->finish();
        pendingTicket_.reset();
        pendingDemand_ = 0;
        changed = true;
    }
    if (tentativeTicket_ && tentativeTicket_->cancelled()) {
        tentativeTicket_->finish();
        tentativeTicket_.reset();
        tentativeDemand_ = 0;
        changed = true;
    }
    if (changed) signalProgressLocked();
}

std::shared_ptr<SessionCacheProgress> SessionCacheCoordinator::progress() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rejected_ || !attached_) return {};
    if (!progress_) {
        auto progress = std::make_shared<SessionCacheProgress>();
        if (!progress->valid()) return {};
        progress_ = std::move(progress);
    }
    return progress_;
}

void SessionCacheCoordinator::signalProgress() {
    std::lock_guard<std::mutex> lock(mutex_);
    signalProgressLocked();
}

bool SessionCacheCoordinator::attach(int fd) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (attached_ || rejected_) return false;
    attached_ = cache_.attach(fd);
    return attached_;
}

bool SessionCacheCoordinator::isAttached() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return attached_ && !rejected_;
}

void SessionCacheCoordinator::setWriteObserver(const std::weak_ptr<SessionCacheWriteObserver>& observer) {
    std::lock_guard<std::mutex> lock(mutex_);
    writeObserver_ = observer;
}

bool SessionCacheCoordinator::attachTemporaryFile(const std::string& cacheDirectory) {
    if (cacheDirectory.empty() || cacheDirectory.front() != '/' ||
        cacheDirectory.find('\0') != std::string::npos) return false;
    std::string name = cacheDirectory;
    if (name.back() != '/') name.push_back('/');
    name += ".playback-session-XXXXXX";
    std::vector<char> path(name.begin(), name.end());
    path.push_back('\0');
    const int fd = mkstemp(path.data());
    if (fd < 0) return false;
    // No named file survives a process death; keep the fd alive in this session.
    const bool unlinked = unlink(path.data()) == 0;
    const bool closeOnExec = fcntl(fd, F_SETFD, FD_CLOEXEC) == 0;
    bool attached = false;
    if (unlinked && closeOnExec) {
        try { attached = attach(fd); } catch (...) { close(fd); throw; }
    }
    close(fd);
    return attached;
}

uint64_t SessionCacheCoordinator::beginRequest() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rejected_ || request_ == std::numeric_limits<uint64_t>::max()) {
        if (!rejected_) failure_ = Failure::RequestExhausted;
        rejected_ = true;
        responseActive_ = false;
        closeCacheLocked();
        return 0;
    }
    responseActive_ = false;
    ++request_;
    signalProgressLocked();
    return request_;
}

SessionCacheCoordinator::Admission SessionCacheCoordinator::beginResponse(
    uint64_t request, const SessionOriginGuard::Response& response) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rejected_) return {Result::Rejected, SessionOriginGuard::Result::InvalidResponse, 0};
    if (!request || request != request_ || responseActive_)
        return {Result::StaleResponse, SessionOriginGuard::Result::InvalidResponse, 0};
    const auto verdict = origin_.inspect(response);
    if (verdict != SessionOriginGuard::Result::Accept) {
        failure_ = verdict == SessionOriginGuard::Result::Uncacheable ? Failure::UncacheableOrigin :
            verdict == SessionOriginGuard::Result::Changed ? Failure::ChangedOrigin : Failure::InvalidResponse;
        rejected_ = true;
        responseActive_ = false;
        closeCacheLocked();
        return {Result::Rejected, verdict, 0};
    }
    responseStart_ = response.status == 206 ? response.rangeStart : 0;
    responseEnd_ = response.status == 206 ? response.rangeEnd : 0;
    responseActive_ = true;
    return {Result::Ok, verdict, request};
}

SessionCacheCoordinator::Result SessionCacheCoordinator::translate(SessionSparseCache::Result result) {
    switch (result) {
        case SessionSparseCache::Result::Ok: return Result::Ok;
        case SessionSparseCache::Result::Invalid: return Result::Invalid;
        case SessionSparseCache::Result::Missing: return Result::Missing;
        case SessionSparseCache::Result::Capacity: return Result::Capacity;
        case SessionSparseCache::Result::IoError: return Result::IoError;
    }
    return Result::IoError;
}

SessionCacheCoordinator::Result SessionCacheCoordinator::write(uint64_t token, uint64_t offset,
    const void* data, size_t size, size_t* available) {
    std::shared_ptr<SessionCacheWriteObserver> observer;
    Result result;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        result = writeLocked(token, offset, data, size, available);
        if (result == Result::Ok) observer = writeObserver_.lock();
    }
    if (observer) observer->onCacheWrite(offset, data, size);
    return result;
}

SessionCacheCoordinator::Result SessionCacheCoordinator::writeFromSource(uint64_t token,
    uint64_t sourceOffset, bool validOffset, uint64_t offset, const void* data, size_t size, size_t* available) {
    return writeSource(token, sourceOffset, validOffset, offset, data, size, available, false, {0, 0});
}

SessionCacheCoordinator::Result SessionCacheCoordinator::writeFromSourceChunk(uint64_t token,
    uint64_t sourceOffset, bool validOffset, uint64_t offset, const void* data, size_t size, size_t* available,
    SessionByteCache::Range pendingRange) {
    return writeSource(token, sourceOffset, validOffset, offset, data, size, available, true, pendingRange);
}

SessionCacheCoordinator::Result SessionCacheCoordinator::writeSource(uint64_t token,
    uint64_t sourceOffset, bool validOffset, uint64_t offset, const void* data, size_t size,
    size_t* available, bool segmented, SessionByteCache::Range pendingRange) {
    std::shared_ptr<SessionCacheWriteObserver> observer;
    Result result;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (rejected_ || !attached_) return Result::Rejected;
        if (!token || token > request_) {
            failure_ = Failure::MissingIdentity;
            rejected_ = true;
            responseActive_ = false;
            closeCacheLocked();
            return Result::Invalid;
        }
        if (token < request_) return Result::StaleResponse;
        if (!responseActive_ || !validOffset || sourceOffset != offset) {
            failure_ = !responseActive_ ? Failure::InvalidResponse : Failure::OffsetMismatch;
            rejected_ = true;
            responseActive_ = false;
            closeCacheLocked();
            return Result::Invalid;
        }
        result = writeLocked(token, offset, data, size, available, segmented, pendingRange);
        if (result == Result::Ok) observer = writeObserver_.lock();
    }
    if (observer) observer->onCacheWrite(offset, data, size);
    return result;
}

SessionCacheCoordinator::Result SessionCacheCoordinator::writeLocked(uint64_t token, uint64_t offset,
    const void* data, size_t size, size_t* available, bool segmented, SessionByteCache::Range pendingRange) {
    if (rejected_ || !attached_) return Result::Rejected;
    if (!responseActive_ || !token || token != request_) return Result::StaleResponse;
    if (!data || !size || size > std::numeric_limits<uint64_t>::max() - offset ||
        offset < responseStart_ || (responseEnd_ && offset + size > responseEnd_) ||
        (segmented && (size > SessionSparseCache::kBlockBytes - offset % SessionSparseCache::kBlockBytes ||
         pendingRange.start > pendingRange.end ||
         (pendingRange.start < pendingRange.end && pendingRange.end != offset)))) {
        failure_ = Failure::InvalidBody;
        rejected_ = true;
        responseActive_ = false;
        closeCacheLocked();
        return Result::Invalid;
    }
    // Normal and unsegmented writes retain their original behaviour; the
    // segmented writer waits only while an owner has an unresolved demand.
    if (segmented) reapCancelledDemandLocked();
    if (segmented && (pendingDemand_ || tentativeDemand_)) {
        if (available) *available = 0;
        return Result::WouldBlock;
    }
    // Earlier responses have separate identities. Protect only bytes belonging
    // to this response, even when the decoder is still behind its start.
    if (segmented && pendingRange.start < pendingRange.end)
        pendingRange.start = std::max(pendingRange.start, responseStart_);
    bool blocked = false;
    const auto result = translate(cache_.write(offset, data, size, available, segmented ? &blocked : nullptr, pendingRange));
    // A block-bounded segment makes no partial progress when allocation has no
    // evictable slot. Metadata/fragmentation failures remain terminal.
    if (segmented && result == Result::Capacity && blocked) return Result::WouldBlock;
    if (result != Result::Ok) {
        failure_ = result == Result::Capacity ? Failure::Capacity :
            result == Result::IoError ? Failure::StorageIo : Failure::InvalidBody;
        rejected_ = true;
        responseActive_ = false;
        closeCacheLocked();
    }
#ifdef PLAYBACK_DIAGNOSTICS
    else if (offset < bootstrapBytes_.size()) {
        const size_t start = static_cast<size_t>(offset);
        const size_t count = std::min(size, bootstrapBytes_.size() - start);
        std::memcpy(bootstrapBytes_.data() + start, data, count);
        for (size_t i = 0; i < count; ++i) bootstrapPresent_.set(start + i);
    }
#endif
    return result;
}

SessionCacheCoordinator::Result SessionCacheCoordinator::read(uint64_t offset, void* data,
    size_t size, size_t* remaining) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rejected_ || !attached_) {
        if (failure_ != Failure::None) readFailureObserved_ = true;
        return Result::Rejected;
    }
    const auto result = translate(cache_.read(offset, data, size, remaining));
    if (result == Result::IoError) {
        failure_ = Failure::StorageIo;
        readFailureObserved_ = true;
        rejected_ = true;
        responseActive_ = false;
        closeCacheLocked();
    }
    return result;
}

bool SessionCacheCoordinator::tryReadResident(uint64_t offset, void* data, size_t size) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && !rejected_ && attached_ && cache_.tryReadResident(offset, data, size);
}

#ifdef PLAYBACK_DIAGNOSTICS
bool SessionCacheCoordinator::omitForTest(uint64_t offset, size_t size) {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.omitForTest(offset, size);
}

bool SessionCacheCoordinator::tryReadBootstrap(uint64_t request, void* data, size_t size) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || rejected_ || !attached_ || !responseActive_ || request <= 1 ||
        request != request_ || responseStart_ != 0 || !data || !size || size > bootstrapBytes_.size() ||
        (responseEnd_ && size > responseEnd_)) return false;
    for (size_t i = 0; i < size; ++i) if (!bootstrapPresent_.test(i)) return false;
    std::memcpy(data, bootstrapBytes_.data(), size);
    return true;
}
#endif

bool SessionCacheCoordinator::snapshot(SessionByteCache::Snapshot& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.snapshot(result);
}

bool SessionCacheCoordinator::trySnapshot(SessionByteCache::Snapshot& result) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && !rejected_ && attached_ && cache_.snapshot(result);
}

bool SessionCacheCoordinator::tryCapacityBytes(size_t& result) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && !rejected_ && attached_ && cache_.tryCapacityBytes(result);
}

SessionByteCache::ProtectResult SessionCacheCoordinator::tryProtectRanges(
        std::vector<SessionByteCache::Range> ranges, size_t reserveSlots) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return SessionByteCache::ProtectResult::Busy;
    if (rejected_ || !attached_) return SessionByteCache::ProtectResult::Invalid;
    reapCancelledDemandLocked();
    if (pendingDemand_ || tentativeDemand_) return SessionByteCache::ProtectResult::Busy;
    bool changed = false;
    const auto result = cache_.tryProtectRanges(std::move(ranges), reserveSlots, &changed);
    if (changed) signalProgressLocked();
    return result;
}

#ifdef PLAYBACK_DIAGNOSTICS
SessionByteCache::ProtectResult SessionCacheCoordinator::tryReserveFutureForTest(
        std::vector<SessionByteCache::Range> ranges, size_t reserveSlots) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return SessionByteCache::ProtectResult::Busy;
    if (rejected_ || !attached_) return SessionByteCache::ProtectResult::Invalid;
    reapCancelledDemandLocked();
    if (pendingDemand_ || tentativeDemand_) return SessionByteCache::ProtectResult::Busy;
    bool changed = false;
    const auto result = cache_.tryReserveFutureForTest(std::move(ranges), reserveSlots, &changed);
    if (changed) signalProgressLocked();
    return result;
}
#endif

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryBeginDemand(
        uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket) {
    return beginDemand(token, ticket, false);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryBeginTentativeDemand(
        uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket) {
    if (!ticket) return DemandResult::Unavailable;
    return beginDemand(token, ticket, true);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::beginDemand(
        uint64_t& token, std::shared_ptr<SessionCacheDemandTicket>* ticket, bool tentative) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return DemandResult::Busy;
    if (rejected_ || !attached_ || demandEpoch_ == std::numeric_limits<uint64_t>::max())
        return DemandResult::Unavailable;
    reapCancelledDemandLocked();
    // A tentative operation must be decided before either slot is replaced.
    if (tentativeDemand_) return DemandResult::Busy;
    std::shared_ptr<SessionCacheDemandTicket> next;
    try {
        if (!progress_) {
            auto progress = std::make_shared<SessionCacheProgress>();
            if (!progress->valid()) return DemandResult::Unavailable;
            progress_ = std::move(progress);
        }
        next.reset(new SessionCacheDemandTicket(demandEpoch_ + 1, progress_));
    } catch (...) { return DemandResult::Unavailable; }
    // Signal while holding the coordinator lock, before changing ownership.
    // A woken writer must acquire this same lock before observing the demand,
    // so it cannot miss the transition. If the channel is broken, keep the
    // old demand and its ticket intact and report that no replacement exists.
    if (!progress_->notify()) return DemandResult::Unavailable;
    auto& activeToken = tentative ? tentativeDemand_ : pendingDemand_;
    auto& activeTicket = tentative ? tentativeTicket_ : pendingTicket_;
    if (activeTicket) activeTicket->finish();
    activeToken = ++demandEpoch_;
    activeTicket = std::move(next);
    token = activeToken;
    if (ticket) *ticket = activeTicket;
    return DemandResult::Ok;
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryResolveDemand(
        uint64_t token, std::vector<SessionByteCache::Range> ranges, size_t reserveSlots) {
    return resolveDemand(token, std::move(ranges), reserveSlots, false);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryResolveTentativeDemand(
        uint64_t token, std::vector<SessionByteCache::Range> ranges, size_t reserveSlots) {
    return resolveDemand(token, std::move(ranges), reserveSlots, true);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::resolveDemand(
        uint64_t token, std::vector<SessionByteCache::Range> ranges, size_t reserveSlots, bool tentative) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return DemandResult::Busy;
    if (rejected_ || !attached_) return DemandResult::Unavailable;
    auto& activeToken = tentative ? tentativeDemand_ : pendingDemand_;
    auto& activeTicket = tentative ? tentativeTicket_ : pendingTicket_;
    if (activeTicket && activeTicket->cancelled()) {
        const bool current = token && token == activeToken;
        reapCancelledDemandLocked();
        return current ? DemandResult::Cancelled : DemandResult::Stale;
    }
    if (!token || token != activeToken) return DemandResult::Stale;
    if (!activeTicket || !activeTicket->claim()) return DemandResult::Busy;
#ifdef PLAYBACK_DIAGNOSTICS
    if (demandClaimHookForTest_) demandClaimHookForTest_(demandClaimHookDataForTest_);
#endif
    bool changed = false;
    SessionByteCache::ProtectResult result;
    try { result = cache_.tryReserveFutureUnion(std::move(ranges), reserveSlots, &changed); }
    catch (...) { activeTicket->rollback(); throw; }
    if (result != SessionByteCache::ProtectResult::Protected) {
        activeTicket->rollback();
        if (result == SessionByteCache::ProtectResult::Busy) return DemandResult::Busy;
        if (result == SessionByteCache::ProtectResult::TooLarge) return DemandResult::TooLarge;
        return DemandResult::Unavailable;
    }
    activeTicket->finish();
    activeTicket.reset();
    activeToken = 0;
    // Resolution must wake the writer even if the protection did not change.
    return signalProgressLocked() ? DemandResult::Ok : DemandResult::WakeFailed;
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryAbortDemand(uint64_t token) {
    return abortDemand(token, false);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryAbortTentativeDemand(uint64_t token) {
    return abortDemand(token, true);
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::abortDemand(uint64_t token, bool tentative) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return DemandResult::Busy;
    if (rejected_ || !attached_) return DemandResult::Unavailable;
    auto& activeToken = tentative ? tentativeDemand_ : pendingDemand_;
    auto& activeTicket = tentative ? tentativeTicket_ : pendingTicket_;
    if (activeTicket && activeTicket->cancelled()) {
        const bool current = token && token == activeToken;
        reapCancelledDemandLocked();
        return current ? DemandResult::Cancelled : DemandResult::Stale;
    }
    if (!token || token != activeToken) return DemandResult::Stale;
    if (activeTicket) activeTicket->finish();
    activeTicket.reset();
    activeToken = 0;
    return signalProgressLocked() ? DemandResult::Ok : DemandResult::WakeFailed;
}

SessionCacheCoordinator::DemandResult SessionCacheCoordinator::tryFailDemand(uint64_t token, Failure reason) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return DemandResult::Busy;
    if (rejected_ || !attached_) return DemandResult::Unavailable;
    if (pendingTicket_ && pendingTicket_->cancelled()) {
        const bool current = token && token == pendingDemand_;
        reapCancelledDemandLocked();
        return current ? DemandResult::Cancelled : DemandResult::Stale;
    }
    if (!token || token != pendingDemand_) return DemandResult::Stale;
    // A tentative seek may still be rejected; the old request cannot tear
    // down the shared cache until that decision has completed.
    reapCancelledDemandLocked();
    if (token != pendingDemand_) return DemandResult::Cancelled;
    if (tentativeDemand_) return DemandResult::Busy;
    if (reason != Failure::Capacity && reason != Failure::IndexUnavailable) return DemandResult::Unavailable;
    if (!pendingTicket_ || !pendingTicket_->claim()) return DemandResult::Busy;
#ifdef PLAYBACK_DIAGNOSTICS
    if (demandClaimHookForTest_) demandClaimHookForTest_(demandClaimHookDataForTest_);
#endif
    pendingDemand_ = 0;
    failure_ = reason;
    rejected_ = true;
    responseActive_ = false;
    return closeCacheLocked() ? DemandResult::Ok : DemandResult::WakeFailed;
}

#ifdef PLAYBACK_DIAGNOSTICS
void SessionCacheCoordinator::setDemandClaimHookForTest(void (*hook)(void*) noexcept, void* data) {
    std::lock_guard<std::mutex> lock(mutex_);
    demandClaimHookForTest_ = hook;
    demandClaimHookDataForTest_ = data;
}
#endif

bool SessionCacheCoordinator::tryClearProtection() {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return false;
    if (rejected_ || !attached_) return true;
    reapCancelledDemandLocked();
    if (pendingDemand_ || tentativeDemand_) return false;
    bool changed = false;
    if (!cache_.tryClearProtection(&changed)) return false;
    if (changed) signalProgressLocked();
    return true;
}

bool SessionCacheCoordinator::revision(uint64_t& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.revision(result);
}

bool SessionCacheCoordinator::coversSnapshot(const SessionByteCache::Snapshot& snapshot) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.coversSnapshot(snapshot);
}

bool SessionCacheCoordinator::tryCoversSnapshot(const SessionByteCache::Snapshot& snapshot, bool& covered) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return false;
    covered = !rejected_ && attached_ && cache_.coversSnapshot(snapshot);
    return true;
}

bool SessionCacheCoordinator::rangeBefore(uint64_t offset, SessionByteCache::Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.rangeBefore(offset, result);
}

bool SessionCacheCoordinator::rangeAfter(uint64_t offset, SessionByteCache::Range& result) const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.rangeAfter(offset, result);
}

bool SessionCacheCoordinator::hasEvicted() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return !rejected_ && attached_ && cache_.hasEvicted();
}

void SessionCacheCoordinator::protectRead(uint64_t offset) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!rejected_ && attached_ && cache_.protectRead(offset)) signalProgressLocked();
}

void SessionCacheCoordinator::reject(Failure failure) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!rejected_ && failure != Failure::None) failure_ = failure;
    rejected_ = true;
    responseActive_ = false;
    closeCacheLocked();
}

SessionCacheCoordinator::Failure SessionCacheCoordinator::failure() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return failure_;
}

bool SessionCacheCoordinator::isCancelled() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return rejected_ && failure_ == Failure::None;
}

bool SessionCacheCoordinator::readFailureObserved() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return readFailureObserved_ && failure_ != Failure::None;
}

void SessionCacheCoordinator::recordReadException() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!rejected_) failure_ = Failure::Internal;
    rejected_ = true;
    responseActive_ = false;
    readFailureObserved_ = failure_ != Failure::None;
    closeCacheLocked();
}

void SessionCacheCoordinator::cancel() {
    std::lock_guard<std::mutex> lock(mutex_);
    rejected_ = true;
    responseActive_ = false;
    closeCacheLocked();
}
