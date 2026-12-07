#pragma once

#include <cstddef>
#include <cstdint>

// Called after a complete validated source write and after the coordinator
// lock is released. Notifications may arrive out of order or after session
// invalidation. Implementations must not perform I/O or wait on index work;
// a bounded queue may use a short, dedicated synchronization section.
// Discarded or stale observations must remain unknown, never confirmed.
class SessionCacheWriteObserver {
public:
    virtual ~SessionCacheWriteObserver() = default;
    virtual void onCacheWrite(uint64_t offset, const void* data, size_t size) noexcept = 0;
};
