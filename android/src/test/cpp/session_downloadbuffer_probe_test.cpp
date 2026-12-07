#include <gst/gst.h>
#include <jni.h>
#include "../../main/cpp/session_origin_guard.h"
#include "../../main/cpp/session_cache_coordinator.h"
#include "../../main/cpp/session_http_response.h"
#include "../../main/cpp/session_http_source_bridge.h"
#include "../../main/cpp/session_gst_cache_binding.h"
#include "../../main/cpp/session_cache_recovery.h"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cerrno>
#include <cmath>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <thread>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>

extern "C" GType playback_probe_download_buffer_get_type(void);
extern "C" void playback_probe_set_phase(unsigned);
extern "C" uint64_t playback_probe_hit_bytes();
extern "C" uint64_t playback_probe_write_bytes();
extern "C" uint64_t playback_probe_first_read();
extern "C" bool playback_probe_watched_refetched();
extern "C" gboolean playback_probe_start_session(void);
extern "C" void playback_probe_stop_session(void);
extern "C" gboolean playback_probe_prepare_request(uint64_t);
extern "C" gboolean playback_probe_response_ready(void);
extern "C" int playback_probe_origin_response(const SessionOriginGuard::Response*);
extern "C" gboolean playback_probe_origin_invalid(void);
extern "C" int playback_probe_try_coordinated_write(uint64_t, const void*, size_t);
extern "C" gboolean playback_probe_snapshot_ranges(gboolean (*)(gpointer, guint64, guint64), gpointer, guint64*);
extern "C" void playback_probe_bind_element(GstElement*);
extern "C" void playback_probe_bind_failure(GstElement*);
extern "C" unsigned playback_probe_failure_created();
extern "C" unsigned playback_probe_failure_destroyed();
extern "C" int playback_probe_failure_fd();

