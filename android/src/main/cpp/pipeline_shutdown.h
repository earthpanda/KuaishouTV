#pragma once

#include <android/log.h>
#include <gst/gst.h>

// A source error can abort the downward transition before every child reaches
// NULL. GStreamer resets a failed state on the next explicit state request.
// This retries local cleanup only; it never retries the source or playback.
inline GstStateChangeReturn playback_shutdown_pipeline(GstElement* pipeline) {
    auto result = gst_element_set_state(pipeline, GST_STATE_NULL);
    for (int attempt = 2; result == GST_STATE_CHANGE_FAILURE && attempt <= 3; ++attempt) {
        __android_log_print(ANDROID_LOG_WARN, "PlaybackRelease", "event=null_retry attempt=%d", attempt);
        result = gst_element_set_state(pipeline, GST_STATE_NULL);
    }
    if (result == GST_STATE_CHANGE_FAILURE)
        __android_log_print(ANDROID_LOG_ERROR, "PlaybackRelease", "event=null_failed attempts=3");
    return result;
}
