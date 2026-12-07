#pragma once

#include "session_cache_invalidation.h"
#include <gst/gst.h>
#include <atomic>

// A cache callback only flips an atomic flag and wakes the existing control
// context. A single source coalesces repeated evictions without a new thread.
class SessionCoverageSignal final : public SessionCacheInvalidation {
public:
    explicit SessionCoverageSignal(GMainContext* context);
    ~SessionCoverageSignal() override;
    void notify() noexcept override;
    bool pending() const noexcept { return pending_.load(); }
    void consume() noexcept { pending_.exchange(false); }
private:
    GMainContext* context_;
    std::atomic<bool> pending_{false};
};

// Caller owns the source and destroys it before releasing the signal.
GSource* playback_coverage_source(SessionCoverageSignal* signal, GMainContext* context,
                                  GSourceFunc callback, gpointer data);
