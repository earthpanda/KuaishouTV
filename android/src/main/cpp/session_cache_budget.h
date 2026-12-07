#pragma once

#include <cstddef>
#include <cstdint>

// Session-local disk budget, including headroom for file-system allocation.
// A zero result disables disk caching for this session; it must not stop playback.
class SessionCacheBudget {
public:
    static constexpr uint64_t MaximumBytes = 512ull * 1024 * 1024;
    static constexpr uint64_t MinimumFreeBytes = 256ull * 1024 * 1024;
    static constexpr uint64_t BlockBytes = 256ull * 1024;
    static constexpr uint64_t MinimumCacheBytes = 1024ull * 1024;

    static size_t select(uint64_t availableBytes, size_t requestedBytes);
    static size_t forFile(int fd, size_t requestedBytes);
};
