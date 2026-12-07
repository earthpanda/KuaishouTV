#pragma once

#include <gst/gst.h>
#include <cstdint>
#include <memory>
class PlaybackOutputRecording;

// Private GstAudioSink output for Android API 26+. GStreamer owns its output thread/clock.
gboolean playback_register_aaudio_sink();
void playback_aaudio_record(GstElement* sink, std::shared_ptr<PlaybackOutputRecording> recording);
#ifdef PLAYBACK_DIAGNOSTICS
// Test-only control; absent from release builds and the public SDK API.
gboolean playback_aaudio_test_error(GstElement* sink, int error, unsigned disconnectsAfterOpen);
gboolean playback_aaudio_test_snapshot(GstElement* sink, int64_t* written, int64_t* read, unsigned* recoveries);
#endif
