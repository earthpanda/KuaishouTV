#include "session_sparse_file_probe.h"
#include "../../main/cpp/session_sparse_cache.h"
#include "../../main/cpp/session_cache_coordinator.h"
#include "../../main/cpp/session_gst_sparse_proxy.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <mutex>
#include <new>
#include <unistd.h>

namespace {
std::atomic<unsigned> phase{0};
std::atomic<unsigned> phaseReads{0};
std::atomic<uint64_t> hitBytes{0};
std::atomic<uint64_t> writeBytes{0};
std::atomic<uint64_t> firstRead{UINT64_MAX};
std::atomic<uint64_t> watchedStart{UINT64_MAX};
std::atomic<uint64_t> watchedEnd{UINT64_MAX};
std::atomic<bool> watchedRefetched{false};
std::atomic<unsigned> watchedFirstHits{0};
std::atomic<unsigned> watchedReturnHits{0};
std::mutex activeMutex;
std::shared_ptr<SessionCacheCoordinator> activeCoordinator;
std::atomic<uint64_t> responseToken{0};
std::atomic<uint64_t> pendingRequest{0};
std::atomic<uint64_t> pendingOffset{0};
std::atomic<bool> responseReady{false};
struct SparseProbe {
    // Small on purpose for a fast, repeatable eviction probe.
    SessionSparseCache cache{4 * 1024 * 1024};
    std::shared_ptr<SessionCacheCoordinator> coordinator;

    bool attach(int fd) {
        if (!std::getenv("PLAYBACK_TEST_ORIGIN_CHANGE") && !std::getenv("PLAYBACK_TEST_GUARDED")) return cache.attach(fd);
        {
            std::lock_guard<std::mutex> lock(activeMutex);
            coordinator = activeCoordinator;
        }
        return coordinator && (coordinator->isAttached() || coordinator->attach(fd));
    }
    void protect(uint64_t offset) {
        if (coordinator) coordinator->protectRead(offset); else cache.protectRead(offset);
    }
    SessionSparseCache::Result write(uint64_t offset, const void* data, size_t count, size_t* available) {
        if (!coordinator) return cache.write(offset, data, count, available);
        const auto result = coordinator->write(responseToken.load(), offset, data, count, available);
        if (result == SessionCacheCoordinator::Result::Ok) return SessionSparseCache::Result::Ok;
        if (result == SessionCacheCoordinator::Result::Invalid) return SessionSparseCache::Result::Invalid;
        if (result == SessionCacheCoordinator::Result::Capacity) return SessionSparseCache::Result::Capacity;
        return SessionSparseCache::Result::IoError;
    }
    SessionSparseCache::Result read(uint64_t offset, void* data, size_t count, size_t* remaining) {
        if (!coordinator) return cache.read(offset, data, count, remaining);
        const auto result = coordinator->read(offset, data, count, remaining);
        if (result == SessionCacheCoordinator::Result::Ok) return SessionSparseCache::Result::Ok;
        if (result == SessionCacheCoordinator::Result::Invalid) return SessionSparseCache::Result::Invalid;
        if (result == SessionCacheCoordinator::Result::Missing) return SessionSparseCache::Result::Missing;
        return SessionSparseCache::Result::IoError;
    }
    bool snapshot(SessionByteCache::Snapshot& result) const {
        return coordinator ? coordinator->snapshot(result) : cache.snapshot(result);
    }
    bool revision(uint64_t& result) const {
        return coordinator ? coordinator->revision(result) : cache.revision(result);
    }
    bool before(uint64_t offset, SessionByteCache::Range& result) const {
        return coordinator ? coordinator->rangeBefore(offset, result) : cache.rangeBefore(offset, result);
    }
    bool after(uint64_t offset, SessionByteCache::Range& result) const {
        return coordinator ? coordinator->rangeAfter(offset, result) : cache.rangeAfter(offset, result);
    }
    bool hasEvicted() const { return coordinator ? coordinator->hasEvicted() : cache.hasEvicted(); }
};
SparseProbe* activeProbe = nullptr;
SparseProbe* probe(GstSparseFile* file) { return reinterpret_cast<SparseProbe*>(file); }
GQuark errorDomain() { return g_quark_from_static_string("gst-sparse-file-io-error-quark"); }
void failed(GError** error, int code, const char* message) {
    if (error) g_set_error_literal(error, errorDomain(), code, message);
}

}

