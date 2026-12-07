#include "frame_step.h"

void PlaybackFrameStep::clear() { *this = PlaybackFrameStep{}; }

GstClockTime PlaybackFrameStep::displayedPosition(GstElement* video) {
    if (!video || !g_object_class_find_property(G_OBJECT_GET_CLASS(video), "last-sample"))
        return GST_CLOCK_TIME_NONE;
    GstSample* sample = nullptr;
    g_object_get(video, "last-sample", &sample, nullptr);
    if (!sample) return GST_CLOCK_TIME_NONE;
    const GstBuffer* buffer = gst_sample_get_buffer(sample);
    const auto pts = buffer ? GST_BUFFER_PTS(buffer) : GST_CLOCK_TIME_NONE;
    const GstSegment* segment = gst_sample_get_segment(sample);
    // MP4 edit lists/B-frame decode can rebase raw PTS (e.g. first PTS=100ms at
    // media time zero). Report the sample's stream time, never assume raw PTS=playhead.
    const auto position = segment && segment->format == GST_FORMAT_TIME && GST_CLOCK_TIME_IS_VALID(pts)
        ? gst_segment_to_stream_time(segment, GST_FORMAT_TIME, pts) : GST_CLOCK_TIME_NONE;
    gst_sample_unref(sample);
    return position;
}

bool PlaybackFrameStep::begin(GstElement* pipeline, GstElement* video) {
    GstState state = GST_STATE_NULL;
    if (!pipeline || status == STEPPING || status == END_OF_MEDIA ||
        gst_element_get_state(pipeline, &state, nullptr, 0) != GST_STATE_CHANGE_SUCCESS ||
        state != GST_STATE_PAUSED) return false;
    const auto current = displayedPosition(video);
    if (!GST_CLOCK_TIME_IS_VALID(current)) return false; // Excludes audio-only/unprerolled sources.
    GstEvent* event = gst_event_new_step(GST_FORMAT_BUFFERS, 1, 1.0, TRUE, FALSE);
    const auto next = gst_event_get_seqnum(event);
    if (!gst_element_send_event(pipeline, event)) return false;
    sequence = next;
    framePosition = current; // Last frame remains visible if no successor exists.
    deadlineUs = g_get_monotonic_time() + 3 * G_USEC_PER_SEC;
    done = eos = false;
    status = STEPPING;
    return true;
}

void PlaybackFrameStep::onMessage(GstMessage* message) {
    if (status != STEPPING || GST_MESSAGE_TYPE(message) != GST_MESSAGE_STEP_DONE ||
        gst_message_get_seqnum(message) != sequence) return;
    GstFormat format;
    guint64 amount, duration;
    gdouble rate;
    gboolean flush, intermediate, atEnd;
    gst_message_parse_step_done(message, &format, &amount, &rate, &flush, &intermediate, &duration, &atEnd);
    // Audio TIME steps have their own sequence; never complete a video request with one.
    if (format == GST_FORMAT_BUFFERS && amount == 1 && flush && !intermediate) {
        done = true;
        eos = atEnd;
    }
}

PlaybackFrameStep::Progress PlaybackFrameStep::poll(GstElement* pipeline, GstElement* video) {
    GstState state = GST_STATE_NULL;
    if (done && pipeline &&
        gst_element_get_state(pipeline, &state, nullptr, 0) == GST_STATE_CHANGE_SUCCESS &&
        state == GST_STATE_PAUSED) {
        const auto current = displayedPosition(video);
        if (GST_CLOCK_TIME_IS_VALID(current) || eos) {
            if (GST_CLOCK_TIME_IS_VALID(current)) framePosition = current;
            status = eos ? END_OF_MEDIA : COMPLETE;
            return Progress::FINISHED;
        }
    }
    return g_get_monotonic_time() >= deadlineUs ? Progress::TIMED_OUT : Progress::WAITING;
}
