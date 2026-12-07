#pragma once

// Test-only adapter for checking whether upstream downloadbuffer can use a
// bounded session cache. This is not registered by or linked into the SDK.
#include <glib.h>
#include "../../../../third_party/gstreamer/subprojects/gstreamer/plugins/elements/gstsparsefile.h"

G_BEGIN_DECLS
GstSparseFile* playback_probe_sparse_new(void);
void playback_probe_sparse_free(GstSparseFile* file);
gboolean playback_probe_sparse_set_fd(GstSparseFile* file, gint fd);
void playback_probe_sparse_clear(GstSparseFile* file);
gsize playback_probe_sparse_write(GstSparseFile* file, gsize offset, gconstpointer data,
                                 gsize count, gsize* available, GError** error);
gsize playback_probe_sparse_read(GstSparseFile* file, gsize offset, gpointer data,
                                gsize count, gsize* remaining, GError** error);
guint playback_probe_sparse_n_ranges(GstSparseFile* file);
gboolean playback_probe_sparse_get_range_before(GstSparseFile* file, gsize offset, gsize* start, gsize* stop);
gboolean playback_probe_sparse_get_range_after(GstSparseFile* file, gsize offset, gsize* start, gsize* stop);
gboolean playback_session_sparse_has_evicted(GstSparseFile* file);
void playback_session_sparse_protect_read(GstSparseFile* file, guint64 offset);
G_END_DECLS