namespace {
void check(bool condition, const char* message) {
    if (!condition) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

struct SourceCounts {
    std::atomic<unsigned> buffers{0};
    std::atomic<uint64_t> bytes{0};
    std::atomic<unsigned> firstRange{0};
    std::atomic<unsigned> secondRange{0};
    std::atomic<bool> sawLastRange{false};
    std::atomic<unsigned> rewindsAfterLastRange{0};
    SessionOriginGuard origin;
    std::atomic<unsigned> headers{0};
    std::atomic<bool> blocked{false};
    std::atomic<unsigned> blockedBuffers{0};
    std::atomic<uint64_t> bytesAtBlock{0};
    std::atomic<bool> coordinatorError{false};
    std::atomic<unsigned> coordinatorDenied{0};
    std::atomic<bool> cacheInvalidated{false};
    std::atomic<uint64_t> hookRequest{0}, hookAccepted{0};
    std::atomic<unsigned> hookHeaders{0}, hookBuffers{0}, hookErrors{0};
    std::atomic<bool> injectedStale{false};
    std::atomic<unsigned> staleInjectionErrors{0};
};
const PlaybackHttpSourceOps testHttpHooks{
    [](gpointer owner) -> guint64 { return ++static_cast<SourceCounts*>(owner)->hookRequest; },
    [](gpointer owner, guint64 token, guint status, const gchar* range, const gchar* contentRange,
       const gchar* etag, const gchar* encoding) {
        auto& counts = *static_cast<SourceCounts*>(owner);
        SessionOriginGuard::Response facts{};
        if (token != counts.hookRequest.load() || !SessionHttpResponse::parse(status, range ? range : "",
            contentRange ? contentRange : "", etag ? etag : "", encoding ? encoding : "", facts) ||
            counts.origin.inspect(facts) != SessionOriginGuard::Result::Accept) {
            ++counts.hookErrors;
            return;
        }
        counts.hookAccepted = token;
        ++counts.hookHeaders;
    },
    [](gpointer owner, guint64 token, GstBuffer*) {
        auto& counts = *static_cast<SourceCounts*>(owner);
        if (token != counts.hookRequest.load() || token != counts.hookAccepted.load()) ++counts.hookErrors;
        ++counts.hookBuffers;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    , nullptr
#endif
};
constexpr guint64 secondOffset = 8 * 1024 * 1024;
GstPadProbeReturn countSource(GstPad*, GstPadProbeInfo*, gpointer user);

GstPadProbeReturn injectStaleBuffer(GstPad* pad, GstPadProbeInfo* info, gpointer user) {
    auto& counts = *static_cast<SourceCounts*>(user);
    GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
    if (!buffer || !GST_BUFFER_OFFSET_IS_VALID(buffer) || GST_BUFFER_OFFSET(buffer) < secondOffset ||
        counts.injectedStale.exchange(true)) return GST_PAD_PROBE_OK;
    GstBuffer* stale = gst_buffer_copy_deep(buffer);
    if (!stale || !playback_session_cache_tag_buffer(stale, 1)) {
        if (stale) gst_buffer_unref(stale);
        ++counts.staleInjectionErrors;
        return GST_PAD_PROBE_OK;
    }
    // This runs before downloadbuffer's chain function. The recursively
    // delivered copy models an old request arriving just before real B data;
    // gst_pad_chain takes ownership, and the guard prevents reinjection.
    if (gst_pad_chain(pad, stale) != GST_FLOW_OK) ++counts.staleInjectionErrors;
    return GST_PAD_PROBE_OK;
}

void observePlaybackSource(GstElement*, GstElement* source, gpointer user) {
    auto& counts = *static_cast<SourceCounts*>(user);
    if (!playback_probe_prepare_request(0)) counts.coordinatorError = true;
    GstPad* pad = gst_element_get_static_pad(source, "src");
    if (!pad) return;
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_UPSTREAM), countSource, user, nullptr);
    gst_object_unref(pad);
}

struct PlaybackCounts {
    std::atomic<unsigned> video{0};
    std::atomic<unsigned> audio{0};
    std::atomic<unsigned> caches{0};
    std::atomic<guint64> videoPts{GST_CLOCK_TIME_NONE};
    std::atomic<guint64> audioPts{GST_CLOCK_TIME_NONE};
    std::shared_ptr<SessionCacheCoordinator> sdkSession;
    std::atomic<bool> bindingFailed{false};
    std::atomic<bool> fallback{false};
    std::atomic<unsigned> fallbackQueues{0}, fallbackCaches{0};
};

void bindSdkPlaybackSource(GstElement*, GstElement* source, gpointer user) {
    auto& counts = *static_cast<PlaybackCounts*>(user);
    if (!counts.fallback && !playback_session_http_bind(source, counts.sdkSession)) counts.bindingFailed = true;
}

uint64_t cachedBytes(const std::shared_ptr<SessionCacheCoordinator>& session) {
    SessionByteCache::Snapshot snapshot{};
    if (!session || !session->snapshot(snapshot)) return 0;
    uint64_t total = 0;
    for (const auto& range : snapshot.ranges) total += range.end - range.start;
    return total;
}

void countHandoff(GstElement* sink, GstBuffer* buffer, GstPad*, gpointer user) {
    auto& counts = *static_cast<PlaybackCounts*>(user);
    if (g_strcmp0(GST_ELEMENT_NAME(sink), "probe-video") == 0) {
        counts.videoPts = GST_BUFFER_PTS(buffer); ++counts.video;
    } else { counts.audioPts = GST_BUFFER_PTS(buffer); ++counts.audio; }
}

void countElements(GstBin*, GstBin*, GstElement* element, gpointer user) {
    auto& counts = *static_cast<PlaybackCounts*>(user);
    GstElementFactory* factory = gst_element_get_factory(element);
    const char* name = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : nullptr;
    if (counts.fallback && name) {
        if (g_strcmp0(name, "queue2") == 0) ++counts.fallbackQueues;
        if (g_strcmp0(name, "downloadbuffer") == 0 ||
            G_TYPE_CHECK_INSTANCE_TYPE(element, playback_probe_download_buffer_get_type())) ++counts.fallbackCaches;
    }
    const bool production = std::getenv("PLAYBACK_TEST_PRODUCTION_BRIDGE") && factory &&
        g_strcmp0(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "downloadbuffer") == 0;
    if (!counts.fallback && (production || (!std::getenv("PLAYBACK_TEST_PRODUCTION_BRIDGE") &&
                       G_TYPE_CHECK_INSTANCE_TYPE(element, playback_probe_download_buffer_get_type())))) {
        ++counts.caches;
        if (counts.sdkSession) {
            if (!playback_session_cache_bind(element, counts.sdkSession)) counts.bindingFailed = true;
        } else playback_probe_bind_element(element);
    }
}

int testPlayback(const char* url) {
    GstRegistry* registry = gst_registry_get();
    if (!std::getenv("PLAYBACK_TEST_PRODUCTION_BRIDGE")) {
        GstPluginFeature* original = gst_registry_lookup_feature(registry, "downloadbuffer");
        if (original) { gst_registry_remove_feature(registry, original); gst_object_unref(original); }
        check(gst_element_register(nullptr, "downloadbuffer", GST_RANK_NONE,
                                   playback_probe_download_buffer_get_type()), "register playback cache");
    }
    GstElement* player = gst_element_factory_make("playbin", "probe-player");
    GstElement* video = gst_element_factory_make("fakesink", "probe-video");
    GstElement* audio = gst_element_factory_make("fakesink", "probe-audio");
    check(player && video && audio, "create real media player and output sinks");
    PlaybackCounts counts;
    if (std::getenv("PLAYBACK_TEST_SDK_MP4")) {
        counts.sdkSession = std::make_shared<SessionCacheCoordinator>(4 * 1024 * 1024);
        g_signal_connect(player, "source-setup", G_CALLBACK(bindSdkPlaybackSource), &counts);
    }
    SourceCounts sourceCounts;
    if (std::getenv("PLAYBACK_TEST_GUARDED"))
        g_signal_connect(player, "source-setup", G_CALLBACK(observePlaybackSource), &sourceCounts);
    g_signal_connect(player, "deep-element-added", G_CALLBACK(countElements), &counts);
    g_object_set(video, "signal-handoffs", TRUE, "sync", TRUE, nullptr);
    g_object_set(audio, "signal-handoffs", TRUE, "sync", TRUE, nullptr);
    g_signal_connect(video, "handoff", G_CALLBACK(countHandoff), &counts);
    g_signal_connect(audio, "handoff", G_CALLBACK(countHandoff), &counts);
    guint flags = 0;
    g_object_get(player, "flags", &flags, nullptr);
    g_object_set(player, "flags", flags | (1u << 7), "uri", url,
                 "video-sink", video, "audio-sink", audio, nullptr);
    if (std::getenv("PLAYBACK_TEST_FALLBACK_RATE"))
        g_object_set(player, "volume", 0.37, "mute", TRUE, nullptr);
    GstBus* bus = gst_element_get_bus(player);
    check(gst_element_set_state(player, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start real playback");
    auto awaitFrame = [&](guint previousVideo, guint previousAudio, const char* phaseName, int target,
                          bool expectCacheFailure = false) -> bool {
        const gint64 deadline = g_get_monotonic_time() + 15 * G_TIME_SPAN_SECOND;
        while (g_get_monotonic_time() < deadline) {
            GstMessage* message = gst_bus_timed_pop_filtered(bus, 100 * GST_MSECOND,
                static_cast<GstMessageType>(GST_MESSAGE_ERROR | GST_MESSAGE_EOS));
            if (message) {
                if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR) {
                    GError* error = nullptr; gchar* detail = nullptr;
                    gst_message_parse_error(message, &error, &detail);
                    std::fprintf(stderr, "PLAYBACK_ERROR phase=%s message=%s detail=%s\n", phaseName,
                                 error ? error->message : "unknown", detail ? detail : "none");
                    const bool cacheFailure = expectCacheFailure && counts.sdkSession && error &&
                        counts.sdkSession->failure() != SessionCacheCoordinator::Failure::None &&
                        error->domain == GST_RESOURCE_ERROR &&
                        (error->code == GST_RESOURCE_ERROR_WRITE || error->code == GST_RESOURCE_ERROR_OPEN_READ);
                    if (error) g_error_free(error);
                    g_free(detail);
                    if (cacheFailure) { gst_message_unref(message); return false; }
                }
                gst_message_unref(message);
                check(false, "unexpected playback error or EOS");
            }
            const auto videoPts = counts.videoPts.load();
            const auto audioPts = counts.audioPts.load();
            if (counts.video.load() > previousVideo && counts.audio.load() > previousAudio &&
                videoPts != GST_CLOCK_TIME_NONE && audioPts != GST_CLOCK_TIME_NONE &&
                videoPts >= guint64(target) * GST_SECOND && videoPts < guint64(target + 3) * GST_SECOND &&
                audioPts >= guint64(target) * GST_SECOND && audioPts < guint64(target + 3) * GST_SECOND) {
                gint64 position = -1;
                gst_element_query_position(player, GST_FORMAT_TIME, &position);
                std::printf("PLAYBACK_FRAME phase=%s position_ms=%lld video=%u audio=%u cache=%u video_pts_ms=%llu audio_pts_ms=%llu hit_bytes=%llu written_bytes=%llu\n", phaseName,
                            static_cast<long long>(position / GST_MSECOND), counts.video.load(),
                            counts.audio.load(), counts.caches.load(),
                            static_cast<unsigned long long>(videoPts / GST_MSECOND),
                            static_cast<unsigned long long>(audioPts / GST_MSECOND),
                            static_cast<unsigned long long>(playback_probe_hit_bytes()),
                            static_cast<unsigned long long>(playback_probe_write_bytes()));
                std::fflush(stdout);
                return true;
            }
        }
        std::fprintf(stderr, "PLAYBACK_TIMEOUT phase=%s video=%u audio=%u cache=%u\n", phaseName,
                     counts.video.load(), counts.audio.load(), counts.caches.load());
        check(false, "video and audio did not resume");
        return false;
    };
    auto recover = [&](int target, double restoreRate) {
        SessionByteCache::Snapshot invalid{};
        check(!counts.sdkSession->snapshot(invalid), "failed cache no longer exposes old ranges");
        counts.fallback = true;
        counts.sdkSession->cancel();
        GstState fallbackState = GST_STATE_VOID_PENDING;
        SessionCacheRecovery recovery(player, bus);
        check(recovery.begin(!std::getenv("PLAYBACK_TEST_FALLBACK_INITIAL")) &&
              gst_element_get_state(player, &fallbackState, nullptr, 5 * GST_SECOND) != GST_STATE_CHANGE_FAILURE &&
              fallbackState == recovery.resetState(), "stop failed input pipeline");
        const bool pauseResult = recovery.startOrdinaryBuffering();
        const auto waitResult = gst_element_get_state(player, &fallbackState, nullptr, 15 * GST_SECOND);
        if (!pauseResult || waitResult == GST_STATE_CHANGE_FAILURE ||
            fallbackState != GST_STATE_PAUSED) {
            std::fprintf(stderr, "FALLBACK_STATE set=%d wait=%d state=%s queues=%u caches=%u\n",
                pauseResult, waitResult, gst_element_state_get_name(fallbackState),
                counts.fallbackQueues.load(), counts.fallbackCaches.load());
            while (GstMessage* pending = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR)) {
                GError* reason = nullptr; gchar* detail = nullptr;
                gst_message_parse_error(pending, &reason, &detail);
                std::fprintf(stderr, "FALLBACK_ERROR source=%s error=%s detail=%s\n",
                    GST_OBJECT_NAME(GST_MESSAGE_SRC(pending)), reason ? reason->message : "unknown",
                    detail ? detail : "none");
                g_clear_error(&reason); g_free(detail); gst_message_unref(pending);
            }
        }
        check(pauseResult && waitResult != GST_STATE_CHANGE_FAILURE &&
              fallbackState == GST_STATE_PAUSED, "restore player with ordinary buffering while paused");
        check(counts.fallbackQueues.load() > 0 && counts.fallbackCaches.load() == 0,
              "recovery creates an ordinary queue rather than a new download cache");
        check(recovery.seek(gint64(target) * 1000, restoreRate), "restore the latest target and rate");
        int finalTarget = target;
        if (std::getenv("PLAYBACK_TEST_FALLBACK_LATEST")) {
            finalTarget = 40;
            check(recovery.seek(gint64(finalTarget) * 1000, restoreRate),
                  "replace the in-flight recovery target");
        }
        check(gst_element_get_state(player, nullptr, nullptr, 15 * GST_SECOND) != GST_STATE_CHANGE_FAILURE,
              "wait for restored paused seek");
        GstState restoredState = GST_STATE_VOID_PENDING;
        gst_element_get_state(player, &restoredState, nullptr, 0);
        check(restoredState == GST_STATE_PAUSED && recovery.complete(), "fallback must preserve paused intent");
        if (std::getenv("PLAYBACK_TEST_FALLBACK_RATE")) {
            gdouble volume = 0, actualRate = 0;
            gboolean muted = FALSE;
            GstFormat format = GST_FORMAT_UNDEFINED;
            gint64 start = 0, stop = 0;
            g_object_get(player, "volume", &volume, "mute", &muted, nullptr);
            GstQuery* segment = gst_query_new_segment(GST_FORMAT_TIME);
            const gboolean queried = gst_element_query(player, segment);
            if (queried) gst_query_parse_segment(segment, &actualRate, &format, &start, &stop);
            gst_query_unref(segment);
            check(queried && format == GST_FORMAT_TIME && std::abs(actualRate - restoreRate) < 0.001 &&
                  std::abs(volume - 0.37) < 0.001 && muted,
                  "fallback retains the selected rate, volume and mute");
        }
        const auto fallbackVideo = counts.video.load(), fallbackAudio = counts.audio.load();
        g_usleep(G_TIME_SPAN_SECOND);
        check(counts.video.load() == fallbackVideo && counts.audio.load() == fallbackAudio,
              "fallback does not resume playback without an explicit play");
        check(gst_element_set_state(player, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
              "explicitly resume after fallback");
        check(awaitFrame(fallbackVideo, fallbackAudio, "fallback-resumed", finalTarget),
              "ordinary playback resumes at latest target");
        std::puts("PASS cache failure fallback preserves paused intent and target");
    };
    if (std::getenv("PLAYBACK_TEST_FALLBACK_INITIAL")) {
        check(!awaitFrame(0, 0, "initial-cache-failure", 0, true), "unsupported source rejects the cache");
        check(counts.sdkSession->failure() == SessionCacheCoordinator::Failure::UncacheableOrigin,
              "failure identifies an uncacheable origin");
        recover(0, 1.0);
        gst_element_set_state(player, GST_STATE_NULL);
        gst_object_unref(bus);
        gst_object_unref(player);
        std::puts("PASS initial uncacheable origin falls back");
        std::fflush(stdout);
        return 0;
    }
    awaitFrame(0, 0, "start", 0);
    check(counts.caches.load() > 0, "playbin created the test downloadbuffer");
    check(gst_element_set_state(player, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE, "pause player");
    GstState state = GST_STATE_VOID_PENDING;
    check(gst_element_get_state(player, &state, nullptr, 5 * GST_SECOND) != GST_STATE_CHANGE_FAILURE &&
          state == GST_STATE_PAUSED, "player enters paused state");
    gint64 pausedAt = -1, pausedAfter = -1;
    check(gst_element_query_position(player, GST_FORMAT_TIME, &pausedAt), "query paused position");
    const auto bytesAtPause = counts.sdkSession ? cachedBytes(counts.sdkSession) : playback_probe_write_bytes();
    g_usleep(3 * G_USEC_PER_SEC);
    check(gst_element_query_position(player, GST_FORMAT_TIME, &pausedAfter), "query continued paused position");
    const auto bytesAfterPause = counts.sdkSession ? cachedBytes(counts.sdkSession) : playback_probe_write_bytes();
    std::printf("PAUSED_PREFETCH position_ms=%lld after_ms=%lld bytes_before=%llu bytes_after=%llu\n",
                static_cast<long long>(pausedAt / GST_MSECOND), static_cast<long long>(pausedAfter / GST_MSECOND),
                static_cast<unsigned long long>(bytesAtPause), static_cast<unsigned long long>(bytesAfterPause));
    std::fflush(stdout);
    check(pausedAfter >= pausedAt && pausedAfter - pausedAt < 150 * GST_MSECOND,
          "paused position must remain stable");
    check(bytesAfterPause > bytesAtPause, "network bytes continue to enter cache while paused");
    const auto previousVideo = counts.video.load();
    const auto previousAudio = counts.audio.load();
    check(gst_element_set_state(player, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "resume player");
    awaitFrame(previousVideo, previousAudio, "resumed", 0);
    unsigned phaseNumber = 0;
    uint64_t firstA = UINT64_MAX;
    for (const auto& step : {std::pair<const char*, int>{"A", 20}, {"B", 220}, {"A-again", 20}}) {
        playback_probe_set_phase(++phaseNumber);
        const auto priorVideo = counts.video.load();
        const auto priorAudio = counts.audio.load();
        const bool injectFailure = std::getenv("PLAYBACK_TEST_FALLBACK") && phaseNumber == 2;
        const double requestedRate = injectFailure && std::getenv("PLAYBACK_TEST_FALLBACK_RATE") ? 2.0 : 1.0;
        check(gst_element_seek(player, requestedRate, GST_FORMAT_TIME,
              static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
              GST_SEEK_TYPE_SET, gint64(step.second) * GST_SECOND, GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE),
              "seek real media");
        const bool output = awaitFrame(priorVideo, priorAudio, step.first, step.second, injectFailure);
        if (injectFailure) {
            check(!output, "changed representation triggers a cache write failure");
            check(counts.sdkSession->failure() == SessionCacheCoordinator::Failure::ChangedOrigin,
                  "failure identifies the changed source");
            recover(step.second, requestedRate);
            break;
        }
        if (phaseNumber == 1 && !counts.sdkSession) firstA = playback_probe_first_read();
        if (phaseNumber == 3 && !counts.sdkSession) {
            check(firstA != UINT64_MAX && playback_probe_first_read() == firstA,
                  "return to A reads the same media bytes");
            check(!playback_probe_watched_refetched(), "return to A does not refetch the watched bytes");
        }
    }
    check(!counts.bindingFailed.load(), "SDK source and cache bindings succeed");
    if (std::getenv("PLAYBACK_TEST_GUARDED"))
        check(sourceCounts.headers.load() >= 2 && !sourceCounts.blocked && !sourceCounts.coordinatorError,
              "real MP4 retains stable source identity across range requests");
    if (std::getenv("PLAYBACK_TEST_GUARDED")) {
        check(gst_element_set_state(player, GST_STATE_READY) != GST_STATE_CHANGE_FAILURE,
              "release element while keeping session");
        GstState ready = GST_STATE_VOID_PENDING;
        check(gst_element_get_state(player, &ready, nullptr, 5 * GST_SECOND) != GST_STATE_CHANGE_FAILURE &&
              ready == GST_STATE_READY, "pipeline reaches READY");
        playback_probe_set_phase(4);
        const auto previousVideo = counts.video.load();
        const auto previousAudio = counts.audio.load();
        check(gst_element_set_state(player, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
              "recreate element within the same session");
        awaitFrame(previousVideo, previousAudio, "recreated", 0);
        playback_probe_set_phase(5);
        const auto priorVideo = counts.video.load();
        const auto priorAudio = counts.audio.load();
        check(gst_element_seek_simple(player, GST_FORMAT_TIME,
              static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
              20 * GST_SECOND), "seek cached A after element recreation");
        awaitFrame(priorVideo, priorAudio, "A-after-recreate", 20);
        check(playback_probe_first_read() == firstA && !playback_probe_watched_refetched(),
              "element recreation keeps the prior A bytes without refetching");
        std::puts("PASS session cache survives element recreation");
    }
    gst_element_set_state(player, GST_STATE_NULL);
    if (std::getenv("PLAYBACK_TEST_GUARDED")) playback_probe_stop_session();
    gst_object_unref(bus);
    gst_object_unref(player);
    std::puts("PASS playbin MP4 A-B-A output");
    std::fflush(stdout);
    return 0;
}

GstPadProbeReturn countSource(GstPad*, GstPadProbeInfo* info, gpointer user) {
    auto& counts = *static_cast<SourceCounts*>(user);
    const bool guarded = std::getenv("PLAYBACK_TEST_ORIGIN_CHANGE") || std::getenv("PLAYBACK_TEST_GUARDED");
    if (guarded && (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_UPSTREAM)) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEEK) {
            gdouble rate = 0;
            GstFormat format = GST_FORMAT_UNDEFINED;
            GstSeekFlags flags = GST_SEEK_FLAG_NONE;
            GstSeekType startType = GST_SEEK_TYPE_NONE, stopType = GST_SEEK_TYPE_NONE;
            gint64 start = -1, stop = -1;
            gst_event_parse_seek(event, &rate, &format, &flags, &startType, &start, &stopType, &stop);
            if (format == GST_FORMAT_BYTES && startType == GST_SEEK_TYPE_SET && start >= 0 &&
                !playback_probe_prepare_request(static_cast<uint64_t>(start))) counts.coordinatorError = true;
        }
    }
    if ((GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) &&
        (std::getenv("PLAYBACK_TEST_ORIGIN_CHANGE") || std::getenv("PLAYBACK_TEST_GUARDED"))) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        const GstStructure* structure = gst_event_get_structure(event);
        if (structure && gst_structure_has_name(structure, "http-headers")) {
            const GstStructure* request = gst_value_get_structure(gst_structure_get_value(structure, "request-headers"));
            const GstStructure* response = gst_value_get_structure(gst_structure_get_value(structure, "response-headers"));
            auto header = [](const GstStructure* headers, const char* name) -> const char* {
                if (!headers) return nullptr;
                for (gint i = 0; i < gst_structure_n_fields(headers); ++i) {
                    const gchar* field = gst_structure_nth_field_name(headers, i);
                    if (g_ascii_strcasecmp(field, name) == 0) return gst_structure_get_string(headers, field);
                }
                return nullptr;
            };
            unsigned status = 0;
            gst_structure_get_uint(structure, "http-status-code", &status);
            const char* range = header(request, "Range");
            const char* contentRange = header(response, "Content-Range");
            const char* tag = header(response, "ETag");
            const char* encoding = header(response, "Content-Encoding");
            SessionOriginGuard::Response facts{};
            const bool valid = SessionHttpResponse::parse(status, range ? range : "", contentRange ? contentRange : "",
                                                           tag ? tag : "", encoding ? encoding : "", facts);
            const auto result = valid ? counts.origin.inspect(facts) : SessionOriginGuard::Result::InvalidResponse;
            const int cacheVerdict = valid ? playback_probe_origin_response(&facts) :
                playback_probe_origin_invalid() ? static_cast<int>(SessionOriginGuard::Result::InvalidResponse) : -1;
            if (cacheVerdict != static_cast<int>(result)) counts.coordinatorError = true;
            ++counts.headers;
            std::printf("ORIGIN_HEADER status=%u requested=%llu verdict=%d cache_verdict=%d\n", status,
                        static_cast<unsigned long long>(facts.requestedOffset), static_cast<int>(result), cacheVerdict);
            std::fflush(stdout);
            if (result != SessionOriginGuard::Result::Accept) {
                guint64 revision = 0;
                counts.cacheInvalidated = !playback_probe_snapshot_ranges(
                    [](gpointer, guint64, guint64) -> gboolean { return TRUE; }, nullptr, &revision);
                counts.bytesAtBlock = playback_probe_write_bytes();
                counts.blocked = true;
            }
        }
    }
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        if (guarded && !counts.blocked.load() && !playback_probe_response_ready()) return GST_PAD_PROBE_DROP;
        if (counts.blocked.load()) {
            GstMapInfo map{};
            if (!GST_BUFFER_OFFSET_IS_VALID(buffer) || !gst_buffer_map(buffer, &map, GST_MAP_READ)) {
                counts.coordinatorError = true;
                return GST_PAD_PROBE_DROP;
            }
            const auto result = playback_probe_try_coordinated_write(GST_BUFFER_OFFSET(buffer), map.data, map.size);
            gst_buffer_unmap(buffer, &map);
            if (result == static_cast<int>(SessionCacheCoordinator::Result::Rejected)) ++counts.coordinatorDenied;
            else counts.coordinatorError = true;
        }
        if (counts.blocked.load()) { ++counts.blockedBuffers; return GST_PAD_PROBE_DROP; }
        ++counts.buffers;
        counts.bytes += gst_buffer_get_size(buffer);
        if (GST_BUFFER_OFFSET_IS_VALID(buffer)) {
            const auto offset = GST_BUFFER_OFFSET(buffer);
            if (offset < 65536) ++counts.firstRange;
            if (offset >= secondOffset && offset < secondOffset + 65536) ++counts.secondRange;
            if (offset >= 16 * 1024 * 1024 - 65536) counts.sawLastRange = true;
            else if (counts.sawLastRange.load()) ++counts.rewindsAfterLastRange;
        }
    }
    return GST_PAD_PROBE_OK;
}
}

