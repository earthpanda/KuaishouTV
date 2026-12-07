/* Included only by the source-built downloadbuffer wrapper, before its macros.
 * The SDK binding is an optional C callback table; no link back to SDK native. */
#include "session_gst_sparse_proxy.h"
#ifdef PLAYBACK_DIAGNOSTICS
#include <android/log.h>
static gint playback_sparse_trace_read_tick;
static gint playback_sparse_trace_write_tick;
static gboolean
playback_sparse_trace_due (gint *last_tick)
{
  if (!g_getenv ("PLAYBACK_TEST_CACHE_BUFFER_TRACE") || g_getenv ("PLAYBACK_TEST_QUIET_CACHE_TRACE")) return FALSE;
  const gint tick = (gint) (g_get_monotonic_time () / 250000);
  return g_atomic_int_exchange (last_tick, tick) != tick;
}
#endif

typedef struct {
  GstSparseFile *original;
  const PlaybackSessionSparseOps *ops;
  gpointer custom;
} PlaybackSessionSparseProxy;

static inline gboolean
playback_session_sparse_is_bound (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  return proxy && proxy->ops != NULL;
}

#ifdef PLAYBACK_DIAGNOSTICS
/* Diagnostic writer bridge: the handle retains the original session while
 * qlock is dropped. Never dereference the old sparse-file pointer afterwards. */
typedef struct {
  const PlaybackSessionBackpressureOps *ops;
  gpointer handle;
} PlaybackSessionWriterWait;

static inline PlaybackSessionWriterWait *
playback_session_writer_acquire (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  const PlaybackSessionBackpressureOps *ops = proxy && proxy->ops ? proxy->ops->backpressure : NULL;
  if (!ops || !ops->chunk_size || !ops->write_chunk || !ops->acquire || !ops->release ||
      !ops->matches || !ops->revision || !ops->wait || !ops->signal) return NULL;
  PlaybackSessionWriterWait *wait = g_try_new0 (PlaybackSessionWriterWait, 1);
  if (!wait) return NULL;
  wait->ops = ops;
  wait->handle = ops->acquire (proxy->custom);
  if (!wait->handle) { g_free (wait); return NULL; }
  return wait;
}

static inline void
playback_session_writer_release (PlaybackSessionWriterWait *wait)
{
  if (!wait) return;
  wait->ops->release (wait->handle);
  g_free (wait);
}

static inline gboolean
playback_session_writer_matches (GstSparseFile *file, PlaybackSessionWriterWait *wait)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  return proxy && proxy->ops && wait && proxy->ops->backpressure == wait->ops &&
      wait->ops->matches (proxy->custom, wait->handle);
}

static inline void
playback_session_writer_signal (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (proxy && proxy->ops && proxy->ops->backpressure && proxy->ops->backpressure->signal)
    proxy->ops->backpressure->signal (proxy->custom);
}
#endif

GQuark
playback_session_sparse_binding_quark (void)
{
  return g_quark_from_static_string ("playback-session-sparse-binding-v1");
}

