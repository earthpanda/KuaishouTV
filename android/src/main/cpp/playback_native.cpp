#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <gst/gst.h>
#include <gst/video/videooverlay.h>
#include <gst/gl/gstglbasefilter.h>
#include <unistd.h>
#include <fcntl.h>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#ifdef PLAYBACK_DIAGNOSTICS
#include <algorithm>
#include <vector>
#endif
#include "grayscale_filter.h"
#include "playback_diagnostics.h"
#include "pipeline_shutdown.h"
#include "aaudio_sink.h"
#include "audio_rate_filter.h"
#include "media_info.h"
#include "segment_loop.h"
#include "input_uri.h"
#ifdef PLAYBACK_SMB_ENABLED
#include "smb_input.h"
#endif
#include "frame_step.h"
#include "video_scrub.h"
#include "buffered_timeline.h"
#include "audio_tracks.h"
#include "audio_cutover.h"
#include "subtitles.h"
#include "frame_capture.h"
#include "output_recording.h"
#include "session_resume_position.h"
#include "session_subtitle_positions.h"
#include "session_text_index_capture.h"
#include "session_text_range_fetch.h"
#include "session_text_fetch_worker.h"
#include "session_subtitle_recovery.h"
#include "session_cache_coordinator.h"
#include "session_gst_cache_binding.h"
#include "session_download_control.h"
#include "session_cache_recovery.h"
#include "session_media_index.h"
#include "session_coverage_source.h"
#include "session_cache_playback_gate.h"
#include "session_audio_evidence.h"

namespace {
JavaVM* vm = nullptr;
#ifdef PLAYBACK_DIAGNOSTICS
// A unique test-process file gives the device probe a completion signal even
// if logcat drops messages. This is never enabled by the application.
void append_test_recovery_event(const char* event) {
    const char* path = g_getenv("PLAYBACK_TEST_RECOVERY_EVENT_FILE");
    if (!path || !*path) return;
    if (FILE* file = std::fopen(path, "a")) {
        std::fprintf(file, "%s\n", event);
        std::fclose(file);
    }
}
#endif
// Wire values mirror PlaybackTypes / NativeSession. No opaque GStreamer pointers cross the API.
enum Event { PHASE=1, POSITION, BUFFERING, SEEKABLE, RATE_CHANGED, DECODER, FRAMES, ERROR, REJECTED, RELEASED, EFFECT_CHANGED, MEDIA_INFO, AUDIO_CHANGED, LOOP_CHANGED, STEP_CHANGED, SCRUB_CHANGED, AUDIO_TRACKS, AUDIO_SELECTED, SUBTITLE_TRACKS, SUBTITLE_SELECTED, SUBTITLE_CUE, BUFFERED_RANGE, SUBTITLE_NOTICE, SESSION_CACHE_STATUS, SESSION_CACHE_RANGES
#ifdef PLAYBACK_DIAGNOSTICS
    , TEST_AUDIO_STATE=1000, TEST_CACHE_STATE=1001, TEST_RATE_PENDING=1002, TEST_MEDIA_INDEX=1003, TEST_MEDIA_RANGES=1004, TEST_PROJECTION_HELD=1005, TEST_COVERAGE_INVALIDATED=1006, TEST_CACHE_WRITE_STATS=1007, TEST_TEXT_INDEX=1008, TEST_TEXT_ORIGIN=1009, TEST_TEXT_STATUS=1010, TEST_TEXT_ORIGIN_INVALIDATED=1011
#endif
};
enum Phase { IDLE, PREPARING, PLAYING, PAUSED, BUFFERING_PHASE, ENDED, FAILED };
enum Error { SOURCE_IO, UNSUPPORTED_MEDIA, DECODE_FAILED, OUTPUT_FAILED, PIPELINE_FAILED,
    COMMAND_REJECTED, SEEK_UNAVAILABLE, RATE_UNAVAILABLE, LOOP_UNAVAILABLE=10, STEP_UNAVAILABLE, SCRUB_UNAVAILABLE, AUDIO_TRACK_UNAVAILABLE, SUBTITLE_UNAVAILABLE, SCRUB_TIMEOUT, SOURCE_CHANGED, SOURCE_SEEK_UNSUPPORTED };
enum Kind { LOAD=0, PLAY=1, PAUSE, STOP, SEEK, RATE, VOLUME, SURFACE, RELEASE, EFFECT, MUTE, LOOP, STEP,
    SCRUB_BEGIN, SCRUB_TO, SCRUB_END, SCRUB_CANCEL, SELECT_AUDIO, SELECT_SUBTITLE, ADD_SUBTITLE, CAPTURE, RECORD_START, RECORD_STOP
#ifdef PLAYBACK_DIAGNOSTICS
    , TEST_AUDIO_ERROR, TEST_AUDIO_SNAPSHOT, TEST_CACHE_CONTINUE, TEST_CACHE_FAIL, TEST_CACHE_OMIT, TEST_CACHE_GAP_CHECK, TEST_TEXT_INVALIDATE_ORIGIN, TEST_TEXT_INDEX_CONTINUE
#endif
};
constexpr size_t MAX_COMMANDS = 32;
constexpr guint64 MAX_BUFFER_BYTES = 16 * 1024 * 1024;
constexpr guint64 MAX_BUFFER_TIME = 3 * GST_SECOND;
// Network source queues may keep reading after the startup threshold is met.
// Preserve the approximately three-second startup target while allowing a
// twelve-second forward target; one input buffer can exceed the queue limit.
constexpr guint64 NETWORK_PREFETCH_TIME = 12 * GST_SECOND;
constexpr double NETWORK_START_WATERMARK = 0.25;
constexpr const char* SOURCE_CHANGED_DETAIL = "source_changed_reopen_required";

struct Env {
    JNIEnv* env = nullptr;
    bool attached = false;
    Env() {
        if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            attached = vm->AttachCurrentThread(&env, nullptr) == JNI_OK;
        }
    }
    ~Env() { if (attached) vm->DetachCurrentThread(); }
};

struct Command {
    jint networkBufferTargetMs = 0;
    Kind kind = LOAD;
    jlong generation = 0;
    gint fd = -1;
    std::string uri;
#ifdef PLAYBACK_SMB_ENABLED
    std::shared_ptr<SmbTarget> smbTarget;
#endif
    // Empty for legacy loads. A configured cache belongs only to this source generation.
    std::string sessionCacheDirectory;
    size_t sessionCacheCapacity = 0;
    std::string subtitlePayload;
    gint mode = 0;
    gint effect = 0;
    bool test = false;
    bool play = false;
    gint64 positionMs = 0;
    gint64 endMs = -1;
    gint64 bufferEpoch = -1; // Optional caller identity; never changes playback semantics.
    double scalar = 0;
    ANativeWindow* window = nullptr;
    std::shared_ptr<PlaybackCaptureRequest> capture;
    std::shared_ptr<PlaybackOutputRecording> recording;
    ~Command() {
        if (fd >= 0) ::close(fd);
        if (window) ANativeWindow_release(window);
    }
};

struct Session;
// One control-thread owner for a cache fallback. The diagnostic entry point
// currently drives it; the same lifecycle will be used by the public session.
struct CacheFallbackState {
    std::unique_ptr<SessionCacheRecovery> recovery;
    std::shared_ptr<PlaybackOutputRecording> recording;
    GSource* source = nullptr;
    gint64 target = 0, revision = 0, dispatchedRevision = -1;
    int audioTrack = -1;
    gint64 pendingAudioId = 0, pendingSubtitleId = 0;
    int pendingAudioTrack = -1, pendingSubtitleTrack = -1;
    bool holdPausedAfterRecovery = false;
    SessionResumePosition position;

    void clear() {
        if (source) {
            g_source_destroy(source);
            g_source_unref(source);
            source = nullptr;
        }
        recovery.reset();
        recording.reset();
        audioTrack = -1;
        pendingAudioId = pendingSubtitleId = 0;
        pendingAudioTrack = pendingSubtitleTrack = -1;
        holdPausedAfterRecovery = false;
        position.clear();
        target = revision = 0;
        dispatchedRevision = -1;
    }
};

struct PipelineContext {
    PipelineContext(Session* owner, jlong sourceGeneration, gint decodeMode, bool isNetwork, jint bufferTargetMs)
        : session(owner), generation(sourceGeneration), mode(decodeMode), network(isNetwork),
          networkBufferTargetMs(bufferTargetMs) {
        g_weak_ref_init(&cacheDownload, nullptr);
    }
    ~PipelineContext() { g_weak_ref_clear(&cacheDownload); }
    Session* session;
    const jlong generation;
    const gint mode;
    const bool network;
    const jint networkBufferTargetMs;
    bool formalCache = false;
    PlaybackBufferedTimeline* bufferTimeline = nullptr;
    std::shared_ptr<SessionTextIndexCapture> subtitleIndex;
    std::unique_ptr<SessionTextOrigin> subtitleOrigin;
    std::shared_ptr<SessionCacheCoordinator> cache;
    GWeakRef cacheDownload;
    std::shared_ptr<std::atomic<bool>> cacheRefillPending = std::make_shared<std::atomic<bool>>(false);
    std::string cacheDirectory;
    std::shared_ptr<SessionMediaIndex> mediaIndex;
    std::shared_ptr<SessionCoverageSignal> coverageSignal;
    std::string mediaRanges;
#ifdef PLAYBACK_DIAGNOSTICS
    std::shared_ptr<SessionMediaIndex> testMediaIndex;
    std::shared_ptr<SessionTextIndexCapture> testTextIndex;
    bool testTextIndexReported = false;
    std::unique_ptr<SessionTextOrigin> testTextOrigin;
    bool testTextOriginReported = false;
    std::shared_ptr<SessionCoverageSignal> testCoverageSignal;
    bool testMediaIndexReported = false;
    bool testProjectionHeldReported = false;
    std::string testMediaRanges;
#endif
};

struct Session {
    jobject callback = nullptr;
    jmethodID eventMethod = nullptr;
    jmethodID captureMethod = nullptr;
    GMainContext* context = nullptr;
    GMainLoop* loop = nullptr;
    GSource* busSource = nullptr;
    GSource* timerSource = nullptr;
    GSource* coverageSource = nullptr;
    GSource* coverageRetrySource = nullptr;
    unsigned coverageRetries = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    bool testCoverageRetryHeld = false;
#endif
    GstElement* pipeline = nullptr;
    GstElement* videoSink = nullptr;
    GstElement* audioSink = nullptr;
    GstElement* frameFilter = nullptr;
    PlaybackDiagnostics diagnostics;
    PlaybackSegmentLoop interval;
    PlaybackFrameStep step;
    GSource* stepSource = nullptr;
    PlaybackVideoScrub scrub;
    GSource* scrubSource = nullptr;
    gint64 lastLoopReportUs = 0;
    std::unique_ptr<PipelineContext> hooks;
    // One fetch worker per player; source-specific coordination is replaced on load.
    std::unique_ptr<SessionTextFetchWorker> textFetch;
    std::unique_ptr<SessionSubtitleRecovery> subtitleRecovery;
    SessionSubtitlePositions subtitleSeekPosition;
    bool subtitleRecoveryActive = false, subtitleAwaitFrame = false, subtitleSurfacePending = false;
    int subtitleNoticeStatus = -1, subtitleNoticeTrack = -1;
    gint64 subtitleNoticeEpoch = -1, subtitleNoticeSelection = -1;
    CacheFallbackState cacheFallback;
    SessionAudioEvidence audioEvidence;
    SessionResumePosition initialCachePosition;
#ifdef PLAYBACK_DIAGNOSTICS
    bool testRecordingHeldGateReported = false;
    bool testCachePendingSubtitleRetried = false;
    bool testCachePendingAudioRetried = false;
    bool testCacheRecoveryHold = false;
    bool testCacheHoldAfterLoopSeek = false;
    gint64 testLastBufferTraceUs = 0;
    gint64 testLastGateTraceUs = 0;
    gint64 testLastQueueTraceUs = 0;
    gint64 testLastBridgeTraceUs = 0;
    gint64 testLastProtectWaitTraceUs = 0;
    gint64 testPrerollUntilUs = 0;
    gint64 testAudioUntilUs = 0;
    GSource* testCoverageSource = nullptr;
    GSource* testDemandSource = nullptr;
    uint64_t testDemandToken = 0;
    uint64_t testCandidateToken = 0;
    std::shared_ptr<SessionCacheDemandTicket> testDemandTicket;
    gint64 testDemandPositionNs = 0;
    gint64 testDemandReplacementNs = 0;
    bool testDemandQueued = false;
    bool testDemandPrepareFirst = false;
    bool testCandidateReadyReported = false;
    bool testDemandAbort = false, testDemandAttempted = false, testDemandAwaitFrame = false;
    bool testDemandForGate = false;
    gint64 testGateDemandUntilNs = 0;
    bool testDemandReplace = false;
    SessionCacheCoordinator::Failure testDemandFallbackReason = SessionCacheCoordinator::Failure::None;
    bool testDemandHoldInjected = false, testDemandHoldReported = false;
    // Isolated selected-track diagnostic. Dragging cancels it until the final
    // preroll is confirmed; direct seeks and other timeline operations still
    // disable it and are not covered by this experiment.
    // Reused across source changes; stop only cancels, release joins the worker.
    std::unique_ptr<SessionSubtitleRecovery> testTextRecovery;
    bool testTextActive = false;
    bool testTextRestoreEnabled = false, testTextRecoveryStarted = false;
    bool testTextStatusArmed = false;
    int testTextStatus = -1;
    SessionResumePosition testTextSeekPosition;
    bool testTextAwaitSeekFrame = false;
    bool testTextSurfaceSeekPending = false;
    bool testTextSurfaceTrackPending = false;
#endif
    std::unique_ptr<PlaybackBufferedTimeline> bufferTimeline;
    gint64 bufferEpoch = 0, lastBufferStart = G_MININT64, lastBufferEnd = G_MININT64;
    gint64 knownDurationMs = -1;
    ANativeWindow* window = nullptr;
    gint sourceFd = -1;
#ifdef PLAYBACK_SMB_ENABLED
    std::string smbUri;
#endif
    jlong generation = 0;
    bool wantsPlay = false;
    bool live = false;
    bool prepared = false;
    bool missingVideo = false; // decodebin reported a video stream with no usable decoder.
    bool pendingStartSeek = false;
    // A full Surface graph rebuild settles on the restored frame. Keep this
    // intent beyond the asynchronous seek so a late cache rejection cannot
    // resume playback before the caller explicitly presses PLAY.
    bool surfaceRebindPaused = false;
    bool surfaceExposePending = false;
    unsigned surfaceExposeAttempts = 0;
    bool seekable = false;
    gint64 startPositionMs = 0;
    gint buffering = 100;
    bool cacheBufferingSource = false;
    bool cacheGateActive = false;
    double rate = 1;
    double pendingRate = 1;
    bool hasPendingRate = false;
    GSource* pendingRateSource = nullptr;
    double volume = 1;
    bool muted = false;
    guint64 droppedFrames = 0;
    std::string decoderReport;
    std::string mediaInfoReport;
    std::string audioTracksReport;
    int selectedAudio = -1;
    PlaybackAudioSelection audioSelection;
    GSource* audioSelectionSource = nullptr;
    PlaybackSubtitles subtitles;
    GSource* subtitleSource = nullptr;
    std::string subtitleTracksReport;
    std::string subtitleCueReport;
    gint64 subtitleStart = -1, subtitleEnd = -1;
    // Internal wire identity. Captions are scoped to the accepted timeline
    // command and subtitle selection, in addition to the source generation.
    gint64 subtitleSelectionVersion = 0;
    gint64 subtitleReportedEpoch = -1, subtitleReportedSelection = -1;
    std::mutex mailboxMutex;
    std::deque<std::unique_ptr<Command>> mailbox;
    bool scheduled = false;
    bool closing = false;
    std::shared_ptr<PlaybackCaptureRequest> capture; // mailboxMutex protects admission/cancellation.
    std::mutex recordingMutex;
    std::shared_ptr<PlaybackOutputRecording> recording;
};

gboolean record_draw(GstElement* sink, GstGLContext* context, GstSample* sample, gpointer data) {
    auto* s = static_cast<Session*>(data);
    std::shared_ptr<PlaybackOutputRecording> recording;
    { std::lock_guard<std::mutex> lock(s->recordingMutex); recording = s->recording; }
    if (recording) try { recording->video(sink, context, sample); }
        catch (const std::exception&) { recording->abort("recording GPU sample allocation failed"); }
    return FALSE; // glimagesink continues its unchanged display draw.
}

void stop_recording(Session* s, bool cancel) {
    std::shared_ptr<PlaybackOutputRecording> recording;
    { std::lock_guard<std::mutex> lock(s->recordingMutex); recording = std::move(s->recording); }
    if (!recording) return;
    if (!cancel) recording->beginStop();
#ifdef PLAYBACK_DIAGNOSTICS
    const gint64 testDetachStart = g_getenv("PLAYBACK_TEST_RECORDING_STOP_TRACE") ? g_get_monotonic_time() * 1000 : 0;
    // Deterministic test of a slow detach, without changing the audio device.
    if (!cancel && g_getenv("PLAYBACK_TEST_RECORDING_DETACH_DELAY")) g_usleep(500000);
#endif
    playback_aaudio_record(s->audioSink, {});
#ifdef PLAYBACK_DIAGNOSTICS
    if (testDetachStart) __android_log_print(ANDROID_LOG_INFO, "PlaybackRecord",
        "event=test_audio_detach start_ns=%lld end_ns=%lld", static_cast<long long>(testDetachStart),
        static_cast<long long>(g_get_monotonic_time() * 1000));
#endif
    recording->stop(cancel);
}

void capture_frame(Session* s, const std::shared_ptr<PlaybackCaptureRequest>& request) {
    if (!request || request->cancelled) return;
    PlaybackCapturedFrame result;
    result.detail = "NO_FRAME";
    if (request->generation == s->generation && s->prepared && !s->scrub.active() &&
        s->step.status != PlaybackFrameStep::STEPPING)
        result = playback_capture_frame(s->videoSink, *request);
    {
        // Main can finish the continuation and enqueue the next capture before the JNI
        // notification returns. Release admission before publishing completion; this local
        // shared_ptr still owns the finished request throughout pixel delivery.
        std::lock_guard<std::mutex> lock(s->mailboxMutex);
        if (s->capture == request) s->capture.reset();
    }
    if (!request->cancelled) {
        Env scope;
        if (scope.env) {
            auto* env = scope.env;
            jbyteArray bytes = nullptr;
            if (!result.rgba.empty()) {
                bytes = env->NewByteArray(static_cast<jsize>(result.rgba.size()));
                if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(result.rgba.size()),
                    reinterpret_cast<const jbyte*>(result.rgba.data()));
                if (!bytes || env->ExceptionCheck()) {
                    env->ExceptionClear(); result.detail = "ALLOCATION_FAILED";
                    if (bytes) { env->DeleteLocalRef(bytes); bytes = nullptr; }
                }
            }
            jstring detail = env->NewStringUTF(result.detail.c_str());
            if (detail) env->CallVoidMethod(s->callback, s->captureMethod, request->generation, request->id,
                result.positionNs, result.width, result.height, detail, bytes);
            if (bytes) env->DeleteLocalRef(bytes);
            if (detail) env->DeleteLocalRef(detail);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
}

void emit(Session* s, jlong generation, Event event, jlong a=0, jlong b=0, const char* text="") {
    Env scope;
    if (!scope.env) return;
    jstring detail = scope.env->NewStringUTF(text);
    if (detail) {
        scope.env->CallVoidMethod(s->callback, s->eventMethod, generation, static_cast<jint>(event), a, b, detail);
        scope.env->DeleteLocalRef(detail);
    }
    // Java callbacks only enqueue onto the host handler. Do not continue with a pending JNI exception.
    if (scope.env->ExceptionCheck()) scope.env->ExceptionClear();
}

void phase(Session* s, Phase value) { emit(s, s->generation, PHASE, value); }
void clear_scrub(Session* s);
void start_scrub_poll(Session* s);
void start_audio_selection_poll(Session* s);
void stop_cache_recovery(Session* s) {
    s->cacheFallback.clear();
#ifdef PLAYBACK_DIAGNOSTICS
    s->testRecordingHeldGateReported = false;
    s->testCacheRecoveryHold = false;
    s->testCacheHoldAfterLoopSeek = false;
    s->testPrerollUntilUs = 0;
    s->testAudioUntilUs = 0;
#endif
}
bool start_cache_recovery(Session* s, GstObject* origin, const GError* error);

void report_subtitle_cue(Session* s, const std::string& cue, gint64 start, gint64 end,
    gint64 framePosition, bool force = false) {
    const bool contentChanged = cue != s->subtitleCueReport || start != s->subtitleStart || end != s->subtitleEnd;
    const bool changed = contentChanged || s->subtitleReportedEpoch != s->bufferEpoch ||
        s->subtitleReportedSelection != s->subtitleSelectionVersion;
    if (!changed && !force) return;
#if defined(PLAYBACK_DIAGNOSTICS)
    if (contentChanged) __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitles",
        "event=cue generation=%" G_GINT64_FORMAT " track=%d visible=%d frame_ns=%" G_GINT64_FORMAT
        " start_ns=%" G_GINT64_FORMAT " end_ns=%" G_GINT64_FORMAT
        " previous_start_ns=%" G_GINT64_FORMAT " previous_end_ns=%" G_GINT64_FORMAT,
        s->generation, s->subtitles.selected, !cue.empty(), framePosition, start, end,
        s->subtitleStart, s->subtitleEnd);
#endif
    s->subtitleCueReport = cue; s->subtitleStart = start; s->subtitleEnd = end;
    s->subtitleReportedEpoch = s->bufferEpoch;
    s->subtitleReportedSelection = s->subtitleSelectionVersion;
    const auto wire = std::to_string(s->bufferEpoch) + "\t" + std::to_string(s->subtitleSelectionVersion) + "\t" + cue;
    emit(s, s->generation, SUBTITLE_CUE, start, end, wire.c_str());
}

void cancel_subtitle_recovery(Session* s) {
    if (s->subtitleRecovery) s->subtitleRecovery->cancel();
    s->subtitleSeekPosition.clear();
    s->subtitleRecoveryActive = s->subtitleAwaitFrame = s->subtitleSurfacePending = false;
    s->subtitleNoticeStatus = s->subtitleNoticeTrack = -1;
    s->subtitleNoticeEpoch = s->subtitleNoticeSelection = -1;
}

void report_subtitle_notice(Session* s, int status, gint64 frame) {
    const int track = s->subtitles.selected;
    if (track < 0 || track >= PlaybackSubtitles::EXTERNAL_TRACK ||
        (status == 1 && frame < 0)) return;
    if (s->subtitleNoticeStatus == status && s->subtitleNoticeTrack == track &&
        s->subtitleNoticeEpoch == s->bufferEpoch && s->subtitleNoticeSelection == s->subtitleSelectionVersion) return;
    s->subtitleNoticeStatus = status;
    s->subtitleNoticeTrack = track;
    s->subtitleNoticeEpoch = s->bufferEpoch;
    s->subtitleNoticeSelection = s->subtitleSelectionVersion;
    const auto identity = std::to_string(s->bufferEpoch) + "\t" +
        std::to_string(s->subtitleSelectionVersion) + "\t" + std::to_string(track);
    emit(s, s->generation, SUBTITLE_NOTICE, status, frame, identity.c_str());
}

void clear_loop(Session* s) {
    s->interval.clear();
    emit(s, s->generation, LOOP_CHANGED, -1, -1);
}

void clear_step(Session* s) {
    if (s->stepSource) {
        g_source_destroy(s->stepSource);
        g_source_unref(s->stepSource);
        s->stepSource = nullptr;
    }
    s->step.clear();
    emit(s, s->generation, STEP_CHANGED, PlaybackFrameStep::IDLE, -1);
}

void clear_audio_selection(Session* s) {
    if (s->audioSelectionSource) {
        g_source_destroy(s->audioSelectionSource);
        g_source_unref(s->audioSelectionSource);
        s->audioSelectionSource = nullptr;
    }
    s->audioSelection.clear();
}

void clear_pending_rate(Session* s) {
    s->hasPendingRate = false;
    if (s->pendingRateSource) {
        g_source_destroy(s->pendingRateSource);
        g_source_unref(s->pendingRateSource);
        s->pendingRateSource = nullptr;
    }
}

// Coverage callbacks run on the control context; the index stays alive through
// the old demuxer's probe closures until the pipeline has stopped.
void clear_session_coverage(Session* s) {
    s->cacheGateActive = false;
    s->cacheBufferingSource = false;
    if (s->coverageRetrySource) {
#ifdef PLAYBACK_DIAGNOSTICS
        if (s->testCoverageRetryHeld) std::fprintf(stderr, "CACHE_RETRY_TEST_CANCELLED\n");
#endif
        g_source_destroy(s->coverageRetrySource);
        g_source_unref(s->coverageRetrySource);
        s->coverageRetrySource = nullptr;
    }
    s->coverageRetries = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    s->testCoverageRetryHeld = false;
    if (s->testDemandSource) {
        g_source_destroy(s->testDemandSource);
        g_source_unref(s->testDemandSource);
        s->testDemandSource = nullptr;
    }
    if (s->testDemandTicket) {
        const auto result = s->testDemandTicket->cancel();
        if (result == SessionCacheDemandTicket::CancelResult::WakeFailed)
            __android_log_print(ANDROID_LOG_ERROR, "PlaybackCacheTest", "event=test_demand_cancel_wake_failed");
    }
    if (s->testCandidateToken && s->hooks && s->hooks->mediaIndex)
        s->hooks->mediaIndex->cancelCandidate(s->testCandidateToken);
    s->testDemandTicket.reset();
    s->testDemandToken = 0;
    s->testCandidateToken = 0;
    s->testDemandPositionNs = 0;
    s->testDemandReplacementNs = 0;
    s->testDemandQueued = s->testDemandAbort = s->testDemandAttempted = s->testDemandAwaitFrame = false;
    s->testDemandPrepareFirst = false;
    s->testCandidateReadyReported = false;
    s->testDemandForGate = false;
    s->testGateDemandUntilNs = 0;
    s->testDemandReplace = false;
    s->testDemandFallbackReason = SessionCacheCoordinator::Failure::None;
    s->testDemandHoldInjected = s->testDemandHoldReported = false;
#endif
    if (s->coverageSource) {
        g_source_destroy(s->coverageSource);
        g_source_unref(s->coverageSource);
        s->coverageSource = nullptr;
    }
    if (s->hooks && !s->hooks->mediaRanges.empty()) {
        s->hooks->mediaRanges.clear();
        emit(s, s->generation, SESSION_CACHE_RANGES);
    }
}

void clear_pipeline(Session* s) {
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=clear_begin");
#endif
    clear_pending_rate(s);
    clear_session_coverage(s);
    cancel_subtitle_recovery(s);
    s->subtitleRecovery.reset();
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=subtitle_cancelled");
    // Isolated verifier only: prove timeout diagnostics capture a blocked
    // control thread. Do not alter the production release deadline.
    if (s->pipeline && g_strcmp0(g_getenv("PLAYBACK_TEST_RELEASE_TRACE_HOLD"), "1") == 0) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=test_hold_begin");
        g_usleep(12 * G_USEC_PER_SEC);
    }
#endif
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testCoverageSource) {
        g_source_destroy(s->testCoverageSource);
        g_source_unref(s->testCoverageSource);
        s->testCoverageSource = nullptr;
    }
    if (s->hooks && !s->hooks->testMediaRanges.empty()) {
        s->hooks->testMediaRanges.clear();
        emit(s, s->generation, TEST_MEDIA_RANGES);
    }
#endif
    stop_cache_recovery(s);
#ifdef PLAYBACK_DIAGNOSTICS
    s->testCachePendingSubtitleRetried = false;
    s->testCachePendingAudioRetried = false;
    if (s->testTextRecovery) s->testTextRecovery->cancel();
    s->testTextRecovery.reset();
    s->testTextActive = false;
    s->testTextSeekPosition.clear();
    s->testTextAwaitSeekFrame = false;
    s->testTextSurfaceSeekPending = false;
    s->testTextSurfaceTrackPending = false;
    s->testTextRestoreEnabled = s->testTextRecoveryStarted = false;
    s->testTextStatusArmed = false;
    s->testTextStatus = -1;
#endif
    stop_recording(s, true);
    {
        std::lock_guard<std::mutex> lock(s->mailboxMutex);
        if (s->capture) s->capture->cancelled = true;
    }
    if (s->subtitleSource) {
        g_source_destroy(s->subtitleSource); g_source_unref(s->subtitleSource); s->subtitleSource = nullptr;
    }
    clear_audio_selection(s);
    clear_scrub(s);
    clear_step(s);
    clear_loop(s);
    if (s->busSource) {
        g_source_destroy(s->busSource);
        g_source_unref(s->busSource);
        s->busSource = nullptr;
    }
    if (s->pipeline) {
        s->diagnostics.marker("pipeline_end", -1, s->rate);
        const gint64 started = g_get_monotonic_time();
        // State NULL asks sources/queues/decoders to flush and stop before their objects are unref'd.
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=pipeline_null_begin");
#endif
        const auto result = playback_shutdown_pipeline(s->pipeline);
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=pipeline_null_done result=%d", result);
#endif
        gst_object_unref(s->pipeline);
        s->pipeline = nullptr;
        s->diagnostics.cleanup(started, result);
    }
    s->diagnostics.clear();
    s->audioEvidence.clear();
    s->initialCachePosition.clear();
    s->subtitles.clear();
    s->subtitleTracksReport.clear();
    emit(s, s->generation, SUBTITLE_TRACKS);
    report_subtitle_cue(s, {}, -1, -1, -1, true);
    if (s->videoSink) { gst_object_unref(s->videoSink); s->videoSink = nullptr; }
    if (s->audioSink) { gst_object_unref(s->audioSink); s->audioSink = nullptr; }
    if (s->frameFilter) { gst_object_unref(s->frameFilter); s->frameFilter = nullptr; }
    if (s->hooks && s->hooks->cache) s->hooks->cache->cancel();
    s->hooks.reset();
    s->bufferTimeline.reset();
    if (s->sourceFd >= 0) { ::close(s->sourceFd); s->sourceFd = -1; }
