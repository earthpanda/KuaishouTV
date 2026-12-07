#include "../../main/cpp/session_cache_coordinator.h"
#ifdef PLAYBACK_DIAGNOSTICS
#include "../../main/cpp/session_timeline_map.h"
#endif

#include <cstdio>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <memory>
#include <mutex>
#include <signal.h>
#include <sys/wait.h>
#include <thread>
#include <utility>
#include <unistd.h>

namespace {
using C = SessionCacheCoordinator;
using G = SessionOriginGuard;
struct InvalidationCounter : SessionCacheInvalidation {
    std::atomic<unsigned> count{0};
    void notify() noexcept override { ++count; }
};
struct WriteObserver : SessionCacheWriteObserver {
    explicit WriteObserver(C* owner) : cache(owner) {}
    C* cache;
    unsigned count = 0;
    uint64_t lastOffset = 0;
    size_t lastSize = 0;
    bool snapshotAvailable = false;
    void onCacheWrite(uint64_t offset, const void*, size_t size) noexcept override {
        SessionByteCache::Snapshot snapshot{};
        try { snapshotAvailable = cache->trySnapshot(snapshot); } catch (...) { snapshotAvailable = false; }
        ++count; lastOffset = offset; lastSize = size;
    }
};
// Test-only gate simulates a cache operation holding the coordinator lock.
// Production invalidation callbacks must never block or re-enter the cache.
struct InvalidationGate : SessionCacheInvalidation {
    std::mutex mutex;
    std::condition_variable wake;
    bool entered = false, released = false;
    void notify() noexcept override {
        std::unique_lock<std::mutex> lock(mutex);
        entered = true;
        wake.notify_one();
        wake.wait(lock, [this] { return released; });
    }
};
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL session coordinator: %s\n", message); std::exit(1); }
}
int temporaryFile() {
    char path[] = "/data/local/tmp/playback-coordinator-test-XXXXXX";
    const int fd = mkstemp(path);
    if (fd >= 0) unlink(path);
    return fd;
}
bool directoryEmpty(const char* path) {
    DIR* dir = opendir(path);
    if (!dir) return false;
    bool empty = true;
    while (const dirent* entry = readdir(dir)) {
        if (std::strcmp(entry->d_name, ".") && std::strcmp(entry->d_name, "..")) { empty = false; break; }
    }
    closedir(dir);
    return empty;
}
size_t descriptorCount() {
    DIR* dir = opendir("/proc/self/fd");
    check(dir != nullptr, "inspect process descriptors");
    size_t count = 0;
    while (const dirent* entry = readdir(dir)) if (entry->d_name[0] != '.') ++count;
    closedir(dir);
    return count;
}
}