static GstSparseFile *
playback_sparse_proxy_new (GstElement *element)
{
  PlaybackSessionSparseProxy *proxy = g_new0 (PlaybackSessionSparseProxy, 1);
  PlaybackSessionSparseBinding *binding = g_object_get_qdata (G_OBJECT (element),
      playback_session_sparse_binding_quark ());
#ifdef PLAYBACK_DIAGNOSTICS
  if (g_getenv ("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
    __android_log_print (ANDROID_LOG_INFO, "PlaybackCacheTest", "event=sparse_open bound=%d", binding != NULL);
#endif
  if (binding) {
    const PlaybackSessionSparseOps *ops = binding->ops;
    if (!ops || !ops->create || !ops->destroy || !ops->set_fd || !ops->clear ||
        !ops->write || !ops->read || !ops->before || !ops->after ||
        !ops->protect || !ops->has_evicted || !(proxy->custom = ops->create (binding->owner))) {
      g_free (proxy);
      return NULL;
    }
    proxy->ops = ops;
  } else {
    proxy->original = gst_sparse_file_new ();
    if (!proxy->original) { g_free (proxy); return NULL; }
  }
  return (GstSparseFile *) proxy;
}

static void
playback_sparse_proxy_free (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return;
  if (proxy->ops) proxy->ops->destroy (proxy->custom);
  else gst_sparse_file_free (proxy->original);
  g_free (proxy);
}

static gboolean
playback_sparse_proxy_set_fd (GstSparseFile *file, gint fd)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return FALSE;
#ifdef PLAYBACK_DIAGNOSTICS
  if (g_getenv ("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
    __android_log_print (ANDROID_LOG_INFO, "PlaybackCacheTest", "event=sparse_set_fd bound=%d", proxy->ops != NULL);
#endif
  return proxy->ops ? proxy->ops->set_fd (proxy->custom, fd) : gst_sparse_file_set_fd (proxy->original, fd);
}

static void
playback_sparse_proxy_clear (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return;
  if (proxy->ops) proxy->ops->clear (proxy->custom);
  else gst_sparse_file_clear (proxy->original);
}

static gsize
playback_sparse_proxy_write (GstSparseFile *file, GstBuffer *buffer, gsize offset,
    gconstpointer data, gsize count, gsize *available, GError **error)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return 0;
  gsize result = proxy->ops ? proxy->ops->write (proxy->custom, buffer, offset, data, count, available, error) :
      gst_sparse_file_write (proxy->original, offset, data, count, available, error);
#ifdef PLAYBACK_DIAGNOSTICS
  if (proxy->ops && (playback_sparse_trace_due (&playback_sparse_trace_write_tick) ||
      (!result && g_getenv ("PLAYBACK_TEST_CACHE_BOOTSTRAP"))))
    __android_log_print (ANDROID_LOG_INFO, "PlaybackCacheTest", "event=sparse_write offset=%zu size=%zu result=%zu following=%zu error=%d",
        offset, count, result, result && available ? *available : 0,
        error && *error ? (*error)->code : 0);
#endif
  return result;
}

static gsize
playback_sparse_proxy_read (GstSparseFile *file, gsize offset, gpointer data, gsize count,
    gsize *remaining, GError **error)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return 0;
  gsize result = proxy->ops ? proxy->ops->read (proxy->custom, offset, data, count, remaining, error) :
      gst_sparse_file_read (proxy->original, offset, data, count, remaining, error);
#ifdef PLAYBACK_DIAGNOSTICS
  if (proxy->ops && playback_sparse_trace_due (&playback_sparse_trace_read_tick))
    __android_log_print (ANDROID_LOG_INFO, "PlaybackCacheTest", "event=sparse_read offset=%zu size=%zu result=%zu remaining=%zu",
        offset, count, result, result && remaining ? *remaining : 0);
#endif
  return result;
}

static gboolean
playback_sparse_proxy_before (GstSparseFile *file, gsize offset, gsize *start, gsize *stop)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return FALSE;
  return proxy->ops ? proxy->ops->before (proxy->custom, offset, start, stop) :
      gst_sparse_file_get_range_before (proxy->original, offset, start, stop);
}

static gboolean
playback_sparse_proxy_after (GstSparseFile *file, gsize offset, gsize *start, gsize *stop)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (!proxy) return FALSE;
  return proxy->ops ? proxy->ops->after (proxy->custom, offset, start, stop) :
      gst_sparse_file_get_range_after (proxy->original, offset, start, stop);
}

static void
playback_session_sparse_protect_read (GstSparseFile *file, guint64 offset)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  if (proxy && proxy->ops) proxy->ops->protect (proxy->custom, offset);
}

static gboolean
playback_session_sparse_has_evicted (GstSparseFile *file)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  return proxy && proxy->ops && proxy->ops->has_evicted (proxy->custom);
}

#ifdef PLAYBACK_DIAGNOSTICS
static gboolean
playback_session_sparse_try_capacity (GstSparseFile *file, gsize *capacity)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  return proxy && proxy->ops && proxy->ops->try_capacity &&
      proxy->ops->try_capacity (proxy->custom, capacity);
}
#endif

static gboolean
playback_session_sparse_stale_write (GstSparseFile *file, GError *error)
{
  PlaybackSessionSparseProxy *proxy = (PlaybackSessionSparseProxy *) file;
  return proxy && proxy->ops && error && error->domain == PLAYBACK_SESSION_STALE_WRITE_DOMAIN &&
      error->code == PLAYBACK_SESSION_STALE_WRITE_CODE;
}
