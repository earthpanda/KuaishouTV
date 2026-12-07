#pragma once
#include <gst/gst.h>
G_BEGIN_DECLS
typedef gboolean (*PlaybackSessionTextIndexFn)(gpointer context, guint track_id,
    const gchar* stream_id, guint64 offset, guint32 size, gint64 start_ns, gint64 end_ns);
/* Diagnostic-only. Invoke on qtdemux's streaming thread, after pads are
 * exposed. On FALSE discard every callback. No byte is fetched here. */
gboolean playback_session_qtdemux_text_index(GstElement* element,
    PlaybackSessionTextIndexFn callback, gpointer context);

/* Test-only incremental capture. Invoke from the same demux streaming
 * callback as the full walk; a cursor belongs to exactly one demux lifetime. */
typedef struct {
    guint stream_count, stream_index, sample_index, completed_tracks;
    guint track_id, track_samples;
    guint64 total_samples;
    guint text_track_count;
    guint text_track_ids[64], text_track_samples[64];
    gint64 previous_end;
    gboolean started, finished;
} PlaybackSessionTextCursor;
typedef enum {
    PLAYBACK_TEXT_CURSOR_ERROR = -1,
    PLAYBACK_TEXT_CURSOR_NOT_READY = 0,
    PLAYBACK_TEXT_CURSOR_MORE = 1,
    PLAYBACK_TEXT_CURSOR_COMPLETE = 2
} PlaybackSessionTextCursorResult;
PlaybackSessionTextCursorResult playback_session_qtdemux_text_cursor_advance(
    GstElement* element, PlaybackSessionTextCursor* cursor, guint budget,
    PlaybackSessionTextIndexFn callback, gpointer context);
G_END_DECLS
