/* Includes the same proxy as the test downloadbuffer, without registering a
 * second element. Verifies dispatch, ownership and the unbound implementation. */
#include "../../main/cpp/session_gst_sparse_proxy.c"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef struct {
  char byte;
  guint created, destroyed, writes;
  guint64 protected_offset;
  GstBuffer *last_buffer;
} Owner;

static void check (gboolean ok, const char *message) {
  if (!ok) { fprintf (stderr, "FAIL sparse proxy: %s\n", message); exit (1); }
}
static gpointer fake_create (gpointer owner) { ((Owner *) owner)->created++; return owner; }
static void fake_destroy (gpointer file) { ((Owner *) file)->destroyed++; }
static gboolean fake_set_fd (gpointer file, gint fd) { (void) file; close (fd); return TRUE; }
static void fake_clear (gpointer file) { ((Owner *) file)->byte = 0; }
static gsize fake_write (gpointer file, GstBuffer *buffer, gsize offset, gconstpointer data,
    gsize count, gsize *available, GError **error) {
  Owner *owner = file; (void) offset; (void) error;
  owner->last_buffer = buffer; owner->byte = *(const char *) data; owner->writes++;
  if (available) *available = 0;
  return count;
}
static gsize fake_read (gpointer file, gsize offset, gpointer data, gsize count,
    gsize *remaining, GError **error) {
  (void) offset; (void) error; memset (data, ((Owner *) file)->byte, count);
  if (remaining) *remaining = 0;
  return count;
}
static gboolean fake_range (gpointer file, gsize offset, gsize *start, gsize *stop) {
  (void) file; if (start) *start = offset; if (stop) *stop = offset + 1; return TRUE;
}
static void fake_protect (gpointer file, guint64 offset) { ((Owner *) file)->protected_offset = offset; }
static gboolean fake_evicted (gpointer file) { return ((Owner *) file)->writes > 0; }
#ifdef PLAYBACK_DIAGNOSTICS
static gboolean fake_capacity (gpointer file, gsize *capacity) { (void) file; *capacity = 4096; return TRUE; }
#endif
static const PlaybackSessionSparseOps ops = {
  fake_create, fake_destroy, fake_set_fd, fake_clear, fake_write, fake_read,
  fake_range, fake_range, fake_protect, fake_evicted, NULL
#ifdef PLAYBACK_DIAGNOSTICS
  , fake_capacity
#endif
};

int main (void) {
  GObject *first = g_object_new (G_TYPE_OBJECT, NULL);
  GObject *second = g_object_new (G_TYPE_OBJECT, NULL);
  GObject *unbound = g_object_new (G_TYPE_OBJECT, NULL);
  GObject *bad = g_object_new (G_TYPE_OBJECT, NULL);
  Owner a = {0}, b = {0};
  PlaybackSessionSparseBinding first_binding = {&ops, &a}, second_binding = {&ops, &b};
  PlaybackSessionSparseBinding bad_binding = {NULL, &a};
  g_object_set_qdata (first, playback_session_sparse_binding_quark (), &first_binding);
  g_object_set_qdata (second, playback_session_sparse_binding_quark (), &second_binding);
  g_object_set_qdata (bad, playback_session_sparse_binding_quark (), &bad_binding);
  GstSparseFile *fa = playback_sparse_proxy_new ((GstElement *) first);
  GstSparseFile *fb = playback_sparse_proxy_new ((GstElement *) second);
  GstSparseFile *original = playback_sparse_proxy_new ((GstElement *) unbound);
  check (fa && fb && original && a.created == 1 && b.created == 1, "create independent bindings");
  GError *stale = g_error_new_literal (PLAYBACK_SESSION_STALE_WRITE_DOMAIN,
      PLAYBACK_SESSION_STALE_WRITE_CODE, "old request");
  check (playback_session_sparse_stale_write (fa, stale) &&
      !playback_session_sparse_stale_write (original, stale),
      "only bound session caches recognize the stale-write control result");
  g_clear_error (&stale);
  check (!playback_sparse_proxy_new ((GstElement *) bad), "invalid binding cannot silently use original cache");
  char x = 'a', y = 'b', result = 0;
  GstBuffer *marker = (GstBuffer *) &a;
  check (playback_sparse_proxy_write (fa, marker, 0, &x, 1, NULL, NULL) == 1 &&
      playback_sparse_proxy_write (fb, NULL, 0, &y, 1, NULL, NULL) == 1 && a.last_buffer == marker,
      "write dispatches to the right owner and preserves buffer identity");
  check (playback_sparse_proxy_read (fa, 0, &result, 1, NULL, NULL) == 1 && result == 'a' &&
      playback_sparse_proxy_read (fb, 0, &result, 1, NULL, NULL) == 1 && result == 'b',
      "owners do not share bytes");
  playback_session_sparse_protect_read (fa, 42);
  check (a.protected_offset == 42 && b.protected_offset == 0 && playback_session_sparse_has_evicted (fa),
      "protection and eviction are dispatched per owner");
  playback_sparse_proxy_clear (fa);
  check (a.byte == 0 && b.byte == 'b', "clear affects only the selected owner");

  char path[] = "/data/local/tmp/playback-proxy-fallback-XXXXXX";
  int fd = mkstemp (path);
  check (fd > 0 && unlink (path) == 0 && playback_sparse_proxy_set_fd (original, fd),
      "attach original sparse file");
  check (playback_sparse_proxy_write (original, NULL, 7, &x, 1, NULL, NULL) == 1 &&
      playback_sparse_proxy_read (original, 7, &result, 1, NULL, NULL) == 1 && result == 'a',
      "unbound proxy preserves original sparse read/write");
  gsize start = 0, stop = 0;
  check (playback_sparse_proxy_before (original, 7, &start, &stop) && start == 7 && stop == 8,
      "unbound proxy preserves original sparse ranges");
  check (playback_sparse_proxy_after (original, 7, &start, &stop) && start == 7 && stop == 8,
      "unbound proxy preserves original forward range lookup");
  playback_sparse_proxy_free (original);
  check (fcntl (fd, F_GETFD) < 0 && errno == EBADF, "unbound proxy releases original fd");
  playback_sparse_proxy_free (fa); playback_sparse_proxy_free (fb);
  check (a.destroyed == 1 && b.destroyed == 1, "each custom file is released once");
  g_object_unref (first); g_object_unref (second); g_object_unref (unbound); g_object_unref (bad);
  puts ("PASS sparse proxy: independent bindings, buffer identity and original fallback");
  return 0;
}
