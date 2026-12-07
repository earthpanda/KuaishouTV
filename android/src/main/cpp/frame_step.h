#pragma once
#include <gst/gst.h>

/** Control-thread request. No clock, pixel mapping or worker thread; playbin coordinates audio.
 * STEP_DONE precedes the new preroll: completion also requires a settled PAUSED pipeline.
 */
struct PlaybackFrameStep {
    enum Status { IDLE, STEPPING, COMPLETE, END_OF_MEDIA };
    enum class Progress { WAITING, FINISHED, TIMED_OUT };
    Status status = IDLE;
    guint32 sequence = GST_SEQNUM_INVALID;
    GstClockTime framePosition = GST_CLOCK_TIME_NONE;
    gint64 deadlineUs = 0;
    bool done = false, eos = false;
    void clear();
    bool begin(GstElement* pipeline, GstElement* video);
    void onMessage(GstMessage* message);
    Progress poll(GstElement* pipeline, GstElement* video);
    static GstClockTime displayedPosition(GstElement* video);
};