int main() {
    gst_init(nullptr, nullptr);
    if (std::getenv("PLAYBACK_TEST_ORIGIN_CHANGE") || std::getenv("PLAYBACK_TEST_GUARDED"))
        check(playback_probe_start_session(), "create coordinator before network source");
    if (const char* url = std::getenv("PLAYBACK_TEST_MP4_URL")) return testPlayback(url);
    check(gst_element_register(nullptr, "playbackprobedownloadbuffer", GST_RANK_NONE,
                               playback_probe_download_buffer_get_type()), "register test element");
    if (std::getenv("PLAYBACK_TEST_BIND_FAILURE")) {
        char directory[] = "/data/local/tmp/playback-proxy-failure-XXXXXX";
        check(mkdtemp(directory), "create isolated cache directory");
        const std::string name = std::string(directory) + "/cache-XXXXXX";
        GstElement* element = gst_element_factory_make("playbackprobedownloadbuffer", "failed-cache");
        check(element != nullptr, "create failure test cache");
        playback_probe_bind_failure(element);
        g_object_set(element, "temp-template", name.c_str(), nullptr);
        check(gst_element_set_state(element, GST_STATE_PAUSED) == GST_STATE_CHANGE_FAILURE,
              "failed cache attach reports state failure");
        const int fd = playback_probe_failure_fd();
        check(playback_probe_failure_created() == 1 && playback_probe_failure_destroyed() == 1 &&
              fd >= 0 && fcntl(fd, F_GETFD) == -1 && errno == EBADF,
              "failed attach destroys adapter and closes its descriptor");
        DIR* dir = opendir(directory);
        check(dir != nullptr, "inspect test cache directory");
        bool empty = true;
        while (const dirent* entry = readdir(dir))
            if (std::strcmp(entry->d_name, ".") && std::strcmp(entry->d_name, "..")) empty = false;
        closedir(dir);
        check(empty && rmdir(directory) == 0, "failed attach leaves no temporary file");
        gst_element_set_state(element, GST_STATE_NULL);
        gst_object_unref(element);
        std::puts("PASS failed cache attach releases adapter, fd and temporary file");
        std::fflush(stdout);
        return 0;
    }
    const char* url = std::getenv("PLAYBACK_TEST_CACHE_URL");
    char inputName[] = "/data/local/tmp/playback-cache-source-XXXXXX";
    std::vector<unsigned char> data(65536);
    if (!url) {
        const int input = mkstemp(inputName);
        check(input >= 0, "create test source");
        for (int block = 0; block < 256; ++block) {
            for (size_t i = 0; i < data.size(); ++i) data[i] = static_cast<unsigned char>(block * 37 + i * 7 + 11);
            check(write(input, data.data(), data.size()) == static_cast<ssize_t>(data.size()), "write test source");
        }
        close(input);
    }

    GstElement* pipeline = gst_pipeline_new("session-cache-probe");
    GstElement* source = gst_element_factory_make(url ? "souphttpsrc" : "filesrc", "source");
    GstElement* cache = gst_element_factory_make((std::getenv("PLAYBACK_TEST_PROXY_BASELINE") ||
        std::getenv("PLAYBACK_TEST_AAR_CACHE"))
        ? "downloadbuffer" : "playbackprobedownloadbuffer", "cache");
    check(pipeline && source && cache, "create real upstream and cache elements");
    std::shared_ptr<SessionCacheCoordinator> sdkSession;
    if (std::getenv("PLAYBACK_TEST_SDK_HTTP_PIPELINE")) {
        check(url, "SDK HTTP pipeline requires an HTTP source");
        sdkSession = std::make_shared<SessionCacheCoordinator>(4 * 1024 * 1024);
        check(playback_session_http_bind(source, sdkSession) && playback_session_cache_bind(cache, sdkSession),
              "bind source and cache to the same SDK session");
    } else if (!std::getenv("PLAYBACK_TEST_PROXY_UNBOUND")) playback_probe_bind_element(cache);
    g_object_set(source, "location", url ? url : inputName, "blocksize", guint{65536}, nullptr);
    if (url) g_object_set(source, "retries", 0, "timeout", 15, nullptr);
    g_object_set(cache, "temp-template", "/data/local/tmp/playback-cache-probe-XXXXXX",
                 "max-size-bytes", guint{512 * 1024}, "max-size-time", guint64{0}, nullptr);
    gst_bin_add_many(GST_BIN(pipeline), source, cache, nullptr);
    check(gst_element_link(source, cache), "link source and cache");
    GstPad* sourcePad = gst_element_get_static_pad(source, "src");
    GstPad* cachedPad = gst_element_get_static_pad(cache, "src");
    SourceCounts sourceCounts;
    PlaybackHttpSourceBinding sourceBinding{&testHttpHooks, &sourceCounts};
    if (std::getenv("PLAYBACK_TEST_REAL_HTTP_HOOK")) {
        check(url, "real HTTP hook requires an HTTP source");
        g_object_set_qdata(G_OBJECT(source), playback_http_source_binding_quark(), &sourceBinding);
    }
    gst_pad_add_probe(sourcePad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_UPSTREAM), countSource, &sourceCounts, nullptr);
    if (std::getenv("PLAYBACK_TEST_INJECT_STALE")) {
        GstPad* sinkPad = gst_element_get_static_pad(cache, "sink");
        check(sinkPad, "find cache sink for stale buffer test");
        gst_pad_add_probe(sinkPad, GST_PAD_PROBE_TYPE_BUFFER, injectStaleBuffer, &sourceCounts, nullptr);
        gst_object_unref(sinkPad);
    }
    check(gst_element_set_state(pipeline, GST_STATE_READY) != GST_STATE_CHANGE_FAILURE, "ready");
    check(gst_pad_activate_mode(cachedPad, GST_PAD_MODE_PULL, TRUE), "activate cached pull pad");
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "playing");
    if (std::getenv("PLAYBACK_TEST_SDK_HTTP_404")) {
        GstBus* errorBus = gst_element_get_bus(pipeline);
        GstMessage* message = gst_bus_timed_pop_filtered(errorBus, 10 * GST_SECOND, GST_MESSAGE_ERROR);
        check(message && sdkSession->failure() == SessionCacheCoordinator::Failure::None,
              "HTTP 404 reaches the original source error path, not cache fallback");
        GError* error = nullptr; gchar* detail = nullptr;
        gst_message_parse_error(message, &error, &detail);
        check(error && error->domain == GST_RESOURCE_ERROR &&
              (error->code == GST_RESOURCE_ERROR_NOT_FOUND || error->code == GST_RESOURCE_ERROR_OPEN_READ),
              "HTTP 404 remains a resource error");
        g_clear_error(&error); g_free(detail); gst_message_unref(message); gst_object_unref(errorBus);
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(sourcePad); gst_object_unref(cachedPad); gst_object_unref(pipeline);
        std::puts("PASS HTTP 404 remains a source failure");
        std::fflush(stdout);
        return 0;
    }
    auto readAt = [&](guint64 offset) {
        GstBuffer* buffer = nullptr;
        const auto flow = gst_pad_get_range(cachedPad, offset, 65536, &buffer);
        check(flow == GST_FLOW_OK && buffer, "read requested source range");
        GstMapInfo map{};
        check(gst_buffer_map(buffer, &map, GST_MAP_READ), "map output");
        for (size_t i = 0; i < data.size(); ++i)
            data[i] = static_cast<unsigned char>((offset / 65536) * 37 + i * 7 + 11);
        check(map.size == data.size() && std::memcmp(map.data, data.data(), data.size()) == 0,
              "cache returns bytes from the requested source position");
        gst_buffer_unmap(buffer, &map);
        gst_buffer_unref(buffer);
    };
    readAt(0);
    check(sourceCounts.firstRange.load() >= 1, "initial range is read from source");
    if (std::getenv("PLAYBACK_TEST_ORIGIN_CHANGE")) {
        check(sourceCounts.headers.load() > 0 && !sourceCounts.blocked.load(), "initial origin response is accepted");
        GstFlowReturn readResult = GST_FLOW_OK;
        std::thread seek([&] {
            GstBuffer* buffer = nullptr;
            readResult = gst_pad_get_range(cachedPad, secondOffset, 65536, &buffer);
            if (buffer) gst_buffer_unref(buffer);
        });
        const gint64 deadline = g_get_monotonic_time() + 10 * G_TIME_SPAN_SECOND;
        while (!sourceCounts.blocked.load() && g_get_monotonic_time() < deadline) g_usleep(10000);
        const bool changed = sourceCounts.blocked.load();
        const gint64 dropDeadline = g_get_monotonic_time() + 3 * G_TIME_SPAN_SECOND;
        while (changed && sourceCounts.blockedBuffers.load() == 0 && g_get_monotonic_time() < dropDeadline)
            g_usleep(10000);
        const unsigned dropped = sourceCounts.blockedBuffers.load();
        gst_element_set_state(pipeline, GST_STATE_NULL);
        seek.join();
        check(changed, "new representation must be detected before its bytes enter cache");
        check(dropped > 0, "response body from changed origin is dropped before caching");
        check(playback_probe_write_bytes() == sourceCounts.bytesAtBlock.load(),
              "changed response body must not add bytes to the cache");
        check(!sourceCounts.coordinatorError && sourceCounts.coordinatorDenied > 0 && sourceCounts.cacheInvalidated,
              "coordinator invalidates old ranges and rejects changed response body");
        check(readResult != GST_FLOW_OK, "blocked representation must not satisfy the pending read");
        playback_probe_stop_session();
        std::printf("PASS changed origin blocks cache write: headers=%u dropped_buffers=%u\n",
                    sourceCounts.headers.load(), sourceCounts.blockedBuffers.load());
        gst_object_unref(sourcePad);
        gst_object_unref(cachedPad);
        gst_object_unref(pipeline);
        std::fflush(stdout);
        return 0;
    }
    if (std::getenv("PLAYBACK_TEST_PROTECTED_READ")) {
        const gint64 deadline = g_get_monotonic_time() + 10 * G_TIME_SPAN_SECOND;
        while (sourceCounts.bytes.load() < 6 * 1024 * 1024 && g_get_monotonic_time() < deadline)
            g_usleep(10000);
        check(sourceCounts.bytes.load() >= 6 * 1024 * 1024, "source advanced past cache capacity");
        const auto beforeProtectedRead = sourceCounts.firstRange.load();
        readAt(0);
        check(sourceCounts.firstRange.load() == beforeProtectedRead,
              "current read block stays available while newer data replaces old blocks");
        std::printf("PROTECTED_READ source_bytes=%llu first_range_reads=%u\n",
                    static_cast<unsigned long long>(sourceCounts.bytes.load()), beforeProtectedRead);
        std::fflush(stdout);
    }
    readAt(secondOffset);
    if (std::getenv("PLAYBACK_TEST_INJECT_STALE"))
        check(sourceCounts.injectedStale && sourceCounts.staleInjectionErrors == 0,
              "late old-request buffer is discarded before current data is cached");
    check(sourceCounts.secondRange.load() >= 1, "second range is read from source");
    if (std::getenv("PLAYBACK_TEST_GUARDED"))
        check(sourceCounts.headers.load() >= 2 && !sourceCounts.blocked && !sourceCounts.coordinatorError,
              "stable origin accepts both initial and range responses");
    const auto beforeReturn = sourceCounts.firstRange.load();
    readAt(0);
    check(sourceCounts.firstRange.load() == beforeReturn, "return to first range must use cached bytes");
    if (std::getenv("PLAYBACK_TEST_PROXY_UNBOUND")) {
        if (std::getenv("PLAYBACK_TEST_REAL_HTTP_HOOK")) {
            check(sourceCounts.hookRequest.load() >= 2 && sourceCounts.hookHeaders.load() >= 2 &&
                  sourceCounts.hookBuffers.load() > 0 && sourceCounts.hookErrors.load() == 0,
                  "actual HTTP source associates requests, responses and body buffers");
            std::printf("PASS actual HTTP hook: requests=%llu headers=%u buffers=%u\n",
                static_cast<unsigned long long>(sourceCounts.hookRequest.load()),
                sourceCounts.hookHeaders.load(), sourceCounts.hookBuffers.load());
        }
        std::printf("PASS unbound downloadbuffer retains original sparse behavior: first_reads=%u second_reads=%u\n",
                    sourceCounts.firstRange.load(), sourceCounts.secondRange.load());
        std::fflush(stdout);
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(sourcePad);
        gst_object_unref(cachedPad);
        gst_object_unref(pipeline);
        return 0;
    }
    for (guint64 offset = secondOffset; offset < secondOffset + 6 * 1024 * 1024; offset += 65536)
        readAt(offset);
    const auto beforeEvictedReturn = sourceCounts.firstRange.load();
    readAt(0);
    check(sourceCounts.firstRange.load() > beforeEvictedReturn,
          "the evicted first range must be read again from the source");
    if (std::getenv("PLAYBACK_TEST_CACHE_EOF")) {
        // Evict A again so that the post-EOF seek below tests a real miss.
        for (guint64 offset = secondOffset; offset < secondOffset + 6 * 1024 * 1024; offset += 65536)
            readAt(offset);
        readAt(16 * 1024 * 1024 - 65536);
        const auto beforeEofWait = sourceCounts.buffers.load();
        g_usleep(2000000);
        const auto afterEofWait = sourceCounts.buffers.load();
        std::printf("EOF_SOURCE_BUFFERS before=%u after=%u refilled_buffers=%u\n", beforeEofWait, afterEofWait,
                    sourceCounts.rewindsAfterLastRange.load());
        std::fflush(stdout);
        check(sourceCounts.rewindsAfterLastRange.load() == 0,
              "bounded cache must not fetch evicted bytes immediately after reaching EOF");
        check(afterEofWait - beforeEofWait < 128, "bounded cache must not repeatedly refetch evicted ranges at EOF");
        const auto beforeExplicitSeek = sourceCounts.firstRange.load();
        readAt(0);
        check(sourceCounts.firstRange.load() > beforeExplicitSeek,
              "an explicit seek after EOF must still recover evicted bytes");
        GstBus* bus = gst_element_get_bus(pipeline);
        GstMessage* message = nullptr;
        while ((message = gst_bus_pop(bus)) != nullptr) {
            const auto* structure = gst_message_get_structure(message);
            check(!structure || !gst_structure_has_name(structure, "GstCacheDownloadComplete"),
                  "an evicted file must not report a complete download");
            gst_message_unref(message);
        }
        gst_object_unref(bus);
        gchar* tempPath = nullptr;
        g_object_get(cache, "temp-location", &tempPath, nullptr);
        struct stat fileInfo{};
        const int statResult = tempPath ? stat(tempPath, &fileInfo) : -1;
        std::printf("CACHE_STORAGE stat=%d size=%lld blocks=%lld\n", statResult,
                    static_cast<long long>(fileInfo.st_size), static_cast<long long>(fileInfo.st_blocks));
        std::fflush(stdout);
        check(tempPath && statResult == 0 && fileInfo.st_size <= 4 * 1024 * 1024 &&
              fileInfo.st_blocks * 512 <= 4 * 1024 * 1024,
              "bounded cache must not allocate more than its test budget");
        g_free(tempPath);
    }
    std::printf("PASS upstream downloadbuffer A-B-A and eviction: source_buffers=%u first_range_reads=%u second_range_reads=%u\n",
                sourceCounts.buffers.load(), sourceCounts.firstRange.load(), sourceCounts.secondRange.load());
    std::fflush(stdout);
    gst_element_set_state(pipeline, GST_STATE_NULL);
    if (std::getenv("PLAYBACK_TEST_GUARDED")) playback_probe_stop_session();
    gst_object_unref(sourcePad);
    gst_object_unref(cachedPad);
    gst_object_unref(pipeline);
    if (!url) unlink(inputName);
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SessionDownloadBufferProbe_nativeRun(JNIEnv*, jclass) {
    return main();
}
