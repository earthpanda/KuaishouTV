#include "session_subtitle_positions.h"
#include <jni.h>
#include <gst/gst.h>
#include <cstdio>
#include <cstdlib>

static void require(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

static void frame(GstPad* source, guint32 sequence, GstClockTime time) {
    GstSegment segment;
    gst_segment_init(&segment, GST_FORMAT_TIME);
    GstEvent* event = gst_event_new_segment(&segment);
    gst_event_set_seqnum(event, sequence);
    require(gst_pad_push_event(source, event), "send segment");
    GstBuffer* buffer = gst_buffer_new_allocate(nullptr, 1, nullptr);
    GST_BUFFER_PTS(buffer) = time;
    require(gst_pad_push(source, buffer) == GST_FLOW_OK, "push frame");
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_probe_SubtitlePositionsProbe_verify(JNIEnv*, jclass) {
    GstElement* sink = gst_element_factory_make("fakesink", nullptr);
    require(sink != nullptr, "fakesink available");
    g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
    GstPad* source = gst_pad_new("source", GST_PAD_SRC);
    GstPad* sinkPad = gst_element_get_static_pad(sink, "sink");
    require(gst_pad_set_active(source, TRUE), "activate source");
    require(gst_pad_link(source, sinkPad) == GST_PAD_LINK_OK, "link source");
    require(gst_element_set_state(sink, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start sink");
    require(gst_pad_push_event(source, gst_event_new_stream_start("subtitle-position-test")), "stream start");

    SessionResumePosition initial;
    require(initial.armInitial(sink), "arm initial video timeline");
    require(!initial.observedFrame(0), "initial timeline needs a real buffer");
    frame(source, 51, 0);
    require(initial.observedFrame(0), "initial frame is confirmed by its own segment");
    frame(source, 52, GST_SECOND);
    require(!initial.observedFrame(GST_SECOND) && !initial.observedFrame(0),
            "a later segment permanently invalidates the initial timeline");
    frame(source, 51, 0);
    require(!initial.observedFrame(0), "an old segment cannot revive initial evidence");
    initial.clear();
    require(initial.armInitial(sink), "rearm a fresh initial timeline");
    frame(source, 61, 0);
    require(initial.observedFrame(0), "fresh initial timeline accepts its own frame");
    require(gst_pad_push_event(source, gst_event_new_flush_start()), "flush initial timeline");
    require(!initial.observedFrame(0), "flush immediately invalidates initial evidence");
    require(gst_pad_push_event(source, gst_event_new_flush_stop(TRUE)), "finish initial flush");
    frame(source, 61, 0);
    require(!initial.observedFrame(0), "an old sequence cannot revive evidence after flush");
    initial.clear();

    SessionSubtitlePositions pending;
    SessionResumePosition first, second;
    require(first.arm(sink, 598000, 101), "arm current segment");
    require(second.arm(sink, 0, 102), "arm queued segment");
    pending.append(first);
    pending.append(second);
    frame(source, 101, 598 * GST_SECOND);
    require(!pending.consume(0), "queued segment must not match an old frame");
    require(pending.consume(598 * GST_SECOND), "consume current segment without losing queued segment");
    require(!pending.empty(), "queued segment remains after current frame");
    frame(source, 102, 0);
    require(pending.consume(0) && pending.empty(), "consume queued segment on its own frame");

    SessionResumePosition obsolete, latest;
    require(obsolete.arm(sink, 1, 201) && latest.arm(sink, 2, 202), "arm replacement segments");
    pending.append(obsolete);
    pending.append(latest);
    frame(source, 201, GST_SECOND);
    frame(source, 202, 2 * GST_SECOND);
    require(!pending.consume(GST_SECOND), "superseded segment must not confirm an old frame");
    require(pending.consume(2 * GST_SECOND) && pending.empty(), "newer output discards superseded probes");

    for (guint32 i = 0; i < SessionSubtitlePositions::MAX_PENDING + 1; ++i) {
        SessionResumePosition position;
        require(position.arm(sink, i, 1000 + i), "arm bounded position");
        pending.append(position);
    }
    require(pending.overflowed(), "overflow is explicit");
    pending.clear();
    require(pending.empty() && !pending.overflowed(), "clear removes probes and overflow");
    gst_element_set_state(sink, GST_STATE_NULL);
    gst_pad_unlink(source, sinkPad);
    gst_pad_set_active(source, FALSE);
    gst_object_unref(sinkPad);
    gst_object_unref(source);
    gst_object_unref(sink);
    std::puts("SESSION_SUBTITLE_POSITIONS result=PASS");
}