int main() {
    constexpr size_t capacity = 1024 * 1024;
    const G::Response initial{200, 0, 0, 0, 0, "\"version-1\"", ""};
    const G::Response range{206, 100, 100, 200, 1000, "\"version-1\"", "identity"};
    const G::Response changed{206, 200, 200, 300, 1000, "\"version-2\"", ""};
    const char original[] = "original";
    const char future[] = "future";
    char out[sizeof(original)]{};
    auto signal = std::make_shared<InvalidationCounter>();
    C cache(capacity, signal);
    size_t effectiveCapacity = 123;
    check(!cache.tryCapacityBytes(effectiveCapacity) && effectiveCapacity == 123,
          "unattached session cannot publish a capacity");
    check(cache.tryProtectRanges({{0, 1}}, 1) == SessionByteCache::ProtectResult::Invalid &&
          cache.tryClearProtection(), "unattached session has no protection");
    const auto request1 = cache.beginRequest();
    check(request1 && cache.beginResponse(request1, initial).result == C::Result::Ok,
          "headers may arrive before the cache file exists");
    const int fd = temporaryFile();
    check(fd >= 0 && cache.attach(fd), "attach cache");
    close(fd);
    check(cache.tryCapacityBytes(effectiveCapacity) && effectiveCapacity == 3 * 256 * 1024,
          "session reports actual usable slots rather than requested bytes");
    auto writeObserver = std::make_shared<WriteObserver>(&cache);
    cache.setWriteObserver(writeObserver);
    check(cache.write(request1, 0, original, sizeof(original)) == C::Result::Ok,
          "accept first representation and body");
    auto progress = cache.progress();
    check(progress && progress->valid(), "attached session creates a progress wakeup");
    auto revision = progress->snapshot();
    check(cache.tryProtectRanges({{0, sizeof(original)}}, 1) == SessionByteCache::ProtectResult::Protected &&
          progress->snapshot() != revision, "new protection signals progress");
    revision = progress->snapshot();
    check(cache.tryProtectRanges({{0, sizeof(original)}}, 1) == SessionByteCache::ProtectResult::Protected &&
          progress->snapshot() == revision, "identical protection does not cause wakeup churn");
    check(cache.tryClearProtection() && progress->snapshot() != revision,
          "releasing protection signals a blocked writer");
    revision = progress->snapshot();
    check(cache.tryClearProtection() && progress->snapshot() == revision,
          "repeated protection release does not cause wakeup churn");
    cache.protectRead(0);
    check(progress->snapshot() != revision, "the initial reader protection signals progress");
    revision = progress->snapshot();
    cache.protectRead(1);
    check(progress->snapshot() == revision, "reader movement within one block does not cause wakeup churn");
    cache.protectRead(SessionSparseCache::kBlockBytes);
    check(progress->snapshot() != revision, "reader movement into a new block signals progress");
    cache.protectRead(UINT64_MAX);
    check(writeObserver->count == 1 && writeObserver->lastOffset == 0 &&
          writeObserver->lastSize == sizeof(original) && writeObserver->snapshotAvailable,
          "accepted bytes are observed after coordinator lock is released");
    SessionByteCache::Snapshot firstSnapshot{};
    check(cache.snapshot(firstSnapshot) && cache.coversSnapshot(firstSnapshot),
          "initial session snapshot is covered");
    revision = progress->snapshot();
    const auto request2 = cache.beginRequest();
    check(progress->snapshot() != revision, "a new source request wakes the old writer");
#ifdef PLAYBACK_DIAGNOSTICS
    check(!cache.tryReadBootstrap(request1, out, sizeof(original)) &&
          !cache.tryReadBootstrap(request2, out, sizeof(original)),
          "bootstrap rejects old and not-yet-confirmed response identities");
#endif
    check(request2 > request1 && cache.write(request1, 0, future, sizeof(future)) == C::Result::StaleResponse,
          "new request immediately prevents old body writes");
    check(cache.beginResponse(request1, initial).result == C::Result::StaleResponse,
          "late old response headers cannot replace the new request");
    const auto second = cache.beginResponse(request2, range);
#ifdef PLAYBACK_DIAGNOSTICS
    check(!cache.tryReadBootstrap(request2, out, sizeof(original)),
          "bootstrap does not reuse a prefix outside the accepted response range");
#endif
    check(second.result == C::Result::Ok && cache.write(second.token, 100, future, sizeof(future)) == C::Result::Ok,
          "same version range is admitted");
    check(writeObserver->count == 2 && writeObserver->lastOffset == 100 &&
          writeObserver->lastSize == sizeof(future), "stale write is not observed");
    check(cache.coversSnapshot(firstSnapshot), "new range preserves earlier snapshot coverage");
    check(signal->count == 0, "same-origin append does not signal loss");
    check(cache.read(0, out, sizeof(original)) == C::Result::Ok &&
          std::memcmp(out, original, sizeof(original)) == 0, "old cached bytes remain unchanged");
    check(cache.read(100, out, sizeof(future)) == C::Result::Ok &&
          std::memcmp(out, future, sizeof(future)) == 0, "new cached range is readable");
    const auto request3 = cache.beginRequest();
    const auto mismatch = cache.beginResponse(request3, changed);
#ifdef PLAYBACK_DIAGNOSTICS
    check(!cache.tryReadBootstrap(request3, out, sizeof(original)),
          "bootstrap rejects changed representations");
#endif
    check(mismatch.result == C::Result::Rejected && mismatch.verdict == G::Result::Changed,
          "changed source is rejected");
    check(cache.failure() == C::Failure::ChangedOrigin, "changed source retains its failure cause");
    check(!cache.coversSnapshot(firstSnapshot), "changed origin invalidates earlier snapshots");
    check(signal->count > 0, "changed origin signals invalidation");
    check(!cache.readFailureObserved(), "source rejection alone is not evidence of a failed pull");
    SessionByteCache::Snapshot snapshot{};
    check(!cache.snapshot(snapshot) && cache.read(0, out, sizeof(original)) == C::Result::Rejected &&
          cache.write(second.token, 100, future, sizeof(future)) == C::Result::Rejected && !cache.beginRequest(),
          "changed source invalidates prior bytes and stays rejected");
    check(writeObserver->count == 2, "rejected writes are not observed");
    check(cache.readFailureObserved(), "a rejected cache read records the failed pull");

    C sameOffset(capacity);
    const int sameFd = temporaryFile();
    check(sameFd >= 0 && sameOffset.attach(sameFd), "attach repeated-offset test cache");
    close(sameFd);
    const auto oldRequest = sameOffset.beginRequest();
    const auto currentRequest = sameOffset.beginRequest();
    check(sameOffset.beginResponse(oldRequest, initial).result == C::Result::StaleResponse,
          "same-offset late response cannot replace the latest request");
    const auto current = sameOffset.beginResponse(currentRequest, initial);
    check(current.result == C::Result::Ok &&
          sameOffset.write(oldRequest, 0, original, sizeof(original)) == C::Result::StaleResponse &&
          sameOffset.write(current.token, 0, future, sizeof(future)) == C::Result::Ok,
          "same-offset late body cannot overwrite the latest request");
    check(sameOffset.writeFromSource(oldRequest, 999, true, 0, original, sizeof(original)) == C::Result::StaleResponse &&
          sameOffset.failure() == C::Failure::None,
          "old request is discarded before checking its unrelated source offset");
#ifdef PLAYBACK_DIAGNOSTICS
    check(sameOffset.tryReadBootstrap(currentRequest, out, sizeof(future)) &&
          std::memcmp(out, future, sizeof(future)) == 0,
          "a stale response cannot replace the current identity-checked memory prefix");
#endif
    check(sameOffset.writeFromSource(currentRequest + 1, 0, true, 0, original, sizeof(original)) == C::Result::Invalid &&
          sameOffset.failure() == C::Failure::MissingIdentity,
          "an unknown future request is an error, not a silently discarded old buffer");

    C malformed(capacity);
    const int secondFd = temporaryFile();
    check(secondFd >= 0 && malformed.attach(secondFd), "attach independent second cache");
    close(secondFd);
    const auto r = malformed.beginRequest();
    check(malformed.write(r, 100, future, sizeof(future)) == C::Result::StaleResponse,
          "body cannot enter before its headers");
    const auto accepted = malformed.beginResponse(r, range);
    check(accepted.result == C::Result::Ok, "accept valid bounded response");
    check(malformed.write(accepted.token, 199, future, sizeof(future)) == C::Result::Invalid &&
          malformed.read(0, out, 1) == C::Result::Rejected, "out-of-range body invalidates cache");
    check(malformed.failure() == C::Failure::InvalidBody, "invalid body retains its failure cause");

    C noValidator(capacity);
    const int thirdFd = temporaryFile();
    check(thirdFd >= 0 && noValidator.attach(thirdFd), "attach third cache");
    close(thirdFd);
    const auto v = noValidator.beginRequest();
    const G::Response weak{200, 0, 0, 0, 0, "W/\"weak\"", ""};
    const auto decision = noValidator.beginResponse(v, weak);
    check(decision.result == C::Result::Rejected && decision.verdict == G::Result::Uncacheable,
          "weak validator cannot enable session reuse");
    noValidator.cancel();
    check(noValidator.failure() == C::Failure::UncacheableOrigin, "cancellation preserves the original failure");
    check(!noValidator.beginRequest(), "cancel prevents new requests");

#ifdef PLAYBACK_DIAGNOSTICS
    C bootstrapMissing(capacity);
    const int bootstrapFd = temporaryFile();
    check(bootstrapFd >= 0 && bootstrapMissing.attach(bootstrapFd), "attach bootstrap test cache");
    const auto bootstrapFirst = bootstrapMissing.beginRequest();
    check(bootstrapMissing.beginResponse(bootstrapFirst, initial).result == C::Result::Ok &&
          bootstrapMissing.write(bootstrapFirst, 0, original, sizeof(original) - 1) == C::Result::Ok,
          "prepare a truncated cached prefix");
    const auto bootstrapNext = bootstrapMissing.beginRequest();
    check(bootstrapMissing.beginResponse(bootstrapNext, initial).result == C::Result::Ok &&
          !bootstrapMissing.tryReadBootstrap(bootstrapNext, out, sizeof(original)),
          "bootstrap refuses a prefix that is not fully cached");
    check(bootstrapMissing.write(bootstrapNext, sizeof(original) - 1, original + sizeof(original) - 1, 1) == C::Result::Ok,
          "complete the observed prefix in a separate write");
    check(ftruncate(bootstrapFd, 0) == 0, "remove backing data to prove bootstrap does not read disk");
    std::memset(out, 0x7f, sizeof(out));
    check(bootstrapMissing.tryReadBootstrap(bootstrapNext, out, sizeof(original)) &&
          std::memcmp(out, original, sizeof(original)) == 0,
          "identity-checked complete prefix survives unavailable backing data");
    close(bootstrapFd);
    const auto bootstrapWeak = bootstrapMissing.beginRequest();
    check(bootstrapMissing.beginResponse(bootstrapWeak, weak).verdict == G::Result::Uncacheable &&
          !bootstrapMissing.tryReadBootstrap(bootstrapWeak, out, sizeof(original) - 1),
          "bootstrap refuses previously cached bytes after a weak response");

    C bootstrapCancelled(capacity);
    const int cancelledFd = temporaryFile();
    check(cancelledFd >= 0 && bootstrapCancelled.attach(cancelledFd), "attach cancelled bootstrap test cache");
    close(cancelledFd);
    const auto beforeCancel = bootstrapCancelled.beginRequest();
    check(bootstrapCancelled.beginResponse(beforeCancel, initial).result == C::Result::Ok &&
          bootstrapCancelled.write(beforeCancel, 0, original, sizeof(original)) == C::Result::Ok,
          "prepare bootstrap bytes before cancellation");
    const auto afterCancel = bootstrapCancelled.beginRequest();
    check(bootstrapCancelled.beginResponse(afterCancel, initial).result == C::Result::Ok,
          "confirm the bootstrap response before cancellation");
    bootstrapCancelled.cancel();
    check(!bootstrapCancelled.tryReadBootstrap(afterCancel, out, sizeof(original)),
          "bootstrap refuses cached bytes after cancellation");

    C bootstrapEvicted(capacity);
    const int evictedFd = temporaryFile();
    check(evictedFd >= 0 && bootstrapEvicted.attach(evictedFd), "attach bounded bootstrap cache");
    close(evictedFd);
    const auto beforeEviction = bootstrapEvicted.beginRequest();
    check(bootstrapEvicted.beginResponse(beforeEviction, initial).result == C::Result::Ok &&
          bootstrapEvicted.write(beforeEviction, 0, original, sizeof(original)) == C::Result::Ok,
          "cache the original prefix before eviction");
    const char marker = 'x';
    for (uint64_t block = 1; block <= 6; ++block) {
        check(bootstrapEvicted.write(beforeEviction, block * 256 * 1024, &marker, 1) == C::Result::Ok,
              "fill enough distinct blocks to evict the first block");
    }
    check(bootstrapEvicted.read(0, out, sizeof(original)) == C::Result::Missing,
          "the prefix must actually be evicted from the bounded disk cache");
    const auto afterEviction = bootstrapEvicted.beginRequest();
    check(bootstrapEvicted.beginResponse(afterEviction, initial).result == C::Result::Ok &&
          bootstrapEvicted.tryReadBootstrap(afterEviction, out, sizeof(original)) &&
          std::memcmp(out, original, sizeof(original)) == 0,
          "confirmed same-source bootstrap survives disk eviction");
#endif

    C damaged(capacity);
    const int damagedFd = temporaryFile();
    check(damagedFd >= 0 && damaged.attach(damagedFd), "attach cache for read failure test");
    const auto damagedRequest = damaged.beginRequest();
    check(damaged.beginResponse(damagedRequest, initial).result == C::Result::Ok &&
          damaged.write(damagedRequest, 0, original, sizeof(original)) == C::Result::Ok,
          "prepare cached bytes before simulated storage damage");
    check(ftruncate(damagedFd, 0) == 0, "simulate truncated cache storage");
    check(damaged.read(0, out, sizeof(original)) == C::Result::IoError &&
          damaged.failure() == C::Failure::StorageIo && damaged.readFailureObserved() && !damaged.snapshot(snapshot),
          "storage read failure invalidates cache and records the cause");
    close(damagedFd);

    char directory[] = "/data/local/tmp/playback-session-owner-XXXXXX";
    check(mkdtemp(directory) != nullptr, "create a private test directory");
    {
        auto owner = std::make_shared<C>(capacity);
        check(owner->attachTemporaryFile(directory) && directoryEmpty(directory),
              "live cache file has no persistent directory entry");
        const auto request = owner->beginRequest();
        const auto admitted = owner->beginResponse(request, initial);
        check(admitted.result == C::Result::Ok &&
              owner->write(admitted.token, 0, original, sizeof(original)) == C::Result::Ok,
              "session-owned temporary cache is writable");
        {
            auto firstElement = owner;
            check(firstElement->read(0, out, sizeof(original)) == C::Result::Ok,
                  "first element can read session data");
        }
        {
            auto recreatedElement = owner;
            check(recreatedElement->read(0, out, sizeof(original)) == C::Result::Ok &&
                  std::memcmp(out, original, sizeof(original)) == 0,
                  "session data survives replacement of an element reference");
        }
    }
    check(directoryEmpty(directory) && rmdir(directory) == 0, "released session leaves no file behind");
    char killedDirectory[] = "/data/local/tmp/playback-killed-owner-XXXXXX";
    check(mkdtemp(killedDirectory) != nullptr, "create a second private test directory");
    int ready[2]{};
    check(pipe(ready) == 0, "create child readiness pipe");
    const pid_t child = fork();
    check(child >= 0, "start isolated cache owner");
    if (child == 0) {
        close(ready[0]);
        C childCache(capacity);
        if (!childCache.attachTemporaryFile(killedDirectory)) _exit(2);
        const auto childRequest = childCache.beginRequest();
        const auto childResponse = childCache.beginResponse(childRequest, initial);
        if (childResponse.result != C::Result::Ok ||
            childCache.write(childResponse.token, 0, original, sizeof(original)) != C::Result::Ok ||
            write(ready[1], "x", 1) != 1) _exit(3);
        for (;;) pause();
    }
    close(ready[1]);
    char signalByte = 0;
    const bool childReady = read(ready[0], &signalByte, 1) == 1 && signalByte == 'x';
    close(ready[0]);
    if (childReady) kill(child, SIGKILL);
    int childStatus = 0;
    check(waitpid(child, &childStatus, 0) == child && childReady && WIFSIGNALED(childStatus) &&
          WTERMSIG(childStatus) == SIGKILL, "terminate the active cache owner");
    check(directoryEmpty(killedDirectory) && rmdir(killedDirectory) == 0,
          "forced process death leaves no named cache file");
    C missingDirectory(capacity);
    check(!missingDirectory.attachTemporaryFile("/data/local/tmp/playback-does-not-exist/session"),
          "unavailable cache directory cannot enable disk caching");
    const auto fdCount = descriptorCount();
    C cancelled(capacity);
    const int cancelFd = temporaryFile();
    check(cancelFd >= 0 && cancelled.attach(cancelFd), "attach cancellation test cache");
    close(cancelFd);
    const auto cancelRequest = cancelled.beginRequest();
    check(cancelRequest && cancelled.beginResponse(cancelRequest, initial).result == C::Result::Ok &&
          cancelled.write(cancelRequest, 0, original, sizeof(original)) == C::Result::Ok &&
          cancelled.snapshot(firstSnapshot) && cancelled.coversSnapshot(firstSnapshot),
          "capture a covered snapshot before cancellation");
    check(descriptorCount() == fdCount + 1, "cancellation test owns one descriptor");
    auto cancelProgress = cancelled.progress();
    check(cancelProgress && cancelProgress->valid(), "cancellation test owns a progress channel");
    const auto progressBeforeCancel = cancelProgress->snapshot();
    auto wake = SessionCacheProgress::WaitResult::Error;
    std::thread waiting([&] { wake = cancelProgress->waitAfter(progressBeforeCancel); });
    cancelled.cancel();
    waiting.join();
    check(wake == SessionCacheProgress::WaitResult::Changed && !cancelled.progress(),
          "cancellation wakes a blocked writer and prevents new waiters");
    cancelProgress.reset();
    effectiveCapacity = 123;
    check(!cancelled.tryCapacityBytes(effectiveCapacity) && effectiveCapacity == 123,
          "cancelled session cannot publish a stale capacity");
    check(cancelled.tryProtectRanges({{0, 1}}, 1) == SessionByteCache::ProtectResult::Invalid &&
          cancelled.tryClearProtection(), "cancelled session cannot regain stale protection");
#ifdef PLAYBACK_DIAGNOSTICS
    check(cancelled.tryReserveFutureForTest({{0, 1}}, 1) == SessionByteCache::ProtectResult::Invalid,
          "cancelled session cannot reserve future bytes");
#endif
    check(!cancelled.coversSnapshot(firstSnapshot), "session cancellation invalidates prior snapshots");
    check(cancelled.failure() == C::Failure::None, "ordinary cancellation is not a cache failure");
    check(cancelled.read(0, out, 1) == C::Result::Rejected && !cancelled.readFailureObserved(),
          "normal cancellation must not be reported as failed cache I/O");
    check(descriptorCount() == fdCount, "cancel closes the session descriptor before owner destruction");

    auto gate = std::make_shared<InvalidationGate>();
    C busy(capacity, gate);
    const int busyFd = temporaryFile();
    check(busyFd >= 0 && busy.attach(busyFd), "attach busy cache");
    close(busyFd);
    const auto busyRequest = busy.beginRequest();
    check(busy.beginResponse(busyRequest, initial).result == C::Result::Ok &&
          busy.write(busyRequest, 0, original, sizeof(original)) == C::Result::Ok &&
          busy.snapshot(firstSnapshot), "prepare busy snapshot");
    uint64_t pendingBeforeCancel = 0;
    check(busy.tryBeginDemand(pendingBeforeCancel) == C::DemandResult::Ok && pendingBeforeCancel,
          "create a demand before the session lock becomes busy");
    std::thread canceller([&busy] { busy.cancel(); });
    {
        std::unique_lock<std::mutex> lock(gate->mutex);
        check(gate->wake.wait_for(lock, std::chrono::seconds(3), [&gate] { return gate->entered; }),
              "cancellation reached the test gate while holding the session lock");
    }
    bool covered = true;
    effectiveCapacity = 123;
    check(!busy.tryCapacityBytes(effectiveCapacity) && effectiveCapacity == 123,
          "a busy session does not block the caller or publish a capacity");
    check(busy.tryProtectRanges({{0, 1}}, 1) == SessionByteCache::ProtectResult::Busy &&
          !busy.tryClearProtection(), "protection and release skip a busy session without waiting");
#ifdef PLAYBACK_DIAGNOSTICS
    check(busy.tryReserveFutureForTest({{0, 1}}, 1) == SessionByteCache::ProtectResult::Busy,
          "future reservation never waits behind an active session operation");
#endif
    uint64_t busyDemand = 77;
    check(busy.tryBeginDemand(busyDemand) == C::DemandResult::Busy && busyDemand == 77,
          "beginning a demand never waits on the active session lock or changes its token");
    std::shared_ptr<SessionCacheDemandTicket> busyTentative;
    check(busy.tryBeginTentativeDemand(busyDemand, &busyTentative) == C::DemandResult::Busy &&
          busyDemand == 77 && !busyTentative,
          "tentative handoff also retains its identity while the session lock is busy");
    check(busy.tryAbortDemand(pendingBeforeCancel) == C::DemandResult::Busy,
          "a busy abort must be retained for retry or covered by session cancellation");
    check(!busy.trySnapshot(snapshot) && !busy.tryCoversSnapshot(firstSnapshot, covered),
          "projection skips a busy session instead of waiting for its lock");
#ifdef PLAYBACK_DIAGNOSTICS
    check(!busy.tryReadResident(0, out, 1), "backfill skips a busy session without waiting");
    check(!busy.tryReadBootstrap(busyRequest, out, 1), "bootstrap skips a busy session without waiting");
#endif
    {
        std::lock_guard<std::mutex> lock(gate->mutex);
        gate->released = true;
        gate->wake.notify_one();
    }
    canceller.join();
    check(busy.tryAbortDemand(pendingBeforeCancel) == C::DemandResult::Unavailable,
          "completed session cancellation makes the old demand unavailable");
    check(!busy.trySnapshot(snapshot) && busy.tryCoversSnapshot(firstSnapshot, covered) && !covered,
          "projection observes invalidation after the busy operation finishes");
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        auto lockedGate = std::make_shared<InvalidationGate>();
        C locked(capacity, lockedGate);
        const int fd = temporaryFile();
        check(fd >= 0 && locked.attach(fd), "attach lock-independent cancellation session");
        close(fd);
        const auto request = locked.beginRequest();
        check(locked.beginResponse(request, initial).result == C::Result::Ok,
              "admit lock-independent cancellation source");
        for (size_t i = 0; i < 3; ++i)
            check(locked.write(request, i * block, original, 1) == C::Result::Ok,
                  "fill cache before controlled lock hold");
        auto wake = locked.progress();
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(wake && locked.tryBeginDemand(token, &ticket) == C::DemandResult::Ok &&
              ticket && ticket->id() == token, "create cancellable demand ticket");
        C::Result writerResult = C::Result::Invalid;
        std::thread writer([&] { writerResult = locked.write(request, 3 * block, original, 1); });
        {
            std::unique_lock<std::mutex> lock(lockedGate->mutex);
            check(lockedGate->wake.wait_for(lock, std::chrono::seconds(3), [&] { return lockedGate->entered; }),
                  "controlled eviction holds the coordinator lock");
        }
        const auto revision = wake->snapshot();
        check(locked.tryAbortDemand(token) == C::DemandResult::Busy,
              "ordinary cancellation observes the busy coordinator");
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::Cancelled &&
              wake->snapshot() != revision,
              "ticket cancellation does not wait for the lock and wakes the writer");
        {
            std::lock_guard<std::mutex> lock(lockedGate->mutex);
            lockedGate->released = true;
            lockedGate->wake.notify_one();
        }
        writer.join();
        check(writerResult == C::Result::Ok &&
              locked.writeFromSourceChunk(request, 3 * block + 1, true, 3 * block + 1, original, 1) == C::Result::Ok &&
              ticket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "the next segmented write consumes cancellation and resumes without stale gating");
    }
    {
        const auto before = descriptorCount();
        C closing(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && closing.attach(fd), "attach ticket resource session");
        close(fd);
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(closing.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket,
              "create ticket before session cancellation");
        closing.cancel();
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::Finished &&
              descriptorCount() == before,
              "a retained ticket does not retain the closed session descriptor or wakeup");
    }
    {
        const auto before = descriptorCount();
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        {
            C destroyed(capacity);
            const int fd = temporaryFile();
            check(fd >= 0 && destroyed.attach(fd), "attach destroyed ticket session");
            close(fd);
            uint64_t token = 0;
            check(destroyed.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket,
                  "create ticket before destroying its owner");
        }
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::Finished &&
              descriptorCount() == before,
              "a retained ticket neither revives nor retains a destroyed session");
    }
    for (const bool failInsteadOfResolve : {false, true}) {
        C cancelledDemand(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && cancelledDemand.attach(fd), "attach cancelled demand session");
        close(fd);
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(cancelledDemand.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket &&
              ticket->cancel() == SessionCacheDemandTicket::CancelResult::Cancelled,
              "cancel the current demand before a worker completes");
        const auto result = failInsteadOfResolve
            ? cancelledDemand.tryFailDemand(token, C::Failure::Capacity)
            : cancelledDemand.tryResolveDemand(token, {{0, 1}}, 1);
        check(result == C::DemandResult::Cancelled && cancelledDemand.isAttached() &&
              cancelledDemand.failure() == C::Failure::None,
              "a cancelled demand cannot reserve bytes or fail its live session");
    }
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        using Demand = C::DemandResult;
        using Cancel = SessionCacheDemandTicket::CancelResult;
        C handoff(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && handoff.attach(fd), "attach tentative demand session");
        close(fd);
        const auto request = handoff.beginRequest();
        check(handoff.beginResponse(request, initial).result == C::Result::Ok,
              "admit tentative demand source");
        uint64_t old = 0, next = 0, extra = 123;
        std::shared_ptr<SessionCacheDemandTicket> oldTicket, nextTicket, extraTicket;
        check(handoff.tryBeginDemand(old, &oldTicket) == Demand::Ok &&
              handoff.tryBeginTentativeDemand(next, &nextTicket) == Demand::Ok && next > old,
              "old and tentative demands hold independent identities");
        check(handoff.tryBeginTentativeDemand(extra, &extraTicket) == Demand::Busy && extra == 123 && !extraTicket &&
              handoff.tryBeginDemand(extra, &extraTicket) == Demand::Busy && extra == 123 && !extraTicket,
              "a third demand cannot replace either undecided owner");
        check(handoff.tryFailDemand(old, C::Failure::Capacity) == Demand::Busy &&
              handoff.isAttached(), "old failure waits for the tentative decision");
        check(handoff.writeFromSourceChunk(request, 0, true, 0, original, sizeof(original)) == C::Result::WouldBlock,
              "both unresolved demands gate segmented writes");
        check(nextTicket->cancel() == Cancel::Cancelled &&
              handoff.tryResolveTentativeDemand(next, {{block, block + 1}}, 1) == Demand::Cancelled &&
              handoff.writeFromSourceChunk(request, 0, true, 0, original, sizeof(original)) == C::Result::WouldBlock,
              "rejected tentative demand cannot release the old gate");
        check(handoff.tryResolveDemand(old, {{0, 1}}, 1) == Demand::Ok &&
              oldTicket->cancel() == Cancel::Finished &&
              handoff.writeFromSourceChunk(request, 0, true, 0, original, sizeof(original)) == C::Result::Ok,
              "old owner resolves normally after rejection");
        old = next = 0;
        check(handoff.tryBeginDemand(old, &oldTicket) == Demand::Ok &&
              handoff.tryBeginTentativeDemand(next, &nextTicket) == Demand::Ok &&
              handoff.tryResolveTentativeDemand(next, {{block, block + 1}}, 1) == Demand::Ok &&
              nextTicket->cancel() == Cancel::Finished,
              "accepted tentative target can be reserved without destroying old ownership");
        check(handoff.writeFromSourceChunk(request, block, true, block, future, sizeof(future)) == C::Result::WouldBlock &&
              oldTicket->cancel() == Cancel::Cancelled &&
              handoff.writeFromSourceChunk(request, block, true, block, future, sizeof(future)) == C::Result::Ok,
              "old gate remains until its owner cancels after acceptance");
        check(handoff.read(0, out, 1) == C::Result::Ok && handoff.read(block, out, 1) == C::Result::Ok,
              "accepted handoff retains old and new protected bytes");
        old = next = 0;
        check(handoff.tryBeginDemand(old, &oldTicket) == Demand::Ok &&
              handoff.tryBeginTentativeDemand(next, &nextTicket) == Demand::Ok &&
              handoff.tryResolveDemand(old, {{0, 1}}, 1) == Demand::Ok &&
              handoff.writeFromSourceChunk(request, block, true, block, future, sizeof(future)) == C::Result::WouldBlock,
              "resolving the old owner cannot release the undecided tentative gate");
        check(handoff.tryAbortTentativeDemand(next) == Demand::Ok &&
              handoff.writeFromSourceChunk(request, block, true, block, future, sizeof(future)) == C::Result::Ok,
              "aborting the last gate lets the writer resume after old completion");
        old = next = 0;
        check(handoff.tryBeginDemand(old, &oldTicket) == Demand::Ok &&
              handoff.tryBeginTentativeDemand(next, &nextTicket) == Demand::Ok,
              "create both tickets before closing the session");
        handoff.cancel();
        check(oldTicket->cancel() == Cancel::Finished && nextTicket->cancel() == Cancel::Finished &&
              handoff.tryResolveTentativeDemand(next, {{0, 1}}, 1) == Demand::Unavailable,
              "closing invalidates both owners without allowing stale commits");
    }
