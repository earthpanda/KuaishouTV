/* Isolated test build of the pinned MP4 demuxer under a distinct type name.
 * Not linked into the SDK and never registered in the application process. */
#define GETTEXT_PACKAGE "gst-plugins-good-1.0"
#define HAVE_ZLIB 1
#define GstQTDemux PlaybackProbeQTDemux
#define GstQTDemuxClass PlaybackProbeQTDemuxClass
#define gst_qtdemux playback_probe_qtdemux
#define gst_qtdemux_get_type playback_probe_qtdemux_get_type
#define gst_qtdemux_init playback_probe_qtdemux_init
#define gst_qtdemux_class_init playback_probe_qtdemux_class_init
#define playback_probe_qtdemux_parent_class parent_class
#define qtdemux playback_probe_qtdemux_instance
#include "../../../../third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4/qtdemux.c"
#include "session_qtdemux_probe.h"

#include "../../main/cpp/session_qtdemux_index.h"
#define PLAYBACK_QT_INDEX_SYMBOL playback_probe_qtdemux_index
#include "../../main/cpp/session_qtdemux_index_impl.h"

#include "../../main/cpp/session_qtdemux_text_index.h"
#define PLAYBACK_QT_TEXT_INDEX_SYMBOL playback_probe_qtdemux_text_index
#include "../../main/cpp/session_qtdemux_text_index_impl.h"
#define PLAYBACK_QT_TEXT_CURSOR_SYMBOL playback_probe_qtdemux_text_cursor
#include "../../main/cpp/session_qtdemux_text_cursor_impl.h"

typedef struct {
  gint64 target;
  PlaybackProbeTextSampleFn callback;
  gpointer context;
  guint found;
} TextProbeQuery;

static gboolean
probe_text_match (gpointer data, guint track_id, const gchar *stream_id,
    guint64 offset, guint32 size, gint64 start, gint64 end)
{
  TextProbeQuery *query = data;
  if (start <= query->target && query->target < end) {
    ++query->found;
    return query->callback (query->context, track_id, stream_id, offset, size, start, end);
  }
  return TRUE;
}

gboolean
playback_probe_qtdemux_text_at (GstElement *element, gint64 target_ns,
    PlaybackProbeTextSampleFn callback, gpointer context)
{
  TextProbeQuery query = { target_ns, callback, context, 0 };
  gboolean indexed = callback && target_ns >= 0 &&
      playback_probe_qtdemux_text_index (element, probe_text_match, &query);
  return indexed;
}
