#pragma once
#include <gst/gst.h>

/** Control-thread only. Seqnums isolate late/duplicate segment-done messages after reconfiguration.
 * GStreamer owns clocking, clipping, bounded decode queues and inter-segment running-time.
 */
struct PlaybackSegmentLoop {
    enum class Continuation { IGNORED, QUEUED, FAILED, DEFERRED };
    gint64 startMs = -1;
    gint64 endMs = -1;
    guint32 sequence = GST_SEQNUM_INVALID;
    bool wholeVideo = false;
    double segmentRate = 1.0;
    bool active() const { return sequence != GST_SEQNUM_INVALID; }
    void clear();
    static bool valid(gint64 start, gint64 end);
    bool configure(GstElement* pipeline, gint64 start, gint64 end, double rate,
        bool whole = false, gint64 initialPositionMs = -1, bool initialAccurate = true,
        guint32 requestedSequence = GST_SEQNUM_INVALID);
    // A scrub needs its final preroll before a following segment can reach the sink.
    // Keep at most one matching completion; a new seek/clear invalidates it.
    Continuation onDone(GstElement* pipeline, GstMessage* message, bool defer = false,
                        guint32 requestedSequence = GST_SEQNUM_INVALID);
    Continuation resumeDeferred(GstElement* pipeline, guint32 requestedSequence = GST_SEQNUM_INVALID);
private:
    guint32 deferredSequence = GST_SEQNUM_INVALID;
    Continuation continueCurrent(GstElement* pipeline, guint32 requestedSequence);
};
