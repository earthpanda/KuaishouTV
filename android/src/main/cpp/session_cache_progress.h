#pragma once

#include <atomic>
#include <cstdint>

// Session-owned wakeup primitive for one download writer. The owner must keep
// this object alive while the writer waits and notify on cancellation. No
// cache or downloadbuffer lock may be held while waiting.
class SessionCacheProgress {
public:
    enum class WaitResult { Changed, Busy, Error };
    SessionCacheProgress() noexcept;
    ~SessionCacheProgress();
    SessionCacheProgress(const SessionCacheProgress&) = delete;
    SessionCacheProgress& operator=(const SessionCacheProgress&) = delete;

    bool valid() const noexcept { return fd_ >= 0; }
    uint64_t snapshot() const noexcept { return revision_.load(std::memory_order_acquire); }
    // Nonblocking, including when called under the session/cache lock. False
    // means the notification mechanism failed, not that the cache advanced.
    bool notify() noexcept;
    // The caller must recheck its request identity, seek/flush and capacity
    // after Changed. A second simultaneous waiter receives Busy.
    WaitResult waitAfter(uint64_t revision) noexcept;
#ifdef PLAYBACK_DIAGNOSTICS
    bool waiterActiveForTest() const noexcept { return waiter_.load(std::memory_order_acquire); }
    void failForTest() noexcept { failed_.store(true, std::memory_order_release); }
#endif

private:
    int fd_ = -1;
    std::atomic<uint64_t> revision_{0};
    std::atomic<bool> waiter_{false};
    std::atomic<bool> failed_{false};
};
