#pragma once

#include <gst/gst.h>
#include "../../../../third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstsparsefile.h"

G_BEGIN_DECLS

/* Internal control result: an old request's buffer is discarded by the
 * bounded downloadbuffer without changing its write position. */
#define PLAYBACK_SESSION_STALE_WRITE_DOMAIN (g_quark_from_static_string("playback-session-stale-write-v1"))
#define PLAYBACK_SESSION_STALE_WRITE_CODE 1
#define PLAYBACK_SESSION_WAIT_WRITE_DOMAIN (g_quark_from_static_string("playback-session-wait-write-v1"))
#define PLAYBACK_SESSION_WAIT_WRITE_CODE 1
#define PLAYBACK_SESSION_CANCEL_WRITE_DOMAIN (g_quark_from_static_string("playback-session-cancel-write-v1"))
#define PLAYBACK_SESSION_CANCEL_WRITE_CODE 1

/* Optional writer protocol. A wait handle retains its session and must remain
 * alive across the unlocked wait. Wait results use 0=changed, 1=busy, 2=error. */
typedef struct {
  gsize (*chunk_size) (guint64 offset, gsize remaining);
  gsize (*write_chunk) (gpointer file, GstBuffer *buffer, gsize offset, guint64 pending_start,
                        guint64 pending_end, gconstpointer data,
                        gsize count, gsize *available, GError **error);
  gpointer (*acquire) (gpointer file);
  void (*release) (gpointer handle);
  gboolean (*matches) (gpointer file, gpointer handle);
  guint64 (*revision) (gpointer handle);
  gint (*wait) (gpointer handle, guint64 revision);
  void (*signal) (gpointer file);
} PlaybackSessionBackpressureOps;

/* Optional per-element binding. The element owns the binding and owner for its
 * entire lifetime; create() must retain anything needed by its returned file.
 * An unbound downloadbuffer delegates to the original GStreamer sparse file. */
typedef struct {
  gpointer (*create) (gpointer owner);
  void (*destroy) (gpointer file);
  gboolean (*set_fd) (gpointer file, gint fd);
  void (*clear) (gpointer file);
  gsize (*write) (gpointer file, GstBuffer *buffer, gsize offset, gconstpointer data,
                  gsize count, gsize *available, GError **error);
  gsize (*read) (gpointer file, gsize offset, gpointer data, gsize count,
                 gsize *remaining, GError **error);
  gboolean (*before) (gpointer file, gsize offset, gsize *start, gsize *stop);
  gboolean (*after) (gpointer file, gsize offset, gsize *start, gsize *stop);
  void (*protect) (gpointer file, guint64 offset);
  gboolean (*has_evicted) (gpointer file);
  const PlaybackSessionBackpressureOps *backpressure;
#ifdef PLAYBACK_DIAGNOSTICS
  gboolean (*try_capacity) (gpointer file, gsize *capacity);
#endif
} PlaybackSessionSparseOps;

typedef struct {
  const PlaybackSessionSparseOps *ops;
  gpointer owner;
} PlaybackSessionSparseBinding;

/* Binding is installed before the element changes state. */
GQuark playback_session_sparse_binding_quark (void);

G_END_DECLS