#ifdef PLAYBACK_DIAGNOSTICS
    for (int operation = 0; operation < 2; ++operation) {
        C failedTentative(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && failedTentative.attach(fd), "attach tentative wakeup failure session");
        close(fd);
        auto wake = failedTentative.progress();
        uint64_t old = 0, next = 0;
        std::shared_ptr<SessionCacheDemandTicket> oldTicket, nextTicket;
        check(wake && failedTentative.tryBeginDemand(old, &oldTicket) == C::DemandResult::Ok &&
              failedTentative.tryBeginTentativeDemand(next, &nextTicket) == C::DemandResult::Ok,
              "create both demands before injected wakeup failure");
        wake->failForTest();
        const auto result = operation == 0 ? failedTentative.tryResolveTentativeDemand(next, {{0, 1}}, 1)
                                           : failedTentative.tryAbortTentativeDemand(next);
        check(result == C::DemandResult::WakeFailed && nextTicket->cancel() == SessionCacheDemandTicket::CancelResult::Finished &&
              failedTentative.tryAbortDemand(old) == C::DemandResult::WakeFailed &&
              oldTicket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "tentative completion reports wake failure and preserves the old owner");
    }
    for (int operation = 0; operation < 3; ++operation) {
        C failedCompletion(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && failedCompletion.attach(fd), "attach completion wakeup failure session");
        close(fd);
        auto wake = failedCompletion.progress();
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(wake && failedCompletion.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket,
              "create demand before completion wakeup failure");
        wake->failForTest();
        const auto result = operation == 0 ? failedCompletion.tryResolveDemand(token, {{0, 1}}, 1)
                          : operation == 1 ? failedCompletion.tryAbortDemand(token)
                                           : failedCompletion.tryFailDemand(token, C::Failure::Capacity);
        check(result == C::DemandResult::WakeFailed &&
              (operation != 2 || failedCompletion.failure() == C::Failure::Capacity),
              "demand completion cannot report a successful wakeup when the channel is broken");
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "the completed demand cannot be retried after a failed wakeup");
    }
    {
        C failedBegin(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && failedBegin.attach(fd), "attach demand wakeup failure session");
        close(fd);
        auto wake = failedBegin.progress();
        uint64_t current = 0;
        std::shared_ptr<SessionCacheDemandTicket> oldTicket;
        check(wake && failedBegin.tryBeginDemand(current, &oldTicket) == C::DemandResult::Ok,
              "create old demand before failed replacement wakeup");
        wake->failForTest();
        uint64_t replacement = 12345;
        std::shared_ptr<SessionCacheDemandTicket> replacementTicket;
        check(failedBegin.tryBeginDemand(replacement, &replacementTicket) == C::DemandResult::Unavailable &&
              replacement == 12345 && !replacementTicket,
              "failed wakeup cannot report a newly installed demand");
        check(failedBegin.tryBeginTentativeDemand(replacement, &replacementTicket) == C::DemandResult::Unavailable &&
              replacement == 12345 && !replacementTicket,
              "failed tentative wakeup leaves the old demand and output untouched");
        check(failedBegin.tryAbortDemand(current) == C::DemandResult::WakeFailed &&
              oldTicket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "failed replacement retains the previous demand for its owner");
    }
    for (int operation = 0; operation < 3; ++operation) {
        C committing(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && committing.attach(fd), "attach committing demand session");
        close(fd);
        InvalidationGate gate;
        committing.setDemandClaimHookForTest([](void* data) noexcept {
            static_cast<InvalidationGate*>(data)->notify();
        }, &gate);
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(committing.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket,
              "create demand for controlled commit race");
        C::DemandResult result = C::DemandResult::Unavailable;
        std::thread worker([&] {
            if (operation == 2) result = committing.tryFailDemand(token, C::Failure::Capacity);
            else result = committing.tryResolveDemand(token,
                {{0, operation == 1 ? static_cast<uint64_t>(capacity * 4) : 1}}, 1);
        });
        {
            std::unique_lock<std::mutex> lock(gate.mutex);
            check(gate.wake.wait_for(lock, std::chrono::seconds(3), [&] { return gate.entered; }),
                  "worker has claimed the demand before cancellation");
        }
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::Committing,
              "a claimed demand cannot be reported as cancelled");
        {
            std::lock_guard<std::mutex> lock(gate.mutex);
            gate.released = true;
            gate.wake.notify_one();
        }
        worker.join();
        if (operation == 1) {
            check(result == C::DemandResult::TooLarge &&
                  ticket->cancel() == SessionCacheDemandTicket::CancelResult::Cancelled &&
                  committing.tryResolveDemand(token, {{0, 1}}, 1) == C::DemandResult::Cancelled &&
                  committing.failure() == C::Failure::None,
                  "failed reservation rolls back, allowing cancellation without session failure");
        } else {
            check(result == C::DemandResult::Ok &&
                  ticket->cancel() == SessionCacheDemandTicket::CancelResult::Finished &&
                  (operation != 2 || committing.failure() == C::Failure::Capacity),
                  "committed resolution or failure remains final after a cancellation race");
        }
    }
    {
        C failedWake(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && failedWake.attach(fd), "attach failed-wakeup session");
        close(fd);
        auto wake = failedWake.progress();
        uint64_t token = 0;
        std::shared_ptr<SessionCacheDemandTicket> ticket;
        check(wake && failedWake.tryBeginDemand(token, &ticket) == C::DemandResult::Ok && ticket,
              "create demand before injected wakeup failure");
        wake->failForTest();
        check(ticket->cancel() == SessionCacheDemandTicket::CancelResult::WakeFailed &&
              ticket->cancel() == SessionCacheDemandTicket::CancelResult::WakeFailed,
              "repeated cancellation must not hide a failed wakeup");
        check(failedWake.tryResolveDemand(token, {{0, 1}}, 1) == C::DemandResult::Cancelled &&
              failedWake.failure() == C::Failure::None,
              "wakeup failure still cancels the demand without failing the session");
    }
    check(!busy.tryReadResident(0, out, 1), "backfill cannot read a cancelled session");