#ifdef PLAYBACK_SMB_ENABLED
    if (!s->smbUri.empty()) { playback_smb_unregister(s->smbUri); s->smbUri.clear(); }
#endif
    s->prepared = false;
    s->missingVideo = false;
    s->seekable = false;
    s->pendingStartSeek = false;
    s->surfaceRebindPaused = false;
    s->surfaceExposePending = false;
    s->surfaceExposeAttempts = 0;
    s->buffering = 100;
    s->knownDurationMs = -1;
    s->lastBufferStart = s->lastBufferEnd = G_MININT64;
    s->rate = 1;
    s->droppedFrames = 0;
    s->decoderReport.clear();
    s->mediaInfoReport.clear();
    s->audioTracksReport.clear();
    s->selectedAudio = -1;
    emit(s, s->generation, AUDIO_TRACKS, -1);
}

void fail(Session* s, Error code, const char* diagnostic) {
    s->wantsPlay = false;
    clear_pipeline(s);
    emit(s, s->generation, ERROR, code, 0, diagnostic);
}

bool missing_video_decoder(GstMessage* message) {
    // Decodebin's documented missing-plugin message contains the unsupported caps.
    // It may still expose audio or another usable video stream, so this is not by
    // itself a terminal error. Do not treat optional text/audio plugins as video.
    if (!gst_message_has_name(message, "missing-plugin")) return false;
    const GstStructure* structure = gst_message_get_structure(message);
    if (g_strcmp0(gst_structure_get_string(structure, "type"), "decoder") != 0) return false;
    const GValue* detail = gst_structure_get_value(structure, "detail");
    if (!detail || !GST_VALUE_HOLDS_CAPS(detail)) return false;
    const GstCaps* caps = gst_value_get_caps(detail);
    return caps && gst_caps_get_size(caps) > 0 &&
        g_str_has_prefix(gst_structure_get_name(gst_caps_get_structure(caps, 0)), "video/");
}

bool fail_if_video_unavailable(Session* s) {
    if (!s->pipeline || !s->missingVideo || s->live) return false;
    gint videos = 0;
    g_object_get(s->pipeline, "n-video", &videos, nullptr);
    if (videos > 0) return false; // An unsupported alternative must not break playable video.
    fail(s, UNSUPPORTED_MEDIA, "video stream has no usable decoder for the selected mode");
    return true;
}

void set_unsigned(GObject* object, const char* name, guint64 value) {
    GParamSpec* property = g_object_class_find_property(G_OBJECT_GET_CLASS(object), name);
    if (!property || !(property->flags & G_PARAM_WRITABLE)) return;
    const GType type = G_PARAM_SPEC_VALUE_TYPE(property);
    if (type == G_TYPE_UINT) g_object_set(object, name, static_cast<guint>(value), nullptr);
    else if (type == G_TYPE_INT) g_object_set(object, name, static_cast<gint>(value), nullptr);
    else if (type == G_TYPE_UINT64) g_object_set(object, name, value, nullptr);
    else if (type == G_TYPE_INT64) g_object_set(object, name, static_cast<gint64>(value), nullptr);
}

bool is_video_decoder(GstElementFactory* factory) {
    const char* klass = gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS);
    return klass && g_strrstr(klass, "Decoder") && g_strrstr(klass, "Video");
}

bool is_hardware(GstElementFactory* factory) {
    const char* klass = gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS);
    // Androidmedia uses MediaCodec hardware/software classification, not merely its factory name.
    return klass && g_strrstr(klass, "Hardware");
}

gint autoplug_select(GstElement*, GstPad*, GstCaps* caps, GstElementFactory* factory, gpointer data) {
    const auto* pc = static_cast<PipelineContext*>(data);
    // Prefer an SDK decoder for the formats tested here when it accepts these
    // caps. Keep this decision scoped to the current pipeline, not global rank.
    const char* name = gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory));
    if (name && g_str_has_prefix(name, "amcauddec-") && caps &&
        !gst_caps_is_any(caps) && gst_caps_get_size(caps) == 1) {
        const GstStructure* input = gst_caps_get_structure(caps, 0);
        int mpegversion = 0;
        const char* preferred = gst_structure_has_name(input, "audio/x-vorbis") ? "vorbisdec" :
            (gst_structure_has_name(input, "audio/mpeg") &&
             gst_structure_get_int(input, "mpegversion", &mpegversion) && mpegversion == 4 ? "avdec_aac" : nullptr);
        GstElementFactory* software = preferred ? gst_element_factory_find(preferred) : nullptr;
        if (software) {
            const bool supports = gst_element_factory_can_sink_any_caps(software, caps);
            gst_object_unref(software);
            if (supports) return 2; // SKIP this MediaCodec candidate
        }
    }
    if (!is_video_decoder(factory)) return 0; // TRY
    const bool hardware = is_hardware(factory);
    return ((pc->mode == 1 && !hardware) || (pc->mode == 2 && hardware)) ? 2 : 0; // SKIP / TRY
}

#ifdef PLAYBACK_DIAGNOSTICS
void test_multiqueue_time_cap(GObject* object, GParamSpec*, gpointer) {
    guint64 current = 0;
    g_object_get(object, "max-size-time", &current, nullptr);
    if (current == 0) {
        g_object_set(object, "max-size-time", MAX_BUFFER_TIME, nullptr);
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                            "event=test_multiqueue_time_cap ns=%llu",
                            static_cast<unsigned long long>(MAX_BUFFER_TIME));
    }
}

#endif

void element_setup(GstElement*, GstElement* element, gpointer data) {
    auto* pc = static_cast<PipelineContext*>(data);
    if (g_signal_lookup("autoplug-select", G_OBJECT_TYPE(element))) {
        g_signal_connect(element, "autoplug-select", G_CALLBACK(autoplug_select), pc);
    }
    GstElementFactory* factory = gst_element_get_factory(element);
    if (!factory) return;
    const char* klass = gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS);
    const char* name = gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory));
    if (g_str_equal(name, "qtdemux") && std::atomic_load(&pc->subtitleIndex)) {
        try {
            // A rebuilt graph has a new stream namespace and must publish a new index.
            auto capture = std::make_shared<SessionTextIndexCapture>(pc->generation);
            std::atomic_store(&pc->subtitleIndex, capture);
            capture->attach(element);
        } catch (...) { /* Subtitle confidence remains unknown. */ }
    }
    if (pc->cache && g_str_equal(name, "downloadbuffer")) {
        const std::string tempTemplate = pc->cacheDirectory + "/.playback-element-XXXXXX";
        g_object_set(element, "temp-template", tempTemplate.c_str(), nullptr);
        if (!playback_session_cache_bind(element, pc->cache)) {
            pc->cache->reject(SessionCacheCoordinator::Failure::Internal);
            GST_ELEMENT_ERROR(element, RESOURCE, WRITE, ("Session cache setup failed."), (nullptr));
        }
        else {
            g_weak_ref_set(&pc->cacheDownload, G_OBJECT(element));
#ifdef PLAYBACK_DIAGNOSTICS
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "generation=%lld event=cache_element_bound",
                static_cast<long long>(pc->generation));
            emit(pc->session, pc->generation, TEST_CACHE_STATE, 3);
#endif
        }
    }
    if (pc->cache && pc->mediaIndex && g_str_equal(name, "qtdemux")) {
        try { pc->mediaIndex->attach(element); }
        catch (const std::exception&) { /* Unknown coverage does not block playback. */ }
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (pc->testMediaIndex && g_str_equal(name, "qtdemux")) {
        try { pc->testMediaIndex->attach(element); }
        catch (const std::exception&) { /* Test will observe missing index. */ }
    }
    if (g_str_equal(name, "qtdemux") && std::atomic_load(&pc->testTextIndex)) {
        try {
            // Recovery creates a new demux/stream-ID namespace. Keep the old
            // capture alive for its callbacks but publish only the new graph.
            const bool enabled = g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INDEX_GATE"), "1") != 0;
            auto capture = std::make_shared<SessionTextIndexCapture>(pc->generation, false, enabled);
            std::atomic_store(&pc->testTextIndex, capture);
            capture->attach(element);
        }
        catch (const std::exception&) { /* Test will observe missing index. */ }
    }
#endif
    if (pc->bufferTimeline && klass && g_strrstr(klass, "Demuxer")) {
        try { pc->bufferTimeline->attach(element); }
        catch (const std::exception&) { pc->bufferTimeline->disable(); }
    }
    if (klass && g_strrstr(klass, "Decoder")) {
        const bool video = is_video_decoder(factory);
        if (video && !is_hardware(factory)) {
            // Bound libav's own workers as well as our command mailbox. This is a conservative
            // initial profile, not a claim that every video is real-time with two workers.
            set_unsigned(G_OBJECT(element), "max-threads", 2);
        }
    }
    if (g_str_equal(name, "queue") || g_str_equal(name, "queue2") || g_str_equal(name, "multiqueue")) {
        if (g_str_equal(name, "multiqueue") && pc->network && !pc->cache) {
            // Ordinary network push demuxers can expose sparse text streams.
            // Let multiqueue recognize them so empty subtitle queues do not
            // grow A/V queues while draining the upstream buffering queue.
            // The session-cache pull graph retains its existing scheduling.
            g_object_set(element, "sync-by-running-time", TRUE, nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_getenv("PLAYBACK_TEST_SPARSE_MULTIQUEUE"))
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_sparse_multiqueue_enabled");
#endif
        }
        set_unsigned(G_OBJECT(element), "max-size-bytes", MAX_BUFFER_BYTES);
        set_unsigned(G_OBJECT(element), "max-size-time", MAX_BUFFER_TIME);
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_str_equal(name, "multiqueue") && pc->cache &&
            g_getenv("PLAYBACK_TEST_MULTIQUEUE_TIME_CAP")) {
            g_signal_connect(element, "notify::max-size-time", G_CALLBACK(test_multiqueue_time_cap), nullptr);
            test_multiqueue_time_cap(G_OBJECT(element), nullptr, nullptr);
        }
#endif
        playback_configure_audio_queue(element);
        if (pc->network && g_str_equal(name, "queue2")) {
            gboolean isBufferingQueue = FALSE;
            g_object_get(element, "use-buffering", &isBufferingQueue, nullptr);
            if (isBufferingQueue) {
                // uridecodebin configures its source queue before adding it to
                // playbin. Other queues, including the audio queue, retain their
                // existing limits and do not control this network threshold.
                set_unsigned(G_OBJECT(element), "max-size-time", NETWORK_PREFETCH_TIME);
                const double watermark = pc->networkBufferTargetMs > 0
                    ? static_cast<double>(pc->networkBufferTargetMs) / (NETWORK_PREFETCH_TIME / GST_MSECOND)
                    : NETWORK_START_WATERMARK;
                g_object_set(element, "high-watermark", watermark, nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
                if (pc->networkBufferTargetMs > 0) {
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
                        "event=network_buffer_target generation=%lld target_ms=%d",
                        static_cast<long long>(pc->generation), pc->networkBufferTargetMs);
                }
#endif
            }
        }
    }
}

void source_setup(GstElement*, GstElement* source, gpointer data) {
    auto* pc = static_cast<PipelineContext*>(data);
    set_unsigned(G_OBJECT(source), "timeout", 15);
    set_unsigned(G_OBJECT(source), "retries", 0);
    GstElementFactory* factory = gst_element_get_factory(source);
    if (factory && g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "souphttpsrc")) {
        // Kotlin admits the initial host against Android's cleartext policy.
        // GIO is not Android's HTTP stack: do not let redirects bypass that check
        // or downgrade HTTPS. Direct links fail explicitly on 3xx; TLS stays strict.
        g_object_set(source, "automatic-redirect", FALSE, "ssl-strict", TRUE, nullptr);
        if (pc && pc->cache) {
            if (!playback_session_http_bind(source, pc->cache)) {
                pc->cache->reject(SessionCacheCoordinator::Failure::Internal);
                GST_ELEMENT_ERROR(source, RESOURCE, WRITE, ("Session cache source setup failed."), (nullptr));
            }
#ifdef PLAYBACK_DIAGNOSTICS
            else {
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "generation=%lld event=cache_source_bound",
                    static_cast<long long>(pc->generation));
                emit(pc->session, pc->generation, TEST_CACHE_STATE, 2);
            }
#endif
        }
    }
}

void query_media(Session* s) {
    // ASYNC_DONE and DURATION_CHANGED during a flush may report transient unknown
    // values. Retain source facts so another gesture can replace the current seek.
    if (!s->pipeline || s->scrub.active()) return;
    gint64 position = -1, duration = -1;
    gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position);
    gst_element_query_duration(s->pipeline, GST_FORMAT_TIME, &duration);
    s->knownDurationMs = duration < 0 ? -1 : duration / GST_MSECOND;
    emit(s, s->generation, POSITION, position < 0 ? 0 : position / GST_MSECOND,
        duration < 0 ? -1 : duration / GST_MSECOND);
    GstQuery* query = gst_query_new_seeking(GST_FORMAT_TIME);
    gboolean canSeek = FALSE;
    if (gst_element_query(s->pipeline, query)) gst_query_parse_seeking(query, nullptr, &canSeek, nullptr, nullptr);
    gst_query_unref(query);
    s->seekable = canSeek;
    emit(s, s->generation, SEEKABLE, canSeek);
}

void query_decoders(Session* s) {
    if (!s->pipeline || !GST_IS_BIN(s->pipeline)) return;
    GString* summary = g_string_new("");
    GString* report = g_string_new("");
    GstIterator* it = gst_bin_iterate_recurse(GST_BIN(s->pipeline));
    GValue item = G_VALUE_INIT;
    bool done = false;
    guint iterations = 0;
    while (!done && iterations++ < 1024) {
        switch (gst_iterator_next(it, &item)) {
            case GST_ITERATOR_OK: {
                auto* element = GST_ELEMENT(g_value_get_object(&item));
                GstElementFactory* factory = gst_element_get_factory(element);
                const char* klass = factory ? gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS) : nullptr;
                if (klass && g_strrstr(klass, "Decoder")) {
                    GstPad* pad = gst_element_get_static_pad(element, "src");
                    GstCaps* caps = pad ? gst_pad_get_current_caps(pad) : nullptr;
                    // Report decoders with negotiated output, not every attempted factory.
                    if (caps) {
                        g_string_append_printf(summary, "%s\t%d\t%d\n", gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)),
                            is_hardware(factory), is_video_decoder(factory));
                        if (is_video_decoder(factory)) {
                            gchar* description = gst_caps_to_string(caps);
                            g_string_append_printf(report, "decoder=%s hardware=%d caps=%s;",
                                gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)),
                                is_hardware(factory), description);
                            g_free(description);
                        }
                        gst_caps_unref(caps);
                    }
                    if (pad) gst_object_unref(pad);
                }
                g_value_reset(&item);
                break;
            }
            case GST_ITERATOR_RESYNC:
                gst_iterator_resync(it);
                g_string_truncate(summary, 0);
                g_string_truncate(report, 0);
                break;
            default: done = true; break;
        }
    }
    if (G_VALUE_TYPE(&item)) g_value_unset(&item);
    gst_iterator_free(it);
    emit(s, s->generation, DECODER, 0, 0, summary->str);
#ifdef PLAYBACK_DIAGNOSTICS
    if (report->len && s->decoderReport != report->str) {
        s->decoderReport = report->str;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackVideo", "generation=%lld event=decoder_output %s",
            static_cast<long long>(s->generation), report->str);
    }
#endif
    g_string_free(summary, TRUE);
    g_string_free(report, TRUE);
}

bool seek(Session* s, gint64 positionMs, double rate, bool accurate = false,
          guint32 sequence = GST_SEQNUM_INVALID) {
    query_media(s);
    if (!s->seekable || !s->prepared || positionMs < 0 || positionMs > G_MAXINT64 / GST_MSECOND) return false;
    const auto flags = static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH |
        (accurate ? GST_SEEK_FLAG_ACCURATE : GST_SEEK_FLAG_KEY_UNIT));
    // SET/NONE removes a previous segment stop. SeekType NONE would retain stop=B.
    bool accepted;
    if (sequence == GST_SEQNUM_INVALID) {
        accepted = gst_element_seek(s->pipeline, rate, GST_FORMAT_TIME, flags,
            GST_SEEK_TYPE_SET, positionMs * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
    } else {
        GstEvent* event = gst_event_new_seek(rate, GST_FORMAT_TIME, flags,
            GST_SEEK_TYPE_SET, positionMs * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
        gst_event_set_seqnum(event, sequence);
        accepted = gst_element_send_event(s->pipeline, event);
    }
    s->diagnostics.marker(accepted ? "seek_accepted" : "seek_rejected", positionMs, rate);
    return accepted;
}

bool arm_cache_segment(Session* s, gint64 targetMs, SessionResumePosition& position, guint32& sequence);

// Surface replacement saves the current position, returns the graph to READY,
// and then waits for a fresh PAUSED graph before seeking back. ASYNC_DONE can
// be delivered before the state query observes PAUSED, or can be lost during
// a rapid window handoff. Retry from the state/timer path once the graph is
// actually ready so the saved seek cannot remain pending forever.
bool complete_pending_start_seek(Session* s, bool allowDetached, const char* source) {
#ifndef PLAYBACK_DIAGNOSTICS
    (void)source;
#endif
    if (!s || !s->pipeline || !s->pendingStartSeek || (!s->window && !allowDetached)) return false;
    if (!allowDetached) {
        GstState current = GST_STATE_NULL;
        if (gst_element_get_state(s->pipeline, &current, nullptr, 0) == GST_STATE_CHANGE_FAILURE ||
            current < GST_STATE_PAUSED) return false;
    }
    if (fail_if_video_unavailable(s)) return false;
    s->prepared = true;
    query_media(s);
    if (s->window) s->subtitles.restoreGraphTrack(s->pipeline);
    s->pendingStartSeek = false;
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe",
            "event=surface_seek_before source=%s target_ms=%lld prepared=%d seekable=%d",
            source ? source : "retry", static_cast<long long>(s->startPositionMs), s->prepared, s->seekable);
#endif
    guint32 sequence = GST_SEQNUM_INVALID;
    bool subtitleSeekArmed = false;
    if (s->subtitleRecovery && s->subtitleSurfacePending && s->window) {
        const auto next = sequence == GST_SEQNUM_INVALID ? gst_util_seqnum_next() : sequence;
        subtitleSeekArmed = s->subtitleSeekPosition.arm(s->videoSink, s->startPositionMs, next);
        if (subtitleSeekArmed) sequence = next;
    }
    s->subtitleSurfacePending = false;
#ifdef PLAYBACK_DIAGNOSTICS
    bool textSeekArmed = false;
    if (s->testTextSurfaceSeekPending && s->window && s->testTextActive) {
        s->testTextSurfaceTrackPending = true;
        // A missing/unconfirmed track is nonfatal: still verify the new output
        // frame and report its subtitle as unknown.
        const auto next = gst_util_seqnum_next();
        textSeekArmed = s->testTextSeekPosition.arm(s->videoSink, s->startPositionMs, next);
        if (textSeekArmed) sequence = next;
    }
    s->testTextSurfaceSeekPending = false;
#endif
    SessionResumePosition nextCachePosition;
    arm_cache_segment(s, s->startPositionMs, nextCachePosition, sequence);
    if (!seek(s, s->startPositionMs, s->rate, true, sequence)) {
        s->subtitleSeekPosition.clear();
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe",
                "event=surface_seek_rejected target_ms=%lld prepared=%d seekable=%d",
                static_cast<long long>(s->startPositionMs), s->prepared, s->seekable);
        s->testTextSeekPosition.clear();
#endif
        emit(s, s->generation, REJECTED, SEEK_UNAVAILABLE, 0, "initial seek unavailable");
    } else {
        s->cacheFallback.position.swap(nextCachePosition);
        s->subtitleAwaitFrame = subtitleSeekArmed;
#ifdef PLAYBACK_DIAGNOSTICS
        s->testTextAwaitSeekFrame = textSeekArmed;
#endif
    }
    return true;
}

bool arm_subtitle_segment(Session* s, gint64 targetMs, SessionResumePosition& position, guint32& sequence) {
    if (!s->subtitleRecovery || !s->window || s->subtitles.selected < 0 ||
        s->subtitles.selected >= PlaybackSubtitles::EXTERNAL_TRACK) return false;
    const auto candidate = gst_util_seqnum_next();
    if (!position.arm(s->videoSink, targetMs, candidate)) return false;
    sequence = candidate;
    return true;
}

bool arm_cache_segment(Session* s, gint64 targetMs, SessionResumePosition& position, guint32& sequence) {
    if (!s->pipeline || !s->hooks || !s->hooks->cache) return false;
    const auto candidate = sequence == GST_SEQNUM_INVALID ? gst_util_seqnum_next() : sequence;
    if (!position.arm(s->videoSink, targetMs, candidate)) return false;
    sequence = candidate;
    return true;
}

bool set_loop(Session* s, Command* command, SessionResumePosition& nextSubtitlePosition, bool& subtitleArmed) {
    if (command->positionMs == -1 && command->endMs == -1) {
        if (!s->interval.active()) { clear_loop(s); return false; }
        gint64 position = -1;
        if (!s->pipeline || !gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position) || position < 0) {
            emit(s, s->generation, REJECTED, LOOP_UNAVAILABLE, 0, "cannot leave interval at current position");
            return false;
        }
        guint32 sequence = GST_SEQNUM_INVALID;
        subtitleArmed = arm_subtitle_segment(s, position / GST_MSECOND, nextSubtitlePosition, sequence);
        SessionResumePosition nextCachePosition;
        arm_cache_segment(s, position / GST_MSECOND, nextCachePosition, sequence);
        if (!seek(s, position / GST_MSECOND, s->rate, true, sequence)) {
            emit(s, s->generation, REJECTED, LOOP_UNAVAILABLE, 0, "cannot leave interval at current position");
            return false;
        }
        s->cacheFallback.position.swap(nextCachePosition);
        clear_loop(s);
        s->diagnostics.marker("loop_cleared", position / GST_MSECOND, s->rate);
        return true;
    }
    query_media(s);
    gint64 duration = -1;
    const bool whole = command->scalar == 1;
    gint64 position = 0;
    if (whole && s->pipeline) gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position);
    if (!s->pipeline || !s->prepared || s->live || !s->seekable ||
        !gst_element_query_duration(s->pipeline, GST_FORMAT_TIME, &duration) || duration < 0 ||
        (!whole && command->endMs > duration / GST_MSECOND)) {
        emit(s, s->generation, REJECTED, LOOP_UNAVAILABLE, 0, "interval unavailable; require prepared seekable source and valid duration");
        return false;
    }
    const gint64 initial = whole ? MIN(MAX(gint64{0}, position / GST_MSECOND), duration / GST_MSECOND - 1) : -1;
    guint32 sequence = GST_SEQNUM_INVALID;
    subtitleArmed = arm_subtitle_segment(s, whole ? initial : command->positionMs, nextSubtitlePosition, sequence);
    SessionResumePosition nextCachePosition;
    arm_cache_segment(s, whole ? initial : command->positionMs, nextCachePosition, sequence);
    if (!s->interval.configure(s->pipeline, whole ? 0 : command->positionMs,
            whole ? duration / GST_MSECOND : command->endMs, s->rate, whole, initial, true, sequence)) {
        emit(s, s->generation, REJECTED, LOOP_UNAVAILABLE, 0, "interval unavailable; require prepared seekable source and valid duration");
        return false;
    }
    s->cacheFallback.position.swap(nextCachePosition);
    s->pendingStartSeek = false;
    s->lastLoopReportUs = g_get_monotonic_time();
    emit(s, s->generation, LOOP_CHANGED, s->interval.startMs, s->interval.endMs, whole ? "video" : "interval");
    s->diagnostics.marker("loop_enabled", s->interval.startMs, s->rate);
    return true;
}

// Called only on the session context, before teardown drops the bus and source ancestry.
// Synchronous state failures and asynchronous bus errors share one terminal path.
void pipeline_error(Session* s, GstMessage* message) {
    GError* error = nullptr;
    gchar* debug = nullptr;
    gst_message_parse_error(message, &error, &debug);
    // One safe record per terminal pipeline error, including release builds. Element
    // type/factory and GError domain/code do not contain source paths or URLs.
    GstObject* origin = GST_MESSAGE_SRC(message);
    // A different strong validator means bytes from this session cannot be
    // combined. Stop before considering the ordinary-cache fallback: doing a
    // silent reload here could switch media versions under the user.
    if (s->hooks && s->hooks->cache &&
        s->hooks->cache->failure() == SessionCacheCoordinator::Failure::ChangedOrigin) {
        __android_log_print(ANDROID_LOG_ERROR, "PlaybackError", "generation=%lld reason=source_changed",
            static_cast<long long>(s->generation));
        g_clear_error(&error);
        g_free(debug);
        fail(s, SOURCE_CHANGED, SOURCE_CHANGED_DETAIL);
        return;
    }
    try {
        if (start_cache_recovery(s, origin, error)) {
            g_clear_error(&error);
            g_free(debug);
            return;
        }
    } catch (const std::exception&) { /* Preserve the ordinary terminal error path. */ }
    GstElementFactory* factory = origin && GST_IS_ELEMENT(origin)
        ? gst_element_get_factory(GST_ELEMENT(origin)) : nullptr;
    __android_log_print(ANDROID_LOG_ERROR, "PlaybackError",
        "generation=%lld scrub_operation=%lld scrub_target_ms=%lld source_type=%s factory=%s domain=%s code=%d",
        static_cast<long long>(s->generation),
        static_cast<long long>(s->scrub.active() ? s->scrub.id : 0),
        static_cast<long long>(s->scrub.active() ? s->scrub.targetMs : -1),
        origin ? G_OBJECT_TYPE_NAME(origin) : "unknown",
        factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : "unknown",
        error ? g_quark_to_string(error->domain) : "unknown", error ? error->code : 0);
#ifdef PLAYBACK_DIAGNOSTICS
    // Raw details are opt-in only in isolated synthetic-media test processes.
    if (g_strcmp0(g_getenv("PLAYBACK_TEST_ERROR_DETAILS"), "1") == 0) {
        __android_log_print(ANDROID_LOG_ERROR, "PlaybackError", "test_detail=%.1000s debug=%.2000s",
            error && error->message ? error->message : "", debug ? debug : "");
    }
#endif
    g_free(debug);
    Error code = PIPELINE_FAILED;
    const GstStructure* details = nullptr;
    guint httpStatus = 0;
    gst_message_parse_error_details(message, &details);
    const bool hasHttpStatus = details && gst_structure_get_uint(details, "http-status-code", &httpStatus);
    const bool httpNotFound = error && error->domain == GST_RESOURCE_ERROR && hasHttpStatus && httpStatus == 404;
    const bool unsupportedHttpSeek = error && error->domain == GST_RESOURCE_ERROR &&
        error->code == GST_RESOURCE_ERROR_SEEK && factory &&
        g_strcmp0(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "souphttpsrc") == 0 &&
        hasHttpStatus && httpStatus == 200;
    if (error && error->domain == GST_RESOURCE_ERROR) {
        GstObject* source = GST_MESSAGE_SRC(message);
        const bool output = source && (
            GST_IS_GL_BASE_FILTER(source) ||
            (s->audioSink && (source == GST_OBJECT(s->audioSink) ||
                gst_object_has_as_ancestor(source, GST_OBJECT(s->audioSink)))) ||
            (s->videoSink && (source == GST_OBJECT(s->videoSink) ||
                gst_object_has_as_ancestor(source, GST_OBJECT(s->videoSink)))));
        code = unsupportedHttpSeek ? SOURCE_SEEK_UNSUPPORTED : output ? OUTPUT_FAILED : SOURCE_IO;
    }
    else if (error && error->domain == GST_STREAM_ERROR) {
        code = error->code == GST_STREAM_ERROR_CODEC_NOT_FOUND || error->code == GST_STREAM_ERROR_TYPE_NOT_FOUND ||
            error->code == GST_STREAM_ERROR_WRONG_TYPE
            ? UNSUPPORTED_MEDIA : DECODE_FAILED;
    }
    else if (error && error->domain == GST_LIBRARY_ERROR && factory &&
             gst_element_factory_list_is_type(factory, GST_ELEMENT_FACTORY_TYPE_DECODER)) {
        // Decoder implementations can report codec failures in the library
        // domain; preserve other library and resource error categories.
        code = DECODE_FAILED;
    }
    // Error messages may contain private paths/URLs. Only emit domain/code, not raw debug.
    gchar* diagnostic = httpNotFound ? g_strdup("http_404") : unsupportedHttpSeek ? g_strdup("http_range_not_supported") :
        g_strdup_printf("gstreamer:%s:%d", error ? g_quark_to_string(error->domain) : "unknown", error ? error->code : 0);
    fail(s, code, diagnostic);
    g_free(diagnostic);
    if (error) g_error_free(error);
}

