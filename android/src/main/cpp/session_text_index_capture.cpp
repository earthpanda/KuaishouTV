#include "session_text_index_capture.h"
#include "session_qtdemux_text_index.h"
#include <algorithm>
#include <cstdio>
#include <new>

namespace {
using Owner = std::shared_ptr<SessionTextIndexCapture>;
void releaseOwner(gpointer data) { delete static_cast<Owner*>(data); }
void releaseClosure(gpointer data, GClosure*) { releaseOwner(data); }
}

SessionTextIndexCapture::~SessionTextIndexCapture() {
#ifdef PLAYBACK_DIAGNOSTICS
    if (chunks_ && !ready_) {
        std::printf("TEXT_CHUNK_STOP chunks=%u samples=%zu active_us=%" G_GINT64_FORMAT " elapsed_us=%" G_GINT64_FORMAT "\n",
            chunks_, partial_ ? partial_->sampleCount() : 0, totalChunkUs_,
            firstChunkUs_ ? g_get_monotonic_time() - firstChunkUs_ : 0);
        std::fflush(stdout);
    }
#endif
}

void SessionTextIndexCapture::attach(GstElement* demux) {
    auto* owner = new (std::nothrow) Owner(shared_from_this());
    if (owner) g_signal_connect_data(demux, "pad-added", G_CALLBACK(padAdded), owner,
        releaseClosure, static_cast<GConnectFlags>(0));
}

void SessionTextIndexCapture::padAdded(GstElement*, GstPad* pad, gpointer data) {
    auto* owner = new (std::nothrow) Owner(*static_cast<Owner*>(data));
    if (!owner) return;
    if (!gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, buffer, owner, releaseOwner)) delete owner;
}

gboolean SessionTextIndexCapture::append(gpointer data, guint track, const gchar* stream,
    guint64 offset, guint32 size, gint64 start, gint64 end) {
    auto* index = static_cast<SessionTextIndex*>(data);
    try { return stream && index->append(track, stream, {offset, size, start, end, track}); }
    catch (...) { return FALSE; }
}

