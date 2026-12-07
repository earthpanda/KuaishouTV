#pragma once

#include <gst/gst.h>

// Control-thread-only transition for a single failed cache. It does not own
// playback intent, the latest target, track selection, loops or recording.
// The caller must coordinate those and observe the new graph's errors. State
// queries are non-blocking; no timeout, timer or worker is created here.
// complete() confirms the paused graph state, not arrival of the requested
// video frame. The caller must observe frame/segment identity before claiming
// an accurate seek, and must coordinate cancellation and stale bus messages.
class SessionCacheRecovery {
public:
    enum class Phase { Idle, Stopping, Preparing, Seeking, Complete, Failed };
    SessionCacheRecovery(GstElement* player, GstBus* bus);
    ~SessionCacheRecovery();
    SessionCacheRecovery(const SessionCacheRecovery&) = delete;
    SessionCacheRecovery& operator=(const SessionCacheRecovery&) = delete;

    // Suppress stale graph messages while another owner asynchronously releases
    // references needed before the reset. The destructor restores the bus.
    bool prepareForReset();
    bool begin(bool wasPrepared);
    bool startOrdinaryBuffering();
    // A new flushing seek may replace an earlier in-flight target. The caller
    // still owns command revision/acknowledgment and final frame verification.
    bool seek(gint64 positionMs, double rate, guint32 sequence = GST_SEQNUM_INVALID);
    // The caller may use an existing segment/loop owner to issue its own
    // flushing seek. This transition only tracks the resulting graph state.
    bool externalSeekStarted();
    // An existing gesture owns its own seek and frame-sequence confirmation.
    bool handoffToScrub();
    bool complete();
    Phase phase() const { return phase_; }
    GstState resetState() const { return resetState_; }

private:
    bool reached(GstState target) const;
    bool fail();
    void restoreBus();
    GstElement* player_;
    GstBus* bus_;
    GstState resetState_ = GST_STATE_VOID_PENDING;
    Phase phase_ = Phase::Idle;
    bool busFlushing_ = false;
};