struct CacheRefillRequest {
    std::shared_ptr<SessionCacheCoordinator> cache;
    std::shared_ptr<std::atomic<bool>> pending;
};

void request_cache_refill(PipelineContext* hooks) {
    if (!hooks || !hooks->cache || hooks->cacheRefillPending->exchange(true)) return;
    auto* element = static_cast<GstElement*>(g_weak_ref_get(&hooks->cacheDownload));
    if (!element) {
        hooks->cacheRefillPending->store(false);
        return;
    }
    auto* request = new (std::nothrow) CacheRefillRequest{hooks->cache, hooks->cacheRefillPending};
    if (!request) {
        hooks->cacheRefillPending->store(false);
        gst_object_unref(element);
        return;
    }
    // A byte seek can wait for upstream I/O; never perform it on the session
    // control thread. The element and ticket survive graph teardown safely.
    gst_element_call_async(element, [](GstElement* target, gpointer data) {
        auto* current = static_cast<CacheRefillRequest*>(data);
        if (current->cache->isAttached()) playback_session_download_refill(target);
    }, request, [](gpointer data) {
        auto* current = static_cast<CacheRefillRequest*>(data);
        current->pending->store(false);
        delete current;
    });
    gst_object_unref(element);
}

#ifdef PLAYBACK_DIAGNOSTICS
// Read the existing multiqueue pad counters only for an explicitly enabled
// diagnostic run. These counters alone are not evidence of decodable output.
void trace_cache_multiqueue_levels(Session* s) {
    if (!s->pipeline || !GST_IS_BIN(s->pipeline)) return;
    GstIterator* elements = gst_bin_iterate_recurse(GST_BIN(s->pipeline));
    GValue item = G_VALUE_INIT;
    while (gst_iterator_next(elements, &item) == GST_ITERATOR_OK) {
        auto* element = GST_ELEMENT(g_value_get_object(&item));
        GstElementFactory* factory = gst_element_get_factory(element);
        if (factory && g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "multiqueue")) {
            guint maxBuffers = 0, maxBytes = 0;
            guint64 maxTime = 0;
            gboolean syncByTime = FALSE;
            g_object_get(element, "max-size-buffers", &maxBuffers, "max-size-bytes", &maxBytes,
                         "max-size-time", &maxTime, "sync-by-running-time", &syncByTime, nullptr);
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=test_multiqueue_limits buffers=%u bytes=%u time_ns=%llu sync=%d",
                maxBuffers, maxBytes, static_cast<unsigned long long>(maxTime), syncByTime);
            GstIterator* pads = gst_element_iterate_sink_pads(element);
            GValue padItem = G_VALUE_INIT;
            while (gst_iterator_next(pads, &padItem) == GST_ITERATOR_OK) {
                auto* pad = GST_PAD(g_value_get_object(&padItem));
                guint buffers = 0, bytes = 0;
                guint64 time = 0;
                g_object_get(pad, "current-level-buffers", &buffers, "current-level-bytes", &bytes,
                             "current-level-time", &time, nullptr);
                GstCaps* caps = gst_pad_get_current_caps(pad);
                gchar* capsText = caps ? gst_caps_to_string(caps) : nullptr;
                const char* sinkName = GST_PAD_NAME(pad);
                gchar* srcName = g_str_has_prefix(sinkName, "sink_")
                    ? g_strconcat("src_", sinkName + 5, nullptr) : nullptr;
                GstPad* src = srcName ? gst_element_get_static_pad(element, srcName) : nullptr;
                GstEvent* sinkSegment = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
                GstEvent* srcSegment = src ? gst_pad_get_sticky_event(src, GST_EVENT_SEGMENT, 0) : nullptr;
                gchar* sinkStream = gst_pad_get_stream_id(pad);
                gchar* srcStream = src ? gst_pad_get_stream_id(src) : nullptr;
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_multiqueue_level pad=%s buffers=%u bytes=%u time_ns=%llu caps=%s",
                    GST_PAD_NAME(pad), buffers, bytes, static_cast<unsigned long long>(time),
                    capsText ? capsText : "unknown");
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_multiqueue_identity pad=%s linked=%d sink_seq=%u src_seq=%u sink_stream=%s src_stream=%s",
                    sinkName, src && gst_pad_is_linked(src), sinkSegment ? gst_event_get_seqnum(sinkSegment) : 0,
                    srcSegment ? gst_event_get_seqnum(srcSegment) : 0,
                    sinkStream ? sinkStream : "unknown", srcStream ? srcStream : "unknown");
                g_free(srcName);
                g_free(sinkStream);
                g_free(srcStream);
                if (sinkSegment) gst_event_unref(sinkSegment);
                if (srcSegment) gst_event_unref(srcSegment);
                if (src) gst_object_unref(src);
                g_free(capsText);
                if (caps) gst_caps_unref(caps);
                g_value_reset(&padItem);
            }
            if (G_IS_VALUE(&padItem)) g_value_unset(&padItem);
            gst_iterator_free(pads);
        }
        g_value_reset(&item);
    }
    if (G_IS_VALUE(&item)) g_value_unset(&item);
    gst_iterator_free(elements);
}

// Diagnostic hypothesis only. Even these observations are not an atomic
// lease over queued data or proof that encoded samples will decode.
bool test_cache_multiqueue_runway(Session* s) {
    auto rejected = [s](const char* why) {
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
            g_get_monotonic_time() - s->testLastBridgeTraceUs >= G_USEC_PER_SEC) {
            s->testLastBridgeTraceUs = g_get_monotonic_time();
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_bridge_rejected reason=%s", why);
        }
        return false;
    };
    if (!s->pipeline || !GST_IS_BIN(s->pipeline) || std::abs(s->rate - 1.0) > 0.001 ||
        !s->bufferTimeline || !s->hooks || !s->hooks->mediaIndex || !s->hooks->cache ||
        s->audioSelection.active()) return rejected("context");
    const auto frame = PlaybackFrameStep::displayedPosition(s->videoSink);
    const guint32 expected = s->scrub.status == PlaybackVideoScrub::COMPLETE
        ? s->scrub.completedSequence() : s->cacheFallback.position.sequence();
    if (!GST_CLOCK_TIME_IS_VALID(frame) || frame > G_MAXINT64 || expected == GST_SEQNUM_INVALID) return rejected("frame_or_sequence");
    PlaybackBufferedTimeline::Range forward;
    if (!s->bufferTimeline->range(static_cast<gint64>(frame), forward) || forward.sequence != expected ||
        forward.startNs != static_cast<gint64>(frame) || forward.endNs - forward.startNs < 2 * GST_SECOND)
        return rejected("demux_range");
    SessionMediaIndex::Projection projection;
    bool covered = false;
    if (!s->hooks->mediaIndex->projection(projection)) return rejected("projection_unavailable");
    if (!s->hooks->cache->tryCoversSnapshot(projection.bytes, covered)) return rejected("snapshot_busy");
    if (!covered) return rejected("snapshot_evicted");
    bool bridged = false;
    for (const auto& range : projection.continuationPlaybackRanges)
        if (range.startNs <= forward.endNs && range.endNs > forward.endNs) { bridged = true; break; }
    if (!bridged) return rejected("no_cache_bridge");
    gint selectedVideo = -1, selectedAudio = -1;
    g_object_get(s->pipeline, "current-video", &selectedVideo, "current-audio", &selectedAudio, nullptr);
    if (selectedVideo < 0 || selectedAudio < 0 ||
        !g_signal_lookup("get-video-pad", G_OBJECT_TYPE(s->pipeline)) ||
        !g_signal_lookup("get-audio-pad", G_OBJECT_TYPE(s->pipeline))) return rejected("selected_pads_unavailable");
    GstPad* videoPad = nullptr;
    GstPad* audioPad = nullptr;
    g_signal_emit_by_name(s->pipeline, "get-video-pad", selectedVideo, &videoPad);
    g_signal_emit_by_name(s->pipeline, "get-audio-pad", selectedAudio, &audioPad);
    gchar* videoStream = videoPad ? gst_pad_get_stream_id(videoPad) : nullptr;
    gchar* audioStream = audioPad ? gst_pad_get_stream_id(audioPad) : nullptr;
    if (videoPad) gst_object_unref(videoPad);
    if (audioPad) gst_object_unref(audioPad);
    if (!videoStream || !audioStream) { g_free(videoStream); g_free(audioStream); return rejected("selected_stream_unavailable"); }
    GstIterator* elements = gst_bin_iterate_recurse(GST_BIN(s->pipeline));
    GValue item = G_VALUE_INIT;
    unsigned queues = 0, video = 0, audio = 0, allAudio = 0;
    bool enough = true;
    while (gst_iterator_next(elements, &item) == GST_ITERATOR_OK) {
        auto* element = GST_ELEMENT(g_value_get_object(&item));
        GstElementFactory* factory = gst_element_get_factory(element);
        if (factory && g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "multiqueue")) {
            ++queues;
            GstIterator* pads = gst_element_iterate_sink_pads(element);
            GValue padItem = G_VALUE_INIT;
            while (gst_iterator_next(pads, &padItem) == GST_ITERATOR_OK) {
                auto* pad = GST_PAD(g_value_get_object(&padItem));
                GstCaps* caps = gst_pad_get_current_caps(pad);
                const GstStructure* format = caps && gst_caps_get_size(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
                const char* name = format ? gst_structure_get_name(format) : nullptr;
                if (name && (g_str_has_prefix(name, "video/") || g_str_has_prefix(name, "audio/"))) {
                    const bool isVideo = g_str_has_prefix(name, "video/");
                    if (!isVideo) ++allAudio;
                    gchar* stream = gst_pad_get_stream_id(pad);
                    const bool selected = stream && g_str_equal(stream, isVideo ? videoStream : audioStream);
                    g_free(stream);
                    if (!selected) { if (caps) gst_caps_unref(caps); g_value_reset(&padItem); continue; }
                    guint64 time = 0;
                    guint buffers = 0;
                    g_object_get(pad, "current-level-time", &time, "current-level-buffers", &buffers, nullptr);
                    const char* sinkName = GST_PAD_NAME(pad);
                    gchar* srcName = g_str_has_prefix(sinkName, "sink_") ? g_strconcat("src_", sinkName + 5, nullptr) : nullptr;
                    GstPad* src = srcName ? gst_element_get_static_pad(element, srcName) : nullptr;
                    GstEvent* in = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
                    GstEvent* out = src ? gst_pad_get_sticky_event(src, GST_EVENT_SEGMENT, 0) : nullptr;
                    enough = enough && buffers > 0 && time >= GST_SECOND && src && gst_pad_is_linked(src) &&
                        !GST_PAD_IS_FLUSHING(pad) && !GST_PAD_IS_FLUSHING(src) && in && out &&
                        gst_event_get_seqnum(in) == expected && gst_event_get_seqnum(out) == expected;
                    if (in) gst_event_unref(in);
                    if (out) gst_event_unref(out);
                    if (src) gst_object_unref(src);
                    g_free(srcName);
                    if (isVideo) ++video; else ++audio;
                }
                if (caps) gst_caps_unref(caps);
                g_value_reset(&padItem);
            }
            if (G_IS_VALUE(&padItem)) g_value_unset(&padItem);
            gst_iterator_free(pads);
        }
        g_value_reset(&item);
    }
    if (G_IS_VALUE(&item)) g_value_unset(&item);
    gst_iterator_free(elements);
    g_free(videoStream);
    g_free(audioStream);
    return (queues == 1 && video == 1 && audio == 1 && allAudio == 1 && enough) || rejected("queue_evidence");
}
#endif

#ifdef PLAYBACK_DIAGNOSTICS
gboolean test_poll_indexed_demand(gpointer data) {
    auto* s = static_cast<Session*>(data);
    auto finish = [&]() -> gboolean {
        if (s->testCandidateToken && s->hooks && s->hooks->mediaIndex)
            s->hooks->mediaIndex->cancelCandidate(s->testCandidateToken);
        auto* completed = std::exchange(s->testDemandSource, nullptr);
        if (completed) g_source_unref(completed);
        s->testDemandToken = 0;
        s->testCandidateToken = 0;
        s->testDemandTicket.reset();
        s->testDemandPositionNs = 0;
        s->testDemandReplacementNs = 0;
        s->testDemandQueued = false;
        s->testDemandPrepareFirst = false;
        s->testCandidateReadyReported = false;
        s->testDemandAbort = false;
        s->testDemandForGate = false;
        s->testDemandReplace = false;
        s->testDemandFallbackReason = SessionCacheCoordinator::Failure::None;
        return G_SOURCE_REMOVE;
    };
    if (!s->hooks || !s->hooks->cache || !s->hooks->mediaIndex) return finish();
    auto& cache = *s->hooks->cache;
    auto ensureGate = [&]() -> SessionCacheCoordinator::DemandResult {
        if (s->testDemandToken) return SessionCacheCoordinator::DemandResult::Ok;
        const auto result = cache.tryBeginDemand(s->testDemandToken, &s->testDemandTicket);
        if (result == SessionCacheCoordinator::DemandResult::Ok)
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_prepared_demand_gate_acquired");
        return result;
    };
    if (s->testDemandHoldInjected && !s->testDemandHoldReported && s->hooks->mediaIndex->candidateHeldForTest()) {
        s->testDemandHoldReported = true;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_demand_worker_held");
        if (s->testDemandForGate && g_getenv("PLAYBACK_TEST_GATE_INVALIDATE_INDEX")) {
            s->hooks->mediaIndex->invalidateForTest();
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_gate_index_invalidated");
        }
    }
    if (s->testDemandReplace && !s->testDemandAbort) {
        uint64_t replacement = 0;
        const auto result = s->testDemandToken ? cache.tryBeginDemand(replacement, &s->testDemandTicket) :
            SessionCacheCoordinator::DemandResult::Ok;
        if (result == SessionCacheCoordinator::DemandResult::Busy) return G_SOURCE_CONTINUE;
        if (result != SessionCacheCoordinator::DemandResult::Ok) {
            s->testDemandAbort = true;
            return G_SOURCE_CONTINUE;
        }
        // The previous gate stays active until its replacement token exists;
        // stale worker completion cannot release the new gate.
        s->testDemandToken = replacement;
        s->testDemandPositionNs = s->testDemandReplacementNs;
        s->testDemandReplacementNs = 0;
        s->testDemandQueued = false;
        s->testCandidateReadyReported = false;
        if (s->testCandidateToken)
            s->hooks->mediaIndex->cancelCandidate(s->testCandidateToken);
        s->testCandidateToken = 0;
        s->testDemandReplace = false;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_indexed_demand_replaced");
    }
    if (s->testDemandFallbackReason != SessionCacheCoordinator::Failure::None && !s->testDemandAbort) {
        const auto gate = ensureGate();
        if (gate == SessionCacheCoordinator::DemandResult::Busy) return G_SOURCE_CONTINUE;
        if (gate != SessionCacheCoordinator::DemandResult::Ok) {
            fail(s, PIPELINE_FAILED, "cache demand fallback gate unavailable");
            return G_SOURCE_REMOVE;
        }
        const auto result = cache.tryFailDemand(s->testDemandToken, s->testDemandFallbackReason);
        if (result == SessionCacheCoordinator::DemandResult::Busy) return G_SOURCE_CONTINUE;
        if (result == SessionCacheCoordinator::DemandResult::WakeFailed) {
            fail(s, PIPELINE_FAILED, "cache demand failure wakeup failed");
            return G_SOURCE_REMOVE;
        }
        if (result != SessionCacheCoordinator::DemandResult::Ok) {
            s->testDemandAbort = true;
            return G_SOURCE_CONTINUE;
        }
        auto* origin = g_weak_ref_get(&s->hooks->cacheDownload);
        const bool started = origin && start_cache_recovery(s, GST_OBJECT(origin), nullptr);
        if (origin) g_object_unref(origin);
        // Recovery clears this source; it owns all remaining state and emits
        // the existing capacity fallback status. Never continue this callback.
        if (!started) fail(s, PIPELINE_FAILED, "demand fallback unavailable");
        return G_SOURCE_REMOVE;
    }
    if (s->testDemandAbort) {
        const auto result = s->testDemandTicket ? s->testDemandTicket->cancel() :
            SessionCacheDemandTicket::CancelResult::Finished;
        if (result == SessionCacheDemandTicket::CancelResult::Committing) return G_SOURCE_CONTINUE;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_indexed_demand_abort result=%d",
                            static_cast<int>(result));
        if (result == SessionCacheDemandTicket::CancelResult::WakeFailed)
            fail(s, PIPELINE_FAILED, "cache demand cancellation wakeup failed");
        s->testDemandAwaitFrame = false;
        return finish();
    }
    if (!s->testDemandQueued) {
        auto queued = SessionMediaIndex::CandidateStatus::Unavailable;
        try { queued = s->hooks->mediaIndex->prepareCandidate(s->testDemandPositionNs, s->testCandidateToken); }
        catch (...) { s->testDemandAbort = true; return G_SOURCE_CONTINUE; }
        if (queued == SessionMediaIndex::CandidateStatus::Busy ||
            (s->testDemandPrepareFirst && queued == SessionMediaIndex::CandidateStatus::NotReady))
            return G_SOURCE_CONTINUE;
        if (queued == SessionMediaIndex::CandidateStatus::Unavailable &&
            (g_getenv("PLAYBACK_TEST_DEMAND_INDEX_FALLBACK") || s->testDemandForGate)) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_demand_index_fallback_requested");
            s->testDemandFallbackReason = SessionCacheCoordinator::Failure::IndexUnavailable;
            return G_SOURCE_CONTINUE;
        }
        if (queued != SessionMediaIndex::CandidateStatus::Pending) {
            s->testDemandAbort = true;
            return G_SOURCE_CONTINUE;
        }
        s->testDemandQueued = true;
    }
    SessionTimelineMap::Candidate candidate;
    auto status = SessionMediaIndex::CandidateStatus::Unavailable;
    try { status = s->hooks->mediaIndex->pollCandidate(s->testCandidateToken, candidate); }
    catch (...) { s->testDemandAbort = true; return G_SOURCE_CONTINUE; }
    if (status == SessionMediaIndex::CandidateStatus::Pending ||
        status == SessionMediaIndex::CandidateStatus::Busy) return G_SOURCE_CONTINUE;
    if (status != SessionMediaIndex::CandidateStatus::Ready) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_indexed_demand_unavailable status=%d",
                            static_cast<int>(status));
        if (status == SessionMediaIndex::CandidateStatus::Unavailable &&
            (g_getenv("PLAYBACK_TEST_DEMAND_INDEX_FALLBACK") || s->testDemandForGate)) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_demand_index_fallback_requested");
            s->testDemandFallbackReason = SessionCacheCoordinator::Failure::IndexUnavailable;
        } else s->testDemandAbort = true;
        return G_SOURCE_CONTINUE;
    }
    if (s->testDemandPrepareFirst && !s->testCandidateReadyReported) {
        s->testCandidateReadyReported = true;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_candidate_prepared_before_gate");
    }
    const auto gate = ensureGate();
    if (gate == SessionCacheCoordinator::DemandResult::Busy) return G_SOURCE_CONTINUE;
    if (gate != SessionCacheCoordinator::DemandResult::Ok) {
        s->testDemandAbort = true;
        return G_SOURCE_CONTINUE;
    }
    std::vector<SessionByteCache::Range> bytes;
    try {
        bytes.reserve(candidate.bytes.size());
        for (const auto& part : candidate.bytes) bytes.push_back({part.start, part.end});
    } catch (...) {
        s->testDemandAbort = true;
        return G_SOURCE_CONTINUE;
    }
    auto result = SessionCacheCoordinator::DemandResult::Unavailable;
    try {
        if (g_getenv("PLAYBACK_TEST_FORCE_DEMAND_CAPACITY"))
            result = SessionCacheCoordinator::DemandResult::TooLarge;
        else result = cache.tryResolveDemand(s->testDemandToken, std::move(bytes), 1);
    }
    catch (...) { s->testDemandAbort = true; return G_SOURCE_CONTINUE; }
    if (result == SessionCacheCoordinator::DemandResult::Busy) return G_SOURCE_CONTINUE;
    if (result == SessionCacheCoordinator::DemandResult::WakeFailed) {
        fail(s, PIPELINE_FAILED, "cache demand resolution wakeup failed");
        return G_SOURCE_REMOVE;
    }
    if (result == SessionCacheCoordinator::DemandResult::TooLarge &&
        (g_getenv("PLAYBACK_TEST_DEMAND_CAPACITY_FALLBACK") ||
         (s->testDemandForGate && g_getenv("PLAYBACK_TEST_GATE_DEMAND")))) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_demand_capacity_fallback_requested injected=%d",
                            g_getenv("PLAYBACK_TEST_FORCE_DEMAND_CAPACITY") != nullptr);
        s->testDemandFallbackReason = SessionCacheCoordinator::Failure::Capacity;
        return G_SOURCE_CONTINUE;
    }
    if (result != SessionCacheCoordinator::DemandResult::Ok) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_indexed_demand_unavailable result=%d",
                            static_cast<int>(result));
        s->testDemandAbort = true;
        return G_SOURCE_CONTINUE;
    }
    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
        "event=test_indexed_demand_ready start_ns=%lld end_ns=%lld",
        static_cast<long long>(candidate.time.startNs), static_cast<long long>(candidate.time.endNs));
    if (s->testDemandForGate) s->testGateDemandUntilNs = candidate.time.endNs;
    return finish();
}

bool test_begin_indexed_demand(Session* s, gint64 positionMs, bool forGate = false) {
    if (!g_getenv("PLAYBACK_TEST_INDEXED_DEMAND") ||
        (s->testDemandAttempted && !g_getenv("PLAYBACK_TEST_PREEXISTING_PROTECTION") &&
         !g_getenv("PLAYBACK_TEST_GATE_DEMAND")) || s->testDemandSource ||
        !s->pipeline || !s->hooks || !s->hooks->cache || !s->hooks->mediaIndex ||
        positionMs < 0 || positionMs > G_MAXINT64 / GST_MSECOND) return false;
    const bool holdForReplacement = !s->testDemandHoldInjected &&
        ((g_getenv("PLAYBACK_TEST_OVERLAPPING_DEMAND") && s->testDemandAttempted) ||
         (forGate && g_getenv("PLAYBACK_TEST_GATE_DEMAND_HOLD")));
    s->testDemandAttempted = true;
    gint selected = -1;
    g_object_get(s->pipeline, "current-audio", &selected, nullptr);
    if (selected != 0 || s->audioSelection.active()) return false;
    auto* source = g_timeout_source_new(10);
    if (!source) return false;
    g_source_set_callback(source, test_poll_indexed_demand, s, nullptr);
    if (!g_source_attach(source, s->context)) {
        g_source_unref(source);
        return false;
    }
    uint64_t token = 0;
    const bool prepareFirst = forGate && g_getenv("PLAYBACK_TEST_PREPARE_BEFORE_GATE");
    if (!prepareFirst && s->hooks->cache->tryBeginDemand(token, &s->testDemandTicket) != SessionCacheCoordinator::DemandResult::Ok) {
        g_source_destroy(source);
        g_source_unref(source);
        return false;
    }
    s->testDemandSource = source;
    s->testDemandToken = token;
    s->testDemandPrepareFirst = prepareFirst;
    s->testDemandPositionNs = positionMs * GST_MSECOND;
    s->testDemandForGate = forGate;
    if (holdForReplacement) {
        s->hooks->mediaIndex->holdCandidateForTest();
        s->testDemandHoldInjected = true;
    }
    auto queued = SessionMediaIndex::CandidateStatus::Unavailable;
    try { queued = s->hooks->mediaIndex->prepareCandidate(s->testDemandPositionNs, s->testCandidateToken); }
    catch (...) { queued = SessionMediaIndex::CandidateStatus::Unavailable; }
    s->testDemandQueued = queued == SessionMediaIndex::CandidateStatus::Pending;
    const bool indexFallback = queued == SessionMediaIndex::CandidateStatus::Unavailable &&
        (g_getenv("PLAYBACK_TEST_DEMAND_INDEX_FALLBACK") ||
         g_getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_START") || forGate);
    if (indexFallback) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_demand_index_fallback_requested");
        s->testDemandFallbackReason = SessionCacheCoordinator::Failure::IndexUnavailable;
    }
    const bool accepted = s->testDemandQueued || queued == SessionMediaIndex::CandidateStatus::Busy || indexFallback ||
        (prepareFirst && queued == SessionMediaIndex::CandidateStatus::NotReady);
    s->testDemandAbort = !accepted;
    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_indexed_demand_begin queued=%d",
                        static_cast<int>(queued));
    return accepted;
}

// This probe tests the current single-track fixture, not production lease
// ownership or cancellation. Atomic byte validation is still mandatory.
void test_protect_current_gop(Session* s, const SessionMediaIndex::Projection& projection, GstClockTime frame) {
    if (!g_getenv("PLAYBACK_TEST_PROTECT_CURRENT_GOP") || !projection.rangeEvidence ||
        !GST_CLOCK_TIME_IS_VALID(frame) || frame > G_MAXINT64) return;
    if (s->testDemandSource) return;
    auto traceWait = [&](const char* reason) {
        if (g_getenv("PLAYBACK_TEST_TRACE_PROTECT_WAIT") &&
            g_get_monotonic_time() - s->testLastProtectWaitTraceUs >= G_USEC_PER_SEC) {
            s->testLastProtectWaitTraceUs = g_get_monotonic_time();
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=test_protect_wait reason=%s frame_ns=%lld evidence=%zu",
                reason, static_cast<long long>(frame), projection.rangeEvidence->size());
        }
    };
    if (s->testDemandAwaitFrame) {
        if (!s->cacheFallback.position.observedFrame(static_cast<gint64>(frame))) {
            traceWait("seek_frame");
            return;
        }
        s->testDemandAwaitFrame = false;
    }
    // Diagnostic only: test whether preserving the bytes needed by the
    // playback gate, rather than only the current GOP, prevents the gate
    // from closing when a fast source evicts the next GOP. This is not a
    // production lease: missing evidence or insufficient capacity preserves
    // the previous protection and requires a separate fallback policy.
    if (g_getenv("PLAYBACK_TEST_PROTECT_GATE_RUNWAY")) {
        if (!std::isfinite(s->rate) || s->rate <= 0) return;
        const double end = static_cast<double>(frame) + 2.5 * GST_SECOND * s->rate;
        if (end > static_cast<double>(G_MAXINT64)) return;
        const auto target = static_cast<gint64>(end);
        gint64 covered = static_cast<gint64>(frame);
        std::vector<SessionByteCache::Range> bytes;
        for (const auto& evidence : *projection.rangeEvidence) {
            if (evidence.time.endNs <= covered) continue;
            if (evidence.time.startNs > covered) break;
            for (const auto& part : evidence.bytes) bytes.push_back({part.start, part.end});
            covered = evidence.time.endNs;
            if (covered > target) break;
        }
        if (bytes.empty()) {
            traceWait("no_current_gop_evidence");
            // Diagnostic only: calculate dependencies even before the whole
            // current GOP has arrived. This reserves bytes, but does not
            // advertise them as cached; existing protection stays in force.
            if (g_getenv("PLAYBACK_TEST_DEMAND_WITHOUT_EVIDENCE") &&
                g_getenv("PLAYBACK_TEST_GATE_DEMAND") && s->wantsPlay &&
                target >= s->testGateDemandUntilNs &&
                test_begin_indexed_demand(s, target / GST_MSECOND, true)) {
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_gate_demand_begin frame_ns=%lld target_ns=%lld",
                    static_cast<long long>(frame), static_cast<long long>(target));
            }
            return;
        }
        if (covered <= target) {
            // Diagnostic: the next GOP may be absent because the existing
            // protected GOP consumes the budget. Calculate its dependencies
            // off-thread and atomically test their union before deciding to
            // fall back. One successful reservation is reused until its GOP
            // no longer covers the target.
            if (g_getenv("PLAYBACK_TEST_GATE_DEMAND") && s->wantsPlay &&
                target >= s->testGateDemandUntilNs &&
                test_begin_indexed_demand(s, target / GST_MSECOND, true)) {
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_gate_demand_begin frame_ns=%lld target_ns=%lld",
                    static_cast<long long>(frame), static_cast<long long>(target));
            }
            return;
        }
        const auto result = s->hooks->cache->tryProtectRanges(std::move(bytes), 1);
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
            "event=test_gate_runway_protection frame_ns=%lld target_ns=%lld covered_ns=%lld result=%d",
            static_cast<long long>(frame), static_cast<long long>(target),
            static_cast<long long>(covered), static_cast<int>(result));
        return;
    }
    for (const auto& evidence : *projection.rangeEvidence) {
        if (evidence.time.startNs <= static_cast<gint64>(frame) &&
            static_cast<gint64>(frame) < evidence.time.endNs) {
            std::vector<SessionByteCache::Range> bytes;
            bytes.reserve(evidence.bytes.size());
            for (const auto& part : evidence.bytes) bytes.push_back({part.start, part.end});
            const auto result = s->hooks->cache->tryProtectRanges(std::move(bytes), 1);
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=test_playback_protection frame_ns=%lld start_ns=%lld end_ns=%lld result=%d",
                static_cast<long long>(frame), static_cast<long long>(evidence.time.startNs),
                static_cast<long long>(evidence.time.endNs), static_cast<int>(result));
            break;
        }
    }
}
#endif

