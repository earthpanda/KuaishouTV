#include "session_cache_budget.h"

#include <algorithm>
#include <limits>
#include <sys/statvfs.h>

size_t SessionCacheBudget::select(uint64_t availableBytes, size_t requestedBytes) {
    const uint64_t reserve = std::max(MinimumFreeBytes, availableBytes / 10);
    if (availableBytes <= reserve) return 0;
    const uint64_t availableForCache = availableBytes - reserve;
    const uint64_t limit = std::min({MaximumBytes, availableForCache,
                                    static_cast<uint64_t>(requestedBytes),
                                    static_cast<uint64_t>(std::numeric_limits<size_t>::max())});
    const uint64_t aligned = limit - limit % BlockBytes;
    return aligned < MinimumCacheBytes ? 0 : static_cast<size_t>(aligned);
}

size_t SessionCacheBudget::forFile(int fd, size_t requestedBytes) {
    struct statvfs info{};
    if (fd < 0 || fstatvfs(fd, &info) != 0) return 0;
    const uint64_t unit = info.f_frsize ? info.f_frsize : info.f_bsize;
    if (!unit) return 0;
    const uint64_t blocks = info.f_bavail;
    const uint64_t available = blocks > std::numeric_limits<uint64_t>::max() / unit
        ? std::numeric_limits<uint64_t>::max() : blocks * unit;
    return select(available, requestedBytes);
}
