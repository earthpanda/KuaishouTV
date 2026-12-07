#pragma once

// Called under cache locks; implementations must be nonblocking, noexcept,
// and must never re-enter cache or invoke application callbacks directly.
class SessionCacheInvalidation {
public:
    virtual ~SessionCacheInvalidation() = default;
    virtual void notify() noexcept = 0;
};