bool playback_buffer_ready(Session* s) {
    if (s->live || s->buffering == 100) {
        s->cacheGateActive = false;
        return true;
    }
    if (!s->wantsPlay || !s->pipeline || !s->window || !s->prepared || s->pendingStartSeek ||
        s->scrub.active() || s->cacheFallback.recovery ||
        !s->cacheBufferingSource || !s->coverageSource || !s->hooks || !s->hooks->cache ||
        !s->hooks->mediaIndex) {
        s->cacheGateActive = false;
        return false;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_CACHE_REQUIRE_PREROLL")) {
        // Experiment: a PAUSED graph must finish preroll for all selected
        // sinks before cached byte coverage may supplement its watermark.
        // This is evidence of decoder output, not proof of audible fidelity.
        GstState state = GST_STATE_NULL;
        auto change = gst_element_get_state(s->pipeline, &state, nullptr, 0);
        if (g_getenv("PLAYBACK_TEST_CACHE_PREROLL_HOLD")) {
            const gint64 now = g_get_monotonic_time();
            if (!s->testPrerollUntilUs) s->testPrerollUntilUs = now + 2 * G_USEC_PER_SEC;
            if (now < s->testPrerollUntilUs) change = GST_STATE_CHANGE_ASYNC;
        }
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=cache_preroll_check state=%d result=%d",
                            static_cast<int>(state), static_cast<int>(change));
        if (change != GST_STATE_CHANGE_SUCCESS || state < GST_STATE_PAUSED) {
            s->cacheGateActive = false;
            return false;
        }
    }
#endif
    const auto frame = PlaybackFrameStep::displayedPosition(s->videoSink);
    // A completed scrub has already checked its own seek sequence and final
    // preroll frame; later frames belong to that completed timeline until a
    // new seek, scrub, source or Surface change clears it.
    const bool confirmedScrub = s->scrub.status == PlaybackVideoScrub::COMPLETE &&
        GST_CLOCK_TIME_IS_VALID(s->scrub.framePosition) && frame >= s->scrub.framePosition;
    const bool confirmedInitial = !confirmedScrub && GST_CLOCK_TIME_IS_VALID(frame) && frame <= G_MAXINT64 &&
        s->initialCachePosition.observedFrame(static_cast<gint64>(frame));
    if (!GST_CLOCK_TIME_IS_VALID(frame) || frame > G_MAXINT64 ||
        (!confirmedScrub && !confirmedInitial && !s->cacheFallback.position.observedFrame(static_cast<gint64>(frame)))) {
        s->cacheGateActive = false;
        return false;
    }
    bool requireAudioEvidence = s->hooks->formalCache;
#ifdef PLAYBACK_DIAGNOSTICS
    requireAudioEvidence = requireAudioEvidence || g_getenv("PLAYBACK_TEST_CACHE_REQUIRE_AUDIO");
#endif
    if (requireAudioEvidence) {
        const auto sequence = confirmedScrub ? s->scrub.completedSequence() : s->cacheFallback.position.sequence();
        bool observed = confirmedInitial ? !s->audioSelection.active() && s->audioEvidence.observedCurrent()
                                         : s->audioEvidence.observed(sequence);
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_AUDIO_HOLD")) {
            const gint64 now = g_get_monotonic_time();
            if (!s->testAudioUntilUs) s->testAudioUntilUs = now + 2 * G_USEC_PER_SEC;
            if (now < s->testAudioUntilUs) observed = false;
        }
#endif
#ifdef PLAYBACK_DIAGNOSTICS
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=cache_audio_evidence sequence=%u observed=%d",
                            sequence, observed);
#endif
        if (!observed) {
            s->cacheGateActive = false;
            return false;
        }
    }
#ifdef PLAYBACK_DIAGNOSTICS
    // Probe independently of the cache-index lock: if the actual A/V queues
    // have runway, can playback survive while the byte snapshot is busy?
    if (g_getenv("PLAYBACK_TEST_MULTIQUEUE_GATE")) {
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
            g_get_monotonic_time() - s->testLastGateTraceUs >= G_USEC_PER_SEC) {
            s->testLastGateTraceUs = g_get_monotonic_time();
            trace_cache_multiqueue_levels(s);
        }
        if (test_cache_multiqueue_runway(s)) {
            s->cacheGateActive = true;
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_multiqueue_gate accepted=1");
            return true;
        }
    }
#endif
    try {
        SessionMediaIndex::Projection projection;
        bool covered = false;
        const bool hasProjection = s->hooks->mediaIndex->projection(projection);
        const bool checkedSnapshot = hasProjection && s->hooks->cache->tryCoversSnapshot(projection.bytes, covered);
        if (!hasProjection || !checkedSnapshot || !covered) {
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
                g_get_monotonic_time() - s->testLastGateTraceUs >= G_USEC_PER_SEC) {
                s->testLastGateTraceUs = g_get_monotonic_time();
                bool independentRunway = false;
                bool snapshotAvailable = false;
                if (hasProjection && checkedSnapshot && !covered && projection.rangeEvidence) {
                    SessionByteCache::Snapshot current;
                    snapshotAvailable = s->hooks->cache->trySnapshot(current);
                    if (snapshotAvailable && current.ranges.size() <= 4096) {
                        std::vector<SessionTimelineMap::ByteRange> bytes;
                        bytes.reserve(current.ranges.size());
                        for (const auto& range : current.ranges) bytes.push_back({range.start, range.end});
                        const auto valid = SessionTimelineMap::validateEvidence(*projection.rangeEvidence, bytes);
                        const gint64 durationNs = s->knownDurationMs > 0 && s->knownDurationMs <= G_MAXINT64 / GST_MSECOND
                            ? s->knownDurationMs * GST_MSECOND : -1;
                        independentRunway = SessionCachePlaybackGate::hasRunway(valid,
                            static_cast<gint64>(frame), s->rate, s->cacheGateActive, durationNs);
                    }
                }
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=cache_gate_snapshot frame=%lld projection=%d checked=%d covered=%d current=%d independent_runway=%d",
                    static_cast<long long>(frame), hasProjection, checkedSnapshot, covered,
                    snapshotAvailable, independentRunway);
            }
#endif
            s->cacheGateActive = false;
            return false;
        }
        const gint64 durationNs = s->knownDurationMs > 0 && s->knownDurationMs <= G_MAXINT64 / GST_MSECOND
            ? s->knownDurationMs * GST_MSECOND : -1;
        const auto& playable = confirmedInitial ? projection.initialPlaybackRanges : projection.continuationPlaybackRanges;
#ifdef PLAYBACK_DIAGNOSTICS
        test_protect_current_gop(s, projection, frame);
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
            g_get_monotonic_time() - s->testLastGateTraceUs >= G_USEC_PER_SEC) {
            s->testLastGateTraceUs = g_get_monotonic_time();
            std::string spans;
            for (const auto& range : playable) {
                if (!spans.empty()) spans += ",";
                spans += std::to_string(range.startNs) + ":" + std::to_string(range.endNs);
                if (spans.size() > 512) break;
            }
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=cache_gate_range frame=%lld initial=%d ranges=%s",
                static_cast<long long>(frame), confirmedInitial, spans.c_str());
            if (s->bufferTimeline) {
                PlaybackBufferedTimeline::Range forward;
                const bool found = s->bufferTimeline->range(static_cast<gint64>(frame), forward);
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_demux_forward frame=%lld found=%d start_ns=%lld end_ns=%lld sequence=%u",
                    static_cast<long long>(frame), found, static_cast<long long>(forward.startNs),
                    static_cast<long long>(forward.endNs), forward.sequence);
            }
            trace_cache_multiqueue_levels(s);
        }
#endif
        s->cacheGateActive = SessionCachePlaybackGate::hasRunway(playable,
            static_cast<gint64>(frame), s->rate, s->cacheGateActive, durationNs);
        if (!s->cacheGateActive) {
            for (const auto& range : playable) {
                if (range.startNs <= static_cast<gint64>(frame) && static_cast<gint64>(frame) < range.endNs) {
                    request_cache_refill(s->hooks.get());
                    break;
                }
            }
        }
        return s->cacheGateActive;
    } catch (...) {
        s->cacheGateActive = false;
        return false;
    }
}

void apply_desired_state(Session* s, bool bufferReady) {
    if (s->cacheFallback.recovery) return;
    if (!s->pipeline) return;
    const GstState target = !s->window ? GST_STATE_READY :
        (s->wantsPlay && !s->scrub.active() && bufferReady ? GST_STATE_PLAYING : GST_STATE_PAUSED);
    if (gst_element_set_state(s->pipeline, target) == GST_STATE_CHANGE_FAILURE) {
        // Element start() can already have posted the specific error synchronously.
        // The watch cannot dispatch until this command returns; consume it before
        // clear_pipeline destroys the bus. Never wait or re-enter the context.
        GstBus* bus = gst_element_get_bus(s->pipeline);
        GstMessage* error = bus ? gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR) : nullptr;
        if (bus) gst_object_unref(bus);
        if (error) {
            pipeline_error(s, error);
            gst_message_unref(error);
        } else {
            fail(s, PIPELINE_FAILED, "pipeline state transition failed without element error");
        }
    }
}

void desired_state(Session* s) { apply_desired_state(s, playback_buffer_ready(s)); }

// The session control thread owns recovery and the newest playback intent.
// Test-only gates and observations do not participate in production builds.
gboolean poll_cache_recovery(gpointer data) {
    auto* s = static_cast<Session*>(data);
    if (!s->cacheFallback.recovery || !s->pipeline) return G_SOURCE_REMOVE;
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testCacheRecoveryHold) return G_SOURCE_CONTINUE;
#endif
    auto& recovery = *s->cacheFallback.recovery;
    auto abort = [&]() -> gboolean {
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=cache_recovery_abort phase=%d target_ms=%lld",
                static_cast<int>(recovery.phase()), static_cast<long long>(s->cacheFallback.target));
#endif
        fail(s, PIPELINE_FAILED, "cache fallback failed");
        return G_SOURCE_REMOVE;
    };
    auto finish = [&]() -> gboolean {
        if (!s->scrub.active() && s->interval.active() &&
            s->interval.resumeDeferred(s->pipeline) == PlaybackSegmentLoop::Continuation::FAILED)
            return abort();
        auto* completed = std::exchange(s->cacheFallback.source, nullptr);
        if (completed) g_source_unref(completed);
        s->cacheFallback.recovery.reset();
        s->cacheFallback.recording.reset();
#ifdef PLAYBACK_DIAGNOSTICS
        s->testRecordingHeldGateReported = false;
        s->testCacheRecoveryHold = false;
        s->testCacheHoldAfterLoopSeek = false;
#endif
        s->pendingStartSeek = false;
        const bool holdPaused = std::exchange(s->cacheFallback.holdPausedAfterRecovery, false);
        // The recovered graph must remain paused after later buffering events,
        // not just report PAUSED once. PLAY during recovery clears the hold.
        if (holdPaused) s->wantsPlay = false;
        s->prepared = true;
        if (s->cacheFallback.pendingSubtitleId) {
            const auto id = std::exchange(s->cacheFallback.pendingSubtitleId, 0);
            const auto track = std::exchange(s->cacheFallback.pendingSubtitleTrack, -1);
            if (!s->subtitles.select(s->pipeline, id, track))
                emit(s, s->generation, SUBTITLE_SELECTED, id, -2, "subtitle selection unavailable after cache fallback");
        }
        if (s->cacheFallback.pendingAudioId) {
            const auto id = std::exchange(s->cacheFallback.pendingAudioId, 0);
            const auto track = std::exchange(s->cacheFallback.pendingAudioTrack, -1);
            if (!s->audioSelection.begin(s->pipeline, id, track))
                emit(s, s->generation, AUDIO_SELECTED, id, -1, "audio selection unavailable after cache fallback");
            else start_audio_selection_poll(s);
        }
        query_media(s);
#ifdef PLAYBACK_DIAGNOSTICS
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "generation=%lld event=cache_fallback_done",
            static_cast<long long>(s->generation));
        if (g_getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED")) {
            std::fprintf(stderr, "generation=%lld event=cache_fallback_done\n",
                static_cast<long long>(s->generation));
            std::fflush(stderr);
            append_test_recovery_event("event=cache_fallback_done");
        }
        emit(s, s->generation, TEST_CACHE_STATE, 5);
#endif
        if (s->scrub.active()) start_scrub_poll(s);
        if (holdPaused) phase(s, PAUSED);
        else if (!s->wantsPlay) phase(s, PAUSED);
        else if (s->buffering < 100) phase(s, BUFFERING_PHASE);
        if (holdPaused) return G_SOURCE_REMOVE;
        desired_state(s);
        return G_SOURCE_REMOVE;
    };
    const bool formalText = s->subtitleRecovery && (
#ifdef PLAYBACK_DIAGNOSTICS
        (s->hooks && s->hooks->formalCache) || g_strcmp0(g_getenv("PLAYBACK_TEST_FORMAL_FALLBACK"), "1") == 0
#else
        true
#endif
    );
    auto dispatchSeek = [&]() -> bool {
        if (!s->interval.active()) {
            SessionResumePosition nextPosition;
            guint32 sequence = GST_SEQNUM_INVALID;
            const bool armed = formalText && arm_subtitle_segment(s, s->cacheFallback.target, nextPosition, sequence);
            if (!recovery.seek(s->cacheFallback.target, s->rate, sequence)) return false;
            if (formalText) {
                cancel_subtitle_recovery(s);
                if (armed) s->subtitleSeekPosition.swap(nextPosition);
                s->subtitleAwaitFrame = armed;
            }
            return true;
        }
        const auto start = s->interval.startMs, end = s->interval.endMs;
        const auto target = MAX(start, MIN(s->cacheFallback.target, end - 1));
        const bool whole = s->interval.wholeVideo;
        return recovery.externalSeekStarted() &&
            s->interval.configure(s->pipeline, start, end, s->rate, whole, target, true);
    };
    auto restoreAudio = [&]() -> bool {
        if (s->cacheFallback.audioTrack < 0) return true;
        int count = 0, selected = -1;
        g_object_get(s->pipeline, "n-audio", &count, "current-audio", &selected, nullptr);
        if (count <= s->cacheFallback.audioTrack || count > PlaybackAudioTracks::MAX_TRACKS) return false;
#ifdef PLAYBACK_DIAGNOSTICS
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_audio_restore_before actual=%d target=%d",
            selected, s->cacheFallback.audioTrack);
#endif
        if (selected != s->cacheFallback.audioTrack)
            g_object_set(s->pipeline, "current-audio", s->cacheFallback.audioTrack, nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_audio_restore_after target=%d",
            s->cacheFallback.audioTrack);
#endif
        s->audioTracksReport.clear();
        s->selectedAudio = -1;
        s->cacheFallback.audioTrack = -1;
        return true;
    };
#ifdef PLAYBACK_DIAGNOSTICS
    const bool audioAfterSeek = g_strcmp0(g_getenv("PLAYBACK_TEST_AUDIO_AFTER_SEEK"), "1") == 0;
#else
    constexpr bool audioAfterSeek = false;
#endif
    if (recovery.phase() == SessionCacheRecovery::Phase::Idle && s->cacheFallback.recording) {
        if (!s->cacheFallback.recording->done() && !s->cacheFallback.recording->holdPlaybackFrames())
            return G_SOURCE_CONTINUE;
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_RECORDING_HELD_GATE") && !s->testRecordingHeldGateReported) {
            s->testRecordingHeldGateReported = true;
            s->testCacheRecoveryHold = true;
            emit(s, s->generation, TEST_CACHE_STATE, 7);
            return G_SOURCE_CONTINUE;
        }
#endif
        if (!recovery.begin(true)) return abort();
        return G_SOURCE_CONTINUE;
    }
    GstState current = GST_STATE_VOID_PENDING, pending = GST_STATE_VOID_PENDING;
    const auto change = gst_element_get_state(s->pipeline, &current, &pending, 0);
    if (change == GST_STATE_CHANGE_FAILURE) return abort();
    if (recovery.phase() == SessionCacheRecovery::Phase::Stopping &&
        current == recovery.resetState() && pending == GST_STATE_VOID_PENDING) {
        if (s->scrub.active() && !s->scrub.prepareForGraphRecovery()) return abort();
        if (formalText) {
            s->subtitles.resetGraphBindings();
            report_subtitle_cue(s, {}, -1, -1, -1, true);
        }
#ifdef PLAYBACK_DIAGNOSTICS
        else if (g_strcmp0(g_getenv("PLAYBACK_TEST_EMBEDDED_RESET_GRAPH"), "1") == 0)
            s->subtitles.testResetGraphBindings();
#endif
        // NULL completion guarantees old streaming callbacks no longer read
        // PipelineContext. The next source is deliberately not cache-bound.
        if (s->hooks && s->hooks->cache) {
            s->hooks->cache->cancel();
            s->hooks->cache.reset();
        }
        if (s->cacheFallback.recording && !s->cacheFallback.recording->done() &&
            !s->cacheFallback.recording->resumePlaybackFrames()) return abort();
        const bool bufferingStarted = recovery.startOrdinaryBuffering();
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                "event=cache_recovery_buffering result=%d phase=%d",
                bufferingStarted, static_cast<int>(recovery.phase()));
#endif
        if (!bufferingStarted) return abort();
    } else if (recovery.phase() == SessionCacheRecovery::Phase::Preparing &&
               current == GST_STATE_PAUSED && pending == GST_STATE_VOID_PENDING) {
        if (!audioAfterSeek && !restoreAudio()) return abort();
        if (s->scrub.active()) {
            if (!recovery.handoffToScrub()) return abort();
            return finish();
        }
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_strcmp0(g_getenv("PLAYBACK_TEST_AUDIO_FALLBACK"), "1") == 0)
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_audio_seek_before");
#endif
        if (!dispatchSeek()) return abort();
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_strcmp0(g_getenv("PLAYBACK_TEST_AUDIO_FALLBACK"), "1") == 0)
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_audio_seek_after");
#endif
        s->cacheFallback.dispatchedRevision = s->cacheFallback.revision;
#ifdef PLAYBACK_DIAGNOSTICS
        if (s->interval.active() && s->testCacheHoldAfterLoopSeek) {
            s->testCacheHoldAfterLoopSeek = false;
            s->testCacheRecoveryHold = true;
            emit(s, s->generation, TEST_CACHE_STATE, 6);
        }
#endif
    } else if (recovery.phase() == SessionCacheRecovery::Phase::Seeking) {
        if (s->scrub.active()) {
            if (!recovery.handoffToScrub()) return abort();
            return finish();
        } else if (s->cacheFallback.dispatchedRevision != s->cacheFallback.revision) {
            if (!dispatchSeek()) return abort();
            s->cacheFallback.dispatchedRevision = s->cacheFallback.revision;
        } else if (recovery.complete()) {
            if (audioAfterSeek && !restoreAudio()) return abort();
#ifdef PLAYBACK_DIAGNOSTICS
            if (!formalText &&
                g_strcmp0(g_getenv("PLAYBACK_TEST_EMBEDDED_RESET_GRAPH"), "1") == 0 &&
                !s->subtitles.testRestoreTrack(s->pipeline)) return abort();
#endif
            return finish();
        }
    }
    return G_SOURCE_CONTINUE;
}

bool start_cache_recovery(Session* s, GstObject* origin, const GError* error) {
    if (!s->pipeline || s->cacheFallback.recovery || !s->hooks || !s->hooks->cache ||
        s->hooks->cache->failure() == SessionCacheCoordinator::Failure::None ||
        !origin || !GST_IS_ELEMENT(origin)) return false;
    const bool wasPrepared = s->prepared;
#ifdef PLAYBACK_DIAGNOSTICS
    const bool audioProbe = s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_AUDIO_FALLBACK"), "1") == 0;
    const bool externalSubtitleProbe = s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_EXTERNAL_SUBTITLE_FALLBACK"), "1") == 0;
    const bool embeddedSubtitleProbe = s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_EMBEDDED_SUBTITLE_FALLBACK"), "1") == 0;
    const bool recordingProbe = s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_RECORDING_FALLBACK"), "1") == 0;
    const bool recordingHandoff = s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_RECORDING_AUTO_HANDOFF"), "1") == 0;
#else
    constexpr bool audioProbe = true, externalSubtitleProbe = true, embeddedSubtitleProbe = true;
    constexpr bool recordingProbe = true, recordingHandoff = true;
#endif
    // A weak validator is a deliberate cache admission rejection. During a
    // Surface graph rebuild the new source may report seekable=false before
    // its demuxer has restored the old timeline. That transient must not turn
    // the known uncacheable response into a terminal SOURCE_IO; ordinary cache
    // failures retain the stricter seekability guard below.
    const bool weakOrigin = s->hooks->cache->failure() == SessionCacheCoordinator::Failure::UncacheableOrigin;
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
            "event=cache_recovery_check prepared=%d seekable=%d weak=%d failure=%d pending_seek=%d surface_hold=%d",
            s->prepared, s->seekable, weakOrigin,
            static_cast<int>(s->hooks->cache->failure()), s->pendingStartSeek, s->surfaceRebindPaused);
#endif
    if (wasPrepared && ((!s->seekable && !weakOrigin) ||
                        (!s->hooks->formalCache && (s->audioSelection.active() || s->subtitles.operation)) ||
                        (s->subtitles.selected >= 0 && !(externalSubtitleProbe && s->subtitles.selected == PlaybackSubtitles::EXTERNAL_TRACK) &&
                         !(embeddedSubtitleProbe && s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK)) ||
                        (s->selectedAudio > 0 && !audioProbe))) return false;
    std::shared_ptr<PlaybackOutputRecording> activeRecording;
    {
        std::lock_guard<std::mutex> lock(s->recordingMutex);
        if (wasPrepared && s->recording && !s->recording->done() && !recordingProbe) return false;
        if (wasPrepared && recordingProbe && recordingHandoff && s->recording && !s->recording->done())
            activeRecording = s->recording;
    }
    GstElementFactory* factory = gst_element_get_factory(GST_ELEMENT(origin));
    const char* factoryName = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : nullptr;
    const bool directCacheError = g_strcmp0(factoryName, "downloadbuffer") == 0;
    const bool failedCachePull = g_strcmp0(factoryName, "qtdemux") == 0 && error &&
        error->domain == GST_STREAM_ERROR && error->code == GST_STREAM_ERROR_FAILED &&
        s->hooks->cache->readFailureObserved();
    if (!directCacheError && !failedCachePull)
        return false;
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testTextActive) {
        s->testTextRecovery->cancel();
        s->testTextRecoveryStarted = false;
    }
#endif
    GstBus* bus = gst_element_get_bus(s->pipeline);
    if (!bus) return false;
    gint64 targetMs = s->startPositionMs;
    if (wasPrepared) {
        if (s->scrub.active()) targetMs = s->scrub.targetMs;
        else if (!s->cacheFallback.position.snapshot(targetMs)) {
            const auto displayed = PlaybackFrameStep::displayedPosition(s->videoSink);
            if (GST_CLOCK_TIME_IS_VALID(displayed) && displayed <= G_MAXINT64)
                targetMs = static_cast<gint64>(displayed / GST_MSECOND);
            else if (s->pendingStartSeek && s->startPositionMs >= 0)
                // Surface rebuilds clear the old pad probe before the new
                // graph has produced a position. The saved target is the only
                // authoritative resume point during this short window.
                targetMs = s->startPositionMs;
            else {
                gint64 position = -1;
                if (!gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position) || position < 0) {
                    if (!s->interval.active()) {
                        gst_object_unref(bus);
                        return false;
                    }
                    // Between loop segments the sinks may have no sample or queryable position.
                    targetMs = s->interval.startMs;
                } else {
                    targetMs = position / GST_MSECOND;
                }
            }
        }
    }
    auto recovery = std::make_unique<SessionCacheRecovery>(s->pipeline, bus);
    gst_object_unref(bus);
    if (wasPrepared) {
        if (s->scrubSource) {
            g_source_destroy(s->scrubSource);
            g_source_unref(s->scrubSource);
            s->scrubSource = nullptr;
        }
    }
    if (s->subtitleRecovery
#ifdef PLAYBACK_DIAGNOSTICS
        && (s->hooks->formalCache || g_strcmp0(g_getenv("PLAYBACK_TEST_FORMAL_FALLBACK"), "1") == 0)
#endif
        ) {
        cancel_subtitle_recovery(s);
        if (s->hooks->subtitleOrigin) s->hooks->subtitleOrigin->requireNewResponse();
    }
    // An uncacheable response leaves the old souphttpsrc/downloadbuffer
    // binding on the READY graph. Reaching NULL is required to discard that
    // source before ordinary network playback is recreated. Keep the existing
    // READY handoff for normal cache failures and recording continuity.
    const bool resetAsFreshGraph = weakOrigin && !activeRecording;
    const bool resetStarted = activeRecording ? recovery->prepareForReset() :
        recovery->begin(resetAsFreshGraph ? false : wasPrepared);
#ifdef PLAYBACK_DIAGNOSTICS
    if (!resetStarted && g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
            "event=cache_recovery_reset_failed prepared=%d fresh=%d phase=%d",
            wasPrepared, resetAsFreshGraph, static_cast<int>(recovery->phase()));
#endif
    if (!resetStarted) return false;
    const auto reason = s->hooks->cache->failure();
    clear_session_coverage(s);
    if (s->hooks->formalCache)
        emit(s, s->generation, SESSION_CACHE_STATUS, 2, static_cast<jlong>(reason));
    s->cacheFallback.target = targetMs;
    // Surface rebuilding intentionally settles on the restored frame before
    // resuming playback. An explicit PLAY command during recovery clears this
    // hold and retains the caller's latest intent.
    // A pending seek only identifies the restore position. PLAY can clear the
    // surface hold while that seek is still pending, and must remain effective.
    s->cacheFallback.holdPausedAfterRecovery = s->surfaceRebindPaused;
    if (s->hooks->formalCache && s->subtitles.operation) {
        s->cacheFallback.pendingSubtitleId = s->subtitles.operation;
        s->cacheFallback.pendingSubtitleTrack = s->subtitles.target;
        s->subtitles.cancelSelection();
#ifdef PLAYBACK_DIAGNOSTICS
        s->testCachePendingSubtitleRetried = true;
#endif
    }
    if (s->hooks->formalCache && s->audioSelection.active()) {
        s->cacheFallback.pendingAudioId = s->audioSelection.id;
        s->cacheFallback.pendingAudioTrack = s->audioSelection.index;
#ifdef PLAYBACK_DIAGNOSTICS
        s->testCachePendingAudioRetried = true;
#endif
        playback_cancel_audio_cutover(s->pipeline);
        clear_audio_selection(s);
    }
    s->cacheFallback.audioTrack = audioProbe && !s->cacheFallback.pendingAudioId ? s->selectedAudio : -1;
    s->cacheFallback.position.clear();
    s->cacheFallback.revision = 0;
    s->cacheFallback.dispatchedRevision = -1;
    s->cacheFallback.recovery = std::move(recovery);
    s->cacheFallback.recording = std::move(activeRecording);
#ifdef PLAYBACK_DIAGNOSTICS
    s->testCacheRecoveryHold = g_strcmp0(g_getenv("PLAYBACK_TEST_CACHE_RECOVERY_HOLD"), "1") == 0;
    s->testCacheHoldAfterLoopSeek = g_strcmp0(g_getenv("PLAYBACK_TEST_CACHE_HOLD_AFTER_LOOP_SEEK"), "1") == 0;
#endif
    s->prepared = false;
    s->cacheFallback.source = g_timeout_source_new(20);
    g_source_set_callback(s->cacheFallback.source, poll_cache_recovery, s, nullptr);
    g_source_attach(s->cacheFallback.source, s->context);
#ifdef PLAYBACK_DIAGNOSTICS
    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "generation=%lld event=cache_fallback_started reason=%d",
        static_cast<long long>(s->generation), static_cast<int>(reason));
    // Preserve the same event in the test process output when investigating
    // logcat loss; this is excluded from release and ordinary debug runs.
    if (g_getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED")) {
        std::fprintf(stderr, "generation=%lld event=cache_fallback_started reason=%d\n",
            static_cast<long long>(s->generation), static_cast<int>(reason));
        std::fflush(stderr);
    }
    emit(s, s->generation, TEST_CACHE_STATE, 4, static_cast<jlong>(reason));
#else
    __android_log_print(ANDROID_LOG_WARN, "PlaybackCache", "generation=%lld event=fallback reason=%d",
        static_cast<long long>(s->generation), static_cast<int>(reason));
#endif
    phase(s, PREPARING);
    return true;
}

// Bus completions and the one deferred across a scrub share failure/reporting semantics.
bool handle_loop_continuation(Session* s, PlaybackSegmentLoop::Continuation result) {
    if (result == PlaybackSegmentLoop::Continuation::FAILED) {
        fail(s, LOOP_UNAVAILABLE, "interval continuation rejected");
        return false;
    }
    if (result == PlaybackSegmentLoop::Continuation::QUEUED &&
        g_get_monotonic_time() - s->lastLoopReportUs >= 10 * G_USEC_PER_SEC) {
        s->lastLoopReportUs = g_get_monotonic_time();
        s->diagnostics.marker("loop_segment_queued", s->interval.startMs, s->rate);
    }
    return true;
}

