#pragma once
#include <gst/gst.h>

// One named output per SDK pipeline; the control boundary finds its actual owner.
GstElement* playback_create_audio_output_bin();
// Transfer event ownership. Order non-flushing control before GStreamer state
// locks, so loop/rate events cannot enter a partial audio reset. Real seeks bypass.
gboolean playback_send_audio_control(GstElement* pipeline, GstEvent* event);

// Keep enough decoded audio to prime the pitch processor at loop boundaries,
// while bounding old serialized completion events as well as old PCM.
void playback_configure_audio_queue(GstElement* element);
// Install the known playbin extension before loading a source. Bounded inactive
// history preserves audible-time samples without stalling active-segment prefetch.
bool playback_configure_audio_selector(GstElement* playbin);

// The ghost pad observes playbin's switch request before its queued STREAM_START.
// Flush the output from the serialized stream thread, never a control-thread writer.
void playback_install_audio_cutover(GstElement* output, GstPad* firstSink);
bool playback_audio_cutover_pending(GstElement* playbin);
void playback_cancel_audio_cutover(GstElement* playbin);
