#include "buffered_timeline.h"
#include <cstdio>
#include <cstdlib>

namespace {
void require(bool condition, const char* message) {
    if (!condition) { std::fprintf(stderr, "BUFFER_TIMELINE_TEST: %s\n", message); std::abort(); }
}
struct Source {
    GstElement* element = gst_element_factory_make("identity", nullptr);
    GstPad* src = nullptr;
    GstPad* sink = nullptr;
    explicit Source(PlaybackBufferedTimeline& timeline) {
        require(element != nullptr, "identity element");
        src = gst_element_get_static_pad(element, "src");
        sink = gst_pad_new(nullptr, GST_PAD_SINK);
        require(src && sink, "pads");
        gst_pad_set_chain_function(sink, +[](GstPad*, GstObject*, GstBuffer* buffer) {
            gst_buffer_unref(buffer); return GST_FLOW_OK;
        });
        gst_pad_set_event_function(sink, +[](GstPad*, GstObject*, GstEvent* event) -> gboolean {
            gst_event_unref(event); return TRUE;
        });
        require(gst_pad_set_active(src, TRUE) && gst_pad_set_active(sink, TRUE), "activate pads");
        require(gst_pad_link(src, sink) == GST_PAD_LINK_OK, "link test source");
        timeline.attach(element);
    }
    ~Source() {
        gst_pad_unlink(src, sink);
        gst_pad_set_active(src, FALSE); gst_pad_set_active(sink, FALSE);
        gst_object_unref(sink); gst_object_unref(src); gst_object_unref(element);
    }
    void start(const char* capsName, guint32 seq, guint64 from = 0) {
        require(gst_pad_push_event(src, gst_event_new_stream_start("test-stream")), "stream start");
        GstCaps* caps = gst_caps_new_empty_simple(capsName);
        GstEvent* capsEvent = gst_event_new_caps(caps); gst_caps_unref(caps);
        require(gst_pad_push_event(src, capsEvent), "caps event");
        GstSegment segment;
        gst_segment_init(&segment, GST_FORMAT_TIME);
        segment.start = segment.time = segment.position = from;
        GstEvent* event = gst_event_new_segment(&segment);
        gst_event_set_seqnum(event, seq);
        require(gst_pad_push_event(src, event), "segment event");
    }
    void flush() {
        require(gst_pad_push_event(src, gst_event_new_flush_start()), "flush start");
        require(gst_pad_push_event(src, gst_event_new_flush_stop(TRUE)), "flush stop");
    }
    void send(guint64 start, guint64 duration) {
        GstBuffer* buffer = gst_buffer_new();
        GST_BUFFER_PTS(buffer) = start;
        GST_BUFFER_DURATION(buffer) = duration;
        require(gst_pad_push(src, buffer) == GST_FLOW_OK, "push buffer");
    }
};
}

void run_buffered_timeline_tests() {
    PlaybackBufferedTimeline timeline;
    PlaybackBufferedTimeline::Range range;
    Source video(timeline), audio(timeline);
    video.start("video/x-h264", 11);
    video.send(0, GST_SECOND);
    require(!timeline.range(0, range), "unknown stream cannot be ignored");
    // Initial segments from a demuxer may have independent seqnums before any seek.
    audio.start("audio/mpeg", 10);
    video.send(2 * GST_SECOND, GST_SECOND);
    audio.send(0, 2 * GST_SECOND);
    require(timeline.range(0, range) && range.startNs == 0 && range.endNs == GST_SECOND,
        "gap must not be counted as buffered");
    video.send(GST_SECOND, GST_SECOND);
    require(timeline.range(0, range) && range.endNs == 2 * GST_SECOND,
        "out of order frames join only when continuous, and audio bounds range");
    video.flush();
    require(!timeline.range(0, range), "flushing immediately invalidates old coverage");
    video.start("video/x-h264", 12, 10 * GST_SECOND);
    video.send(10 * GST_SECOND, GST_SECOND);
    require(!timeline.range(10 * GST_SECOND, range), "old audio segment cannot mix with new video");
    audio.flush();
    audio.start("audio/mpeg", 12, 10 * GST_SECOND);
    audio.send(10 * GST_SECOND, GST_SECOND);
    require(timeline.range(10 * GST_SECOND, range) && range.startNs == 10 * GST_SECOND &&
        range.endNs == 11 * GST_SECOND && range.sequence == 12, "new segment rebuilds coverage");
    video.send(11 * GST_SECOND, GST_CLOCK_TIME_NONE);
    require(!timeline.range(10 * GST_SECOND, range), "missing duration makes coverage unknown");
    puts("PASS: buffered media coverage uses actual timestamps, stream intersection, gaps and seek segments");
}