extern "C" void playback_probe_set_phase(unsigned value) { firstRead = UINT64_MAX; phaseReads = 0; phase = value; }
extern "C" uint64_t playback_probe_hit_bytes() { return hitBytes.load(); }
extern "C" uint64_t playback_probe_write_bytes() { return writeBytes.load(); }
extern "C" uint64_t playback_probe_first_read() { return firstRead.load(); }
extern "C" bool playback_probe_watched_refetched() { return watchedRefetched.load(); }
extern "C" void playback_probe_watch_range(uint64_t start, uint64_t end) {
    watchedStart = start;
    watchedEnd = end;
    watchedRefetched = false;
    watchedFirstHits = 0;
    watchedReturnHits = 0;
}
extern "C" bool playback_probe_watched_first_hit() { return watchedFirstHits.load() > 0; }
extern "C" bool playback_probe_watched_return_hit() { return watchedReturnHits.load() > 0; }
extern "C" gboolean playback_probe_start_session(void) {
    std::lock_guard<std::mutex> lock(activeMutex);
    try {
        activeCoordinator = std::make_shared<SessionCacheCoordinator>(4 * 1024 * 1024);
        responseToken = 0;
        pendingRequest = activeCoordinator->beginRequest();
        pendingOffset = 0;
        responseReady = false;
        return TRUE;
    } catch (...) { return FALSE; }
}
extern "C" void playback_probe_stop_session(void) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (activeCoordinator) activeCoordinator->cancel();
    activeCoordinator.reset();
    responseToken = 0;
    pendingRequest = 0;
    responseReady = false;
}
extern "C" gboolean playback_probe_prepare_request(uint64_t offset) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeCoordinator) return FALSE;
    const auto request = activeCoordinator->beginRequest();
    if (!request) return FALSE;
    pendingRequest = request;
    pendingOffset = offset;
    responseReady = false;
    return TRUE;
}
extern "C" gboolean playback_probe_response_ready(void) { return responseReady.load(); }
extern "C" void playback_session_sparse_protect_read(GstSparseFile* file, guint64 offset) {
    if (file) probe(file)->protect(offset);
}

extern "C" GstSparseFile* playback_probe_sparse_new(void) {
    return reinterpret_cast<GstSparseFile*>(new (std::nothrow) SparseProbe());
}

extern "C" void playback_probe_sparse_free(GstSparseFile* file) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (activeProbe == probe(file)) {
        activeProbe = nullptr;
    }
    delete probe(file);
}

extern "C" gboolean playback_probe_snapshot_ranges(
    gboolean (*callback)(gpointer, guint64, guint64), gpointer context, guint64* revision) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeProbe || !callback || !revision) return FALSE;
    try {
        SessionByteCache::Snapshot snapshot{};
        if (!activeProbe->snapshot(snapshot)) return FALSE;
        *revision = snapshot.revision;
        for (const auto& range : snapshot.ranges)
            if (!callback(context, range.start, range.end)) return FALSE;
        return TRUE;
    } catch (...) { return FALSE; }
}

extern "C" gboolean playback_probe_current_revision(guint64* revision) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeProbe || !revision) return FALSE;
    return activeProbe->revision(*revision);
}

extern "C" int playback_probe_origin_response(const SessionOriginGuard::Response* response) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeCoordinator || !response) return -1;
    try {
        if (response->requestedOffset != pendingOffset.load()) return -1;
        const auto result = activeCoordinator->beginResponse(pendingRequest.load(), *response);
        if (result.result == SessionCacheCoordinator::Result::Ok) {
            responseToken = result.token;
            responseReady = true;
        }
        return static_cast<int>(result.verdict);
    } catch (...) { return -1; }
}

extern "C" gboolean playback_probe_origin_invalid(void) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeCoordinator) return FALSE;
    responseReady = false;
    activeCoordinator->cancel();
    return TRUE;
}

extern "C" int playback_probe_try_coordinated_write(uint64_t offset, const void* data, size_t size) {
    std::lock_guard<std::mutex> lock(activeMutex);
    if (!activeCoordinator) return -1;
    try {
        return static_cast<int>(activeCoordinator->write(responseToken.load(), offset, data, size));
    } catch (...) { return -1; }
}

