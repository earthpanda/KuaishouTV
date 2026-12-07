/* Source-built replacement for the pinned coreelements downloadbuffer object.
 * Without a per-element binding every sparse-file operation delegates to the
 * original GStreamer implementation; bound sessions use the SDK callbacks. */
#define GETTEXT_PACKAGE "gstreamer-1.0"
#define PLAYBACK_BOUNDED_SESSION_CACHE 1
#include "session_gst_sparse_proxy.c"

#ifdef PLAYBACK_DIAGNOSTICS
#include <android/log.h>
#define PLAYBACK_DOWNLOAD_TRACE(...) G_STMT_START { \
  if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") && !g_getenv("PLAYBACK_TEST_QUIET_CACHE_TRACE")) \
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

/* The playback gate requests this only when the displayed frame has a
 * verified, nearly exhausted cached range. Do not infer playback demand from
 * every demux read: metadata and other tracks can read different offsets. */
void
playback_session_download_refill (GstElement * element)
{
  GstDownloadBuffer *dlbuf;
  gsize start, stop;
  gboolean failed = FALSE;

  if (!element || !GST_IS_DOWNLOAD_BUFFER (element))
    return;
  dlbuf = GST_DOWNLOAD_BUFFER (element);
  GST_DOWNLOAD_BUFFER_MUTEX_LOCK (dlbuf);
  if (dlbuf->file && playback_session_sparse_is_bound (dlbuf->file) &&
      GST_PAD_MODE (dlbuf->srcpad) == GST_PAD_MODE_PULL &&
      dlbuf->srcresult == GST_FLOW_OK && !dlbuf->seeking &&
      dlbuf->read_pos < dlbuf->upstream_size &&
      gst_sparse_file_get_range_before (dlbuf->file, dlbuf->read_pos, &start, &stop) &&
      start <= dlbuf->read_pos && dlbuf->read_pos <= stop &&
      stop < dlbuf->upstream_size &&
      (dlbuf->write_pos < dlbuf->read_pos || dlbuf->write_pos > stop)) {
    failed = !perform_seek_to_offset (dlbuf, stop) && dlbuf->srcresult == GST_FLOW_OK;
  }
  GST_DOWNLOAD_BUFFER_MUTEX_UNLOCK (dlbuf);
  if (failed)
    GST_ELEMENT_ERROR (dlbuf, RESOURCE, SEEK,
        ("Unable to refill the current playback range."), (NULL));
}
