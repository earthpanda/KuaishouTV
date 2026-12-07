#pragma once

#include "session_cache_coordinator.h"

#include <gst/gst.h>
#include <memory>

// The caller binds before the element enters READY/PAUSED and retains the
// coordinator for the source generation. Element and file references keep it
// alive independently during teardown. This does not activate download mode.
bool playback_session_cache_bind(GstElement* element, const std::shared_ptr<SessionCacheCoordinator>& session);

// Bind the same session to its HTTP source before it starts. This is not yet
// enabled by the player; rejection still needs a transparent fallback.
bool playback_session_http_bind(GstElement* source, const std::shared_ptr<SessionCacheCoordinator>& session);

// Called by the source boundary on a writable buffer after the matching HTTP
// response is accepted. The identity is carried in copyable GstMeta; the
// binding rejects a missing or stale identity. Elements that discard metadata
// still require a safe fallback before this can be enabled in production.
bool playback_session_cache_tag_buffer(GstBuffer* buffer, uint64_t request);
