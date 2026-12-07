#pragma once

#include <gst/gst.h>

G_BEGIN_DECLS

/* Called off the playback control thread, with a live element reference. */
void playback_session_download_refill(GstElement* element);

G_END_DECLS
