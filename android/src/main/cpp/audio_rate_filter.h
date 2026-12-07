#pragma once

#include <gst/gst.h>

// Pitch compensation only. Playback speed and A/V scheduling remain owned by GstPipeline
// and GstAudioBaseSink. The returned floating element is owned by the caller/playbin.
GstElement* playback_create_audio_rate_filter();

// Floating output bin: converters -> pitch compensation -> converters -> sink, no queue.
// The caller retains a non-floating reference to an unparented sink; the bin takes its own.
// Place after playbin's queues so a rate change cannot leave seconds of old-pitch PCM queued.
GstElement* playback_create_audio_output(GstElement* sink);

// No position change, flushing, decoder restart or fallback seek.
gboolean playback_request_instant_rate(GstElement* pipeline, double rate);