// Adaptive HLS consumes child-source errors and may retry missing fragments
// indefinitely. HTTP header messages still reach the pipeline bus before the
// child error; restrict terminal 404 handling to the current HLS graph.
bool hls_http_not_found(Session* s, GstMessage* message) {
    const GstStructure* headers = gst_message_get_structure(message);
    guint status = 0;
    GstObject* origin = GST_MESSAGE_SRC(message);
    if (!s->pipeline || !origin || !headers || !gst_structure_has_name(headers, "http-headers") ||
        !gst_structure_get_uint(headers, "http-status-code", &status) || status != 404 ||
        !gst_object_has_as_ancestor(origin, GST_OBJECT(s->pipeline))) return false;
    bool hls = false;
    GstObject* current = GST_OBJECT(gst_object_ref(origin));
    while (current && current != GST_OBJECT(s->pipeline)) {
        if (GST_IS_ELEMENT(current)) {
            GstElementFactory* factory = gst_element_get_factory(GST_ELEMENT(current));
            if (factory && g_strcmp0(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "hlsdemux") == 0)
                hls = true;
        }
        GstObject* parent = gst_object_get_parent(current);
        gst_object_unref(current);
        current = parent;
    }
    const bool belongs = current == GST_OBJECT(s->pipeline);
    if (current) gst_object_unref(current);
    return hls && belongs;
}

gboolean bus_message(GstBus*, GstMessage* message, gpointer data) {
    auto* s = static_cast<Session*>(data);
    switch (GST_MESSAGE_TYPE(message)) {
        case GST_MESSAGE_ELEMENT:
            if (hls_http_not_found(s, message)) {
                fail(s, SOURCE_IO, "http_404");
                break;
            }
            if (s->hooks && s->hooks->subtitleOrigin && s->pipeline && GST_MESSAGE_SRC(message) &&
                gst_object_has_as_ancestor(GST_MESSAGE_SRC(message), GST_OBJECT(s->pipeline))) {
                try {
                    s->hooks->subtitleOrigin->observe(gst_message_get_structure(message));
                    if (s->hooks->subtitleOrigin->changed()) {
                        fail(s, SOURCE_CHANGED, SOURCE_CHANGED_DETAIL);
                        break;
                    }
                } catch (...) { /* Lack of verified identity leaves subtitle confidence unknown. */ }
            }
#ifdef PLAYBACK_DIAGNOSTICS
            if (s->hooks && s->hooks->testTextOrigin && s->pipeline && GST_MESSAGE_SRC(message) &&
                gst_object_has_as_ancestor(GST_MESSAGE_SRC(message), GST_OBJECT(s->pipeline))) {
                try {
                    if (s->hooks->testTextOrigin->observe(gst_message_get_structure(message)) &&
                        !s->hooks->testTextOriginReported && s->hooks->testTextOrigin->ready()) {
                        s->hooks->testTextOriginReported = true;
                        emit(s, s->generation, TEST_TEXT_ORIGIN,
                            s->hooks->testTextOrigin->size() <= G_MAXINT64 ?
                            static_cast<jlong>(s->hooks->testTextOrigin->size()) : -1);
                    }
                } catch (...) { /* Diagnostic remains unavailable. */ }
            }
#endif
            if (missing_video_decoder(message)) {
                s->missingVideo = true;
                if (s->prepared) fail_if_video_unavailable(s);
            }
            break;
        case GST_MESSAGE_STEP_DONE:
            s->step.onMessage(message);
            break;
        case GST_MESSAGE_ERROR:
            pipeline_error(s, message);
            return G_SOURCE_CONTINUE;
        case GST_MESSAGE_SEGMENT_DONE: {
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
                __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
                    "event=segment_done generation=%lld message_seq=%u loop_seq=%u scrub=%d target_ms=%lld wants_play=%d",
                    static_cast<long long>(s->generation), gst_message_get_seqnum(message), s->interval.sequence,
                    s->scrub.status, static_cast<long long>(s->scrub.targetMs), s->wantsPlay);
#endif
            const bool defer = s->scrub.active() || static_cast<bool>(s->cacheFallback.recovery);
            SessionResumePosition nextSubtitlePosition;
            guint32 nextSequence = GST_SEQNUM_INVALID;
            const bool subtitleArmed = !defer && s->interval.active() &&
                gst_message_get_seqnum(message) == s->interval.sequence &&
                arm_subtitle_segment(s, s->interval.startMs, nextSubtitlePosition, nextSequence);
            const auto result = s->interval.onDone(s->pipeline, message, defer, nextSequence);
            if (result == PlaybackSegmentLoop::Continuation::QUEUED && subtitleArmed) {
                s->subtitleSeekPosition.append(nextSubtitlePosition);
                s->subtitleAwaitFrame = true;
            }
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
                __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
                    "event=segment_done_result result=%d next_seq=%u", static_cast<int>(result), s->interval.sequence);
#endif
            handle_loop_continuation(s, result);
            break;
        }
        case GST_MESSAGE_EOS:
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
                __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
                    "event=eos generation=%lld message_seq=%u loop_seq=%u scrub=%d",
                    static_cast<long long>(s->generation), gst_message_get_seqnum(message),
                    s->interval.sequence, s->scrub.status);
#endif
            if (s->scrub.active()) break;
            // PAUSED stepping keeps the final GL picture/window instead of tearing down at EOF.
            if (s->step.status == PlaybackFrameStep::STEPPING ||
                s->step.status == PlaybackFrameStep::END_OF_MEDIA) break;
            if (s->interval.active()) {
                fail(s, LOOP_UNAVAILABLE, "unexpected EOS during loop");
                break;
            }
            s->diagnostics.marker("eos", -1, s->rate);
            s->wantsPlay = false;
            query_media(s);
            stop_recording(s, false); // Natural EOF completes output; explicit stop/load still cancel.
            clear_pipeline(s);
            phase(s, ENDED);
            break;
        case GST_MESSAGE_BUFFERING: {
            const int previous = s->buffering;
            const bool previouslyReady = s->live || previous == 100 || s->cacheGateActive;
            gst_message_parse_buffering(message, &s->buffering);
            auto* bufferingOrigin = GST_MESSAGE_SRC(message);
            auto* bufferingFactory = bufferingOrigin && GST_IS_ELEMENT(bufferingOrigin)
                ? gst_element_get_factory(GST_ELEMENT(bufferingOrigin)) : nullptr;
            s->cacheBufferingSource = s->hooks && s->hooks->formalCache && s->hooks->cache &&
                bufferingFactory && g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(bufferingFactory)), "downloadbuffer");
#ifdef PLAYBACK_DIAGNOSTICS
            const gint64 traceNow = g_get_monotonic_time();
            const bool tracePeriodic = g_getenv("PLAYBACK_TEST_BUFFER_PERIODIC") &&
                traceNow - s->testLastBufferTraceUs >= G_USEC_PER_SEC;
            if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") && previous != s->buffering &&
                (tracePeriodic || (previous == 100) != (s->buffering == 100) || (previous < 10) != (s->buffering < 10))) {
                s->testLastBufferTraceUs = traceNow;
                GstBufferingMode mode; gint input = 0, output = 0; gint64 left = 0;
                gst_message_parse_buffering_stats(message, &mode, &input, &output, &left);
                auto* origin = GST_MESSAGE_SRC(message);
                auto* factory = origin && GST_IS_ELEMENT(origin) ? gst_element_get_factory(GST_ELEMENT(origin)) : nullptr;
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=buffer_trace element=%s factory=%s before=%d after=%d mode=%d in=%d out=%d left_ms=%lld",
                    origin ? GST_OBJECT_NAME(origin) : "unknown",
                    factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : "unknown",
                    previous, s->buffering, static_cast<int>(mode), input, output, static_cast<long long>(left));
            }
#endif
            s->diagnostics.buffering(s->buffering);
            if (previous != s->buffering) emit(s, s->generation, BUFFERING, s->buffering);
            const bool ready = playback_buffer_ready(s);
            if (!s->live && previouslyReady != ready) {
                apply_desired_state(s, ready);
                if (s->pipeline && s->wantsPlay && !ready) phase(s, BUFFERING_PHASE);
            }
            break;
        }
        case GST_MESSAGE_STATE_CHANGED:
            if (s->cacheFallback.recovery) break;
            if (s->pipeline && GST_MESSAGE_SRC(message) == GST_OBJECT(s->pipeline)) {
                GstState oldState, state, pending;
                gst_message_parse_state_changed(message, &oldState, &state, &pending);
                s->diagnostics.marker(gst_element_state_get_name(state), -1, s->rate);
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe",
                        "event=state_changed old=%s state=%s pending=%s surface=%d prepared=%d pending_seek=%d",
                        gst_element_state_get_name(oldState), gst_element_state_get_name(state),
                        gst_element_state_get_name(pending), s->window != nullptr, s->prepared, s->pendingStartSeek);
#endif
                if (state >= GST_STATE_PAUSED) {
                    if (fail_if_video_unavailable(s)) break;
                    s->prepared = true;
                    phase(s, state == GST_STATE_PLAYING ? PLAYING :
                        (s->wantsPlay && !s->live && s->buffering < 100 && !s->cacheGateActive ? BUFFERING_PHASE : PAUSED));
                    if (state >= GST_STATE_PAUSED && s->window && s->pendingStartSeek)
                        complete_pending_start_seek(s, false, "state_changed");
                }
            }
            break;
        case GST_MESSAGE_ASYNC_DONE: {
            if (s->cacheFallback.recovery) break;
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") && s->pipeline) {
                GstState state = GST_STATE_NULL, pending = GST_STATE_VOID_PENDING;
                const auto change = gst_element_get_state(s->pipeline, &state, &pending, 0);
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=test_async_state state=%d pending=%d change=%d wants_play=%d buffering=%d",
                    static_cast<int>(state), static_cast<int>(pending), static_cast<int>(change), s->wantsPlay, s->buffering);
            }
#endif
#ifdef PLAYBACK_DIAGNOSTICS
            const bool testOldSurfaceAsync = !s->window &&
                g_strcmp0(g_getenv("PLAYBACK_TEST_SURFACE_STALE_CONTROL"), "1") == 0;
#else
            constexpr bool testOldSurfaceAsync = false;
#endif
            if (s->pipeline && (s->window || testOldSurfaceAsync)) {
                // An ASYNC_DONE queued by the previous graph can arrive after
                // Surface detach. Do not consume the saved resume position until
                // the currently attached graph has actually reached PAUSED.
                GstState current = GST_STATE_NULL;
                if (!testOldSurfaceAsync &&
                    (gst_element_get_state(s->pipeline, &current, nullptr, 0) == GST_STATE_CHANGE_FAILURE ||
                     current < GST_STATE_PAUSED)) break;
                if (fail_if_video_unavailable(s)) break;
                s->prepared = true;
                query_media(s);
                if (s->window) s->subtitles.restoreGraphTrack(s->pipeline);
                complete_pending_start_seek(s, testOldSurfaceAsync,
                    GST_MESSAGE_SRC(message) ? GST_OBJECT_NAME(GST_MESSAGE_SRC(message)) : "async_done");
            }
            break;
        }
        case GST_MESSAGE_DURATION_CHANGED: query_media(s); break;
        case GST_MESSAGE_LATENCY:
            // Audio processing can change its bounded algorithmic latency. Keep the kernel's
            // existing common latency negotiation; do not invent a second A/V clock.
            if (s->pipeline) gst_bin_recalculate_latency(GST_BIN(s->pipeline));
            break;
        case GST_MESSAGE_CLOCK_LOST:
            s->diagnostics.marker("clock_lost", -1, s->rate);
            if (s->pipeline && s->wantsPlay) {
                gst_element_set_state(s->pipeline, GST_STATE_PAUSED);
                desired_state(s);
            }
            break;
        case GST_MESSAGE_QOS: {
            s->diagnostics.qos(message);
            GstFormat format;
            guint64 processed, dropped;
            gst_message_parse_qos_stats(message, &format, &processed, &dropped);
            if (format == GST_FORMAT_BUFFERS && dropped > s->droppedFrames) s->droppedFrames = dropped;
            break;
        }
        default: break;
    }
    return G_SOURCE_CONTINUE;
}

void report_audio_tracks(Session* s) {
    const auto tracks = playback_audio_tracks(s->pipeline && !s->live && s->prepared ? s->pipeline : nullptr);
    if (tracks.wire != s->audioTracksReport || tracks.selected != s->selectedAudio) {
        s->audioTracksReport = tracks.wire;
        s->selectedAudio = tracks.selected;
        emit(s, s->generation, AUDIO_TRACKS, tracks.selected, 0, tracks.wire.c_str());
    }
}

gboolean poll_audio_selection(gpointer data) {
    auto* s = static_cast<Session*>(data);
#ifdef PLAYBACK_DIAGNOSTICS
    // Isolated fault test: hold only acknowledgement, then let the selection
    // reissued by cache recovery use the ordinary poll path.
    if (s->audioSelection.active() && !s->testCachePendingAudioRetried &&
        g_strcmp0(g_getenv("PLAYBACK_TEST_HOLD_AUDIO_SELECTION"), "1") == 0)
        return G_SOURCE_CONTINUE;
#endif
    const auto result = s->audioSelection.poll(s->pipeline);
    if (result == PlaybackAudioSelection::WAIT) {
        // Paused decoders need not produce more buffers. Retain the request without
        // a 50Hz idle timer or forced playback; tick can still observe an early commit.
        if (!s->wantsPlay && s->audioSelectionSource) {
            g_source_unref(std::exchange(s->audioSelectionSource, nullptr));
            return G_SOURCE_REMOVE;
        }
        return G_SOURCE_CONTINUE;
    }
    auto* completed = std::exchange(s->audioSelectionSource, nullptr);
    if (completed) g_source_unref(completed);
    report_audio_tracks(s);
    emit(s, s->generation, AUDIO_SELECTED, s->audioSelection.id,
        result == PlaybackAudioSelection::COMPLETE ? s->audioSelection.index : -1,
        result == PlaybackAudioSelection::COMPLETE ? "" : "audio selector did not confirm within 3 seconds");
    if (result == PlaybackAudioSelection::COMPLETE)
        s->diagnostics.marker("audio_track_selected", s->audioSelection.index, s->rate);
    s->audioSelection.clear();
    return G_SOURCE_REMOVE;
}

void start_audio_selection_poll(Session* s) {
    if (!s->audioSelection.active() || s->audioSelectionSource) return;
    s->audioSelectionSource = g_timeout_source_new(20);
    g_source_set_callback(s->audioSelectionSource, poll_audio_selection, s, nullptr);
    g_source_attach(s->audioSelectionSource, s->context);
}

#ifdef PLAYBACK_DIAGNOSTICS
void test_text_status(Session* s, int status, gint64 frame) {
    if (!s->testTextStatusArmed || g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_STATUS"), "1") != 0 ||
        s->testTextStatus == status) return;
    s->testTextStatus = status;
    emit(s, s->generation, TEST_TEXT_STATUS, status, frame);
}

// A narrowly scoped experiment: use only the current confirmed selected track
// and displayed frame. General timeline operations turn this experiment off.
void test_restore_text(Session* s, gint64 frame, const std::string& cue) {
    if (s->testTextSurfaceTrackPending) {
        if (s->testTextAwaitSeekFrame && s->testTextSeekPosition.observedFrame(frame)) {
            s->testTextStatusArmed = true;
            test_text_status(s, 1, frame);
        }
        return;
    }
    if (s->testTextAwaitSeekFrame && s->testTextSeekPosition.observedFrame(frame)) {
        s->testTextSeekPosition.clear();
        s->testTextAwaitSeekFrame = false;
        s->testTextSurfaceSeekPending = false;
        s->testTextRestoreEnabled = true;
        s->testTextStatusArmed = true;
    }
    if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE")) {
        static int lastReason = -1;
        const int reason = (!s->testTextRestoreEnabled ? 1 : 0) | (!s->testTextActive ? 2 : 0) |
            (s->cacheFallback.recovery ? 4 : 0) | (!s->hooks || !s->hooks->testTextOrigin ||
                !s->hooks->testTextOrigin->ready() ? 8 : 0) | (!s->pipeline ? 16 : 0) |
            (s->subtitles.operation ? 32 : 0) | (s->subtitles.selected < 0 ||
                s->subtitles.selected >= PlaybackSubtitles::EXTERNAL_TRACK ||
                !s->subtitles.canShow(s->subtitles.selected) ? 64 : 0) | (frame < 0 ? 128 : 0);
        if (reason != lastReason) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe",
                "event=gate reason=%d selected=%d frame_ns=%lld",
                reason, s->subtitles.selected, static_cast<long long>(frame));
            std::fprintf(stderr, "TEXT_PROBE gate=%d selected=%d frame=%lld\n", reason,
                s->subtitles.selected, static_cast<long long>(frame));
            lastReason = reason;
        }
    }
    if (!s->testTextRestoreEnabled || !s->testTextActive || s->cacheFallback.recovery || !s->hooks || !s->pipeline ||
        s->subtitles.operation || s->subtitles.selected < 0 ||
        s->subtitles.selected >= PlaybackSubtitles::EXTERNAL_TRACK ||
        !s->subtitles.canShow(s->subtitles.selected) || frame < 0) return;
    if (!s->testTextRecoveryStarted) {
        s->testTextRecovery->activate();
        s->testTextRecoveryStarted = true;
    }
    auto capture = std::atomic_load(&s->hooks->testTextIndex);
    GstPad* pad = nullptr;
    g_signal_emit_by_name(s->pipeline, "get-text-pad", s->subtitles.selected, &pad);
    gchar* id = pad ? gst_pad_get_stream_id(pad) : nullptr;
    if (pad) gst_object_unref(pad);
    SessionSubtitleRecovery::Observation observation;
    observation.generation = s->generation;
    observation.track = s->subtitles.selected;
    observation.trackConfirmed = true;
    observation.frameNs = frame;
    observation.cueVisible = !cue.empty();
    if (id) observation.streamId = id;
    g_free(id);
    observation.index = capture ? capture->snapshot() : nullptr;
    const auto& origin = s->hooks->testTextOrigin;
    if (origin && origin->ready())
        observation.origin = {true, origin->uri(), origin->etag(), origin->size()};
    auto result = s->testTextRecovery->observe(observation);
    if (result.state == SessionSubtitleRecovery::State::SampleReady) {
        const bool applied = s->subtitles.injectTimedText(result.track, result.sample.startNs, result.sample.endNs,
            result.data.data(), result.data.size());
        s->testTextRecovery->sampleApplied(applied);
        test_text_status(s, applied ? 0 : 1, frame);
    } else if (result.state == SessionSubtitleRecovery::State::Confirmed) test_text_status(s, 0, frame);
    else if (result.state == SessionSubtitleRecovery::State::Unconfirmed) test_text_status(s, 1, frame);
}
#endif

void observe_subtitle_recovery(Session* s) {
    if (s->cacheFallback.recovery) return;
    if (!s->subtitleRecovery || !s->hooks || !s->pipeline || !s->window) return;
    const gint64 frame = PlaybackSubtitles::outputFramePosition(s->videoSink);
    if (s->subtitleAwaitFrame) {
        if (s->subtitleSeekPosition.consume(frame)) {
            s->subtitleAwaitFrame = !s->subtitleSeekPosition.empty();
            s->subtitleRecovery->activate();
            s->subtitleRecoveryActive = true;
        } else if (!s->subtitleRecoveryActive) return;
    }
    if (!s->subtitleRecoveryActive || frame < 0) return;
    if (s->subtitleSeekPosition.overflowed() && s->subtitleSeekPosition.empty()) {
        s->subtitleRecovery->cancel();
        gint64 start = -1, end = -1, cueFrame = -1;
        const auto cue = s->subtitles.cue(s->videoSink, start, end, cueFrame);
        report_subtitle_notice(s, !cue.empty() && cueFrame == frame ? 0 : 1, frame);
        return;
    }
    const int track = s->subtitles.selected;
    if (track < 0 || track >= PlaybackSubtitles::EXTERNAL_TRACK || s->subtitles.operation) return;
    gint64 start = -1, end = -1, cueFrame = -1;
    const auto cue = s->subtitles.cue(s->videoSink, start, end, cueFrame);
    SessionSubtitleRecovery::Observation observation;
    observation.generation = s->generation;
    observation.track = track;
    observation.trackConfirmed = s->subtitles.canShow(track);
    observation.frameNs = frame;
    observation.cueVisible = !cue.empty() && cueFrame == frame;
    if (observation.trackConfirmed) {
        GstPad* pad = nullptr;
        g_signal_emit_by_name(s->pipeline, "get-text-pad", track, &pad);
        gchar* id = pad ? gst_pad_get_stream_id(pad) : nullptr;
        if (id) observation.streamId = id;
        g_free(id);
        if (pad) gst_object_unref(pad);
    }
    auto capture = std::atomic_load(&s->hooks->subtitleIndex);
    observation.index = capture ? capture->snapshot() : nullptr;
    const auto& origin = s->hooks->subtitleOrigin;
    if (origin && origin->ready()) observation.origin = {true, origin->uri(), origin->etag(), origin->size()};
    auto result = s->subtitleRecovery->observe(observation);
    if (result.state == SessionSubtitleRecovery::State::SampleReady) {
        const gint64 currentFrame = PlaybackSubtitles::outputFramePosition(s->videoSink);
        if (currentFrame < result.sample.startNs || currentFrame >= result.sample.endNs) {
            s->subtitleRecovery->activate();
            return;
        }
        const bool applied = s->subtitles.canShow(track) && s->subtitles.injectTimedText(track,
            result.sample.startNs, result.sample.endNs, result.data.data(), result.data.size());
        s->subtitleRecovery->sampleApplied(applied);
        report_subtitle_notice(s, applied ? 0 : 1, currentFrame);
    } else if (result.state == SessionSubtitleRecovery::State::Confirmed) report_subtitle_notice(s, 0, frame);
    else if (result.state == SessionSubtitleRecovery::State::Unconfirmed) report_subtitle_notice(s, 1, frame);
}

gboolean subtitle_tick(gpointer data) {
    auto* s = static_cast<Session*>(data);
    if (!s->pipeline || s->cacheFallback.recovery) return G_SOURCE_CONTINUE;
    if (s->prepared && s->window) s->subtitles.restoreGraphTrack(s->pipeline);
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testTextSurfaceTrackPending ||
        (g_strcmp0(g_getenv("PLAYBACK_TEST_EMBEDDED_RESET_GRAPH"), "1") == 0 &&
         g_strcmp0(g_getenv("PLAYBACK_TEST_FORMAL_FALLBACK"), "1") != 0)) {
        if (!(s->testTextSurfaceTrackPending &&
              g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_SURFACE_NO_CONFIRM"), "1") == 0))
            s->subtitles.testConfirmRestoredTrack();
        if (s->testTextSurfaceTrackPending && s->subtitles.canShow(s->subtitles.selected))
            s->testTextSurfaceTrackPending = false;
    }
#endif
    int result = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    // Deterministically exercise a Surface change while the second selection
    // is pending; the gate is confined to the isolated test process.
    if (!(g_strcmp0(g_getenv("PLAYBACK_TEST_SURFACE_HOLD_SELECTION"), "1") == 0 &&
          s->subtitles.operation == 2 && !s->testCachePendingSubtitleRetried))
#endif
        result = s->subtitles.poll(s->pipeline);
    if (result) {
#if defined(PLAYBACK_DIAGNOSTICS)
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitles",
            "event=selection_result generation=%" G_GINT64_FORMAT " id=%" G_GINT64_FORMAT " target=%d success=%d",
            s->generation, s->subtitles.operation, s->subtitles.target, result > 0);
#endif
        emit(s, s->generation, SUBTITLE_SELECTED, s->subtitles.operation,
            result > 0 ? s->subtitles.target : -2,
            result > 0 ? "" : "subtitle stream selection not confirmed");
        s->subtitles.operation = 0;
        if (s->subtitleRecovery) {
            cancel_subtitle_recovery(s);
            if (result > 0 && s->subtitles.selected >= 0 &&
                s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK) {
                s->subtitleRecovery->activate();
                s->subtitleRecoveryActive = true;
            }
        }
    }
    try { observe_subtitle_recovery(s); } catch (...) { /* Subtitle recovery is nonfatal. */ }
    gint64 start, end, framePosition;
    auto cue = s->subtitles.cue(s->videoSink, start, end, framePosition);
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testTextActive) {
        try {
            if (s->testTextSurfaceTrackPending && framePosition < 0)
                framePosition = PlaybackSubtitles::testOutputPosition(s->videoSink);
            test_restore_text(s, framePosition, cue);
            cue = s->subtitles.cue(s->videoSink, start, end, framePosition);
        } catch (...) { /* Experimental text restore must not stop playback. */ }
    }
#endif
    report_subtitle_cue(s, cue, start, end, framePosition);
    return G_SOURCE_CONTINUE;
}

#ifdef PLAYBACK_DIAGNOSTICS
// Test-process probe only: determine whether this actual pipeline can report time
// ranges. Never infer a media-time range from queue fill or byte percentages.
void probe_buffer_ranges(Session* s) {
    if (!s->pipeline || g_strcmp0(g_getenv("PLAYBACK_TEST_BUFFER_QUERY"), "1") != 0) return;
    auto inspect = [](GstElement* element, const char* label) {
        GstQuery* query = gst_query_new_buffering(GST_FORMAT_TIME);
        const gboolean ok = gst_element_query(element, query);
        GstFormat format = GST_FORMAT_UNDEFINED;
        gint64 start = -1, stop = -1;
        gst_query_parse_buffering_range(query, &format, &start, &stop, nullptr);
        const guint count = gst_query_get_n_buffering_ranges(query);
        __android_log_print(ANDROID_LOG_INFO, "PlaybackBufferProbe",
            "element=%s ok=%d format=%d start_ns=%lld end_ns=%lld ranges=%u",
            label, ok, format, static_cast<long long>(start), static_cast<long long>(stop), count);
        gst_query_unref(query);
    };
    inspect(s->pipeline, "playbin");
    GstIterator* iterator = gst_bin_iterate_recurse(GST_BIN(s->pipeline));
    GValue item = G_VALUE_INIT;
    while (gst_iterator_next(iterator, &item) == GST_ITERATOR_OK) {
        auto* element = GST_ELEMENT(g_value_get_object(&item));
        GstElementFactory* factory = gst_element_get_factory(element);
        const char* name = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : "";
        if (g_strcmp0(name, "queue2") == 0 || g_strcmp0(name, "multiqueue") == 0 ||
            g_strcmp0(name, "qtdemux") == 0) inspect(element, name);
        g_value_reset(&item);
    }
    if (G_IS_VALUE(&item)) g_value_unset(&item);
    gst_iterator_free(iterator);
    gint64 position = -1;
    PlaybackBufferedTimeline::Range range;
    if (s->bufferTimeline && gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position) &&
        s->bufferTimeline->range(position, range))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackBufferProbe",
            "element=demux_coverage position_ns=%lld start_ns=%lld end_ns=%lld sequence=%u",
            static_cast<long long>(position), static_cast<long long>(range.startNs),
            static_cast<long long>(range.endNs), range.sequence);
    else __android_log_print(ANDROID_LOG_INFO, "PlaybackBufferProbe", "element=demux_coverage unknown=1%s",
        s->bufferTimeline ? s->bufferTimeline->debug().c_str() : "");
}
#endif

void report_buffered_range(Session* s) {
    gint64 start = -1, end = -1, position = -1;
    PlaybackBufferedTimeline::Range range;
    if (s->bufferTimeline && s->window && s->prepared &&
        gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position) &&
        s->bufferTimeline->range(position, range)) {
        // Round inward so a fractional packet is never presented as fully received.
        start = range.startNs / GST_MSECOND + (range.startNs % GST_MSECOND != 0);
        end = range.endNs / GST_MSECOND;
        if (s->knownDurationMs > 0) end = MIN(end, s->knownDurationMs);
        if (start >= end) start = end = -1;
    }
    if (start == s->lastBufferStart && end == s->lastBufferEnd) return;
    s->lastBufferStart = start; s->lastBufferEnd = end;
    const std::string epoch = std::to_string(s->bufferEpoch);
    emit(s, s->generation, BUFFERED_RANGE, start, end, epoch.c_str());
}

std::string session_candidate_ranges(const std::shared_ptr<SessionMediaIndex>& index,
                                     const std::shared_ptr<SessionCacheCoordinator>& cache,
                                     bool* unavailable = nullptr) {
    if (unavailable) *unavailable = false;
    if (!index || !cache) return {};
    index->requestProjection(cache);
    SessionMediaIndex::Projection projection;
    SessionByteCache::Snapshot snapshot;
    if (!index->projection(projection)) {
        if (unavailable) *unavailable = true;
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            std::fprintf(stderr, "CACHE_RANGE_UNAVAILABLE reason=index\n");
#endif
        return {};
    }
    if (!cache->trySnapshot(snapshot)) {
        if (unavailable) *unavailable = true;
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            std::fprintf(stderr, "CACHE_RANGE_UNAVAILABLE reason=bytes\n");
#endif
        return {};
    }
    if (snapshot.ranges.size() > 4096) return {};
    std::vector<SessionTimelineMap::ByteRange> bytes;
    bytes.reserve(snapshot.ranges.size());
    for (const auto& range : snapshot.ranges) bytes.push_back({range.start, range.end});
    if (!projection.rangeEvidence) return {};
    const auto valid = SessionTimelineMap::validateEvidence(*projection.rangeEvidence, bytes);
#ifdef PLAYBACK_DIAGNOSTICS
    if (valid.empty() && g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
        std::fprintf(stderr, "CACHE_RANGE_UNAVAILABLE reason=evidence evidence=%zu bytes=%zu\n",
                     projection.rangeEvidence->size(), snapshot.ranges.size());
#endif
    if (valid.size() > 256) return {};
    std::string ranges;
    for (const auto& range : valid) {
        const auto start = range.startNs / GST_MSECOND + (range.startNs % GST_MSECOND != 0);
        const auto end = range.endNs / GST_MSECOND;
        if (end > start) ranges += std::to_string(start) + ":" + std::to_string(end) + ";";
    }
    return ranges;
}

// Conservative cache coverage: unsupported or currently unverifiable data
// produces no advertised intervals. Availability can change after this snapshot.
void report_session_ranges(Session* s, bool isRetry = false);

gboolean retry_session_ranges(gpointer data) {
    auto* s = static_cast<Session*>(data);
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->testCoverageRetryHeld) std::fprintf(stderr, "CACHE_RETRY_TEST_FIRED\n");
    s->testCoverageRetryHeld = false;
#endif
    auto* completed = std::exchange(s->coverageRetrySource, nullptr);
    if (completed) g_source_unref(completed);
    report_session_ranges(s, true);
    return G_SOURCE_REMOVE;
}