#endif
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        using Demand = C::DemandResult;
        using Protection = SessionByteCache::ProtectResult;
        C guarded(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && guarded.attach(fd), "attach demand ownership session");
        close(fd);
        const auto request = guarded.beginRequest();
        check(guarded.beginResponse(request, initial).result == C::Result::Ok, "admit demand source");
        std::vector<unsigned char> data(block, 0x54), actual(block);
        check(guarded.writeFromSourceChunk(request, 0, true, 0, data.data(), data.size()) == C::Result::Ok &&
              guarded.tryProtectRanges({{0, block}}, 1) == Protection::Protected,
              "retain the previous playback protection before a new demand");
        auto wake = guarded.progress();
        check(wake && wake->valid(), "create the demand writer wakeup");
        uint64_t first = 0, newest = 0;
        std::shared_ptr<SessionCacheDemandTicket> firstTicket, newestTicket;
        auto revision = wake->snapshot();
        check(guarded.tryBeginDemand(first, &firstTicket) == Demand::Ok && first && wake->snapshot() != revision,
              "starting demand gates the writer and signals the change");
        size_t available = 42;
        check(guarded.writeFromSourceChunk(request, block, true, block, data.data(), data.size(), &available)
                  == C::Result::WouldBlock && available == 0 && guarded.failure() == C::Failure::None &&
              guarded.read(block, actual.data(), 1) == C::Result::Missing,
              "pending demand prevents a source segment from advancing or entering the cache");
        check(guarded.tryProtectRanges({{0, 1}}, 1) == Protection::Busy && !guarded.tryClearProtection(),
              "older playback checks cannot replace or clear protection while demand is pending");
        check(guarded.tryBeginDemand(newest, &newestTicket) == Demand::Ok && newest > first,
              "a newer demand invalidates the older worker token");
        check(firstTicket && newestTicket &&
              firstTicket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "an obsolete ticket cannot cancel its replacement");
        revision = wake->snapshot();
        check(guarded.tryResolveDemand(first, {{block, 2 * block}}, 1) == Demand::Stale &&
              guarded.tryAbortDemand(first) == Demand::Stale && wake->snapshot() == revision,
              "late resolution or cancellation cannot affect the current demand");
        check(guarded.tryResolveDemand(newest, {{block, 3 * block}}, 1) == Demand::TooLarge &&
              guarded.writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == C::Result::WouldBlock &&
              guarded.read(0, actual.data(), 1) == C::Result::Ok,
              "a target fitting alone but not with the old protection retains the gate and prior protection");
        check(guarded.tryAbortDemand(newest) == Demand::Ok && wake->snapshot() != revision,
              "aborting a rejected operation wakes the writer without replacing protection");
        for (size_t i = 1; i < 5; ++i)
            check(guarded.writeFromSourceChunk(request, i * block, true, i * block, data.data(), data.size()) == C::Result::Ok,
                  "writer resumes after aborted demand");
        check(guarded.read(0, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "aborting a demand preserves the prior playback protection");
        uint64_t resolved = 0;
        std::shared_ptr<SessionCacheDemandTicket> resolvedTicket;
        check(guarded.tryBeginDemand(resolved, &resolvedTicket) == Demand::Ok &&
              guarded.tryResolveDemand(resolved, {{block, 2 * block}}, 1) == Demand::Ok &&
              guarded.tryResolveDemand(resolved, {{0, 1}}, 1) == Demand::Stale &&
              resolvedTicket->cancel() == SessionCacheDemandTicket::CancelResult::Finished,
              "a successful result preserves old protection and consumes its token");
        check(guarded.writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == C::Result::Ok,
              "the newly reserved data can arrive after resolution");
        for (size_t i = 5; i < 9; ++i)
            check(guarded.writeFromSourceChunk(request, i * block, true, i * block, data.data(), data.size()) == C::Result::Ok,
                  "unrelated blocks can be recycled after demand resolution");
        check(guarded.read(0, actual.data(), actual.size()) == C::Result::Ok && actual == data &&
              guarded.read(block, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "both old and latest dependencies survive writes while handoff is pending");
        check(guarded.tryProtectRanges({{block, 2 * block}}, 1) == Protection::Protected,
              "after the caller confirms handoff it can retain only new playback evidence");
        for (size_t i = 9; i < 13; ++i)
            check(guarded.writeFromSourceChunk(request, i * block, true, i * block, data.data(), data.size()) == C::Result::Ok,
                  "writes can reuse released old protection");
        check(guarded.read(0, actual.data(), 1) == C::Result::Missing &&
              guarded.read(block, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "completed handoff permits old data to be evicted while new data stays protected");
        uint64_t cancelledDemand = 0;
        check(guarded.tryBeginDemand(cancelledDemand) == Demand::Ok, "start a demand before cancellation");
        guarded.cancel();
        check(guarded.tryResolveDemand(cancelledDemand, {{0, 1}}, 1) == Demand::Unavailable &&
              guarded.tryAbortDemand(cancelledDemand) == Demand::Unavailable &&
              guarded.writeFromSourceChunk(request, 13 * block, true, 13 * block, data.data(), data.size()) == C::Result::Rejected,
              "session cancellation releases the gate and prevents stale worker resurrection");
    }
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        using Demand = C::DemandResult;
        C guarded(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && guarded.attach(fd), "attach capacity-fallback demand session");
        close(fd);
        const auto request = guarded.beginRequest();
        check(guarded.beginResponse(request, initial).result == C::Result::Ok, "admit capacity-fallback source");
        std::vector<unsigned char> data(block, 0x63), actual(block);
        check(guarded.writeFromSourceChunk(request, 0, true, 0, data.data(), data.size()) == C::Result::Ok,
              "seed capacity-fallback session");
        auto progress = guarded.progress();
        check(progress && progress->valid(), "create capacity-fallback progress signal");
        uint64_t old = 0, current = 0;
        check(guarded.tryBeginDemand(old) == Demand::Ok &&
              guarded.tryBeginDemand(current) == Demand::Ok,
              "replace the capacity-fallback demand");
        const auto revision = progress->snapshot();
        check(guarded.tryFailDemand(old, C::Failure::Capacity) == Demand::Stale &&
              guarded.failure() == C::Failure::None && progress->snapshot() == revision &&
              guarded.writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == C::Result::WouldBlock,
              "an obsolete demand cannot fail the current session or release its writer");
        check(guarded.tryFailDemand(current, C::Failure::Internal) == Demand::Unavailable &&
              guarded.failure() == C::Failure::None && progress->snapshot() == revision,
              "the demand fallback cannot invent an unrelated failure reason");
        check(guarded.tryFailDemand(current, C::Failure::Capacity) == Demand::Ok &&
              guarded.failure() == C::Failure::Capacity && progress->snapshot() != revision &&
              guarded.read(0, actual.data(), 1) == C::Result::Rejected &&
              guarded.writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == C::Result::Rejected &&
              guarded.tryFailDemand(current, C::Failure::Capacity) == Demand::Unavailable,
              "current capacity failure closes the cache, wakes waiters and retains its reason");
    }
    {
        using Demand = C::DemandResult;
        C guarded(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && guarded.attach(fd), "attach unavailable-index demand session");
        close(fd);
        uint64_t demand = 0;
        check(guarded.tryBeginDemand(demand) == Demand::Ok &&
              guarded.tryFailDemand(demand, C::Failure::IndexUnavailable) == Demand::Ok &&
              guarded.failure() == C::Failure::IndexUnavailable,
              "unavailable index is retained as a distinct fallback reason");
    }
    {
        C guarded(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && guarded.attach(fd), "attach malformed-source demand session");
        close(fd);
        const auto request = guarded.beginRequest();
        check(guarded.beginResponse(request, initial).result == C::Result::Ok, "admit malformed-source response");
        uint64_t demand = 0;
        check(guarded.tryBeginDemand(demand) == C::DemandResult::Ok &&
              guarded.writeFromSourceChunk(request, 1, true, 0, original, sizeof(original)) == C::Result::Invalid &&
              guarded.failure() == C::Failure::OffsetMismatch,
              "pending demand does not hide an invalid source offset");
    }
#ifdef PLAYBACK_DIAGNOSTICS
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        using Protected = SessionByteCache::ProtectResult;
        C reserved(capacity);
        check(reserved.tryReserveFutureForTest({{0, block}}, 1) == Protected::Invalid,
              "an unattached session cannot reserve future data");
        const int fd = temporaryFile();
        check(fd >= 0 && reserved.attach(fd), "attach future reservation session");
        close(fd);
        const auto request = reserved.beginRequest();
        check(reserved.beginResponse(request, initial).result == C::Result::Ok,
              "admit future reservation response");
        auto wake = reserved.progress();
        check(wake && wake->valid(), "reservation uses the session-owned wakeup");
        auto previousRevision = wake->snapshot();
        check(reserved.tryReserveFutureForTest({{0, block}}, 1) == Protected::Protected &&
              wake->snapshot() != previousRevision, "new reservation wakes a waiting writer");
        previousRevision = wake->snapshot();
        check(reserved.tryReserveFutureForTest({{0, block}}, 1) == Protected::Protected &&
              wake->snapshot() == previousRevision, "unchanged reservation does not churn wakeups");
        SessionByteCache::Snapshot absent{};
        check(reserved.snapshot(absent) && absent.ranges.empty() && reserved.read(0, out, 1) == C::Result::Missing,
              "reservation cannot publish undownloaded bytes");
        check(reserved.tryReserveFutureForTest({{0, 3 * block}}, 1) == Protected::TooLarge &&
              wake->snapshot() == previousRevision, "an oversized replacement preserves the old reservation");
        std::vector<unsigned char> data(block, 0x39), actual(block);
        for (size_t i = 0; i < 5; ++i)
            check(reserved.writeFromSourceChunk(request, i * block, true, i * block,
                      data.data(), data.size()) == C::Result::Ok, "write reserved and evictable source blocks");
        check(reserved.read(0, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "the future reservation protects arriving source bytes");
        reserved.cancel();
        check(reserved.tryReserveFutureForTest({{block, 2 * block}}, 1) == Protected::Invalid &&
              reserved.read(0, actual.data(), actual.size()) == C::Result::Rejected,
              "cancellation cannot revive the old reservation or its data");
    }
    {
        // An indexed candidate reserves only possible dependencies; cache
        // coverage is established independently from the actual source bytes.
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        using Map = SessionTimelineMap;
        const std::vector<Map::Sample> video{{0, 8, 30, 40, true}, {8, 8, 40, 50, false}};
        const std::vector<Map::Sample> audio{{block, 8, 10, 20, true}, {block + 8, 8, 20, 30, true},
                                             {block + 16, 8, 30, 40, true}, {block + 24, 8, 40, 50, true}};
        Map::Candidate candidate;
        check(Map::candidateDependencies(video, &audio, 2, 35, candidate),
              "derive candidate video and selected audio dependencies");
        C reserved(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && reserved.attach(fd), "attach indexed reservation session");
        close(fd);
        const auto request = reserved.beginRequest();
        check(reserved.beginResponse(request, initial).result == C::Result::Ok, "admit indexed source");
        std::vector<SessionByteCache::Range> demand;
        for (const auto& part : candidate.bytes) demand.push_back({part.start, part.end});
        check(reserved.tryReserveFutureForTest(std::move(demand), 1) == SessionByteCache::ProtectResult::Protected,
              "reserve exact possible dependencies before source bytes arrive");
        // This checks byte residency only; the fixture assumes an independently
        // confirmed access point and does not prove real decoder access.
        const Map::Evidence assumedAccess{candidate.time, candidate.bytes};
        SessionByteCache::Snapshot snapshot{};
        check(reserved.snapshot(snapshot) && snapshot.ranges.empty() &&
              Map::validateEvidence({assumedAccess}, {}).empty(), "reservation does not create range evidence");
        std::vector<unsigned char> bytes(block, 0x4a), actual(32);
        check(reserved.writeFromSourceChunk(request, 0, true, 0, bytes.data(), 16) == C::Result::Ok &&
              reserved.writeFromSourceChunk(request, block, true, block, bytes.data(), 32) == C::Result::Ok,
              "download the indexed dependencies");
        for (size_t i = 2; i < 6; ++i)
            check(reserved.writeFromSourceChunk(request, i * block, true, i * block,
                      bytes.data(), bytes.size()) == C::Result::Ok, "recycle unrelated cached data");
        check(reserved.read(0, actual.data(), 16) == C::Result::Ok &&
              reserved.read(block, actual.data(), 32) == C::Result::Ok && reserved.snapshot(snapshot),
              "indexed dependencies remain available after other blocks are evicted");
        std::vector<Map::ByteRange> cached;
        for (const auto& part : snapshot.ranges) cached.push_back({part.start, part.end});
        const auto verified = Map::validateEvidence({assumedAccess}, cached);
        check(verified.size() == 1 && verified[0].startNs == 30 && verified[0].endNs == 50,
              "only actual downloaded dependencies pass independent byte validation");
    }
#endif
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        C segmented(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && segmented.attach(fd), "attach segmented writer cache");
        close(fd);
        const auto request = segmented.beginRequest();
        check(segmented.beginResponse(request, initial).result == C::Result::Ok,
              "admit segmented writer response");
        std::vector<unsigned char> data(block, 0x63), actual(block);
        for (size_t i = 0; i < 3; ++i)
            check(segmented.writeFromSourceChunk(request, i * block, true, i * block,
                      data.data(), data.size()) == C::Result::Ok, "seed one complete block per segment");
        check(segmented.tryProtectRanges({{0, 2 * block}}, 1) == SessionByteCache::ProtectResult::Protected,
              "protect two cached blocks for active playback");
        segmented.protectRead(2 * block);
        check(segmented.writeFromSourceChunk(request, 3 * block, true, 3 * block,
                  data.data(), data.size()) == C::Result::WouldBlock &&
              segmented.failure() == C::Failure::None && segmented.isAttached(),
              "a protected full cache blocks a complete segment without rejecting the source");
        check(segmented.read(0, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "blocked segment preserves existing protected bytes");
        check(segmented.tryClearProtection() &&
              segmented.writeFromSourceChunk(request, 3 * block, true, 3 * block,
                  data.data(), data.size()) == C::Result::Ok,
              "the same identity and offset can be retried after protection is released");
        const auto next = segmented.beginRequest();
        check(next > request && segmented.writeFromSourceChunk(request, 4 * block, true, 4 * block,
                  data.data(), data.size()) == C::Result::StaleResponse && segmented.failure() == C::Failure::None,
              "an old segmented response cannot write or invalidate the new request");
    }
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        C pending(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && pending.attach(fd), "attach pending segment cache");
        close(fd);
        const auto request = pending.beginRequest();
        check(pending.beginResponse(request, initial).result == C::Result::Ok,
              "admit pending segment response");
        std::vector<unsigned char> data(block, 0x71), actual(block);
        for (size_t i = 0; i < 3; ++i)
            check(pending.writeFromSourceChunk(request, i * block, true, i * block,
                      data.data(), data.size()) == C::Result::Ok, "seed pending segment cache");
        check(pending.tryProtectRanges({{0, block}}, 1) == SessionByteCache::ProtectResult::Protected,
              "protect playback block during segmented write");
        pending.protectRead(block);
        check(pending.writeFromSourceChunk(request, 3 * block, true, 3 * block,
                  data.data(), data.size()) == C::Result::Ok,
              "write the first source segment");
        check(pending.writeFromSourceChunk(request, 4 * block, true, 4 * block,
                  data.data(), data.size(), nullptr, {3 * block, 4 * block}) == C::Result::WouldBlock &&
              pending.read(3 * block, actual.data(), actual.size()) == C::Result::Ok && actual == data,
              "unconsumed first segment cannot be evicted to fit the next segment");
        pending.protectRead(4 * block);
        check(pending.writeFromSourceChunk(request, 4 * block, true, 4 * block,
                  data.data(), data.size(), nullptr, {4 * block, 4 * block}) == C::Result::Ok,
              "reading the prior segment makes room for the next segment");
    }
    {
        C malformed(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && malformed.attach(fd), "attach malformed segment cache");
        close(fd);
        const auto request = malformed.beginRequest();
        check(malformed.beginResponse(request, initial).result == C::Result::Ok,
              "admit malformed segment response");
        check(malformed.writeFromSourceChunk(request, SessionSparseCache::kBlockBytes - 1, true,
                  SessionSparseCache::kBlockBytes - 1, original, 2) == C::Result::Invalid &&
              malformed.failure() == C::Failure::InvalidBody,
              "cross-block segments remain terminal invalid input");
    }
    {
        C fragmented(capacity);
        const int fd = temporaryFile();
        check(fd >= 0 && fragmented.attach(fd), "attach fragmented segment cache");
        close(fd);
        const auto request = fragmented.beginRequest();
        check(fragmented.beginResponse(request, initial).result == C::Result::Ok &&
              fragmented.writeFromSourceChunk(request, 0, true, 0, original, 1) == C::Result::Ok &&
              fragmented.tryProtectRanges({{0, 1}}, 1) == SessionByteCache::ProtectResult::Protected,
              "protect the fragmented segment block");
        for (size_t i = 1; i < 128; ++i)
            check(fragmented.writeFromSourceChunk(request, i * 2, true, i * 2, original, 1) == C::Result::Ok,
                  "seed fragmented segment bytes");
        check(fragmented.writeFromSourceChunk(request, 256, true, 256, original, 1) == C::Result::Capacity &&
              fragmented.failure() == C::Failure::Capacity,
              "fragment metadata exhaustion is terminal, not a wait for free slots");
    }
    std::puts("PASS session coordinator: stale requests, origin changes, bounds and cancellation");
}
