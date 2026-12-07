/* Compile the pinned repository source as the sole souphttpsrc object. The
 * remaining soup plugin and libsoup objects retain the official baseline. */
#define GETTEXT_PACKAGE "gst-plugins-good-1.0"
#define PACKAGE_VERSION "1.28.8" /* upstream.lock.json / soup User-Agent */
#define HAVE_STDLIB_H 1
#define LINK_SOUP 3
#define PLAYBACK_SESSION_HTTP_HOOKS 1
#ifdef PLAYBACK_DIAGNOSTICS
#include <android/log.h>
#include <gst/base/gstbasesrc.h>
/* This opt-in is solely for the bounded-prefetch experiment. souphttpsrc
 * adjusts its block size internally without emitting property notifications. */
static void
playback_test_set_blocksize (GstBaseSrc *source, guint size)
{
  if (g_getenv ("PLAYBACK_TEST_BOUNDED_PREFETCH") && size > 64 * 1024) {
    size = 64 * 1024;
    __android_log_print (ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_http_chunk_capped bytes=%u", size);
  }
  gst_base_src_set_blocksize (source, size);
}
#define gst_base_src_set_blocksize(source, size) playback_test_set_blocksize(source, size)
#endif
#include "session_http_source_bridge.h"
#include "../../../../third_party/gstreamer/subprojects/gst-plugins-good/ext/soup/gstsouphttpsrc.c"
