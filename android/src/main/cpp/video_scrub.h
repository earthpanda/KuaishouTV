#pragma once
#include <gst/gst.h>
#include <atomic>
#include "segment_loop.h"

/** One control-thread drag, one in-flight seek and one replaceable target.
 * The sink probe only records segment/buffer identity; PAUSED preroll owns completion.
 * No pixels, decoder workers, clock or per-touch timer are created here.
 */
struct PlaybackVideoScrub {
    enum Status { IDLE, DRAGGING, SETTLING, COMPLETE };
    enum class Progress { WAITING, UPDATED, FINISHED, FAILED };
    gint64 id = 0, targetMs = -1, revision = 0;
    Status status = IDLE;
    GstClockTime framePosition = GST_CLOCK_TIME_NONE;
    bool active() const { return status == DRAGGING || status == SETTLING; }
    bool begin(GstElement* pipeline, GstElement* video, gint64 operation, gint64 durationMs, gint64 initialMs = -1);
    // Keep an active gesture and its latest target while the failed graph is
    // being rebuilt; graph recovery owns the eventual resumed dispatch.
    bool prepareForGraphRecovery();
    bool beginDuringGraphRecovery(GstElement* video, gint64 operation, gint64 durationMs,
                                  gint64 initialMs, bool oldGraphStopped);
    bool request(gint64 operation, gint64 positionMs, bool final, gint64 requestedRevision = 0);
    bool cancel(gint64 operation);
    Progress poll(GstElement* pipeline, GstElement* video, PlaybackSegmentLoop* loop, double rate);
    void clear();
    gint64 mediaDurationMs() const { return durationMs; }
    guint32 completedSequence() const { return status == COMPLETE ? sequence : GST_SEQNUM_INVALID; }
    ~PlaybackVideoScrub() { detach(); }
private:
    bool beginInternal(GstElement* pipeline, GstElement* video, gint64 operation,
                       gint64 durationMs, gint64 initialMs, bool graphRecovering);
    GstPad* pad = nullptr;
    gulong probeId = 0;
    std::atomic<guint32> segmentSequence{GST_SEQNUM_INVALID}, bufferSequence{GST_SEQNUM_INVALID};
    std::atomic<guint32> acceptedSequence{GST_SEQNUM_INVALID};
    std::atomic<bool> suppressBuffers{false};
    guint32 sequence = GST_SEQNUM_INVALID;
    gint64 durationMs = 0, lastDispatchUs = 0;
    bool pending = false, finishing = false, cancelled = false, inFlight = false, inFlightFinal = false;
    static GstPadProbeReturn observe(GstPad*, GstPadProbeInfo*, gpointer);
    void detach();
};