GstPadProbeReturn SessionTextIndexCapture::buffer(GstPad* pad, GstPadProbeInfo*, gpointer data) {
    auto self = *static_cast<Owner*>(data);
    if (self->ready_ || self->attempts_ >= 10) return GST_PAD_PROBE_REMOVE;
    if (!self->enabled_) return GST_PAD_PROBE_OK;
    const gint64 now = g_get_monotonic_time();
    if (now < self->nextAttemptUs_.load()) return GST_PAD_PROBE_OK;
    bool expected = false;
    if (!self->building_.compare_exchange_strong(expected, true)) return GST_PAD_PROBE_OK;
    // Another pad may have completed or scheduled an attempt between the
    // first time check and acquiring this gate.
    if (self->ready_ || self->attempts_ >= 10) {
        self->building_ = false;
        return GST_PAD_PROBE_REMOVE;
    }
    if (g_get_monotonic_time() < self->nextAttemptUs_.load()) {
        self->building_ = false;
        return GST_PAD_PROBE_OK;
    }
    ++self->attempts_;
    self->nextAttemptUs_ = now + G_USEC_PER_SEC;
#ifdef PLAYBACK_DIAGNOSTICS
    const bool measure = g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_CAPTURE_TIMING"), "1") == 0;
    const bool chunked = self->incremental_ || g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_CHUNK_CAPTURE"), "1") == 0;
#else
    const bool measure = false;
    const bool chunked = true;
#endif
    const gint64 started = measure ? g_get_monotonic_time() : 0;
#ifdef PLAYBACK_DIAGNOSTICS
    if (measure && !self->firstChunkUs_) self->firstChunkUs_ = started;
#endif
    try {
        if (chunked) {
            if (!self->partial_) self->partial_ = std::make_shared<SessionTextIndex>(self->generation_);
#ifdef PLAYBACK_DIAGNOSTICS
            const gchar* value = g_getenv("PLAYBACK_TEST_TEXT_CHUNK_BUDGET");
            gchar* end = nullptr;
            const guint64 requested = value ? g_ascii_strtoull(value, &end, 10) : 256;
            const guint budget = value && end && end != value && !*end && requested > 0 && requested <= 256 ?
                static_cast<guint>(requested) : 256;
#else
            const guint budget = 256;
#endif
            auto* demux = gst_pad_get_parent_element(pad);
            const auto result = demux ? playback_session_qtdemux_text_cursor_advance(demux, &self->cursor_, budget,
                append, self->partial_.get()) : PLAYBACK_TEXT_CURSOR_ERROR;
            if (demux) gst_object_unref(demux);
            if (measure) {
                const gint64 elapsed = g_get_monotonic_time() - started;
                self->maxChunkUs_ = std::max(self->maxChunkUs_, elapsed);
#ifdef PLAYBACK_DIAGNOSTICS
                self->totalChunkUs_ += elapsed;
#endif
                ++self->chunks_;
            }
            if (result == PLAYBACK_TEXT_CURSOR_MORE) {
                // Subsequent buffers advance the same bounded capture. This is
                // still experimental; no synchronous full index is published.
                self->nextAttemptUs_ = 0;
                --self->attempts_;
                self->building_ = false;
                return GST_PAD_PROBE_OK;
            }
            if (result == PLAYBACK_TEXT_CURSOR_COMPLETE && self->partial_->seal(true)) {
                if (measure) {
                    std::printf("TEXT_CHUNK_CAPTURE chunks=%u samples=%zu max_us=%" G_GINT64_FORMAT " budget=%u\n",
                        self->chunks_, self->partial_->sampleCount(), self->maxChunkUs_, budget);
#ifdef PLAYBACK_DIAGNOSTICS
                    std::printf("TEXT_CHUNK_TOTAL active_us=%" G_GINT64_FORMAT " elapsed_us=%" G_GINT64_FORMAT "\n",
                        self->totalChunkUs_, g_get_monotonic_time() - self->firstChunkUs_);
#endif
                    std::fflush(stdout);
                }
                std::lock_guard<std::mutex> lock(self->mutex_);
                self->index_ = std::move(self->partial_);
                self->ready_ = true;
            } else {
                self->partial_.reset();
                self->cursor_ = {};
                if (result == PLAYBACK_TEXT_CURSOR_ERROR) self->attempts_ = 10;
            }
            self->building_ = false;
            return self->ready_ || self->attempts_ >= 10 ? GST_PAD_PROBE_REMOVE : GST_PAD_PROBE_OK;
        }
#ifdef PLAYBACK_DIAGNOSTICS
        auto candidate = std::make_shared<SessionTextIndex>(self->generation_);
        auto* demux = gst_pad_get_parent_element(pad);
        const bool success = demux && playback_session_qtdemux_text_index(demux, append, candidate.get());
        if (demux) gst_object_unref(demux);
        const bool sealed = candidate->seal(success);
        if (measure) {
            std::printf("TEXT_CAPTURE_TIMING attempt=%u samples=%zu success=%d elapsed_us=%" G_GINT64_FORMAT "\n",
                self->attempts_.load(), candidate->sampleCount(), sealed, g_get_monotonic_time() - started);
            std::fflush(stdout);
        }
        if (sealed) {
            std::lock_guard<std::mutex> lock(self->mutex_);
            self->index_ = std::move(candidate);
            self->ready_ = true;
        }
#endif
    } catch (...) {
        if (chunked) {
            self->partial_.reset();
            self->cursor_ = {};
        }
        if (measure) {
            std::printf("TEXT_CAPTURE_TIMING attempt=%u exception=1 elapsed_us=%" G_GINT64_FORMAT "\n",
                self->attempts_.load(), g_get_monotonic_time() - started);
            std::fflush(stdout);
        }
        /* Unavailable metadata stays unknown. */
    }
    self->building_ = false;
    return self->ready_ || self->attempts_ >= 10 ? GST_PAD_PROBE_REMOVE : GST_PAD_PROBE_OK;
}

std::shared_ptr<const SessionTextIndex> SessionTextIndexCapture::snapshot() const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() ? index_ : nullptr;
}
