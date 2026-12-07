#include "session_cache_progress.h"

#include <cerrno>
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

static_assert(std::atomic<uint64_t>::is_always_lock_free,
              "cache progress notification must not acquire an internal atomic lock");

SessionCacheProgress::SessionCacheProgress() noexcept : fd_(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {}
SessionCacheProgress::~SessionCacheProgress() { if (fd_ >= 0) close(fd_); }

bool SessionCacheProgress::notify() noexcept {
    if (fd_ < 0 || failed_.load(std::memory_order_acquire)) return false;
    revision_.fetch_add(1, std::memory_order_release);
    const uint64_t one = 1;
    for (;;) {
        const ssize_t written = write(fd_, &one, sizeof(one));
        if (written == sizeof(one)) return true;
        if (written < 0 && errno == EINTR) continue;
        // Saturated eventfd is already readable, so a wakeup is pending.
        if (written < 0 && errno == EAGAIN) return true;
        failed_.store(true, std::memory_order_release);
        return false;
    }
}

SessionCacheProgress::WaitResult SessionCacheProgress::waitAfter(uint64_t revision) noexcept {
    if (fd_ < 0) return WaitResult::Error;
    bool expected = false;
    if (!waiter_.compare_exchange_strong(expected, true, std::memory_order_acquire)) return WaitResult::Busy;
    struct WaitGuard {
        std::atomic<bool>& active;
        ~WaitGuard() { active.store(false, std::memory_order_release); }
    } guard{waiter_};
    for (;;) {
        if (failed_.load(std::memory_order_acquire)) return WaitResult::Error;
        if (snapshot() != revision) return WaitResult::Changed;
        pollfd descriptor{fd_, POLLIN, 0};
        // This is a channel-health check, not a network or playback timeout.
        // A failed eventfd must not leave a writer blocked forever.
        const int ready = poll(&descriptor, 1, 1000);
        if (ready < 0 && errno == EINTR) continue;
        if (ready == 0) continue;
        if (ready < 0 || (descriptor.revents & (POLLERR | POLLHUP | POLLNVAL))) return WaitResult::Error;
        if (descriptor.revents & POLLIN) {
            uint64_t pending = 0;
            const auto readBytes = read(fd_, &pending, sizeof(pending));
            if (readBytes < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            if (readBytes != sizeof(pending)) return WaitResult::Error;
        }
    }
}
