#pragma once
#include <gst/gst.h>

// Source-built GstGLFilter: RGBA/2D GLMemory only; no CPU filter fallback.
// Counter counts submitted shader passes, not physical screen presentations; resets per instance.
gboolean playback_register_grayscale();
guint64 playback_grayscale_frames(GstElement* filter);