extern "C" gboolean playback_probe_sparse_set_fd(GstSparseFile* file, gint fd) {
    if (!file || fd < 0) return FALSE;
    try {
        if (!probe(file)->attach(fd)) return FALSE;
        {
            std::lock_guard<std::mutex> lock(activeMutex);
            activeProbe = probe(file);
        }
        close(fd); // gst_sparse_file_set_fd takes ownership only on success.
        return TRUE;
    } catch (...) { return FALSE; }
}

extern "C" void playback_probe_sparse_clear(GstSparseFile* file) {
    // Probe: preserve data on a flushing seek within the same source.
    (void) file;
}

extern "C" gsize playback_probe_sparse_write(GstSparseFile* file, gsize offset, gconstpointer data,
                                               gsize count, gsize* available, GError** error) {
    if (!file || !count) {
        failed(error, GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT, "invalid cache write"); return 0;
    }
    try {
        const auto result = probe(file)->write(offset, data, count, available);
        if (result != SessionSparseCache::Result::Ok) {
            std::fprintf(stderr, "CACHE_WRITE_FAILED offset=%zu size=%zu result=%d token=%llu\n", offset, count,
                         static_cast<int>(result), static_cast<unsigned long long>(responseToken.load()));
            failed(error, result == SessionSparseCache::Result::Invalid ? GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT :
                   result == SessionSparseCache::Result::Capacity ? GST_SPARSE_FILE_IO_ERROR_NO_SPACE : GST_SPARSE_FILE_IO_ERROR_FAILED,
                   "session cache write did not complete"); return 0;
        }
        writeBytes += count;
        if (phase.load() >= 3 && watchedStart.load() != UINT64_MAX &&
            uint64_t(offset) < watchedEnd.load() && watchedStart.load() < uint64_t(offset) + count)
            watchedRefetched = true;
        return count;
    } catch (...) { failed(error, GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache allocation failed"); return 0; }
}

extern "C" gsize playback_probe_sparse_read(GstSparseFile* file, gsize offset, gpointer data,
                                              gsize count, gsize* remaining, GError** error) {
    if (!file || !count || count > G_MAXSIZE - offset) {
        failed(error, GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT, "invalid cache read"); return 0;
    }
    try {
        const auto result = probe(file)->read(offset, data, count, remaining);
        if (result == SessionSparseCache::Result::Ok) {
                hitBytes += count;
                uint64_t expected = UINT64_MAX;
                if (phase.load() && firstRead.compare_exchange_strong(expected, offset) && phase.load() == 1 &&
                    watchedStart.load() == UINT64_MAX) {
                    watchedStart = offset;
                    watchedEnd = uint64_t(offset) + count;
                }
                const auto watchedBegin = watchedStart.load();
                const auto watchedStop = watchedEnd.load();
                if (watchedBegin != UINT64_MAX && uint64_t(offset) <= watchedBegin &&
                    uint64_t(offset) + count >= watchedStop) {
                    if (phase.load() == 1) ++watchedFirstHits;
                    if (phase.load() == 3) ++watchedReturnHits;
                }
                if (phase.load() && phaseReads.fetch_add(1) < 10) {
                    std::printf("CACHE_READ phase=%u offset=%zu size=%zu\n", phase.load(), offset, count);
                    std::fflush(stdout);
                }
                return count;
        }
        failed(error, result == SessionSparseCache::Result::Missing ? GST_SPARSE_FILE_IO_ERROR_WOULD_BLOCK :
               result == SessionSparseCache::Result::Invalid ? GST_SPARSE_FILE_IO_ERROR_INVALID_ARGUMENT : GST_SPARSE_FILE_IO_ERROR_FAILED,
               "session cache read failed or bytes are not buffered");
        return 0;
    } catch (...) { failed(error, GST_SPARSE_FILE_IO_ERROR_FAILED, "session cache allocation failed"); return 0; }
}

extern "C" guint playback_probe_sparse_n_ranges(GstSparseFile* file) {
    try {
        SessionByteCache::Snapshot snapshot{};
        return file && probe(file)->snapshot(snapshot) ? snapshot.ranges.size() : 0;
    }
    catch (...) { return 0; }
}

extern "C" gboolean playback_session_sparse_has_evicted(GstSparseFile* file) {
    return file && probe(file)->hasEvicted();
}

extern "C" gboolean playback_probe_sparse_get_range_before(GstSparseFile* file, gsize offset,
                                                               gsize* start, gsize* stop) {
    if (!file) return FALSE;
    try {
        SessionByteCache::Range range{};
        if (!probe(file)->before(offset, range)) return FALSE;
        if (start) *start = range.start;
        if (stop) *stop = range.end;
        return TRUE;
    } catch (...) { return FALSE; }
}

extern "C" gboolean playback_probe_sparse_get_range_after(GstSparseFile* file, gsize offset,
                                                              gsize* start, gsize* stop) {
    if (!file) return FALSE;
    try {
        SessionByteCache::Range range{};
        if (!probe(file)->after(offset, range)) return FALSE;
        if (start) *start = range.start;
        if (stop) *stop = range.end;
        return TRUE;
    } catch (...) { return FALSE; }
}

namespace {
gpointer boundCreate(gpointer) { return playback_probe_sparse_new(); }
void boundDestroy(gpointer file) { playback_probe_sparse_free(static_cast<GstSparseFile*>(file)); }
gboolean boundSetFd(gpointer file, gint fd) { return playback_probe_sparse_set_fd(static_cast<GstSparseFile*>(file), fd); }
void boundClear(gpointer file) { playback_probe_sparse_clear(static_cast<GstSparseFile*>(file)); }
gsize boundWrite(gpointer file, GstBuffer*, gsize offset, gconstpointer data, gsize count,
                 gsize* available, GError** error) {
    return playback_probe_sparse_write(static_cast<GstSparseFile*>(file), offset, data, count, available, error);
}
gsize boundRead(gpointer file, gsize offset, gpointer data, gsize count, gsize* remaining, GError** error) {
    return playback_probe_sparse_read(static_cast<GstSparseFile*>(file), offset, data, count, remaining, error);
}
gboolean boundBefore(gpointer file, gsize offset, gsize* start, gsize* stop) {
    return playback_probe_sparse_get_range_before(static_cast<GstSparseFile*>(file), offset, start, stop);
}
gboolean boundAfter(gpointer file, gsize offset, gsize* start, gsize* stop) {
    return playback_probe_sparse_get_range_after(static_cast<GstSparseFile*>(file), offset, start, stop);
}
void boundProtect(gpointer file, guint64 offset) {
    playback_session_sparse_protect_read(static_cast<GstSparseFile*>(file), offset);
}
gboolean boundEvicted(gpointer file) {
    return playback_session_sparse_has_evicted(static_cast<GstSparseFile*>(file));
}
const PlaybackSessionSparseOps testOps{
    boundCreate, boundDestroy, boundSetFd, boundClear, boundWrite, boundRead,
    boundBefore, boundAfter, boundProtect, boundEvicted, nullptr
#ifdef PLAYBACK_DIAGNOSTICS
    , nullptr
#endif
};
std::atomic<unsigned> failedCreated{0}, failedDestroyed{0};
std::atomic<int> failedFd{-1};
gpointer failureCreate(gpointer) { ++failedCreated; return g_malloc0(1); }
void failureDestroy(gpointer file) { ++failedDestroyed; g_free(file); }
gboolean failureSetFd(gpointer, gint fd) { failedFd = fd; return FALSE; }
const PlaybackSessionSparseOps failureOps{
    failureCreate, failureDestroy, failureSetFd, boundClear, boundWrite, boundRead,
    boundBefore, boundAfter, boundProtect, boundEvicted, nullptr
#ifdef PLAYBACK_DIAGNOSTICS
    , nullptr
#endif
};
}

extern "C" void playback_probe_bind_element(GstElement* element) {
    auto* binding = g_new0(PlaybackSessionSparseBinding, 1);
    binding->ops = &testOps;
    g_object_set_qdata_full(G_OBJECT(element), playback_session_sparse_binding_quark(), binding, g_free);
}

extern "C" void playback_probe_bind_failure(GstElement* element) {
    failedCreated = 0; failedDestroyed = 0; failedFd = -1;
    auto* binding = g_new0(PlaybackSessionSparseBinding, 1);
    binding->ops = &failureOps;
    g_object_set_qdata_full(G_OBJECT(element), playback_session_sparse_binding_quark(), binding, g_free);
}
extern "C" unsigned playback_probe_failure_created() { return failedCreated.load(); }
extern "C" unsigned playback_probe_failure_destroyed() { return failedDestroyed.load(); }
extern "C" int playback_probe_failure_fd() { return failedFd.load(); }
