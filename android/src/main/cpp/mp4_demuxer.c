/* Build the repository's LGPL demuxer as the sole qtdemux object in the
 * derived isomp4 archive; all other plugin objects keep the pinned baseline. */
#define GETTEXT_PACKAGE "gst-plugins-good-1.0"
#define HAVE_ZLIB 1
#include "../../../../third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4/qtdemux.c"
#include "session_qtdemux_index.h"
#define PLAYBACK_QT_INDEX_SYMBOL playback_session_qtdemux_index
#include "session_qtdemux_index_impl.h"
#include "session_qtdemux_text_index.h"
#ifdef PLAYBACK_DIAGNOSTICS
#define PLAYBACK_QT_TEXT_INDEX_SYMBOL playback_session_qtdemux_text_index
#include "session_qtdemux_text_index_impl.h"
#endif
#define PLAYBACK_QT_TEXT_CURSOR_SYMBOL playback_session_qtdemux_text_cursor_advance
#include "session_qtdemux_text_cursor_impl.h"
