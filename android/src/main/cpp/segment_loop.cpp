#include "segment_loop.h"
#include "audio_cutover.h"
#include <cmath>

namespace {
guint32 send_segment(GstElement* pipeline, gint64 start, gint64 end, double rate, bool flush,
    bool accurate = true, guint32 requestedSequence = GST_SEQNUM_INVALID) {
    if (!pipeline || !std::isfinite(rate) || rate < 0.5 || rate > 2) return GST_SEQNUM_INVALID;
    auto flags = static_cast<GstSeekFlags>(GST_SEEK_FLAG_SEGMENT |
        (accurate ? GST_SEEK_FLAG_ACCURATE : GST_SEEK_FLAG_KEY_UNIT) |
        (flush ? GST_SEEK_FLAG_FLUSH : 0));
    GstEvent* event = gst_event_new_seek(rate, GST_FORMAT_TIME, flags,
        GST_SEEK_TYPE_SET, start * GST_MSECOND, GST_SEEK_TYPE_SET, end * GST_MSECOND);
    const guint32 sequence = requestedSequence == GST_SEQNUM_INVALID ? gst_util_seqnum_next() : requestedSequence;
    gst_event_set_seqnum(event, sequence);
    return playback_send_audio_control(pipeline, event) ? sequence : GST_SEQNUM_INVALID;
}
}

void PlaybackSegmentLoop::clear() {
    startMs = endMs = -1;
    sequence = GST_SEQNUM_INVALID;
    deferredSequence = GST_SEQNUM_INVALID;
    wholeVideo = false;
    segmentRate = 1.0;
}

bool PlaybackSegmentLoop::valid(gint64 start, gint64 end) {
    return start >= 0 && end <= G_MAXINT64 / GST_MSECOND && end > start && end - start >= 500;
}

bool PlaybackSegmentLoop::configure(GstElement* pipeline, gint64 start, gint64 end, double rate,
    bool whole, gint64 initialPositionMs, bool initialAccurate, guint32 requestedSequence) {
    if (!valid(start, end)) return false;
    const auto first = initialPositionMs < 0 ? start : initialPositionMs;
    if (first < start || first >= end) return false;
    const auto next = send_segment(pipeline, first, end, rate, true, initialAccurate, requestedSequence);
    if (next == GST_SEQNUM_INVALID) return false;
    startMs = start;
    endMs = end;
    sequence = next;
    deferredSequence = GST_SEQNUM_INVALID;
    wholeVideo = whole;
    segmentRate = rate;
    return true;
}

PlaybackSegmentLoop::Continuation PlaybackSegmentLoop::onDone(GstElement* pipeline, GstMessage* message, bool defer,
    guint32 requestedSequence) {
    if (!active() || GST_MESSAGE_TYPE(message) != GST_MESSAGE_SEGMENT_DONE ||
        gst_message_get_seqnum(message) != sequence) return Continuation::IGNORED;
    if (defer) {
        deferredSequence = sequence;
        return Continuation::DEFERRED;
    }
    deferredSequence = GST_SEQNUM_INVALID;
    return continueCurrent(pipeline, requestedSequence);
}

PlaybackSegmentLoop::Continuation PlaybackSegmentLoop::resumeDeferred(GstElement* pipeline, guint32 requestedSequence) {
    const auto pending = deferredSequence;
    deferredSequence = GST_SEQNUM_INVALID;
    if (!active() || pending == GST_SEQNUM_INVALID || pending != sequence) return Continuation::IGNORED;
    return continueCurrent(pipeline, requestedSequence);
}

PlaybackSegmentLoop::Continuation PlaybackSegmentLoop::continueCurrent(GstElement* pipeline, guint32 requestedSequence) {
    // The seek seqnum identifies this segment. Demuxers/bins can report an adjusted position
    // (timebase rounding/edit lists); comparing it byte-for-byte with B can strand playback.
    // The seek's stop still owns clipping. Rendered-buffer bounds are verified separately.
    // SEGMENT_DONE is posted when upstream has queued the segment, before sinks finish it.
    // Queue the next one without FLUSH; never wait for the UI position or reset the A/V clock.
    // Instant-rate overrides survive a non-flushing segment. Sending the latest
    // effective rate here would apply it twice; preserve the last flush's base.
    const auto next = send_segment(pipeline, startMs, endMs, segmentRate, false, true, requestedSequence);
    if (next == GST_SEQNUM_INVALID) return Continuation::FAILED;
    sequence = next;
    return Continuation::QUEUED;
}
