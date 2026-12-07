#pragma once

#include <gst/gst.h>

// An explicit seek remains the requested recovery point until its own video
// segment produces a buffer. Thereafter the same probe tracks stream time as
// playback advances. Only the control thread owns arm/snapshot/clear; the
// pad callback publishes the current segment and time through atomics.
class SessionResumePosition {
public:
    SessionResumePosition() = default;
    SessionResumePosition(const SessionResumePosition&) = delete;
    SessionResumePosition& operator=(const SessionResumePosition&) = delete;
    bool arm(GstElement* video, gint64 targetMs, guint32 sequence);
    // Captures only the first segment of a newly created graph. A flush,
    // replacement stream or later segment permanently invalidates it.
    bool armInitial(GstElement* video);
    // Control-thread ownership transfer, including the installed pad probe.
    void swap(SessionResumePosition& other) noexcept;
    bool snapshot(gint64& positionMs) const;
    // Confirms the displayed stream-time was observed on the armed seek's
    // video segment. A target alone is never evidence of a displayed frame.
    bool observedFrame(gint64 positionNs) const;
    guint32 sequence() const;
    void clear();
    ~SessionResumePosition() { clear(); }

private:
    struct ProbeData;
    static GstPadProbeReturn observe(GstPad*, GstPadProbeInfo*, gpointer);
    static void destroy(gpointer);
    bool install(GstElement* video, gint64 targetMs, guint32 sequence, bool initial);
    GstPad* pad_ = nullptr;
    gulong probe_ = 0;
    ProbeData* data_ = nullptr; // Owned by the pad probe until its destroy callback.
    gint64 targetMs_ = -1;
};
