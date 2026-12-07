/* Test-only renamed copy of the element, using the candidate per-element
 * proxy. Unbound elements delegate to the original sparse-file implementation. */
#define GETTEXT_PACKAGE "gstreamer-1.0"
#define PLAYBACK_BOUNDED_SESSION_CACHE 1
#define GstDownloadBuffer PlaybackProbeDownloadBuffer
#define GstDownloadBufferClass PlaybackProbeDownloadBufferClass
#define gst_download_buffer playback_probe_download_buffer
#define gst_download_buffer_get_type playback_probe_download_buffer_get_type
#define gst_download_buffer_init playback_probe_download_buffer_init
#define gst_download_buffer_class_init playback_probe_download_buffer_class_init
#define playback_probe_download_buffer_parent_class parent_class
#define downloadbuffer playback_probe_downloadbuffer
#include "../../main/cpp/session_gst_sparse_proxy.c"
#ifdef PLAYBACK_DIAGNOSTICS
#include <android/log.h>
#define PLAYBACK_DOWNLOAD_TRACE(...) G_STMT_START { \
  if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE")) \
    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", __VA_ARGS__); \
} G_STMT_END
#define PLAYBACK_TEST_WRITER_WAKE(dlbuf) G_STMT_START { \
  if (g_getenv("PLAYBACK_TEST_SEGMENTED_BACKPRESSURE")) \
    playback_session_writer_signal((dlbuf)->file); \
} G_STMT_END
#endif
#define gst_sparse_file_new() playback_sparse_proxy_new(GST_ELEMENT(dlbuf))
#define gst_sparse_file_free(file) playback_sparse_proxy_free(file)
#define gst_sparse_file_set_fd(file, fd) playback_sparse_proxy_set_fd(file, fd)
#define gst_sparse_file_clear(file) playback_sparse_proxy_clear(file)
#define gst_sparse_file_write(file, offset, data, count, available, error) \
  playback_sparse_proxy_write(file, buffer, offset, data, count, available, error)
#define gst_sparse_file_read(file, offset, data, count, remaining, error) \
  playback_sparse_proxy_read(file, offset, data, count, remaining, error)
#define gst_sparse_file_get_range_before(file, offset, start, stop) \
  playback_sparse_proxy_before(file, offset, start, stop)
#define gst_sparse_file_get_range_after(file, offset, start, stop) \
  playback_sparse_proxy_after(file, offset, start, stop)
#include "../../../../third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstdownloadbuffer.c"

#ifdef PLAYBACK_DIAGNOSTICS
gboolean playback_probe_segment_open (GstElement *element, guint64 read_pos, guint64 write_pos)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  if (dlbuf->file) { GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf); return FALSE; }
  dlbuf->file = playback_sparse_proxy_new (element);
  dlbuf->read_pos = read_pos;
  dlbuf->write_pos = write_pos;
  dlbuf->srcresult = dlbuf->sinkresult = GST_FLOW_OK;
  dlbuf->seeking = FALSE;
  if (dlbuf->file) playback_session_sparse_protect_read (dlbuf->file, read_pos);
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
  return dlbuf->file != NULL;
}

gint playback_probe_segment_run (GstElement *element, GstBuffer *buffer, guint64 *position)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GstMapInfo info;
  GError *error = NULL;
  gsize available = 0;
  if (!gst_buffer_map (buffer, &info, GST_MAP_READ)) return -1;
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  const TestSegmentResult result = playback_test_write_segments (dlbuf, buffer, &info,
      dlbuf->write_pos, &available, &error);
  if (position) *position = dlbuf->write_pos;
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
  gst_buffer_unmap (buffer, &info);
  if (error) { g_printerr ("segment probe error: %s\n", error->message); g_clear_error (&error); }
  return result;
}

void playback_probe_segment_advance (GstElement *element, guint64 read_pos)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  dlbuf->read_pos = read_pos;
  playback_session_sparse_protect_read (dlbuf->file, read_pos);
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
}

void playback_probe_segment_interrupt (GstElement *element, gboolean seek, guint64 position)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  if (seek) { dlbuf->seeking = TRUE; dlbuf->write_pos = position; }
  else dlbuf->sinkresult = GST_FLOW_FLUSHING;
  PLAYBACK_TEST_WRITER_WAKE (dlbuf);
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
}

void playback_probe_segment_close (GstElement *element)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  playback_sparse_proxy_free (dlbuf->file);
  dlbuf->file = NULL;
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
}

gboolean playback_probe_pad_open (GstElement *element, guint64 read_pos, guint64 write_pos)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  g_object_set (element, "temp-template", "/data/local/tmp/playback-pad-probe-XXXXXX", NULL);
  if (!gst_pad_activate_mode (dlbuf->sinkpad, GST_PAD_MODE_PUSH, TRUE)) return FALSE;
  if (!gst_pad_activate_mode (dlbuf->srcpad, GST_PAD_MODE_PULL, TRUE)) {
    gst_pad_activate_mode (dlbuf->sinkpad, GST_PAD_MODE_PUSH, FALSE);
    return FALSE;
  }
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  dlbuf->read_pos = read_pos;
  dlbuf->write_pos = write_pos;
  playback_session_sparse_protect_read (dlbuf->file, read_pos);
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
  return TRUE;
}

gint playback_probe_pad_chain (GstElement *element, GstBuffer *buffer, guint64 *position)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  const GstFlowReturn result = gst_pad_chain (dlbuf->sinkpad, gst_buffer_ref (buffer));
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  if (position) *position = dlbuf->write_pos;
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
  return result;
}

GstBuffer *playback_probe_pad_read (GstElement *element, guint64 offset, guint length)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  GstBuffer *buffer = NULL;
  return gst_pad_get_range (dlbuf->srcpad, offset, length, &buffer) == GST_FLOW_OK ? buffer : NULL;
}

gboolean playback_probe_pad_stop (GstElement *element)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  return gst_pad_activate_mode (dlbuf->sinkpad, GST_PAD_MODE_PUSH, FALSE);
}

gboolean playback_probe_pad_flush (GstElement *element)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  return gst_pad_send_event (dlbuf->sinkpad, gst_event_new_flush_start ());
}

gboolean playback_probe_pad_downstream_flush (GstElement *element, gboolean start)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  return gst_pad_send_event (dlbuf->srcpad, start ? gst_event_new_flush_start () :
      gst_event_new_flush_stop (TRUE));
}

void playback_probe_pad_close (GstElement *element)
{
  GstDownloadBuffer *dlbuf = GST_DOWNLOAD_BUFFER (element);
  gst_pad_activate_mode (dlbuf->srcpad, GST_PAD_MODE_PULL, FALSE);
  gst_pad_activate_mode (dlbuf->sinkpad, GST_PAD_MODE_PUSH, FALSE);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  gst_download_buffer_close_temp_location_file (dlbuf);
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
}
#endif
