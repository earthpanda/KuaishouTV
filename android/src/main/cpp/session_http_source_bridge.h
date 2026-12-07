#pragma once

#include <gst/gst.h>

/* Internal hook for the source-built souphttpsrc. A binding must be installed
 * before starting the element and remain valid until the element is stopped.
 * Nothing installs it in the production player yet: cache rejection and I/O
 * failure need a playback-preserving fallback before it may be enabled. */
typedef struct {
  guint64 (*begin_request) (gpointer owner);
  void (*response) (gpointer owner, guint64 request, guint status,
      const gchar *range, const gchar *content_range, const gchar *etag,
      const gchar *content_encoding);
  void (*buffer) (gpointer owner, guint64 request, GstBuffer *buffer);
#ifdef PLAYBACK_DIAGNOSTICS
  gboolean (*test_bootstrap) (gpointer owner, guint64 request, gpointer data, gsize size);
#endif
} PlaybackHttpSourceOps;

typedef struct {
  const PlaybackHttpSourceOps *ops;
  gpointer owner;
} PlaybackHttpSourceBinding;

static inline GQuark
playback_http_source_binding_quark (void)
{
  return g_quark_from_static_string ("playback-session-http-source-v1");
}

static inline GQuark
playback_http_source_request_quark (void)
{
  return g_quark_from_static_string ("playback-session-http-request-v1");
}

static inline PlaybackHttpSourceBinding *
playback_http_source_binding (GObject *source)
{
  return (PlaybackHttpSourceBinding *) g_object_get_qdata (source,
      playback_http_source_binding_quark ());
}

/* The identity is attached to the SoupMessage for this request, not to the
 * source's current seek offset. Reusing the message for a retry replaces it. */
static inline void
playback_http_source_begin (GObject *source, GObject *message)
{
  PlaybackHttpSourceBinding *binding = playback_http_source_binding (source);
  guint64 *request = NULL;
  if (binding && binding->ops && binding->ops->begin_request) {
    request = g_new (guint64, 1);
    *request = binding->ops->begin_request (binding->owner);
  }
  g_object_set_qdata_full (message, playback_http_source_request_quark (),
      request, g_free);
}

static inline guint64
playback_http_source_request (GObject *message)
{
  guint64 *request = message ? (guint64 *) g_object_get_qdata (message,
      playback_http_source_request_quark ()) : NULL;
  return request ? *request : 0;
}
