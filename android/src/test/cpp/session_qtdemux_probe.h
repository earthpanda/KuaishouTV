#pragma once

#include <gst/gst.h>
#include "../../main/cpp/session_qtdemux_text_index.h"

G_BEGIN_DECLS
typedef gboolean (*PlaybackProbeSampleFn)(gpointer context, gchar kind, guint64 offset,
    guint32 size, gint64 start_ns, gint64 end_ns, gboolean random_access);
GType playback_probe_qtdemux_get_type(void);
/* Test-only; call on this demuxer's streaming thread after pads are exposed.
 * Rejects fragmented, protected, multi-edit or incomplete indexes. */
gboolean playback_probe_qtdemux_index(GstElement* element, PlaybackProbeSampleFn callback, gpointer context);
typedef gboolean (*PlaybackProbeTextSampleFn)(gpointer context, guint track_id,
    const gchar* stream_id, guint64 offset, guint32 size, gint64 start_ns, gint64 end_ns);
/* Isolated lookup proof; only call on the demux streaming thread. */
gboolean playback_probe_qtdemux_text_at(GstElement* element, gint64 target_ns,
    PlaybackProbeTextSampleFn callback, gpointer context);
gboolean playback_probe_qtdemux_text_index(GstElement* element,
    PlaybackSessionTextIndexFn callback, gpointer context);
PlaybackSessionTextCursorResult playback_probe_qtdemux_text_cursor(GstElement* element,
    PlaybackSessionTextCursor* cursor, guint budget, PlaybackSessionTextIndexFn callback, gpointer context);
G_END_DECLS