void report_session_ranges(Session* s, bool isRetry) {
    if (!s->hooks || !s->coverageSource || !s->hooks->formalCache || !s->hooks->mediaIndex) return;
    auto& hooks = *s->hooks;
    if (!isRetry) s->coverageRetries = 0;
    std::string ranges;
    bool unavailable = false;
    try { ranges = session_candidate_ranges(hooks.mediaIndex, hooks.cache, &unavailable); }
    catch (...) { ranges.clear(); }
#ifdef PLAYBACK_DIAGNOSTICS
    bool testHoldRetry = false;
    char testRetryArm[128], testRetryScheduled[128];
    if (g_getenv("PLAYBACK_TEST_COVERAGE_RETRY_GATE") && !isRetry && !s->coverageRetrySource &&
        !hooks.mediaRanges.empty()) {
        std::snprintf(testRetryArm, sizeof(testRetryArm), "/data/local/tmp/playback-retry-%ld.arm", static_cast<long>(getpid()));
        std::snprintf(testRetryScheduled, sizeof(testRetryScheduled), "/data/local/tmp/playback-retry-%ld.scheduled", static_cast<long>(getpid()));
        if (access(testRetryArm, F_OK) == 0) {
            unlink(testRetryArm);
            ranges.clear();
            unavailable = true;
            testHoldRetry = true;
        }
    }
#endif
    if (ranges != hooks.mediaRanges) {
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
            std::fprintf(stderr, "CACHE_RANGE_PUBLISH monotonic_us=%lld empty=%d retry=%d\n",
                         static_cast<long long>(g_get_monotonic_time()), ranges.empty(), isRetry);
#endif
        hooks.mediaRanges = ranges;
        emit(s, s->generation, SESSION_CACHE_RANGES, 0, 0, ranges.c_str());
    }
    // A busy try-lock is not evidence that bytes disappeared. Withdraw any
    // unverified range immediately, then retry promptly without blocking the
    // control thread. Bound retries; the normal tick handles longer failures.
    if (unavailable && !s->coverageRetrySource && s->coverageRetries < 3) {
        ++s->coverageRetries;
        unsigned retryMs = 10;
#ifdef PLAYBACK_DIAGNOSTICS
        if (testHoldRetry) retryMs = 2000;
#endif
        s->coverageRetrySource = g_timeout_source_new(retryMs);
        if (s->coverageRetrySource) {
            g_source_set_callback(s->coverageRetrySource, retry_session_ranges, s, nullptr);
            if (!g_source_attach(s->coverageRetrySource, s->context)) {
                g_source_unref(s->coverageRetrySource);
                s->coverageRetrySource = nullptr;
            }
#ifdef PLAYBACK_DIAGNOSTICS
            else if (testHoldRetry) {
                s->testCoverageRetryHeld = true;
                if (auto* marker = std::fopen(testRetryScheduled, "w")) std::fclose(marker);
                std::fprintf(stderr, "CACHE_RETRY_TEST_SCHEDULED\n");
            }
#endif
        }
    }
}

gboolean tick(gpointer data) {
    auto* s = static_cast<Session*>(data);
#ifdef PLAYBACK_DIAGNOSTICS
    // Test only: an indexed caching policy cannot make safe progress on an
    // unsupported format. Exercise ordinary network recovery before trying
    // to play, rather than leaving the segmented writer waiting indefinitely.
    if (g_getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_START") &&
        (s->wantsPlay || g_getenv("PLAYBACK_TEST_UNSUPPORTED_INDEX_PAUSED")) && s->prepared &&
        !s->cacheFallback.recovery && !s->testDemandAttempted && s->hooks &&
        s->hooks->cache && s->hooks->mediaIndex) {
        size_t video = 0, audio = 0;
        if (s->hooks->mediaIndex->status(video, audio) == SessionMediaIndex::Status::Unsupported &&
            test_begin_indexed_demand(s, 0)) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_unsupported_index_start");
        }
    }
    // Keep the test probe active even when upstream buffering is 100% and the
    // normal cache gate is skipped; this is not a production scheduler.
    if (g_getenv("PLAYBACK_TEST_PROTECT_CURRENT_GOP") && s->pipeline && s->window && s->prepared &&
        s->wantsPlay && !s->scrub.active() && !s->pendingStartSeek && !s->cacheFallback.recovery &&
        s->hooks && s->hooks->cache && s->hooks->mediaIndex) {
        try {
            SessionMediaIndex::Projection projection;
            if (s->hooks->mediaIndex->projection(projection))
                test_protect_current_gop(s, projection, PlaybackFrameStep::displayedPosition(s->videoSink));
        } catch (...) { /* Diagnostic observation must not abort playback. */ }
    }
    if (s->pipeline && s->hooks && s->hooks->cache &&
        g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE") &&
        (g_getenv("PLAYBACK_TEST_MULTIQUEUE_TIME_CAP") || g_getenv("PLAYBACK_TEST_OBSERVE_QUEUE")) &&
        g_get_monotonic_time() - s->testLastQueueTraceUs >= G_USEC_PER_SEC) {
        s->testLastQueueTraceUs = g_get_monotonic_time();
        gint selected = -1;
        g_object_get(s->pipeline, "current-audio", &selected, nullptr);
        GstPad* selectedPad = nullptr;
        if (selected >= 0 && g_signal_lookup("get-audio-pad", G_OBJECT_TYPE(s->pipeline)))
            g_signal_emit_by_name(s->pipeline, "get-audio-pad", selected, &selectedPad);
        gchar* selectedStream = selectedPad ? gst_pad_get_stream_id(selectedPad) : nullptr;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
            "event=test_selected_audio selected=%d pending=%d stream=%s", selected,
            s->audioSelection.active(), selectedStream ? selectedStream : "unknown");
        g_free(selectedStream);
        if (selectedPad) gst_object_unref(selectedPad);
        trace_cache_multiqueue_levels(s);
    }
#endif
    report_session_ranges(s);
    if (s->surfaceExposePending && s->videoSink && s->window) {
        gst_video_overlay_expose(GST_VIDEO_OVERLAY(s->videoSink));
        if (++s->surfaceExposeAttempts >= 8) s->surfaceExposePending = false;
    }
    if (s->pipeline && s->window && s->pendingStartSeek && !s->cacheFallback.recovery) {
        GstState current = GST_STATE_NULL;
        const auto change = gst_element_get_state(s->pipeline, &current, nullptr, 0);
        if (change != GST_STATE_CHANGE_FAILURE && current < GST_STATE_PAUSED)
            gst_element_set_state(s->pipeline, GST_STATE_PAUSED);
    }
    if (s->pipeline && s->window && s->prepared && s->pendingStartSeek)
        complete_pending_start_seek(s, false, "tick");
    if (s->pipeline && s->wantsPlay && !s->scrub.active() && !s->cacheFallback.recovery && s->buffering < 100) {
        const bool wasReady = s->cacheGateActive;
        const bool ready = playback_buffer_ready(s);
        if (wasReady != ready) {
            apply_desired_state(s, ready);
            if (s->pipeline && !ready) phase(s, BUFFERING_PHASE);
        }
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (s->hooks && !s->hooks->testTextIndexReported &&
        s->pipeline && s->subtitles.selected >= 0 && s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK) {
        auto capture = std::atomic_load(&s->hooks->testTextIndex);
        auto index = capture ? capture->snapshot() : nullptr;
        if (index) {
            GstPad* pad = nullptr;
            g_signal_emit_by_name(s->pipeline, "get-text-pad", s->subtitles.selected, &pad);
            gchar* stream = pad ? gst_pad_get_stream_id(pad) : nullptr;
            if (stream) {
                SessionTextIndex::Sample sample{};
                const auto result = index->find(s->generation, stream, 220 * GST_SECOND, sample);
                s->hooks->testTextIndexReported = true;
                emit(s, s->generation, TEST_TEXT_INDEX,
                    result == SessionTextIndex::Result::Found ? static_cast<jlong>(sample.offset) : -1,
                    result == SessionTextIndex::Result::Found ? static_cast<jlong>(sample.size) : -1);
            }
            g_free(stream);
            if (pad) gst_object_unref(pad);
        }
    }
    probe_buffer_ranges(s);
    if (s->hooks && s->hooks->testMediaIndex && !s->hooks->testMediaIndexReported) {
        size_t video = 0, audio = 0;
        const auto status = s->hooks->testMediaIndex->status(video, audio);
        if (status != SessionMediaIndex::Status::Pending) {
            s->hooks->testMediaIndexReported = true;
            emit(s, s->generation, TEST_MEDIA_INDEX,
                 status == SessionMediaIndex::Status::Ready ? static_cast<jlong>(video) : -1,
                 static_cast<jlong>(audio));
        }
    }
    if (s->hooks && s->hooks->testMediaIndex && s->hooks->testMediaIndexReported) {
        try {
            auto& hooks = *s->hooks;
            if (g_getenv("PLAYBACK_TEST_CACHE_ONLY_ACCESS") || g_getenv("PLAYBACK_TEST_OVERFLOW_FALLBACK")) {
                uint64_t count = 0, bytes = 0, oversized = 0, full = 0, allocation = 0;
                hooks.testMediaIndex->droppedWrites(count, bytes, oversized, full, allocation);
                const auto reasons = std::to_string(oversized) + "," + std::to_string(full) + "," + std::to_string(allocation);
                emit(s, s->generation, TEST_CACHE_WRITE_STATS, static_cast<jlong>(count), static_cast<jlong>(bytes), reasons.c_str());
            }
            if (!hooks.testProjectionHeldReported && hooks.testMediaIndex->projectionHeld()) {
                hooks.testProjectionHeldReported = true;
                emit(s, s->generation, TEST_PROJECTION_HELD);
            }
            const auto ranges = session_candidate_ranges(hooks.testMediaIndex, hooks.cache);
            if (ranges != hooks.testMediaRanges) {
                hooks.testMediaRanges = ranges;
                emit(s, s->generation, TEST_MEDIA_RANGES, 0, 0, ranges.c_str());
            }
        } catch (...) {
            if (!s->hooks->testMediaRanges.empty()) {
                s->hooks->testMediaRanges.clear();
                emit(s, s->generation, TEST_MEDIA_RANGES);
            }
        }
    }
#endif
    // During a seek, queries may report unknown duration/seekability; retain source facts.
    if (s->scrub.active()) return G_SOURCE_CONTINUE;
    if (s->pipeline) {
        query_media(s);
        report_buffered_range(s);
        query_decoders(s);
        report_audio_tracks(s);
        if (!s->live && s->prepared) {
            s->subtitles.ready();
            const auto tracks = s->subtitles.tracks(s->pipeline);
            if (tracks != s->subtitleTracksReport) {
                s->subtitleTracksReport = tracks;
                emit(s, s->generation, SUBTITLE_TRACKS, 0, 0, tracks.c_str());
            }
        }
        if (s->audioSelection.active() && !s->audioSelectionSource) poll_audio_selection(s);
        const std::string info = playback_media_info(s->pipeline, s->videoSink, s->audioSink, s->live);
        if (info != s->mediaInfoReport) {
            s->mediaInfoReport = info;
            emit(s, s->generation, MEDIA_INFO, 0, 0, info.c_str());
        }
        emit(s, s->generation, FRAMES, s->frameFilter ? playback_grayscale_frames(s->frameFilter) : 0, s->droppedFrames);
        s->diagnostics.sample(s->pipeline, s->rate, s->buffering);
    }
    return G_SOURCE_CONTINUE;
}

gboolean poll_step(gpointer data) {
    auto* s = static_cast<Session*>(data);
    const auto result = s->step.poll(s->pipeline, s->videoSink);
    if (result == PlaybackFrameStep::Progress::WAITING) return G_SOURCE_CONTINUE;
    GSource* completed = std::exchange(s->stepSource, nullptr);
    g_source_unref(completed); // Context retains it until this callback returns REMOVE.
    if (result == PlaybackFrameStep::Progress::TIMED_OUT) {
        fail(s, STEP_UNAVAILABLE, "frame step did not preroll within 3 seconds");
    } else {
        query_media(s);
        if (s->subtitleRecovery && s->step.status == PlaybackFrameStep::COMPLETE &&
            s->subtitles.canShow(s->subtitles.selected) && s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK) {
            s->subtitleRecovery->activate();
            s->subtitleRecoveryActive = true;
        }
        emit(s, s->generation, STEP_CHANGED, s->step.status,
            GST_CLOCK_TIME_IS_VALID(s->step.framePosition) ? static_cast<jlong>(s->step.framePosition) : -1);
        s->diagnostics.marker(s->step.eos ? "step_end" : "step_complete",
            s->step.framePosition / GST_MSECOND, s->rate);
    }
    return G_SOURCE_REMOVE;
}

void report_scrub(Session* s) {
    gchar* detail = g_strdup_printf("%lld\t%lld\t%lld", static_cast<long long>(s->scrub.targetMs),
        GST_CLOCK_TIME_IS_VALID(s->scrub.framePosition) ? static_cast<long long>(s->scrub.framePosition) : -1LL,
        static_cast<long long>(s->scrub.revision));
    emit(s, s->generation, SCRUB_CHANGED, s->scrub.status, s->scrub.id, detail);
    g_free(detail);
}

void clear_scrub(Session* s) {
    if (s->scrubSource) {
        g_source_destroy(s->scrubSource);
        g_source_unref(s->scrubSource);
        s->scrubSource = nullptr;
    }
    const auto id = s->scrub.id;
    s->scrub.clear();
    if (id) emit(s, s->generation, SCRUB_CHANGED, 0, id);
}

gboolean poll_scrub(gpointer data) {
    auto* s = static_cast<Session*>(data);
    const auto result = s->scrub.poll(s->pipeline, s->videoSink, &s->interval, s->rate);
#ifdef PLAYBACK_DIAGNOSTICS
    if (result != PlaybackVideoScrub::Progress::WAITING &&
        g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
        __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
            "event=scrub_poll result=%d generation=%lld loop_seq=%u scrub=%d target_ms=%lld wants_play=%d",
            static_cast<int>(result), static_cast<long long>(s->generation), s->interval.sequence,
            s->scrub.status, static_cast<long long>(s->scrub.targetMs), s->wantsPlay);
#endif
    if (result == PlaybackVideoScrub::Progress::WAITING) return G_SOURCE_CONTINUE;
    if (result == PlaybackVideoScrub::Progress::UPDATED) {
        report_scrub(s);
        return G_SOURCE_CONTINUE;
    }
    GSource* completed = std::exchange(s->scrubSource, nullptr);
    g_source_unref(completed);
    if (result == PlaybackVideoScrub::Progress::FAILED) {
        fail(s, SCRUB_UNAVAILABLE, "video scrub seek rejected");
    } else {
#ifdef PLAYBACK_DIAGNOSTICS
        // Only a completed final preroll can restart the selected-track probe.
        // Each drag command cancelled any older fetch above; a cancelled drag
        // leaves the probe disabled and must not restore an obsolete result.
        if (s->testTextActive && g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_SCRUB_RESTORE"), "1") == 0 &&
            s->scrub.status == PlaybackVideoScrub::COMPLETE &&
            s->subtitles.canShow(s->subtitles.selected)) {
            s->testTextRestoreEnabled = true;
            s->testTextStatusArmed = true;
        }
        if (s->testTextActive && g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
        {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=scrub status=%d selected=%d enabled=%d",
                s->scrub.status, s->subtitles.selected, s->testTextRestoreEnabled);
            std::fprintf(stderr, "TEXT_PROBE scrub=%d selected=%d enabled=%d\n",
                s->scrub.status, s->subtitles.selected, s->testTextRestoreEnabled);
        }
#endif
        SessionResumePosition nextSubtitlePosition;
        guint32 nextSequence = GST_SEQNUM_INVALID;
        const bool subtitleArmed = s->interval.active() &&
            arm_subtitle_segment(s, s->interval.startMs, nextSubtitlePosition, nextSequence);
        const auto continuation = s->interval.resumeDeferred(s->pipeline, nextSequence);
        if (continuation == PlaybackSegmentLoop::Continuation::QUEUED && subtitleArmed) {
            s->subtitleSeekPosition.append(nextSubtitlePosition);
            s->subtitleAwaitFrame = true;
        }
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
            __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace", "event=deferred_result result=%d next_seq=%u",
                static_cast<int>(continuation), s->interval.sequence);
#endif
        if (!handle_loop_continuation(s, continuation)) return G_SOURCE_REMOVE;
        if (continuation == PlaybackSegmentLoop::Continuation::IGNORED && s->subtitleRecovery &&
            s->scrub.status == PlaybackVideoScrub::COMPLETE &&
            s->subtitles.canShow(s->subtitles.selected) && s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK) {
            s->subtitleRecovery->activate();
            s->subtitleRecoveryActive = true;
        }
        report_scrub(s);
        query_media(s);
        s->diagnostics.marker("scrub_complete", s->scrub.targetMs, s->rate);
        desired_state(s);
    }
    return G_SOURCE_REMOVE;
}

void start_scrub_poll(Session* s) {
    if (s->cacheFallback.recovery) return;
    if (s->scrubSource) return;
    s->scrubSource = g_timeout_source_new(20);
    g_source_set_callback(s->scrubSource, poll_scrub, s, nullptr);
    g_source_attach(s->scrubSource, s->context);
}

// Keep GPU processing in the video output chain. playbin's video-filter property would add a
// CPU videoconvert ahead of it. glcolorconvert keeps compatible OES textures and
// supplies RGBA 2D for grayscale and software formats that need conversion.
std::string video_output_description(int effect, bool requireHardwareTexture) {
    std::string description;
    if (requireHardwareTexture) description += "capsfilter caps=\"video/x-raw(memory:GLMemory),format=RGBA\" ! ";
    description += "glupload ! glcolorconvert ! "
        "playbackgrayscale name=nativefilter enabled=";
    description += effect == 1 ? "true ! " : "false ! ";
    description += "glimagesink name=video rotate-method=automatic";
    return description;
}

#ifdef PLAYBACK_DIAGNOSTICS
gboolean invalidate_test_coverage(gpointer data) {
    auto* s = static_cast<Session*>(data);
    emit(s, s->generation, TEST_COVERAGE_INVALIDATED);
    if (s->hooks && !s->hooks->testMediaRanges.empty()) {
        s->hooks->testMediaRanges.clear();
        emit(s, s->generation, TEST_MEDIA_RANGES);
    }
    return G_SOURCE_CONTINUE;
}
#endif

gboolean invalidate_session_coverage(gpointer data) {
    auto* s = static_cast<Session*>(data);
    // Withdraw affected GOPs immediately; independent cached GOPs can remain
    // visible only when their complete byte evidence is still available.
    report_session_ranges(s);
    if (s->pipeline && s->wantsPlay && s->buffering < 100 && s->cacheGateActive) {
        const bool ready = playback_buffer_ready(s);
        if (!ready) {
            apply_desired_state(s, false);
            if (s->pipeline) phase(s, BUFFERING_PHASE);
        }
    }
    return G_SOURCE_CONTINUE;
}

void load(Session* s, Command* command) {
    clear_pipeline(s);
    s->generation = command->generation;
    s->bufferEpoch = 0;
    s->subtitleSelectionVersion = 0;
    s->wantsPlay = command->play;
    s->live = command->test;
    s->startPositionMs = command->positionMs;
    s->pendingStartSeek = command->positionMs > 0;
    const bool network = !command->test && command->fd < 0 &&
        (g_str_has_prefix(command->uri.c_str(), "http://") ||
         g_str_has_prefix(command->uri.c_str(), "https://"));
    s->hooks = std::make_unique<PipelineContext>(s, s->generation, command->mode, network,
                                                  command->networkBufferTargetMs);
    if (command->sessionCacheCapacity) {
        if (!network || command->sessionCacheDirectory.empty()) {
            fail(s, PIPELINE_FAILED, "session cache requires network media and a cache directory");
            return;
        }
        bool cacheAttached = false;
        auto cacheFailure = SessionCacheCoordinator::Failure::StorageUnavailable;
        try {
            std::shared_ptr<SessionCoverageSignal> signal;
            try { signal = std::make_shared<SessionCoverageSignal>(s->context); }
            catch (...) { /* Continue playback without candidate ranges. */ }
            auto cache = std::make_shared<SessionCacheCoordinator>(command->sessionCacheCapacity, signal);
            if (cache->attachTemporaryFile(command->sessionCacheDirectory)) {
                s->hooks->cacheDirectory = command->sessionCacheDirectory;
                s->hooks->cache = std::move(cache);
                s->hooks->formalCache = true;
                if (signal) {
                    try {
                        auto index = std::make_shared<SessionMediaIndex>();
                        auto* source = playback_coverage_source(signal.get(), s->context,
                                                                 invalidate_session_coverage, s);
                        if (source) {
                            s->coverageSource = source;
                            s->hooks->coverageSignal = std::move(signal);
                            s->hooks->mediaIndex = std::move(index);
                            s->hooks->cache->setWriteObserver(s->hooks->mediaIndex);
                        }
                    } catch (...) {
                        clear_session_coverage(s);
                        s->hooks->mediaIndex.reset();
                        /* Optional indexing failure leaves coverage unknown. */
                    }
                }
                cacheAttached = true;
            }
        } catch (const std::exception&) {
            clear_session_coverage(s);
            s->hooks->cache.reset();
            s->hooks->cacheDirectory.clear();
            s->hooks->formalCache = false;
            cacheFailure = SessionCacheCoordinator::Failure::Internal;
        }
        // A local store is optional. Report why it was unavailable while using
        // the ordinary network graph; actual source errors remain source errors.
        emit(s, s->generation, SESSION_CACHE_STATUS, cacheAttached ? 1 : 2,
             cacheAttached ? 0 : static_cast<jlong>(cacheFailure));
    }
    bool useSubtitleRecovery = network;
#ifdef PLAYBACK_DIAGNOSTICS
    // The existing isolated diagnostic exercises the same coordinator through
    // its own controlled source, never two independent fetches at once.
    if (g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_RESTORE"), "1") == 0) useSubtitleRecovery = false;
#endif
    if (useSubtitleRecovery) {
        try {
            if (!s->textFetch) s->textFetch = std::make_unique<SessionTextFetchWorker>(makeSessionTextFetchTransport());
            s->subtitleRecovery = std::make_unique<SessionSubtitleRecovery>(*s->textFetch);
            s->hooks->subtitleIndex = std::make_shared<SessionTextIndexCapture>(s->generation);
            s->hooks->subtitleOrigin = std::make_unique<SessionTextOrigin>(command->uri);
        } catch (...) { /* Missing optional metadata/fetch work never blocks playback. */ }
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (network && g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_RESTORE"), "1") == 0) {
        try {
            if (!s->textFetch) s->textFetch = std::make_unique<SessionTextFetchWorker>(makeSessionTextFetchTransport());
            s->testTextRecovery = std::make_unique<SessionSubtitleRecovery>(*s->textFetch);
            s->testTextActive = true;
        }
        catch (...) { /* Test will observe missing text. */ }
    }
    if (network && g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INDEX_CAPTURE"), "1") == 0) {
        try { s->hooks->testTextIndex = std::make_shared<SessionTextIndexCapture>(s->generation); }
        catch (...) { /* Test will observe missing index. */ }
    }
    if (network && g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_ORIGIN"), "1") == 0) {
        try { s->hooks->testTextOrigin = std::make_unique<SessionTextOrigin>(command->uri); }
        catch (...) { /* Test will observe missing identity. */ }
    }
    // Isolated shell verifier only. The production API does not enable this
    // until fallback and reusable media-time ranges are integrated.
    const char* cacheDirectory = network && !command->sessionCacheCapacity ? g_getenv("PLAYBACK_TEST_SESSION_CACHE_DIR") : nullptr;
    if (cacheDirectory && cacheDirectory[0] == '/') {
        try {
            size_t testCapacity = 512ull * 1024 * 1024;
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_SMALL_CACHE"), "1") == 0)
                testCapacity = 2ull * 1024 * 1024;
            std::shared_ptr<SessionCoverageSignal> signal;
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_MEDIA_INDEX"), "1") == 0)
                signal = std::make_shared<SessionCoverageSignal>(s->context);
            auto cache = std::make_shared<SessionCacheCoordinator>(testCapacity, signal);
            if (cache->attachTemporaryFile(cacheDirectory)) {
                s->hooks->cache = std::move(cache);
                s->hooks->cacheDirectory = cacheDirectory;
                s->hooks->testCoverageSignal = std::move(signal);
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "generation=%lld event=cache_enabled",
                    static_cast<long long>(s->generation));
                emit(s, s->generation, TEST_CACHE_STATE, 1);
            }
        } catch (const std::exception&) {
            s->hooks->cache.reset();
        }
    }
    if (s->hooks->cache && g_strcmp0(g_getenv("PLAYBACK_TEST_MEDIA_INDEX"), "1") == 0) {
        try {
            auto index = std::make_shared<SessionMediaIndex>();
            s->testCoverageSource = playback_coverage_source(s->hooks->testCoverageSignal.get(), s->context,
                                                              invalidate_test_coverage, s);
            if (s->testCoverageSource) {
                s->hooks->cache->setWriteObserver(index);
                s->hooks->testMediaIndex = std::move(index);
            }
        }
        catch (const std::exception&) { /* The player remains usable without an index. */ }
    }
#endif
    if (!command->test && command->fd < 0 && !command->uri.empty()) {
        try {
            s->bufferTimeline = std::make_unique<PlaybackBufferedTimeline>();
            s->hooks->bufferTimeline = s->bufferTimeline.get();
        } catch (const std::exception&) {
            s->bufferTimeline.reset(); // Playback continues with unknown buffer range.
        }
    }
    s->diagnostics.begin(s->generation, command->mode, command->effect, command->test);
    phase(s, PREPARING);
    if (command->test) {
        std::string pipeline = "videotestsrc is-live=true ! video/x-raw,width=640,height=360,framerate=30/1 ! ";
        pipeline += "queue max-size-buffers=3 max-size-bytes=16777216 max-size-time=3000000000 ! ";
        pipeline += video_output_description(command->effect, false);
        pipeline += " audiotestsrc is-live=true volume=0.03 ! audioconvert ! audioresample ! volume name=master_volume ! playbackaaudiosink name=audio";
        GError* error = nullptr;
        s->pipeline = gst_parse_launch(pipeline.c_str(), &error);
        if (error || !s->pipeline) {
            if (error) g_error_free(error);
            fail(s, PIPELINE_FAILED, "diagnostic pipeline elements unavailable");
            return;
        }
        s->videoSink = gst_bin_get_by_name(GST_BIN(s->pipeline), "video");
        s->audioSink = gst_bin_get_by_name(GST_BIN(s->pipeline), "audio");
        s->frameFilter = gst_bin_get_by_name(GST_BIN(s->pipeline), "nativefilter");
    } else {
        s->pipeline = gst_element_factory_make("playbin", nullptr);
        if (!s->pipeline) { fail(s, PIPELINE_FAILED, "playbin unavailable"); return; }
        g_signal_connect(s->pipeline, "element-setup", G_CALLBACK(element_setup), s->hooks.get());
        g_signal_connect(s->pipeline, "source-setup", G_CALLBACK(source_setup), s->hooks.get());
        GError* outputError = nullptr;
        GstElement* output = gst_parse_bin_from_description(
            video_output_description(command->effect, command->mode == 1).c_str(), TRUE, &outputError);
        if (outputError || !output) {
            if (output) gst_object_unref(output);
            g_clear_error(&outputError);
            fail(s, OUTPUT_FAILED, "GPU video output unavailable");
            return;
        }
        gst_object_ref_sink(output);
        s->videoSink = gst_bin_get_by_name(GST_BIN(output), "video");
        s->frameFilter = gst_bin_get_by_name(GST_BIN(output), "nativefilter");
        g_object_set(s->pipeline, "video-sink", output, nullptr);
        gst_object_unref(output);
        GstElement* textOutput = s->subtitles.create(s->pipeline);
        if (!textOutput) { fail(s, OUTPUT_FAILED, "text output unavailable"); return; }
        g_object_set(s->pipeline, "text-sink", textOutput, nullptr);
        s->subtitles.bindBitmapOutput(s->videoSink);
        s->audioSink = gst_element_factory_make("playbackaaudiosink", nullptr);
        if (!s->audioSink) { fail(s, OUTPUT_FAILED, "AAudio sink unavailable"); return; }
        gst_object_ref_sink(s->audioSink);
        GstElement* audioOutput = playback_create_audio_output(s->audioSink);
        if (!audioOutput) { fail(s, PIPELINE_FAILED, "audio output compensation unavailable"); return; }
        gst_object_ref_sink(audioOutput);
        g_object_set(s->pipeline, "audio-sink", audioOutput, nullptr);
        gst_object_unref(audioOutput);
        if (!playback_configure_audio_selector(s->pipeline)) {
            fail(s, PIPELINE_FAILED, "audio stream selector unavailable"); return;
        }
        set_unsigned(G_OBJECT(s->pipeline), "buffer-size", MAX_BUFFER_BYTES);
        set_unsigned(G_OBJECT(s->pipeline), "buffer-duration", MAX_BUFFER_TIME);
        guint flags = 0;
        g_object_get(s->pipeline, "flags", &flags, nullptr);
        // GstPlayFlags in the locked playback plugin: DEINTERLACE, SOFT_COLORBALANCE.
        // This profile does not ship those optional processors; do not ask playbin to create
        // missing deinterlace/videobalance elements on every load. Grayscale is a separate filter.
        flags &= ~((1u << 9) | (1u << 10));
        flags |= (1u << 2); // The subtitle sink handles text and bitmap streams separately.
        // NATIVE_VIDEO: our output chain owns texture/color conversion; omit CPU vconv/vscale.
        flags |= (1u << 6);
        if (s->hooks->cache) flags |= (1u << 7); // DOWNLOAD backed by this source's bounded session cache
        g_object_set(s->pipeline, "flags", flags, nullptr);
        std::string uri = command->uri;
        if (command->fd >= 0) {
            s->sourceFd = std::exchange(command->fd, -1);
            uri = playback_uri_for_fd(s->sourceFd);
        }
#ifdef PLAYBACK_SMB_ENABLED
        else if (command->smbTarget) {
            uri = playback_smb_register(command->smbTarget);
            if (uri.empty()) { fail(s, PIPELINE_FAILED, "SMB source unavailable"); return; }
            s->smbUri = uri;
        }
#endif
        g_object_set(s->pipeline, "uri", uri.c_str(), nullptr);
    }
    s->diagnostics.attach(s->videoSink, s->audioSink);
    if ((s->hooks && s->hooks->formalCache)
#ifdef PLAYBACK_DIAGNOSTICS
        || g_getenv("PLAYBACK_TEST_CACHE_REQUIRE_AUDIO")
#endif
        ) {
        s->audioEvidence.attach(s->audioSink);
        if (s->hooks && s->hooks->formalCache && s->hooks->cache)
            s->initialCachePosition.armInitial(s->videoSink);
    }
    g_signal_connect(s->videoSink, "client-draw", G_CALLBACK(record_draw), s);
    if (command->test) {
        GstElement* volume = gst_bin_get_by_name(GST_BIN(s->pipeline), "master_volume");
        if (volume) {
            g_object_set(volume, "volume", s->volume, "mute", s->muted, nullptr);
            gst_object_unref(volume);
        }
    } else g_object_set(s->pipeline, "volume", s->volume, "mute", s->muted, nullptr);
    emit(s, s->generation, AUDIO_CHANGED, static_cast<jlong>(std::lround(s->volume * 10000)), s->muted);
    emit(s, s->generation, EFFECT_CHANGED, command->effect);
    gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(s->videoSink), reinterpret_cast<guintptr>(s->window));
    GstBus* bus = gst_element_get_bus(s->pipeline);
    s->busSource = gst_bus_create_watch(bus);
    g_source_set_callback(s->busSource, G_SOURCE_FUNC(bus_message), s, nullptr);
    g_source_attach(s->busSource, s->context);
    gst_object_unref(bus);
    if (!s->live) {
        s->subtitleSource = g_timeout_source_new(20);
        g_source_set_callback(s->subtitleSource, subtitle_tick, s, nullptr);
        g_source_attach(s->subtitleSource, s->context);
    }
    desired_state(s);
}

