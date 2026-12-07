#include "session_gst_cache_binding.h"
#include "session_gst_sparse_proxy.h"
#include "session_http_response.h"
#include "session_http_source_bridge.h"

#include <new>
#include <algorithm>
#include <unistd.h>
#ifdef PLAYBACK_DIAGNOSTICS
#include <android/log.h>
#endif

namespace {
using Session = SessionCacheCoordinator;
using Handle = std::shared_ptr<Session>;

GQuark bindingQuark() { return g_quark_from_static_string("playback-session-sparse-binding-v1"); }
GQuark errorQuark() { return g_quark_from_static_string("gst-sparse-file-io-error-quark"); }
struct RequestMeta {
    GstMeta meta;
    uint64_t request;
};
GType requestMetaApi() {
    static gsize type = 0;
    if (g_once_init_enter(&type)) {
        static const gchar* tags[] = {nullptr};
        const GType value = gst_meta_api_type_register("PlaybackSessionRequestMetaAPI", tags);
        g_once_init_leave(&type, value);
    }
    return static_cast<GType>(type);
}
const GstMetaInfo* requestMetaInfo();
gboolean initRequestMeta(GstMeta* meta, gpointer, GstBuffer*) {
    reinterpret_cast<RequestMeta*>(meta)->request = 0;
    return TRUE;
}
gboolean copyRequestMeta(GstBuffer* destination, GstMeta* meta, GstBuffer*, GQuark type, gpointer) {
    if (!GST_META_TRANSFORM_IS_COPY(type)) return FALSE;
    auto* copy = reinterpret_cast<RequestMeta*>(gst_buffer_add_meta(destination, requestMetaInfo(), nullptr));
    if (!copy) return FALSE;
    copy->request = reinterpret_cast<RequestMeta*>(meta)->request;
    return TRUE;
}
const GstMetaInfo* requestMetaInfo() {
    static gsize info = 0;
    if (g_once_init_enter(&info)) {
        const GstMetaInfo* value = gst_meta_register(requestMetaApi(), "PlaybackSessionRequestMeta",
            sizeof(RequestMeta), initRequestMeta, nullptr, copyRequestMeta);
        g_once_init_leave(&info, reinterpret_cast<gsize>(value));
    }
    return reinterpret_cast<const GstMetaInfo*>(info);
}
void error(GError** target, int code, const char* description) {
    if (target) g_set_error_literal(target, errorQuark(), code, description);
}
gpointer makeFile(gpointer owner) {
    if (!owner) return nullptr;
    return new (std::nothrow) Handle(*static_cast<Handle*>(owner));
}
void destroyFile(gpointer file) { delete static_cast<Handle*>(file); }
Session* session(gpointer file) { return file ? static_cast<Handle*>(file)->get() : nullptr; }
gboolean setFd(gpointer file, gint fd) {
    auto* current = session(file);
    if (!current || fd < 0) return FALSE;
    try {
        // The session can already own an unlinked cache file. The new
        // element's placeholder fd is still consumed on successful binding.
        if (!current->isAttached() && !current->attach(fd) && !current->isAttached()) {
            current->reject(Session::Failure::StorageUnavailable);
            return FALSE;
        }
        close(fd);
        return TRUE;
    } catch (...) { current->reject(Session::Failure::Internal); return FALSE; }
}
void clearOnFlush(gpointer) {
    // Flushing seek does not end the session. Source changes and cancellation
    // explicitly invalidate the coordinator instead.
}
gsize writeInternal(gpointer file, GstBuffer* buffer, gsize offset, gconstpointer data,
                    gsize count, gsize* available, GError** target, bool segmented,
                    SessionByteCache::Range pendingRange) {
    auto* current = session(file);
    const auto* token = buffer ? reinterpret_cast<const RequestMeta*>(
        gst_buffer_get_meta(buffer, requestMetaApi())) : nullptr;
    if (!current || !token || !token->request) {
        if (current) current->reject(Session::Failure::MissingIdentity);
        error(target, GST_SPARSE_FILE_IO_ERROR_INVALID_DATA, "missing cache session or request identity");
        return 0;
    }
    try {
        const auto result = segmented
            ? current->writeFromSourceChunk(token->request, GST_BUFFER_OFFSET(buffer),
                GST_BUFFER_OFFSET_IS_VALID(buffer), offset, data, count, available, pendingRange)
            : current->writeFromSource(token->request, GST_BUFFER_OFFSET(buffer),
                GST_BUFFER_OFFSET_IS_VALID(buffer), offset, data, count, available);
        if (result == Session::Result::Ok) return count;
        if (result == Session::Result::WouldBlock) {
            if (target) g_set_error_literal(target, PLAYBACK_SESSION_WAIT_WRITE_DOMAIN,
                PLAYBACK_SESSION_WAIT_WRITE_CODE, "protected session cache has no writable slot");
            return 0;
        }
        if (segmented && result == Session::Result::Rejected && current->isCancelled()) {
            if (target) g_set_error_literal(target, PLAYBACK_SESSION_CANCEL_WRITE_DOMAIN,
                PLAYBACK_SESSION_CANCEL_WRITE_CODE, "session was cancelled");
            return 0;
        }
        if (result == Session::Result::StaleResponse) {
            if (target) g_set_error_literal(target, PLAYBACK_SESSION_STALE_WRITE_DOMAIN,
                PLAYBACK_SESSION_STALE_WRITE_CODE, "old HTTP response buffer");
            return 0;
        }
        error(target, result == Session::Result::Capacity ? GST_SPARSE_FILE_IO_ERROR_NO_SPACE :
              result == Session::Result::Invalid ? GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT :
              GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache rejected the write");
    } catch (...) {
        current->reject(Session::Failure::Internal);
        error(target, GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache write failed");
    }
    return 0;
}
gsize write(gpointer file, GstBuffer* buffer, gsize offset, gconstpointer data,
            gsize count, gsize* available, GError** target) {
    return writeInternal(file, buffer, offset, data, count, available, target, false, {0, 0});
}
gsize writeChunk(gpointer file, GstBuffer* buffer, gsize offset, guint64 pendingStart, guint64 pendingEnd, gconstpointer data,
                 gsize count, gsize* available, GError** target) {
    return writeInternal(file, buffer, offset, data, count, available, target, true, {pendingStart, pendingEnd});
}

struct WriterWait {
    Handle owner;
    std::shared_ptr<SessionCacheProgress> progress;
};
gsize chunkSize(guint64 offset, gsize remaining) {
    const auto available = SessionSparseCache::kBlockBytes - offset % SessionSparseCache::kBlockBytes;
    return std::min<gsize>(remaining, available);
}
gpointer acquireWait(gpointer file) {
    try {
        auto* owner = static_cast<Handle*>(file);
        if (!owner || !*owner) return nullptr;
        auto progress = (*owner)->progress();
        if (!progress) return nullptr;
        return new (std::nothrow) WriterWait{*owner, std::move(progress)};
    } catch (...) { return nullptr; }
}
void releaseWait(gpointer handle) { delete static_cast<WriterWait*>(handle); }
gboolean matchesWait(gpointer file, gpointer handle) {
    const auto* waiter = static_cast<WriterWait*>(handle);
    return waiter && session(file) == waiter->owner.get();
}
guint64 waitRevision(gpointer handle) {
    const auto* waiter = static_cast<WriterWait*>(handle);
    return waiter ? waiter->progress->snapshot() : 0;
}
gint waitProgress(gpointer handle, guint64 revision) {
    const auto* waiter = static_cast<WriterWait*>(handle);
    return waiter ? static_cast<gint>(waiter->progress->waitAfter(revision)) : 2;
}
void signalWait(gpointer file) {
    try { if (auto* current = session(file)) current->signalProgress(); } catch (...) {}
}
const PlaybackSessionBackpressureOps backpressureOps{
    chunkSize, writeChunk, acquireWait, releaseWait, matchesWait, waitRevision, waitProgress, signalWait
};
gsize read(gpointer file, gsize offset, gpointer data, gsize count, gsize* remaining, GError** target) {
    auto* current = session(file);
    if (!current) { error(target, GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT, "missing cache session"); return 0; }
    try {
        const auto result = current->read(offset, data, count, remaining);
        if (result == Session::Result::Ok) return count;
        error(target, result == Session::Result::Missing ? GST_SPARSE_FILE_IO_ERROR_WOULD_BLOCK :
              result == Session::Result::Invalid ? GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT :
              GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache could not read requested bytes");
    } catch (...) {
        current->recordReadException();
        error(target, GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache read failed");
    }
    return 0;
}
gboolean before(gpointer file, gsize offset, gsize* start, gsize* stop) {
    auto* current = session(file);
    if (!current) return FALSE;
    try {
        SessionByteCache::Range result{};
        if (!current->rangeBefore(offset, result)) return FALSE;
        if (start) *start = result.start;
        if (stop) *stop = result.end;
        return TRUE;
    } catch (...) { return FALSE; }
}
gboolean after(gpointer file, gsize offset, gsize* start, gsize* stop) {
    auto* current = session(file);
    if (!current) return FALSE;
    try {
        SessionByteCache::Range result{};
        if (!current->rangeAfter(offset, result)) return FALSE;
        if (start) *start = result.start;
        if (stop) *stop = result.end;
        return TRUE;
    } catch (...) { return FALSE; }
}
void protect(gpointer file, guint64 offset) {
    try { if (auto* current = session(file)) current->protectRead(offset); } catch (...) {}
}
gboolean evicted(gpointer file) {
    try { auto* current = session(file); return current && current->hasEvicted(); }
    catch (...) { return TRUE; } // Avoid claiming a complete cache on an unknown state.
}
#ifdef PLAYBACK_DIAGNOSTICS
gboolean tryCapacity(gpointer file, gsize* capacity) {
    if (!capacity) return FALSE;
    try {
        size_t value = 0;
        auto* current = session(file);
        if (!current || !current->tryCapacityBytes(value)) return FALSE;
        *capacity = value;
        return TRUE;
    } catch (...) { return FALSE; }
}
#endif
const PlaybackSessionSparseOps ops{makeFile, destroyFile, setFd, clearOnFlush, write, read, before, after, protect, evicted, &backpressureOps
#ifdef PLAYBACK_DIAGNOSTICS
    , tryCapacity
#endif
};
void destroyBinding(gpointer data) {
    auto* binding = static_cast<PlaybackSessionSparseBinding*>(data);
    delete static_cast<Handle*>(binding->owner);
    delete binding;
}
guint64 beginHttpRequest(gpointer owner) {
    try {
        auto request = owner ? (*static_cast<Handle*>(owner))->beginRequest() : 0;
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=http_begin request=%llu", static_cast<unsigned long long>(request));
#endif
        return request;
    }
    catch (...) { if (owner) (*static_cast<Handle*>(owner))->reject(Session::Failure::Internal); return 0; }
}
void acceptHttpResponse(gpointer owner, guint64 request, guint status,
                        const gchar* range, const gchar* contentRange,
                        const gchar* etag, const gchar* contentEncoding) {
    if (!owner) return;
    auto& current = *static_cast<Handle*>(owner);
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=http_response request=%llu status=%u",
                            static_cast<unsigned long long>(request), status);
#endif
    try {
        // HTTP and transport failures belong to the existing network error
        // path. Treating a 404/3xx/status 0 as a cache failure would trigger a
        // second request during fallback despite the SDK's zero-retry policy.
        if (status != 200 && status != 206) return;
        SessionOriginGuard::Response response{};
        // Invalid input is submitted as an invalid response under the same
        // request identity: a late malformed response must not cancel a newer
        // request. The coordinator decides whether that identity is current.
        SessionHttpResponse::parse(status, range ? range : "", contentRange ? contentRange : "",
            etag ? etag : "", contentEncoding ? contentEncoding : "", response);
        current->beginResponse(request, response);
    } catch (...) { current->reject(Session::Failure::Internal); }
}
void tagHttpBuffer(gpointer owner, guint64 request, GstBuffer* buffer) {
    if (!owner) return;
    try {
        if (!playback_session_cache_tag_buffer(buffer, request))
            (*static_cast<Handle*>(owner))->reject(Session::Failure::MissingIdentity);
    } catch (...) { (*static_cast<Handle*>(owner))->reject(Session::Failure::Internal); }
}
#ifdef PLAYBACK_DIAGNOSTICS
gboolean testBootstrap(gpointer owner, guint64 request, gpointer data, gsize size) {
    if (!owner || !g_getenv("PLAYBACK_TEST_CACHE_BOOTSTRAP")) return FALSE;
    bool copied = false;
    try {
        if (!g_getenv("PLAYBACK_TEST_CACHE_BOOTSTRAP_MISS"))
            copied = (*static_cast<Handle*>(owner))->tryReadBootstrap(request, data, size);
    }
    catch (...) { copied = false; }
    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=bootstrap_attempt request=%llu result=%d",
                        static_cast<unsigned long long>(request), copied);
    return copied;
}
const PlaybackHttpSourceOps httpOps{beginHttpRequest, acceptHttpResponse, tagHttpBuffer, testBootstrap};
#else
const PlaybackHttpSourceOps httpOps{beginHttpRequest, acceptHttpResponse, tagHttpBuffer};
#endif
void destroyHttpBinding(gpointer data) {
    auto* binding = static_cast<PlaybackHttpSourceBinding*>(data);
    delete static_cast<Handle*>(binding->owner);
    delete binding;
}
}

bool playback_session_cache_bind(GstElement* element, const std::shared_ptr<SessionCacheCoordinator>& owner) {
    if (!element || !owner || g_object_get_qdata(G_OBJECT(element), bindingQuark())) return false;
    auto* handle = new (std::nothrow) Handle(owner);
    if (!handle) return false;
    auto* binding = new (std::nothrow) PlaybackSessionSparseBinding{&ops, handle};
    if (!binding) { delete handle; return false; }
    g_object_set_qdata_full(G_OBJECT(element), bindingQuark(), binding, destroyBinding);
    return true;
}

bool playback_session_http_bind(GstElement* source, const std::shared_ptr<SessionCacheCoordinator>& owner) {
    if (!source || !owner || g_object_get_qdata(G_OBJECT(source), playback_http_source_binding_quark())) return false;
    auto* handle = new (std::nothrow) Handle(owner);
    if (!handle) return false;
    auto* binding = new (std::nothrow) PlaybackHttpSourceBinding{&httpOps, handle};
    if (!binding) { delete handle; return false; }
    g_object_set_qdata_full(G_OBJECT(source), playback_http_source_binding_quark(), binding, destroyHttpBinding);
    return true;
}

bool playback_session_cache_tag_buffer(GstBuffer* buffer, uint64_t request) {
    if (!buffer || !request || !gst_buffer_is_writable(buffer)) return false;
    auto* token = reinterpret_cast<RequestMeta*>(gst_buffer_get_meta(buffer, requestMetaApi()));
    if (!token) token = reinterpret_cast<RequestMeta*>(gst_buffer_add_meta(buffer, requestMetaInfo(), nullptr));
    if (!token) return false;
    token->request = request;
    return true;
}
