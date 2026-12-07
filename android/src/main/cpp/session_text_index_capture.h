#pragma once
#include "session_text_index.h"
#include "session_qtdemux_text_index.h"
#include <gst/gst.h>
#include <atomic>
#include <memory>
#include <mutex>

// Owner for a single source generation. GStreamer probe closures
// hold the owner through teardown; only completed immutable indexes escape.
class SessionTextIndexCapture : public std::enable_shared_from_this<SessionTextIndexCapture> {
public:
    explicit SessionTextIndexCapture(uint64_t generation, bool incremental = false, bool enabled = true)
        : generation_(generation), incremental_(incremental), enabled_(enabled) {}
    ~SessionTextIndexCapture();
    void attach(GstElement* demux);
    void setEnabled(bool enabled) { enabled_.store(enabled); }
    std::shared_ptr<const SessionTextIndex> snapshot() const;
private:
    static void padAdded(GstElement*, GstPad*, gpointer);
    static GstPadProbeReturn buffer(GstPad*, GstPadProbeInfo*, gpointer);
    static gboolean append(gpointer, guint, const gchar*, guint64, guint32, gint64, gint64);
    const uint64_t generation_;
    [[maybe_unused]] const bool incremental_;
    std::atomic<bool> enabled_;
    std::atomic<bool> building_{false};
    std::atomic<bool> ready_{false};
    // Diagnostic only: do not repeatedly parse unsupported media forever.
    std::atomic<unsigned> attempts_{0};
    std::atomic<gint64> nextAttemptUs_{0};
    std::shared_ptr<SessionTextIndex> partial_;
    PlaybackSessionTextCursor cursor_{};
    unsigned chunks_ = 0;
    gint64 maxChunkUs_ = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    gint64 firstChunkUs_ = 0;
    gint64 totalChunkUs_ = 0;
#endif
    mutable std::mutex mutex_;
    std::shared_ptr<const SessionTextIndex> index_;
};
