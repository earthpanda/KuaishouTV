#pragma once

#include <gst/gst.h>

G_BEGIN_DECLS
typedef gboolean (*PlaybackSessionIndexSampleFn)(gpointer context, gchar kind, guint64 offset,
    guint32 size, gint64 start_ns, gint64 end_ns, gboolean random_access);

/* Internal, synchronous extraction. Call only on the demuxer's streaming
 * thread once its pads are exposed; discard every callback on FALSE. Limited
 * to one indexed, unprotected video and one audio track with one edit each.
 * Track selection, decoder preroll, cache lifetime and publication are the
 * caller's responsibility; this function does not advertise buffered ranges. */
gboolean playback_session_qtdemux_index(GstElement* element,
    PlaybackSessionIndexSampleFn callback, gpointer context);
G_END_DECLS
