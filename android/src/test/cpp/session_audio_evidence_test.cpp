#include "../../main/cpp/session_audio_evidence.h"

#include <jni.h>
#include <cstdio>
#include <cstdlib>

static void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL audio evidence: %s\n", message); std::exit(1); }
}

static GstFlowReturn consume(GstPad*, GstObject*, GstBuffer* buffer) {
    gst_buffer_unref(buffer);
    return GST_FLOW_OK;
}

static gboolean event(GstPad*, GstObject*, GstEvent* value) {
    gst_event_unref(value);
    return TRUE;
}

static void segment(GstPad* pad, guint32 sequence) {
    GstSegment value;
    gst_segment_init(&value, GST_FORMAT_TIME);
    GstEvent* next = gst_event_new_segment(&value);
    gst_event_set_seqnum(next, sequence);
    check(gst_pad_send_event(pad, next), "send segment");
}

static void buffer(GstPad* pad, GstClockTime pts, bool decodeOnly = false) {
    GstBuffer* value = gst_buffer_new();
    GST_BUFFER_PTS(value) = pts;
    if (decodeOnly) GST_BUFFER_FLAG_SET(value, GST_BUFFER_FLAG_DECODE_ONLY);
    check(gst_pad_chain(pad, value) == GST_FLOW_OK, "send buffer");
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SessionDownloadBufferProbe_nativeAudioEvidenceTest(JNIEnv*, jclass) {
    GstPad* pad = gst_pad_new("sink", GST_PAD_SINK);
    check(pad != nullptr, "create sink pad");
    gst_pad_set_chain_function(pad, consume);
    gst_pad_set_event_function(pad, event);
    check(gst_pad_set_active(pad, TRUE), "activate sink pad");
    SessionAudioEvidence evidence;
    check(evidence.attachPad(pad), "attach evidence probe");
    check(gst_pad_send_event(pad, gst_event_new_stream_start("test-audio")), "send stream start");
    segment(pad, 101);
    check(!evidence.observed(101), "segment alone cannot prove decoded output");
    check(!evidence.observedCurrent(), "initial segment alone cannot prove decoded output");
    buffer(pad, GST_CLOCK_TIME_NONE);
    buffer(pad, 10 * GST_SECOND, true);
    check(!evidence.observed(101), "invalid or decode-only buffer is not evidence");
    buffer(pad, 10 * GST_SECOND);
    check(evidence.observed(101) && !evidence.observed(102), "valid audio proves only its own segment");
    check(evidence.observedCurrent(), "initial decoded audio proves the current audio segment");
    segment(pad, 102);
    check(!evidence.observed(101) && !evidence.observed(102), "new segment clears earlier evidence");
    check(!evidence.observedCurrent(), "new segment must not reuse initial audio evidence");
    buffer(pad, 20 * GST_SECOND);
    check(evidence.observed(102), "new segment gains evidence after decoded audio");
    check(gst_pad_send_event(pad, gst_event_new_flush_start()), "send flush start");
    check(!evidence.observed(102), "flush invalidates previous evidence");
    check(!evidence.observedCurrent(), "flush invalidates current audio evidence");
    evidence.clear();
    check(!evidence.observed(102), "released probe retains no evidence");
    gst_pad_set_active(pad, FALSE);
    gst_object_unref(pad);
    std::puts("PASS session audio evidence: sequence, decoded buffer, flush and release");
    return 0;
}
