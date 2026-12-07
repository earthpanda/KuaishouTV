#include <gst/gst.h>
#include <gst/gsttracer.h>
#include <cstdio>
#include <cstring>
#include <vector>

namespace {
// Test process only. Public tracer hooks observe the actual return value, without
// replacing event handlers or reading private node layouts. Logging can perturb timing.
struct EventCall { const char* action; GstEventType type; guint32 sequence; GstPad* pad; };
thread_local std::vector<EventCall> calls;
struct PlaybackEventTracer { GstTracer parent; };
struct PlaybackEventTracerClass { GstTracerClass parent; };
G_DEFINE_TYPE(PlaybackEventTracer, playback_event_tracer, GST_TYPE_TRACER)

void before(const char* action, GstPad* pad, GstEvent* event) {
    // pad remains alive until its synchronous post hook. Avoid path allocations
    // and successful-event logging in the hot path of the race being diagnosed.
    calls.push_back({action, GST_EVENT_TYPE(event), gst_event_get_seqnum(event), pad});
}
void after(const char* action, GstFlowReturn result) {
    if (calls.empty() || std::strcmp(calls.back().action, action) != 0) {
        fprintf(stderr, "event_trace unpaired_hook=%s\n", action);
        return;
    }
    const auto& call = calls.back();
    // Ignore expected unlinked/reconfigure responses during construction and
    // upstream rate fan-out. Only downstream control failures can poison aqueue.
    const bool control = call.type == GST_EVENT_INSTANT_RATE_CHANGE ||
        call.type == GST_EVENT_CUSTOM_DOWNSTREAM_OOB || call.type == GST_EVENT_FLUSH_START ||
        call.type == GST_EVENT_FLUSH_STOP;
    if (result != GST_FLOW_OK && control) {
        auto* path = gst_object_get_path_string(GST_OBJECT(call.pad));
        fprintf(stderr, "event_trace phase=end action=%s event=%s seq=%u result=%s pad=%s wall_us=%lld thread=%p\n",
            action, gst_event_type_get_name(call.type), call.sequence, gst_flow_get_name(result), path ? path : "unknown",
            static_cast<long long>(g_get_monotonic_time()), g_thread_self());
        g_free(path);
    }
    calls.pop_back();
}
void push_before(GObject*, GstClockTime, GstPad* pad, GstEvent* event) { before("push", pad, event); }
void push_after(GObject*, GstClockTime, GstPad*, gboolean result) { after("push", result ? GST_FLOW_OK : GST_FLOW_ERROR); }
void send_before(GObject*, GstClockTime, GstPad* pad, GstEvent* event) { before("send", pad, event); }
void send_after(GObject*, GstClockTime, GstPad*, GstFlowReturn result) { after("send", result); }
void playback_event_tracer_class_init(PlaybackEventTracerClass*) { }
void playback_event_tracer_init(PlaybackEventTracer* tracer) {
    gst_tracing_register_hook(GST_TRACER(tracer), "pad-push-event-pre", G_CALLBACK(push_before));
    gst_tracing_register_hook(GST_TRACER(tracer), "pad-push-event-post", G_CALLBACK(push_after));
    gst_tracing_register_hook(GST_TRACER(tracer), "pad-send-event-pre", G_CALLBACK(send_before));
    gst_tracing_register_hook(GST_TRACER(tracer), "pad-send-event-post", G_CALLBACK(send_after));
}
}

void install_playback_event_trace() {
    auto* tracer = g_object_new(playback_event_tracer_get_type(), nullptr);
    // Each registered hook retains its tracer until gst_deinit/process exit.
    g_object_unref(tracer);
}