// A rate request has one owner on the control thread. During a transient
// PAUSED/PLAYING transition retain only the latest request; never acknowledge
// it until the pipeline actually accepts the instant-rate event.
enum class RateAttempt { Waiting, Finished };
RateAttempt attempt_pending_rate(Session* s) {
    if (!s->hasPendingRate) return RateAttempt::Finished;
    if (s->cacheFallback.recovery) return RateAttempt::Waiting;
    if (!s->pipeline || !s->prepared || s->live) {
        s->hasPendingRate = false;
        emit(s, s->generation, REJECTED, RATE_UNAVAILABLE, 0, "media is not ready for instant rate change");
        return RateAttempt::Finished;
    }
    if (s->scrub.active() || s->step.status == PlaybackFrameStep::STEPPING ||
        s->audioSelection.active() || s->subtitles.operation) return RateAttempt::Waiting;
    GstState state = GST_STATE_NULL;
    const auto status = gst_element_get_state(s->pipeline, &state, nullptr, 0);
    if (status == GST_STATE_CHANGE_ASYNC || (s->wantsPlay && s->buffering < 100))
        return RateAttempt::Waiting;
    if (status == GST_STATE_CHANGE_FAILURE || state < GST_STATE_PAUSED) {
        s->hasPendingRate = false;
        emit(s, s->generation, REJECTED, RATE_UNAVAILABLE, 0, "media is not ready for instant rate change");
        return RateAttempt::Finished;
    }
    const double requested = s->pendingRate;
    s->hasPendingRate = false;
    if (requested == s->rate) {
        emit(s, s->generation, RATE_CHANGED, static_cast<jlong>(s->rate * 1000));
        return RateAttempt::Finished;
    }
    gint64 position = -1;
    gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position);
    s->diagnostics.marker("rate_instant_request", position < 0 ? -1 : position / GST_MSECOND, requested);
    if (!playback_request_instant_rate(s->pipeline, requested)) {
        s->diagnostics.marker("rate_instant_rejected", -1, requested);
        emit(s, s->generation, REJECTED, RATE_UNAVAILABLE, 0, "source does not support instant rate change");
    } else {
        s->rate = requested;
        s->diagnostics.marker("rate_instant_accepted", position < 0 ? -1 : position / GST_MSECOND, s->rate);
        emit(s, s->generation, RATE_CHANGED, static_cast<jlong>(s->rate * 1000));
    }
    return RateAttempt::Finished;
}

gboolean poll_pending_rate(gpointer data) {
    auto* s = static_cast<Session*>(data);
    if (attempt_pending_rate(s) == RateAttempt::Waiting) return G_SOURCE_CONTINUE;
    if (auto* source = std::exchange(s->pendingRateSource, nullptr)) g_source_unref(source);
    return G_SOURCE_REMOVE;
}

#ifdef PLAYBACK_DIAGNOSTICS
void cancel_test_text_restore(Session* s) {
    if (s->testTextActive) {
        if (s->testTextStatus == 1) test_text_status(s, 0, -1);
        s->testTextRecovery->cancel();
        s->testTextSeekPosition.clear();
        s->testTextAwaitSeekFrame = false;
        s->testTextSurfaceSeekPending = false;
        s->testTextSurfaceTrackPending = false;
        s->testTextRestoreEnabled = s->testTextRecoveryStarted = false;
        s->testTextStatusArmed = false;
        s->testTextStatus = -1;
    }
}
#endif

void handle(Session* s, Command* command) {
    if (command->bufferEpoch >= 0) {
        s->bufferEpoch = command->bufferEpoch;
        s->lastBufferStart = s->lastBufferEnd = G_MININT64;
        if (s->bufferTimeline && (command->kind == SEEK || command->kind == LOOP ||
                command->kind == SCRUB_BEGIN || command->kind == SCRUB_TO || command->kind == SCRUB_END ||
                command->kind == SELECT_AUDIO || (command->kind == SURFACE && s->window != command->window) ||
                (command->kind == PLAY && s->step.status == PlaybackFrameStep::END_OF_MEDIA))) s->bufferTimeline->clear();
    }
    if (s->cacheFallback.recovery && command->kind == SEEK && !s->scrub.active()) {
#ifdef PLAYBACK_DIAGNOSTICS
        cancel_test_text_restore(s);
#endif
        if (s->interval.active() && !s->interval.wholeVideo) clear_loop(s);
        s->cacheFallback.target = s->interval.active() && s->interval.wholeVideo ?
            MIN(command->positionMs, s->interval.endMs - 1) : command->positionMs;
        if (s->cacheFallback.revision < G_MAXINT64) ++s->cacheFallback.revision;
        else fail(s, PIPELINE_FAILED, "cache fallback revision exhausted");
        return;
    }
    if (s->subtitles.operation && (command->kind == SEEK || command->kind == RATE ||
        command->kind == LOOP || command->kind == STEP || command->kind == SCRUB_BEGIN)) {
        if (command->kind == SCRUB_BEGIN) emit(s, s->generation, SCRUB_CHANGED, 0, command->endMs);
        emit(s, s->generation, REJECTED, SUBTITLE_UNAVAILABLE, 0, "subtitle selection in progress");
        return;
    }
    if (s->audioSelection.active() && (command->kind == SEEK || command->kind == RATE ||
        command->kind == LOOP || command->kind == STEP || command->kind == SCRUB_BEGIN)) {
        if (command->kind == SCRUB_BEGIN) emit(s, s->generation, SCRUB_CHANGED, 0, command->endMs);
        emit(s, s->generation, REJECTED, AUDIO_TRACK_UNAVAILABLE, 0, "audio track selection in progress");
        return;
    }
    if (s->scrub.active() && (command->kind == PLAY || command->kind == SEEK || command->kind == RATE ||
        command->kind == LOOP || command->kind == STEP)) {
        emit(s, s->generation, REJECTED, SCRUB_UNAVAILABLE, 0, "video scrub in progress");
        return;
    }
    if (s->step.status == PlaybackFrameStep::STEPPING &&
        (command->kind == PLAY || command->kind == SEEK || command->kind == RATE || command->kind == LOOP ||
            command->kind == STEP || command->kind == SCRUB_BEGIN)) {
        if (command->kind == SCRUB_BEGIN) emit(s, s->generation, SCRUB_CHANGED, 0, command->endMs);
        emit(s, s->generation, REJECTED, STEP_UNAVAILABLE, 0, "frame step in progress");
        return;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (command->kind == LOOP || command->kind == STEP ||
        command->kind == SCRUB_BEGIN || command->kind == SCRUB_TO || command->kind == SCRUB_END ||
        command->kind == SCRUB_CANCEL)
        cancel_test_text_restore(s);
#endif
    switch (command->kind) {
        case RECORD_START:
            if (command->generation != s->generation || !s->pipeline || !s->prepared || !s->window ||
                s->scrub.active()) {
                command->recording->stop(true); break;
            }
            {
                std::lock_guard<std::mutex> lock(s->recordingMutex);
                if (s->recording && !s->recording->done()) { command->recording->stop(true); break; }
                s->recording = command->recording;
            }
            playback_aaudio_record(s->audioSink, command->recording);
            gst_video_overlay_expose(GST_VIDEO_OVERLAY(s->videoSink));
            break;
        case RECORD_STOP: {
            bool attached;
            { std::lock_guard<std::mutex> lock(s->recordingMutex); attached = s->recording == command->recording; }
            if (attached) stop_recording(s, command->play);
            else command->recording->stop(command->play);
            break;
        }
        case CAPTURE:
            capture_frame(s, command->capture);
            break;
        case ADD_SUBTITLE:
        case SELECT_SUBTITLE: {
            if (command->generation != s->generation) break;
            const bool ready = s->pipeline && s->prepared && !s->live &&
                !s->scrub.active() &&
                s->step.status != PlaybackFrameStep::STEPPING;
            const bool accepted = ready && (command->kind == ADD_SUBTITLE ?
                s->subtitles.install(s->pipeline, command->endMs, command->subtitlePayload, command->uri) :
                s->subtitles.select(s->pipeline, command->endMs, static_cast<int>(command->positionMs)));
            if (!accepted) {
                emit(s, s->generation, SUBTITLE_SELECTED, command->endMs, -2, "subtitle unavailable");
            } else {
                cancel_subtitle_recovery(s);
                s->subtitleSelectionVersion = command->endMs;
#ifdef PLAYBACK_DIAGNOSTICS
                cancel_test_text_restore(s);
                if (s->testTextActive && command->kind == SELECT_SUBTITLE && command->positionMs >= 0)
                    s->testTextRestoreEnabled = true;
#endif
                if (command->kind == ADD_SUBTITLE) {
                    s->subtitleTracksReport = s->subtitles.tracks(s->pipeline);
                    emit(s, s->generation, SUBTITLE_TRACKS, 0, 0, s->subtitleTracksReport.c_str());
                }
                report_subtitle_cue(s, {}, -1, -1, -1, true);
                subtitle_tick(s);
            }
            break;
        }
        case SELECT_AUDIO: {
            if (command->generation != s->generation) break;
            GstState state = GST_STATE_NULL;
            const bool ready = s->pipeline && s->window && s->prepared && !s->live &&
                !s->scrub.active() &&
                s->step.status != PlaybackFrameStep::STEPPING &&
                gst_element_get_state(s->pipeline, &state, nullptr, 0) != GST_STATE_CHANGE_FAILURE && state >= GST_STATE_PAUSED;
            if (!ready || !s->audioSelection.begin(s->pipeline, command->endMs, static_cast<int>(command->positionMs))) {
                emit(s, s->generation, AUDIO_SELECTED, command->endMs, -1, "audio track unavailable or timeline operation in progress");
                break;
            }
            start_audio_selection_poll(s);
            break;
        }
        case LOAD: load(s, command); break;
        case PLAY:
            if (!s->pipeline) { emit(s, s->generation, REJECTED, COMMAND_REJECTED, 0, "load media before play"); break; }
            s->diagnostics.marker("play_command", -1, s->rate);
            if (s->step.status == PlaybackFrameStep::END_OF_MEDIA && !seek(s, 0, s->rate, true)) {
                emit(s, s->generation, REJECTED, SEEK_UNAVAILABLE, 0, "cannot replay after final frame");
                break;
            }
            clear_step(s);
            s->wantsPlay = true;
            s->surfaceRebindPaused = false;
            s->cacheFallback.holdPausedAfterRecovery = false;
            desired_state(s);
            start_audio_selection_poll(s);
            break;
        case PAUSE:
            s->wantsPlay = false;
            s->audioSelection.deadlineUs = 0;
            desired_state(s);
            // Buffering may already have paused the pipeline, in which case
            // GStreamer does not send another state change for this command.
            // Report PAUSED only once the existing graph is actually settled.
            if (s->pipeline && s->window && s->prepared && !s->cacheFallback.recovery && !s->scrub.active()) {
                GstState current = GST_STATE_NULL, pending = GST_STATE_VOID_PENDING;
                const auto change = gst_element_get_state(s->pipeline, &current, &pending, 0);
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                        "event=test_pause_state state=%d pending=%d change=%d buffering=%d",
                        static_cast<int>(current), static_cast<int>(pending), static_cast<int>(change), s->buffering);
#endif
                if (change == GST_STATE_CHANGE_SUCCESS &&
                    current == GST_STATE_PAUSED && pending == GST_STATE_VOID_PENDING) phase(s, PAUSED);
            }
            break;
        case STOP:
            s->diagnostics.marker("stop_command", -1, s->rate);
            s->wantsPlay = false;
            clear_pipeline(s);
            phase(s, IDLE);
            break;
        case SEEK:
#ifdef PLAYBACK_DIAGNOSTICS
            if (s->testDemandSource && s->testDemandHoldReported && s->hooks && s->hooks->mediaIndex &&
                (g_getenv("PLAYBACK_TEST_OVERLAPPING_DEMAND") || g_getenv("PLAYBACK_TEST_GATE_DEMAND_HOLD")))
                s->hooks->mediaIndex->releaseCandidateForTest();
#endif
            clear_scrub(s);
            clear_step(s);
            if (s->interval.active() && s->interval.wholeVideo) {
                const auto end = s->interval.endMs;
                const auto target = MIN(command->positionMs, end - 1);
                guint32 sequence = GST_SEQNUM_INVALID;
                SessionResumePosition nextSubtitlePosition;
                const bool subtitleSeekArmed =
                    arm_subtitle_segment(s, target, nextSubtitlePosition, sequence);
                SessionResumePosition nextCachePosition;
                arm_cache_segment(s, target, nextCachePosition, sequence);
                if (!s->pipeline || !s->interval.configure(s->pipeline, 0, end, s->rate, true,
                    target, command->scalar == 1, sequence))
                    emit(s, s->generation, REJECTED, SEEK_UNAVAILABLE, 0, "video loop seek unavailable");
                else {
#ifdef PLAYBACK_DIAGNOSTICS
                    if (s->testDemandSource) s->testDemandAbort = true;
                    s->testDemandAwaitFrame = false;
#endif
                    s->cacheFallback.position.swap(nextCachePosition);
                    cancel_subtitle_recovery(s);
                    if (subtitleSeekArmed) s->subtitleSeekPosition.swap(nextSubtitlePosition);
                    s->subtitleAwaitFrame = subtitleSeekArmed;
#ifdef PLAYBACK_DIAGNOSTICS
                    cancel_test_text_restore(s);
#endif
                    s->pendingStartSeek = false;
                }
            } else {
                guint32 sequence = GST_SEQNUM_INVALID;
                SessionResumePosition nextSubtitlePosition;
                bool subtitleSeekArmed = false;
                if (s->subtitleRecovery && s->pipeline && s->window && s->subtitles.selected >= 0 &&
                    s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK) {
                    const auto next = gst_util_seqnum_next();
                    subtitleSeekArmed = nextSubtitlePosition.arm(s->videoSink, command->positionMs, next);
                    if (subtitleSeekArmed) sequence = next;
                }
#ifdef PLAYBACK_DIAGNOSTICS
                // Keep the previous request and frame probe authoritative until
                // this new seek is accepted; rejected commands change nothing.
                SessionResumePosition nextTextPosition;
                bool textSeekArmed = false;
                if (s->testTextActive && s->pipeline &&
                    g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_DIRECT_RESTORE"), "1") == 0 &&
                    s->subtitles.canShow(s->subtitles.selected)) {
                    const auto next = sequence == GST_SEQNUM_INVALID ? gst_util_seqnum_next() : sequence;
                    textSeekArmed = nextTextPosition.arm(s->videoSink, command->positionMs, next);
                    if (textSeekArmed) sequence = next;
                }
#endif
                SessionResumePosition nextCachePosition;
                arm_cache_segment(s, command->positionMs, nextCachePosition, sequence);
#ifdef PLAYBACK_DIAGNOSTICS
                const bool testDemandPreviouslyPending = s->testDemandSource != nullptr;
                const bool testDemandQueued = !testDemandPreviouslyPending && test_begin_indexed_demand(s, command->positionMs);
                const bool testRejectOverlapping = testDemandPreviouslyPending && s->testDemandHoldReported &&
                    g_getenv("PLAYBACK_TEST_REJECT_OVERLAPPING_SEEK");
                if (testRejectOverlapping)
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_overlapping_seek_rejected");
#endif
                if (!s->pipeline ||
#ifdef PLAYBACK_DIAGNOSTICS
                    testRejectOverlapping ||
#endif
                    !seek(s, command->positionMs, s->rate, command->scalar == 1, sequence)) {
#ifdef PLAYBACK_DIAGNOSTICS
                    if (testDemandQueued) s->testDemandAbort = true;
#endif
                    emit(s, s->generation, REJECTED, SEEK_UNAVAILABLE, 0, "source is not ready or seekable");
                } else {
                    s->cacheFallback.position.swap(nextCachePosition);
#ifdef PLAYBACK_DIAGNOSTICS
                    s->testGateDemandUntilNs = 0;
                    if (testDemandPreviouslyPending) {
                        s->testDemandForGate = false;
                        s->testDemandAbort = false;
                        s->testDemandFallbackReason = SessionCacheCoordinator::Failure::None;
                        s->testDemandReplacementNs = command->positionMs * GST_MSECOND;
                        s->testDemandReplace = true;
                    }
                    if (testDemandQueued || testDemandPreviouslyPending) s->testDemandAwaitFrame = true;
#endif
                    cancel_subtitle_recovery(s);
                    if (subtitleSeekArmed) s->subtitleSeekPosition.swap(nextSubtitlePosition);
                    s->subtitleAwaitFrame = subtitleSeekArmed;
#ifdef PLAYBACK_DIAGNOSTICS
                    cancel_test_text_restore(s);
                    s->testTextSeekPosition.swap(nextTextPosition);
                    s->testTextAwaitSeekFrame = textSeekArmed;
#endif
                    s->pendingStartSeek = false;
                    clear_loop(s);
                }
            }
            break;
        case LOOP: {
            clear_scrub(s); clear_step(s);
            SessionResumePosition nextSubtitlePosition;
            bool subtitleArmed = false;
            if (set_loop(s, command, nextSubtitlePosition, subtitleArmed)) {
                cancel_subtitle_recovery(s);
                if (subtitleArmed) s->subtitleSeekPosition.swap(nextSubtitlePosition);
                s->subtitleAwaitFrame = subtitleArmed;
            }
            break;
        }
        case SCRUB_BEGIN: {
            s->cacheFallback.position.clear();
            if (s->cacheFallback.recovery) {
                const gint64 durationMs = s->scrub.active() ? s->scrub.mediaDurationMs() : s->knownDurationMs;
                if (!s->window || !s->seekable || durationMs <= 0 ||
                    !s->scrub.beginDuringGraphRecovery(s->videoSink, command->endMs, durationMs, command->positionMs,
                        s->cacheFallback.recovery->phase() != SessionCacheRecovery::Phase::Stopping)) {
                    emit(s, s->generation, SCRUB_CHANGED, 0, command->endMs);
                    emit(s, s->generation, REJECTED, SCRUB_UNAVAILABLE, 0, "scrub unavailable during cache recovery");
                } else {
                    clear_step(s);
                    if (s->interval.active() && !s->interval.wholeVideo) clear_loop(s);
                    s->pendingStartSeek = false;
                    report_scrub(s);
                }
                break;
            }
            gint64 durationMs = s->scrub.active()
                ? s->scrub.mediaDurationMs() : 0;
            gint64 duration = 0;
            if (!durationMs && s->pipeline && gst_element_query_duration(s->pipeline, GST_FORMAT_TIME, &duration))
                durationMs = duration / GST_MSECOND;
            if (!s->pipeline || !s->window || !s->prepared || s->live || !s->seekable ||
                !durationMs || !s->scrub.begin(s->pipeline, s->videoSink, command->endMs, durationMs, command->positionMs)) {
                emit(s, s->generation, SCRUB_CHANGED, 0, command->endMs);
                emit(s, s->generation, REJECTED, SCRUB_UNAVAILABLE, 0, "scrub requires prepared seekable video and output");
                break;
            }
            cancel_subtitle_recovery(s);
            clear_step(s);
            if (s->interval.active() && !s->interval.wholeVideo) clear_loop(s);
            s->pendingStartSeek = false;
            report_scrub(s);
            s->diagnostics.marker("scrub_begin", -1, s->rate);
            if (s->scrub.active()) start_scrub_poll(s);
            break;
        }
        case SCRUB_TO:
        case SCRUB_END:
        case SCRUB_CANCEL: {
            const bool cancelled = command->kind == SCRUB_CANCEL;
            if (!(cancelled ? s->scrub.cancel(command->endMs) :
                s->scrub.request(command->endMs, command->positionMs, command->kind == SCRUB_END,
                    static_cast<gint64>(command->scalar)))) {
                emit(s, s->generation, REJECTED, SCRUB_UNAVAILABLE, 0, "stale or completed scrub operation");
            } else {
                cancel_subtitle_recovery(s);
                if (s->cacheFallback.recovery && s->scrub.active() &&
                    s->cacheFallback.recovery->phase() != SessionCacheRecovery::Phase::Stopping &&
                    !s->scrub.prepareForGraphRecovery()) {
                    fail(s, PIPELINE_FAILED, "cache recovery could not retain scrub");
                    break;
                }
                if (!cancelled && s->scrub.active()) start_scrub_poll(s);
                if (cancelled) {
                    s->wantsPlay = false;
                    desired_state(s); // Also handles cancel crossing an already-completed final preroll.
                }
                if (command->kind != SCRUB_TO) report_scrub(s);
            }
            break;
        }
        case STEP:
#ifdef PLAYBACK_DIAGNOSTICS
            s->cacheFallback.position.clear();
#endif
            clear_scrub(s);
            if (!s->pipeline || !s->prepared || s->live || s->wantsPlay || !s->seekable ||
                !s->step.begin(s->pipeline, s->videoSink)) {
                emit(s, s->generation, STEP_CHANGED, s->step.status, -1);
                emit(s, s->generation, REJECTED, STEP_UNAVAILABLE, 0, "pause a prepared seekable video before stepping");
                break;
            }
            cancel_subtitle_recovery(s);
            emit(s, s->generation, STEP_CHANGED, PlaybackFrameStep::STEPPING, -1);
            s->stepSource = g_timeout_source_new(20);
            g_source_set_callback(s->stepSource, poll_step, s, nullptr);
            g_source_attach(s->stepSource, s->context);
            break;
        case RATE: {
            s->pendingRate = command->scalar;
            s->hasPendingRate = true;
            if (attempt_pending_rate(s) == RateAttempt::Waiting) {
#ifdef PLAYBACK_DIAGNOSTICS
                if (s->testCacheRecoveryHold)
                    emit(s, s->generation, TEST_RATE_PENDING, static_cast<jlong>(command->scalar * 1000));
#endif
                if (!s->pendingRateSource) {
                    s->pendingRateSource = g_timeout_source_new(20);
                    g_source_set_callback(s->pendingRateSource, poll_pending_rate, s, nullptr);
                    g_source_attach(s->pendingRateSource, s->context);
                }
            } else {
                clear_pending_rate(s);
            }
            break;
        }
        case VOLUME:
        case MUTE: {
            if (command->kind == VOLUME) s->volume = command->scalar;
            else s->muted = command->positionMs == 1;
            if (s->pipeline) {
                GstElement* target = s->live ? gst_bin_get_by_name(GST_BIN(s->pipeline), "master_volume") : s->pipeline;
                if (target) g_object_set(target, "volume", s->volume, "mute", s->muted, nullptr);
                if (s->live && target) gst_object_unref(target);
            }
            emit(s, s->generation, AUDIO_CHANGED, static_cast<jlong>(std::lround(s->volume * 10000)), s->muted);
            break;
        }
        case EFFECT:
            if (!s->frameFilter) {
                emit(s, s->generation, REJECTED, COMMAND_REJECTED, 0, "load media before changing video effect");
            } else {
                g_object_set(s->frameFilter, "enabled", command->positionMs == 1, nullptr);
                emit(s, s->generation, EFFECT_CHANGED, command->positionMs);
#ifdef PLAYBACK_DIAGNOSTICS
                __android_log_print(ANDROID_LOG_INFO, "PlaybackVideo",
                    "generation=%lld event=effect_changed effect=%lld rebuild=false applies=next_video_frame",
                    static_cast<long long>(s->generation), static_cast<long long>(command->positionMs));
#endif
            }
            break;
        case SURFACE: {
            if (s->window == command->window) break;
#ifdef PLAYBACK_DIAGNOSTICS
            const gint64 surfaceStartedUs = g_get_monotonic_time();
            const bool hadWindow = s->window != nullptr;
            const bool hasWindow = command->window != nullptr;
#endif
            const bool resumeSubtitle = s->subtitleRecovery &&
                (s->subtitleRecoveryActive || s->subtitleAwaitFrame || s->subtitleSurfacePending) &&
                s->subtitles.selected >= 0 && s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK;
#ifdef PLAYBACK_DIAGNOSTICS
            const bool textRestorePending = s->testTextSurfaceSeekPending || s->testTextAwaitSeekFrame;
#else
            constexpr bool textRestorePending = false;
#endif
            bool recordingActive = false;
            {
                std::lock_guard<std::mutex> lock(s->recordingMutex);
                recordingActive = s->recording && !s->recording->done();
            }
            // A paused cached graph already owns the decoded frame. Rebinding
            // its window in place avoids throwing away the cache-backed
            // preroll and issuing a new HTTP request while the source is
            // offline. Keep the full READY rebuild for playing, subtitle,
            // recording and recovery paths.
            const bool keepPausedGraph = command->window && s->pipeline && s->hooks && s->hooks->formalCache &&
                s->prepared && !s->wantsPlay && !s->scrub.active() && !resumeSubtitle &&
                !s->subtitleRecoveryActive && !s->subtitleAwaitFrame && !s->subtitleSurfacePending &&
                !textRestorePending && !recordingActive && !s->subtitles.operation;
#ifdef PLAYBACK_DIAGNOSTICS
            const bool cachedGraph = s->hooks && s->hooks->formalCache;
            const bool wasPrepared = s->prepared;
            const bool wasPlaying = s->wantsPlay;
            s->diagnostics.surfaceChange("begin", hadWindow, hasWindow, keepPausedGraph,
                cachedGraph, wasPrepared, wasPlaying, surfaceStartedUs);
#endif
            if (keepPausedGraph) {
                if (s->videoSink) gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(s->videoSink), 0);
                if (s->window) ANativeWindow_release(s->window);
                s->window = std::exchange(command->window, nullptr);
                if (s->videoSink) {
                    gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(s->videoSink),
                        reinterpret_cast<guintptr>(s->window));
                    gst_video_overlay_expose(GST_VIDEO_OVERLAY(s->videoSink));
                }
                s->surfaceExposeAttempts = 0;
                s->surfaceExposePending = true;
#ifdef PLAYBACK_DIAGNOSTICS
                s->diagnostics.surfaceChange("end", hadWindow, hasWindow, keepPausedGraph,
                    cachedGraph, wasPrepared, wasPlaying, surfaceStartedUs);
#endif
                break;
            }
            s->surfaceRebindPaused = true;
#ifdef PLAYBACK_DIAGNOSTICS
            if (g_getenv("PLAYBACK_TEST_CACHE_BUFFER_TRACE"))
                __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest",
                    "event=surface_rebuild_hold enabled=%d", s->surfaceRebindPaused);
