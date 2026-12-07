#include "../../main/cpp/pipeline_shutdown.h"
#include <jni.h>

#include <cstdio>
#include <cstdlib>

struct FaultElement {
    GstElement parent;
    GstStateChange failingTransition;
    int remainingFailures;
    int attempts;
};
struct FaultElementClass { GstElementClass parent; };

G_DEFINE_TYPE(FaultElement, fault_element, GST_TYPE_ELEMENT)

static GstStateChangeReturn change_state(GstElement* element, GstStateChange transition) {
    auto* fault = reinterpret_cast<FaultElement*>(element);
    if (transition == fault->failingTransition) {
        ++fault->attempts;
        if (fault->remainingFailures > 0) {
            --fault->remainingFailures;
            return GST_STATE_CHANGE_FAILURE;
        }
    }
    return GST_ELEMENT_CLASS(fault_element_parent_class)->change_state(element, transition);
}

static void fault_element_class_init(FaultElementClass* klass) {
    GST_ELEMENT_CLASS(klass)->change_state = change_state;
}
static void fault_element_init(FaultElement* fault) {
    fault->failingTransition = GST_STATE_CHANGE_PLAYING_TO_PAUSED;
    fault->remainingFailures = fault->attempts = 0;
}

static void require(bool condition, const char* message) {
    if (!condition) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

static void verify(GstStateChange transition, int failures, int expectedAttempts, bool succeeds) {
    GstElement* pipeline = gst_pipeline_new(nullptr);
    auto* fault = reinterpret_cast<FaultElement*>(g_object_new(fault_element_get_type(), nullptr));
    require(pipeline && fault && gst_bin_add(GST_BIN(pipeline), GST_ELEMENT(fault)), "create test pipeline");
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start test pipeline");
    fault->failingTransition = transition;
    fault->remainingFailures = failures;
    const auto result = playback_shutdown_pipeline(pipeline);
    require((result != GST_STATE_CHANGE_FAILURE) == succeeds, "shutdown result");
    require(fault->attempts == expectedAttempts, "bounded attempts");
    GstState state = GST_STATE_VOID_PENDING;
    gst_element_get_state(pipeline, &state, nullptr, 0);
    if (succeeds) require(state == GST_STATE_NULL, "successful shutdown reaches NULL");
    else {
        require(state != GST_STATE_NULL, "failure is not reported as success");
        fault->remainingFailures = 0;
        require(gst_element_set_state(pipeline, GST_STATE_NULL) != GST_STATE_CHANGE_FAILURE, "release failed fixture");
    }
    gst_object_unref(pipeline);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_probe_PipelineShutdownProbe_nativeRun(JNIEnv*, jclass) {
    verify(GST_STATE_CHANGE_PLAYING_TO_PAUSED, 0, 1, true);
    verify(GST_STATE_CHANGE_PLAYING_TO_PAUSED, 1, 2, true);
    verify(GST_STATE_CHANGE_PAUSED_TO_READY, 1, 2, true);
    verify(GST_STATE_CHANGE_PLAYING_TO_PAUSED, 3, 3, false);
    std::puts("PIPELINE_SHUTDOWN result=PASS");
}
