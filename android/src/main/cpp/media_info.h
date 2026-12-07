#pragma once
#include <gst/gst.h>
#include <string>

// Control-thread query of selected streams. No pad probes, pixels, retained objects or worker.
std::string playback_media_info(GstElement* pipeline, GstElement* video, GstElement* audio, bool test);