#endif
            cancel_subtitle_recovery(s);
            s->subtitleSurfacePending = resumeSubtitle;
#ifdef PLAYBACK_DIAGNOSTICS
            const bool resumeText = s->testTextSurfaceSeekPending ||
                (s->testTextActive && s->subtitles.selected >= 0 &&
                    s->subtitles.selected < PlaybackSubtitles::EXTERNAL_TRACK &&
                    s->subtitles.canShow(s->subtitles.selected) &&
                    (s->testTextRestoreEnabled || s->testTextAwaitSeekFrame));
            // The previous output frame and its in-flight text request cease to
            // be authoritative before the graph is returned to READY.
            cancel_test_text_restore(s);
            s->testTextSurfaceSeekPending = resumeText;
#endif
            // A frame observed before replacing the output cannot establish
            // coverage for the graph that is about to be reconstructed.
            s->cacheFallback.position.clear();
            stop_recording(s, true);
            clear_audio_selection(s);
            if (s->scrub.active()) s->wantsPlay = false;
            clear_scrub(s);
            clear_step(s);
            clear_loop(s);
            if (s->pipeline) {
                if (s->subtitles.operation) {
                    emit(s, s->generation, SUBTITLE_SELECTED, s->subtitles.operation, -2,
                        "subtitle selection interrupted by surface change");
                    s->subtitles.cancelSelection();
                }
                gint64 position = 0;
                bool resumeAtZero = resumeSubtitle && s->window;
#ifdef PLAYBACK_DIAGNOSTICS
                // A zero-position output still needs a confirmed new segment
                // when the selected subtitle graph must be restored.
                resumeAtZero = resumeAtZero || (resumeText && s->window);
#endif
                const bool hasPosition = !s->live && gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position);
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe",
                        "event=surface_position queried=%d position_ns=%lld selected=%d resume_text=%d",
                        hasPosition, static_cast<long long>(position), s->subtitles.selected, resumeText);
#endif
                if (hasPosition &&
                    (position > 0 || (position == 0 && resumeAtZero))) {
                    s->startPositionMs = position / GST_MSECOND;
                    s->pendingStartSeek = true;
                }
                // Flush old EGL/native-window use before releasing the host window reference.
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=surface_ready_before attached=%d selected=%d",
                        s->window != nullptr, s->subtitles.selected);
#endif
                gst_element_set_state(s->pipeline, GST_STATE_READY);
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=surface_state_ready_returned");
#endif
                s->subtitles.resetGraphBindings();
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=surface_bindings_reset");
#endif
                report_subtitle_cue(s, {}, -1, -1, -1, true);
#ifdef PLAYBACK_DIAGNOSTICS
                if (g_getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
                    __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=surface_ready_after attached=%d selected=%d",
                        s->window != nullptr, s->subtitles.selected);
#endif
                s->prepared = false;
            }
            s->audioTracksReport.clear();
            s->selectedAudio = -1;
            emit(s, s->generation, AUDIO_TRACKS, -1);
            if (s->videoSink) gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(s->videoSink), 0);
            if (s->window) ANativeWindow_release(s->window);
            s->window = std::exchange(command->window, nullptr);
            if (s->videoSink) gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(s->videoSink), reinterpret_cast<guintptr>(s->window));
#ifdef PLAYBACK_DIAGNOSTICS
            if (s->pipeline && !s->window && s->pendingStartSeek &&
                g_strcmp0(g_getenv("PLAYBACK_TEST_SURFACE_STALE_ASYNC"), "1") == 0) {
                // Reproduce delivery of an old graph's queued completion while detached.
                auto* stale = gst_message_new_async_done(GST_OBJECT(s->pipeline), GST_CLOCK_TIME_NONE);
                bus_message(nullptr, stale, s);
                gst_message_unref(stale);
                __android_log_print(ANDROID_LOG_INFO, "PlaybackTextProbe", "event=surface_stale_async_injected pending=%d",
                    s->pendingStartSeek);
                std::fprintf(stderr, "SURFACE_STALE_ASYNC_TEST pending=%d\n", s->pendingStartSeek);
                std::fflush(stderr);
            }
#endif
#ifdef PLAYBACK_DIAGNOSTICS
            s->diagnostics.surfaceChange("end", hadWindow, hasWindow, keepPausedGraph,
                cachedGraph, wasPrepared, wasPlaying, surfaceStartedUs);
#endif
            desired_state(s);
            break;
        }
        case RELEASE:
            clear_pipeline(s);
            if (s->window) { ANativeWindow_release(s->window); s->window = nullptr; }
            g_main_loop_quit(s->loop);
            break;
#ifdef PLAYBACK_DIAGNOSTICS
        case TEST_CACHE_CONTINUE:
            s->testCacheRecoveryHold = false;
            if (s->hooks && s->hooks->testMediaIndex && g_getenv("PLAYBACK_TEST_PROJECTION_HOLD"))
                s->hooks->testMediaIndex->continueTestProjection();
            break;
        case TEST_CACHE_FAIL:
            if (s->hooks && s->hooks->cache)
                s->hooks->cache->reject(SessionCacheCoordinator::Failure::StorageIo);
            break;
        case TEST_CACHE_OMIT: {
            bool omitted = s->hooks && s->hooks->cache && command->positionMs >= 0 && command->endMs > 0 &&
                s->hooks->cache->omitForTest(static_cast<uint64_t>(command->positionMs), static_cast<size_t>(command->endMs));
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_cache_omit offset=%lld length=%lld result=%d",
                static_cast<long long>(command->positionMs), static_cast<long long>(command->endMs), omitted);
            break;
        }
        case TEST_CACHE_GAP_CHECK: {
            bool missing = false, prior = false;
            if (s->hooks && s->hooks->cache && command->positionMs >= 0 && command->endMs > 0 && command->mode > 0) {
                std::vector<unsigned char> bytes(static_cast<size_t>(std::max(command->endMs, static_cast<gint64>(command->mode))));
                const auto start = static_cast<uint64_t>(command->positionMs);
                const auto length = static_cast<size_t>(command->endMs);
                missing = s->hooks->cache->read(start, bytes.data(), length) == SessionCacheCoordinator::Result::Missing;
                prior = s->hooks->cache->read(start + length, bytes.data(), static_cast<size_t>(command->mode)) == SessionCacheCoordinator::Result::Ok;
            }
            __android_log_print(ANDROID_LOG_INFO, "PlaybackCacheTest", "event=test_cache_gap_check missing=%d prior=%d", missing, prior);
            break;
        }
        case TEST_TEXT_INVALIDATE_ORIGIN:
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INVALIDATE_ORIGIN"), "1") == 0 &&
                s->hooks && s->hooks->testTextOrigin && s->hooks->testTextOrigin->ready()) {
                s->hooks->testTextOrigin->testInvalidate();
                emit(s, s->generation, TEST_TEXT_ORIGIN_INVALIDATED, 1);
            }
            break;
        case TEST_TEXT_INDEX_CONTINUE:
            if (g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INDEX_GATE"), "1") == 0 && s->hooks) {
                auto capture = std::atomic_load(&s->hooks->testTextIndex);
                if (capture) capture->setEnabled(true);
            }
            break;
        case TEST_AUDIO_ERROR:
            emit(s, s->generation, TEST_AUDIO_STATE, -1,
                 playback_aaudio_test_error(s->audioSink, static_cast<int>(command->positionMs),
                     static_cast<unsigned>(command->endMs)) ? 1 : 0);
            break;
        case TEST_AUDIO_SNAPSHOT: {
            int64_t written = -1, read = -1;
            unsigned recoveries = 0;
            const auto ok = playback_aaudio_test_snapshot(s->audioSink, &written, &read, &recoveries);
            const auto detail = ok ? std::to_string(recoveries) : std::string("unavailable");
            emit(s, s->generation, TEST_AUDIO_STATE, written, read, detail.c_str());
            break;
        }
#endif
    }
}

gboolean drain(gpointer data) {
    auto* s = static_cast<Session*>(data);
    std::deque<std::unique_ptr<Command>> batch;
    {
        std::lock_guard<std::mutex> lock(s->mailboxMutex);
        batch.swap(s->mailbox);
        s->scheduled = false;
    }
    for (const auto& command : batch) {
        if (command->kind != RELEASE) {
            std::lock_guard<std::mutex> lock(s->mailboxMutex);
            if (s->closing) {
                if (command->recording) command->recording->stop(true);
                continue;
            }
        }
        handle(s, command.get());
    }
    return G_SOURCE_REMOVE;
}

bool enqueue(Session* s, std::unique_ptr<Command> command) {
    std::lock_guard<std::mutex> lock(s->mailboxMutex);
    if (s->closing) return false;
    if (command->kind == CAPTURE) {
        if (s->capture && !s->capture->cancelled) return false;
        if (s->mailbox.size() >= MAX_COMMANDS) return false;
        s->capture = command->capture;
    } else if (command->kind == LOAD || command->kind == STOP || command->kind == RELEASE || command->kind == SURFACE) {
        if (s->capture) s->capture->cancelled = true;
    }
    if (command->kind == RELEASE) {
        s->closing = true;
        s->mailbox.clear(); // Destructors close superseded descriptors/window references.
    } else if (command->kind == STOP || command->kind == PAUSE || command->kind == RECORD_STOP || command->kind == SCRUB_END ||
        command->kind == SCRUB_CANCEL || (command->kind == SURFACE && !command->window)) {
        // Lifecycle teardown cannot be refused because ordinary controls filled the mailbox.
        // Keep at most one pending stop, pause and detach; focus loss must also be deliverable.
        for (auto it = s->mailbox.begin(); it != s->mailbox.end();) {
            if (((*it)->kind == command->kind && (command->kind != SURFACE || !(*it)->window)) ||
                ((command->kind == SCRUB_END || command->kind == SCRUB_CANCEL) &&
                    (*it)->kind == SCRUB_TO && (*it)->endMs == command->endMs)) it = s->mailbox.erase(it);
            else ++it;
        }
    } else if (!s->mailbox.empty() && s->mailbox.back()->kind == command->kind &&
        (command->kind == SEEK || command->kind == RATE || command->kind == SURFACE || command->kind == EFFECT ||
            command->kind == VOLUME || command->kind == MUTE || command->kind == LOOP ||
            (command->kind == SCRUB_TO && s->mailbox.back()->endMs == command->endMs))) {
        s->mailbox.back() = std::move(command);
        return true;
    } else if (s->mailbox.size() >= MAX_COMMANDS) return false;
    s->mailbox.push_back(std::move(command));
    if (!s->scheduled) {
        s->scheduled = true;
        GSource* source = g_idle_source_new();
        g_source_set_priority(source, G_PRIORITY_DEFAULT);
        g_source_set_callback(source, drain, s, nullptr);
        g_source_attach(source, s->context);
        g_source_unref(source);
    }
    return true;
}

gpointer session_thread(gpointer data) {
    auto* s = static_cast<Session*>(data);
    g_main_context_push_thread_default(s->context);
    s->timerSource = g_timeout_source_new(500);
    g_source_set_callback(s->timerSource, tick, s, nullptr);
    g_source_attach(s->timerSource, s->context);
    g_main_loop_run(s->loop);
    g_source_destroy(s->timerSource);
    g_source_unref(s->timerSource);
    g_main_context_pop_thread_default(s->context);
    g_main_loop_unref(s->loop);
    g_main_context_unref(s->context);
    // The Java release acknowledgment means background text work has exited.
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=text_worker_join_begin");
#endif
    s->textFetch.reset();
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_RELEASE_TRACE")) __android_log_print(ANDROID_LOG_INFO, "PlaybackReleaseTrace", "stage=text_worker_join_done");
#endif
    emit(s, s->generation, RELEASED);
    Env scope;
    if (scope.env) scope.env->DeleteGlobalRef(s->callback);
    delete s;
    return nullptr;
}
} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* javaVm, void*) {
    vm = javaVm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_ai_playback_internal_NativeSession_nativeStartRecording(JNIEnv* env, jobject, jlong handle,
    jlong generation, jint fd, jint width, jint height, jstring encoder) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (!s || !encoder) return 0;
    const char* name = env->GetStringUTFChars(encoder, nullptr);
    if (!name) return 0;
    const std::string codec(name); env->ReleaseStringUTFChars(encoder, name);
    std::shared_ptr<PlaybackOutputRecording> recording;
    try { recording = PlaybackOutputRecording::create(fd, width, height, codec); }
    catch (const std::exception&) { return 0; }
    if (!recording) return 0;
    auto command = std::make_unique<Command>();
    command->kind = RECORD_START; command->generation = generation; command->recording = recording;
    if (!enqueue(s, std::move(command))) { recording->stop(true); return 0; }
    return reinterpret_cast<jlong>(new std::shared_ptr<PlaybackOutputRecording>(std::move(recording)));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeFinishRecording(JNIEnv*, jobject, jlong handle,
    jlong lease, jboolean cancel) {
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_RECORDING_STOP_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackRecord", "event=test_finish_jni time_ns=%lld cancel=%d",
            static_cast<long long>(g_get_monotonic_time() * 1000), cancel);
#endif
    auto* s = reinterpret_cast<Session*>(handle);
    if (!s || !lease) return false;
    auto command = std::make_unique<Command>(); command->kind = RECORD_STOP;
    command->recording = *reinterpret_cast<std::shared_ptr<PlaybackOutputRecording>*>(lease); command->play = cancel;
    return enqueue(s, std::move(command));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_ai_playback_internal_NativeSession_nativeCreate(JNIEnv* env, jobject callback) {
    static gsize registered = 0;
    if (g_once_init_enter(&registered)) {
        const gboolean ok = playback_register_grayscale() && playback_register_aaudio_sink();
        g_once_init_leave(&registered, ok ? 1 : 2);
    }
    if (registered != 1) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "native filter registration failed");
        return 0;
    }
    auto* s = new Session();
    s->callback = env->NewGlobalRef(callback);
    jclass type = env->GetObjectClass(callback);
    s->eventMethod = env->GetMethodID(type, "onNativeEvent", "(JIJJLjava/lang/String;)V");
    s->captureMethod = env->GetMethodID(type, "onNativeCapture", "(JJJIILjava/lang/String;[B)V");
    env->DeleteLocalRef(type);
    if (!s->callback || !s->eventMethod || !s->captureMethod) {
        if (s->callback) env->DeleteGlobalRef(s->callback);
        delete s;
        return 0;
    }
    s->context = g_main_context_new();
    s->loop = g_main_loop_new(s->context, FALSE);
    GError* error = nullptr;
    GThread* thread = g_thread_try_new("playback-control", session_thread, s, &error);
    if (!thread) {
        g_main_loop_unref(s->loop);
        g_main_context_unref(s->context);
        env->DeleteGlobalRef(s->callback);
        delete s;
        if (error) g_error_free(error);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "native control thread unavailable");
        return 0;
    }
    g_thread_unref(thread); // Detached worker destroys its own session after RELEASE, never a UI join.
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeCapture(JNIEnv*, jobject, jlong handle, jlong generation, jlong id) {
    if (!handle || generation <= 0 || id <= 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = CAPTURE;
    command->capture = std::make_shared<PlaybackCaptureRequest>();
    command->capture->generation = generation; command->capture->id = id;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_internal_NativeSession_nativeCancelCapture(JNIEnv*, jobject, jlong handle, jlong id) {
    if (!handle) return;
    auto* s = reinterpret_cast<Session*>(handle);
    std::lock_guard<std::mutex> lock(s->mailboxMutex);
    if (s->capture && s->capture->id == id) s->capture->cancelled = true;
}

static jboolean enqueue_load(JNIEnv* env, jlong handle, jlong generation, jint fd, jstring uri, jboolean test,
    jint mode, jint effect, jboolean play, jlong positionMs, jint bufferTargetMs) {
    if (!handle || mode < 0 || mode > 2 || effect < 0 || effect > 1 || positionMs < 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->generation = generation;
    command->mode = mode;
    command->effect = effect;
    command->test = test;
    command->play = play;
    command->positionMs = positionMs;
    command->networkBufferTargetMs = bufferTargetMs;
    if (fd >= 0) {
        command->fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
        if (command->fd < 0) return JNI_FALSE;
    } else if (uri) {
        const char* raw = env->GetStringUTFChars(uri, nullptr);
        if (!raw) return JNI_FALSE;
        command->uri = raw;
        env->ReleaseStringUTFChars(uri, raw);
    } else if (!test) return JNI_FALSE;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeLoad(JNIEnv* env, jobject, jlong handle, jlong generation,
    jint fd, jstring uri, jboolean test, jint mode, jint effect, jboolean play, jlong positionMs) {
    return enqueue_load(env, handle, generation, fd, uri, test, mode, effect, play, positionMs, 0);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeLoadWithNetworkBuffer(JNIEnv* env, jobject, jlong handle,
    jlong generation, jstring uri, jint mode, jint effect, jboolean play, jlong positionMs, jint bufferTargetMs) {
    if (!uri || bufferTargetMs < 500 ||
        bufferTargetMs > static_cast<jint>(NETWORK_PREFETCH_TIME / GST_MSECOND)) return JNI_FALSE;
    return enqueue_load(env, handle, generation, -1, uri, JNI_FALSE, mode, effect, play, positionMs, bufferTargetMs);
}

#ifdef PLAYBACK_SMB_ENABLED
extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeLoadSmb(JNIEnv* env, jobject, jlong handle, jlong generation,
    jbyteArray host, jbyteArray share, jbyteArray path, jbyteArray user, jbyteArray password, jbyteArray domain,
    jint mode, jint effect, jboolean play, jlong positionMs) {
    if (!handle || !host || !share || !path || !user || !password || !domain ||
        mode < 0 || mode > 2 || effect < 0 || effect > 1 || positionMs < 0) return JNI_FALSE;
    const auto readBytes = [env](jbyteArray value) {
        const jsize size = env->GetArrayLength(value);
        std::string result(static_cast<size_t>(size), '\0');
        if (size) env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte*>(&result[0]));
        return result;
    };
    try {
        auto target = std::make_shared<SmbTarget>();
        target->host = readBytes(host);
        target->share = readBytes(share);
        target->path = readBytes(path);
        target->user = readBytes(user);
        target->password = readBytes(password);
        target->domain = readBytes(domain);
        if (env->ExceptionCheck() || target->host.empty() || target->share.empty() || target->path.empty())
            return JNI_FALSE;
        auto command = std::make_unique<Command>();
        command->generation = generation;
        command->mode = mode;
        command->effect = effect;
        command->play = play;
        command->positionMs = positionMs;
        command->smbTarget = std::move(target);
        return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
    } catch (...) { return JNI_FALSE; }
}
#endif

// Separate entry preserves the existing JNI ABI for uncached loads. This is
// internal until the Kotlin contract and formal cache recovery are verified.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeLoadWithSessionCache(JNIEnv* env, jobject, jlong handle,
    jlong generation, jstring uri, jint mode, jint effect, jboolean play, jlong positionMs,
    jstring directory, jlong capacityBytes) {
    if (!handle || !uri || !directory || mode < 0 || mode > 2 || effect < 0 || effect > 1 ||
        positionMs < 0 || capacityBytes <= 0 || static_cast<uint64_t>(capacityBytes) > SIZE_MAX) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    const char* source = env->GetStringUTFChars(uri, nullptr);
    if (!source) return JNI_FALSE;
    command->uri = source;
    env->ReleaseStringUTFChars(uri, source);
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return JNI_FALSE;
    command->sessionCacheDirectory = path;
    env->ReleaseStringUTFChars(directory, path);
    if (command->sessionCacheDirectory.empty() || command->sessionCacheDirectory.front() != '/' ||
        (!g_str_has_prefix(command->uri.c_str(), "http://") &&
         !g_str_has_prefix(command->uri.c_str(), "https://"))) return JNI_FALSE;
    command->generation = generation;
    command->mode = mode;
    command->effect = effect;
    command->play = play;
    command->positionMs = positionMs;
    command->sessionCacheCapacity = static_cast<size_t>(capacityBytes);
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

static jboolean enqueue_player_command(jlong handle, jint kind, jlong value, jdouble scalar, jlong endMs, jlong epoch) {
    if (!handle || !((kind >= PLAY && kind <= VOLUME) || kind == EFFECT || kind == MUTE || kind == LOOP || kind == STEP ||
        (kind >= SCRUB_BEGIN && kind <= SCRUB_CANCEL))) return JNI_FALSE;
    if (kind >= SCRUB_BEGIN && kind <= SCRUB_CANCEL &&
        (endMs <= 0 || value < 0 || value > G_MAXINT64 / GST_MSECOND)) return JNI_FALSE;
    if ((kind == SCRUB_TO || kind == SCRUB_END) && (!std::isfinite(scalar) || scalar < 0 ||
        scalar > 9007199254740991.0 || std::floor(scalar) != scalar)) return JNI_FALSE;
    if (kind == LOOP && !((scalar == 0 && ((value == -1 && endMs == -1) || PlaybackSegmentLoop::valid(value, endMs))) ||
        (scalar == 1 && value == 0 && endMs == -1))) return JNI_FALSE;
    if (kind == VOLUME && (!std::isfinite(scalar) || scalar < 0 || scalar > 1)) return JNI_FALSE;
    if (kind == MUTE && value != 0 && value != 1) return JNI_FALSE;
    if (kind == SEEK && scalar != 0 && scalar != 1) return JNI_FALSE;
    if (kind == EFFECT && (value < 0 || value > 1)) return JNI_FALSE;
    if (kind == SEEK && (value < 0 || value > G_MAXINT64 / GST_MSECOND)) return JNI_FALSE;
    if (kind == RATE && (!std::isfinite(scalar) || scalar < 0.5 || scalar > 2)) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = static_cast<Kind>(kind);
    command->positionMs = value;
    command->endMs = endMs;
    command->scalar = scalar;
    command->bufferEpoch = epoch;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeCommand(JNIEnv*, jobject, jlong handle, jint kind, jlong value, jdouble scalar, jlong endMs) {
    return enqueue_player_command(handle, kind, value, scalar, endMs, -1);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTimelineCommand(JNIEnv*, jobject, jlong handle, jint kind,
    jlong value, jdouble scalar, jlong endMs, jlong epoch) {
    if (epoch <= 0) return JNI_FALSE;
    return enqueue_player_command(handle, kind, value, scalar, endMs, epoch);
}

static jboolean enqueue_audio_selection(jlong handle, jlong generation, jlong id, jint index, jlong epoch) {
    if (!handle || generation <= 0 || id <= 0 || index < 0 || index >= PlaybackAudioTracks::MAX_TRACKS) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = SELECT_AUDIO;
    command->generation = generation;
    command->endMs = id;
    command->positionMs = index;
    command->bufferEpoch = epoch;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeSelectAudio(JNIEnv*, jobject, jlong handle,
    jlong generation, jlong id, jint index) {
    return enqueue_audio_selection(handle, generation, id, index, -1);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeSelectAudioWithEpoch(JNIEnv*, jobject, jlong handle,
    jlong generation, jlong id, jint index, jlong epoch) {
    if (epoch <= 0) return JNI_FALSE;
    return enqueue_audio_selection(handle, generation, id, index, epoch);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeSelectSubtitle(JNIEnv*, jobject, jlong handle,
    jlong generation, jlong id, jint index) {
    if (!handle || generation <= 0 || id <= 0 || index < -1 || index > PlaybackSubtitles::EXTERNAL_TRACK) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = SELECT_SUBTITLE; command->generation = generation;
    command->endMs = id; command->positionMs = index;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeAddSubtitle(JNIEnv* env, jobject, jlong handle,
    jlong generation, jlong id, jbyteArray title, jbyteArray payload) {
    if (!handle || generation <= 0 || id <= 0 || !title || !payload) return JNI_FALSE;
    const auto titleSize = env->GetArrayLength(title), size = env->GetArrayLength(payload);
    if (titleSize <= 0 || titleSize > 1024 || size <= 0 || size > 2 * 1024 * 1024) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = ADD_SUBTITLE; command->generation = generation; command->endMs = id;
    command->uri.resize(titleSize); command->subtitlePayload.resize(size);
    env->GetByteArrayRegion(title, 0, titleSize, reinterpret_cast<jbyte*>(command->uri.data()));
    env->GetByteArrayRegion(payload, 0, size, reinterpret_cast<jbyte*>(command->subtitlePayload.data()));
    if (env->ExceptionCheck() || !g_utf8_validate(command->uri.data(), titleSize, nullptr)) return JNI_FALSE;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

static jboolean enqueue_surface(JNIEnv* env, jlong handle, jobject surface, jlong epoch) {
    if (!handle) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = SURFACE;
    command->bufferEpoch = epoch;
    command->window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    if (surface && !command->window) return JNI_FALSE;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeSurface(JNIEnv* env, jobject, jlong handle, jobject surface) {
    return enqueue_surface(env, handle, surface, -1);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeSurfaceWithEpoch(JNIEnv* env, jobject, jlong handle, jobject surface, jlong epoch) {
    if (epoch <= 0) return JNI_FALSE;
    return enqueue_surface(env, handle, surface, epoch);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_internal_NativeSession_nativeRelease(JNIEnv*, jobject, jlong handle) {
    if (!handle) return;
    auto command = std::make_unique<Command>();
    command->kind = RELEASE;
    enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

#ifdef PLAYBACK_DIAGNOSTICS
extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestRecordingHoldFrames(JNIEnv*, jobject, jlong handle) {
    if (!handle || (g_strcmp0(g_getenv("PLAYBACK_TEST_RECORDING_HOLD_CONTROL"), "1") != 0 &&
                    g_strcmp0(g_getenv("PLAYBACK_TEST_RECORDING_REBIND_CONTROL"), "1") != 0)) return JNI_FALSE;
    auto* session = reinterpret_cast<Session*>(handle);
    std::shared_ptr<PlaybackOutputRecording> recording;
    { std::lock_guard<std::mutex> lock(session->recordingMutex); recording = session->recording; }
    return recording && recording->holdPlaybackFrames();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestRecordingResumeFrames(JNIEnv*, jobject, jlong handle) {
    if (!handle || g_strcmp0(g_getenv("PLAYBACK_TEST_RECORDING_REBIND_CONTROL"), "1") != 0) return JNI_FALSE;
    auto* session = reinterpret_cast<Session*>(handle);
    std::shared_ptr<PlaybackOutputRecording> recording;
    { std::lock_guard<std::mutex> lock(session->recordingMutex); recording = session->recording; }
    return recording && recording->resumePlaybackFrames();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestCacheContinue(JNIEnv*, jobject, jlong handle) {
    if (!handle) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_CACHE_CONTINUE;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestCacheFail(JNIEnv*, jobject, jlong handle) {
    if (!handle) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_CACHE_FAIL;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestCacheOmit(JNIEnv*, jobject, jlong handle, jlong offset, jint length) {
    if (!handle || offset < 0 || length <= 0 || length > 65536 ||
        g_strcmp0(g_getenv("PLAYBACK_TEST_CACHE_OMIT"), "1") != 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_CACHE_OMIT;
    command->positionMs = offset;
    command->endMs = length;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestCacheGapCheck(JNIEnv*, jobject, jlong handle, jlong offset,
                                                                    jint length, jint priorLength) {
    if (!handle || offset < 0 || length <= 0 || length > 65536 || priorLength <= 0 || priorLength > 65536 ||
        g_strcmp0(g_getenv("PLAYBACK_TEST_CACHE_OMIT"), "1") != 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_CACHE_GAP_CHECK;
    command->positionMs = offset;
    command->endMs = length;
    command->mode = priorLength;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestInvalidateTextOrigin(JNIEnv*, jobject, jlong handle) {
    if (!handle || g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INVALIDATE_ORIGIN"), "1") != 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_TEXT_INVALIDATE_ORIGIN;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestContinueTextIndex(JNIEnv*, jobject, jlong handle) {
    if (!handle || g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_INDEX_GATE"), "1") != 0) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = TEST_TEXT_INDEX_CONTINUE;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestDemuxTrace(JNIEnv*, jobject, jlong handle) {
    if (!handle) return JNI_FALSE;
    if (g_strcmp0(g_getenv("PLAYBACK_TEST_SELECTOR_TRACE_LATE"), "1") == 0)
        gst_debug_set_threshold_for_name("input-selector", GST_LEVEL_DEBUG);
    else if (g_strcmp0(g_getenv("PLAYBACK_TEST_DEMUX_TRACE"), "1") == 0)
        gst_debug_set_threshold_for_name("qtdemux", GST_LEVEL_DEBUG);
    else return JNI_FALSE;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeSession_nativeTestAudio(JNIEnv*, jobject, jlong handle, jint error, jint disconnectsAfterOpen) {
    if (!handle || error > 0 || disconnectsAfterOpen < 0 || disconnectsAfterOpen > 10) return JNI_FALSE;
    auto command = std::make_unique<Command>();
    command->kind = error == 0 ? TEST_AUDIO_SNAPSHOT : TEST_AUDIO_ERROR;
    command->positionMs = error;
    command->endMs = disconnectsAfterOpen;
    return enqueue(reinterpret_cast<Session*>(handle), std::move(command));
}
#endif
