#include "playback_diagnostics.h"
#include <initializer_list>

#if defined(PLAYBACK_DIAGNOSTICS)
#include <atomic>
#include <android/log.h>
#include <gst/audio/gstaudiobasesink.h>
#include <gst/video/gstvideosink.h>

namespace {
std::atomic<guint> nextTraceId{0};
constexpr gint64 LOG_INTERVAL_US = 10 * G_USEC_PER_SEC;
gint64 ms(GstClockTime value) {
    return GST_CLOCK_TIME_IS_VALID(value) ? static_cast<gint64>(value / GST_MSECOND) : -1;
}
gint64 age(gint64 now, gint64 arrival) { return arrival ? MAX(gint64{0}, (now - arrival) / 1000) : -1; }
}

void PlaybackDiagnostics::begin(gint64 generation, int mode, int effect, bool test) {
    generation_ = generation;
    traceId_ = ++nextTraceId;
    loadStartedUs_ = g_get_monotonic_time();
    active_ = true;
    lastLogUs_ = 0;
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
        "event=load generation=%" G_GINT64_FORMAT " decoder_mode=%d effect=%d test=%d boundary=sink_input_not_presentation trace_id=%" G_GUINT64_FORMAT,
        generation_, mode, effect, test, traceId_);
}

void PlaybackDiagnostics::addProbe(GstElement* sink, Input& input, ProbeContext& context) {
    if (!sink) return;
    input.pad = gst_element_get_static_pad(sink, "sink");
    if (!input.pad) return;
    gst_segment_init(&input.segment, GST_FORMAT_TIME);
    input.probe = gst_pad_add_probe(input.pad,
        static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
            GST_PAD_PROBE_TYPE_EVENT_FLUSH), observe, &context, nullptr);
}

void PlaybackDiagnostics::attach(GstElement* video, GstElement* audio) {
    addProbe(video, video_, videoContext_);
    addProbe(audio, audio_, audioContext_);
}

GstPadProbeReturn PlaybackDiagnostics::observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto* context = static_cast<ProbeContext*>(data);
    std::lock_guard<std::mutex> lock(context->owner->mutex_);
    Input& input = *context->input;
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0 &&
            (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT || GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT_DONE ||
             GST_EVENT_TYPE(event) == GST_EVENT_EOS || GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START ||
             GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
                "event=sink_%s generation=%" G_GINT64_FORMAT " stream=%s seq=%u",
                GST_EVENT_TYPE_NAME(event), context->owner->generation_,
                context->input == &context->owner->video_ ? "video" : "audio", gst_event_get_seqnum(event));
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            const GstSegment* segment = nullptr;
            gst_event_parse_segment(event, &segment);
            if (segment && segment->format == GST_FORMAT_TIME &&
                g_strcmp0(g_getenv("PLAYBACK_TEST_LOOP_TRACE"), "1") == 0)
                __android_log_print(ANDROID_LOG_INFO, "PlaybackLoopTrace",
                    "event=sink_segment_bounds generation=%" G_GINT64_FORMAT " stream=%s seq=%u start_ms=%" G_GINT64_FORMAT " stop_ms=%" G_GINT64_FORMAT,
                    context->owner->generation_, context->input == &context->owner->video_ ? "video" : "audio",
                    gst_event_get_seqnum(event), ms(segment->start), ms(segment->stop));
            input.hasSegment = segment && segment->format == GST_FORMAT_TIME;
            if (input.hasSegment) gst_segment_copy_into(segment, &input.segment);
            input.segmentId = gst_event_get_seqnum(event);
            input.pts = input.running = GST_CLOCK_TIME_NONE;
            input.arrivalUs = 0;
            const auto now = g_get_monotonic_time();
            const bool logSegment = input.hasSegment && (input.forceSegmentLog ||
                !(input.segment.flags & GST_SEGMENT_FLAG_SEGMENT) || now - input.lastSegmentLogUs >= LOG_INTERVAL_US);
            input.firstBufferPending = logSegment;
            input.forceSegmentLog = false;
            if (!logSegment) ++input.suppressedSegments;
            // Non-flushing segments retain the sink's instant-rate anchor. Only a
            // flush resets it; this input probe cannot compute its running-time.
            if (logSegment) {
                input.lastSegmentLogUs = now;
                __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
                "event=segment generation=%" G_GINT64_FORMAT " stream=%s segment=%u start_ms=%" G_GINT64_FORMAT
                " time_ms=%" G_GINT64_FORMAT " base_ms=%" G_GINT64_FORMAT " rate=%.3f applied_rate=%.3f coalesced_segments=%u",
                context->owner->generation_, context->input == &context->owner->video_ ? "video" : "audio",
                input.segmentId, ms(input.segment.start), ms(input.segment.time), ms(input.segment.base),
                input.segment.rate, input.segment.applied_rate, input.suppressedSegments);
                input.suppressedSegments = 0;
            }
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_CHANGE) {
            const auto seqnum = gst_event_get_seqnum(event);
            if (seqnum != input.rateId) {
                double multiplier = 1;
                gst_event_parse_instant_rate_change(event, &multiplier, nullptr);
                input.rateId = seqnum;
                input.rateRequestUs = g_get_monotonic_time();
                input.instantOverride = true;
                input.running = GST_CLOCK_TIME_NONE;
                __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
                    "event=instant_rate_notice generation=%" G_GINT64_FORMAT " stream=%s seq=%u multiplier=%.3f",
                    context->owner->generation_, context->input == &context->owner->video_ ? "video" : "audio",
                    seqnum, multiplier);
            }
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START || GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
            input.hasSegment = false;
            input.pts = input.running = GST_CLOCK_TIME_NONE;
            input.arrivalUs = 0;
            input.firstBufferPending = false;
            input.forceSegmentLog = true;
            input.instantOverride = false;
            input.rateRequestUs = 0;
        }
    }
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        input.pts = GST_BUFFER_PTS(buffer);
        // Instant overrides are coordinated inside the sink without another SEGMENT. The
        // input probe does not own that anchor, so do not report an obsolete running-time.
        input.running = input.hasSegment && !input.instantOverride && GST_CLOCK_TIME_IS_VALID(input.pts)
            ? gst_segment_to_running_time(&input.segment, GST_FORMAT_TIME, input.pts) : GST_CLOCK_TIME_NONE;
        input.arrivalUs = g_get_monotonic_time();
        ++input.buffers;
        if (input.rateRequestUs) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
                "event=first_input_after_rate generation=%" G_GINT64_FORMAT " stream=%s seq=%u elapsed_ms=%" G_GINT64_FORMAT
                " pts_ms=%" G_GINT64_FORMAT " boundary=sink_input_not_presentation",
                context->owner->generation_, context->input == &context->owner->video_ ? "video" : "audio",
                input.rateId, (input.arrivalUs - input.rateRequestUs) / 1000, ms(input.pts));
            input.rateRequestUs = 0;
        }
        if (input.firstBufferPending) {
            input.firstBufferPending = false;
            __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
                "event=first_buffer generation=%" G_GINT64_FORMAT " stream=%s segment=%u pts_ms=%" G_GINT64_FORMAT
                " running_ms=%" G_GINT64_FORMAT " boundary=sink_input_not_presentation trace_id=%" G_GUINT64_FORMAT " since_load_ms=%" G_GINT64_FORMAT,
                context->owner->generation_, context->input == &context->owner->video_ ? "video" : "audio",
                input.segmentId, ms(input.pts), ms(input.running), context->owner->traceId_,
                (input.arrivalUs - context->owner->loadStartedUs_) / 1000);
        }
    }
    return GST_PAD_PROBE_OK;
}

void PlaybackDiagnostics::sample(GstElement* pipeline, double rate, int buffering) {
    const gint64 nowUs = g_get_monotonic_time();
    if (!active_ || nowUs - lastLogUs_ < LOG_INTERVAL_US) return;
    lastLogUs_ = nowUs;
    GstState state = GST_STATE_NULL;
    gst_element_get_state(pipeline, &state, nullptr, 0);
    // State transitions are logged once by marker(). A paused clock and old input/QoS
    // values cannot diagnose playback progress, so do not periodically repeat them.
    if (state != GST_STATE_PLAYING) return;
    gint64 position = -1;
    gst_element_query_position(pipeline, GST_FORMAT_TIME, &position);
    GstClockTime running = GST_CLOCK_TIME_NONE;
    GstClock* clock = gst_element_get_clock(pipeline);
    if (clock) {
        const GstClockTime time = gst_clock_get_time(clock), base = gst_element_get_base_time(pipeline);
        if (GST_CLOCK_TIME_IS_VALID(time) && GST_CLOCK_TIME_IS_VALID(base) && time >= base) running = time - base;
        gst_object_unref(clock);
    }
    // Copy a bounded snapshot under the lock; never log while blocking a streaming callback.
    Input video, audio;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        video = video_;
        audio = audio_;
    }
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
        "event=sample generation=%" G_GINT64_FORMAT " state=%s rate=%.2f buffering_pct=%d clock_running_ms=%" G_GINT64_FORMAT
        " media_position_ms=%" G_GINT64_FORMAT
        " video_attached=%d video_pts_ms=%" G_GINT64_FORMAT " video_running_ms=%" G_GINT64_FORMAT
        " video_segment=%u video_age_ms=%" G_GINT64_FORMAT " video_buffers=%" G_GUINT64_FORMAT " video_instant_override=%d"
        " audio_attached=%d audio_pts_ms=%" G_GINT64_FORMAT " audio_running_ms=%" G_GINT64_FORMAT
        " audio_segment=%u audio_age_ms=%" G_GINT64_FORMAT " audio_buffers=%" G_GUINT64_FORMAT " audio_instant_override=%d"
        " boundary=sink_input_not_presentation",
        generation_, gst_element_state_get_name(state), rate, buffering, ms(running), position < 0 ? -1 : position / GST_MSECOND,
        video.pad != nullptr, ms(video.pts), ms(video.running), video.segmentId,
        age(nowUs, video.arrivalUs), video.buffers, video.instantOverride,
        audio.pad != nullptr, ms(audio.pts), ms(audio.running), audio.segmentId,
        age(nowUs, audio.arrivalUs), audio.buffers, audio.instantOverride);
    reportQos();
}

void PlaybackDiagnostics::reportQos() {
    const gint64 nowUs = g_get_monotonic_time();
    const auto logQos = [&](const char* kind, Qos& value) {
        if (value.messages == value.reportedMessages) return;
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
            "event=qos generation=%" G_GINT64_FORMAT " scope=%s messages=%" G_GUINT64_FORMAT " new_messages=%" G_GUINT64_FORMAT
            " jitter_ms=%.3f age_ms=%" G_GINT64_FORMAT " processed=%" G_GUINT64_FORMAT
            " dropped=%" G_GUINT64_FORMAT " stats_format=%d",
            generation_, kind, value.messages, value.messages - value.reportedMessages,
            static_cast<double>(value.jitterNs) / GST_MSECOND,
            age(nowUs, value.arrivalUs), value.processed, value.dropped, value.format);
        value.reportedMessages = value.messages;
    };
    logQos("video_sink", videoQos_);
    logQos("audio_sink", audioQos_);
    logQos("upstream_or_other", otherQos_);
}

void PlaybackDiagnostics::qos(GstMessage* message) {
    Qos& target = GST_IS_AUDIO_BASE_SINK(GST_MESSAGE_SRC(message)) ? audioQos_ :
        (GST_IS_VIDEO_SINK(GST_MESSAGE_SRC(message)) ? videoQos_ : otherQos_);
    ++target.messages;
    target.arrivalUs = g_get_monotonic_time();
    gst_message_parse_qos_values(message, &target.jitterNs, nullptr, nullptr);
    gst_message_parse_qos_stats(message, &target.format, &target.processed, &target.dropped);
}

void PlaybackDiagnostics::marker(const char* event, gint64 positionMs, double rate) {
    if (active_) __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
        "event=%s generation=%" G_GINT64_FORMAT " position_ms=%" G_GINT64_FORMAT " rate=%.2f trace_id=%" G_GUINT64_FORMAT " since_load_ms=%" G_GINT64_FORMAT,
        event, generation_, positionMs, rate, traceId_, (g_get_monotonic_time() - loadStartedUs_) / 1000);
    if (active_ && (g_str_equal(event, "PAUSED") || g_str_equal(event, "PLAYING"))) {
        lastLogUs_ = 0; // Capture a fresh snapshot on the next PLAYING tick after a transition.
        if (g_str_equal(event, "PAUSED")) reportQos();
    }
}

void PlaybackDiagnostics::surfaceChange(const char* stage, bool hadWindow, bool hasWindow, bool keepGraph,
                                        bool cached, bool prepared, bool wantsPlay, gint64 startedUs) {
    if (!active_) return;
    const gint64 now = g_get_monotonic_time();
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSwitch",
        "event=surface_%s trace_id=%" G_GUINT64_FORMAT " generation=%" G_GINT64_FORMAT
        " had_window=%d has_window=%d keep_graph=%d cached=%d prepared=%d wants_play=%d elapsed_ms=%" G_GINT64_FORMAT " since_load_ms=%" G_GINT64_FORMAT,
        stage, traceId_, generation_, hadWindow, hasWindow, keepGraph, cached, prepared, wantsPlay,
        (now - startedUs) / 1000, (now - loadStartedUs_) / 1000);
}

void PlaybackDiagnostics::buffering(int percentage) {
    if (!active_) return;
    ++bufferMessages_;
    const gint64 now = g_get_monotonic_time();
    // Preserve start/completion and rebuffering transitions. Intermediate progress is sampled
    // at most once per second; report how many bus messages were coalesced, with real percent.
    const bool boundary = lastBufferPercentage_ < 0 ||
        ((percentage == 100) != (lastBufferPercentage_ == 100));
    if (!boundary && now - lastBufferLogUs_ < G_USEC_PER_SEC) return;
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSync",
        "event=buffering generation=%" G_GINT64_FORMAT " buffering_pct=%d messages=%u trace_id=%" G_GUINT64_FORMAT " since_load_ms=%" G_GINT64_FORMAT,
        generation_, percentage, bufferMessages_, traceId_, (now - loadStartedUs_) / 1000);
    lastBufferPercentage_ = percentage;
    lastBufferLogUs_ = now;
    bufferMessages_ = 0;
}

void PlaybackDiagnostics::cleanup(gint64 startedUs, GstStateChangeReturn result) {
    if (active_) reportQos(); // Keep unreported evidence from short playback sessions.
    if (active_) __android_log_print(result == GST_STATE_CHANGE_FAILURE ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO,
        "PlaybackSync", "event=pipeline_released generation=%" G_GINT64_FORMAT
        " elapsed_ms=%" G_GINT64_FORMAT " null_result=%d trace_id=%" G_GUINT64_FORMAT,
        generation_, (g_get_monotonic_time() - startedUs) / 1000, result, traceId_);
}

void PlaybackDiagnostics::clear() {
    // The owner has stopped the pipeline. Probe userdata lives until the session is destroyed.
    for (Input* input : {&video_, &audio_}) {
        if (input->pad) {
            if (input->probe) gst_pad_remove_probe(input->pad, input->probe);
            gst_object_unref(input->pad);
        }
    }
    std::lock_guard<std::mutex> lock(mutex_);
    video_ = Input{};
    audio_ = Input{};
    videoQos_ = audioQos_ = otherQos_ = Qos{};
    active_ = false;
    lastLogUs_ = 0;
    lastBufferLogUs_ = 0;
    lastBufferPercentage_ = -1;
    bufferMessages_ = 0;
}

#else
void PlaybackDiagnostics::begin(gint64, int, int, bool) {}
void PlaybackDiagnostics::attach(GstElement*, GstElement*) {}
void PlaybackDiagnostics::sample(GstElement*, double, int) {}
void PlaybackDiagnostics::qos(GstMessage*) {}
void PlaybackDiagnostics::marker(const char*, gint64, double) {}
void PlaybackDiagnostics::surfaceChange(const char*, bool, bool, bool, bool, bool, bool, gint64) {}
void PlaybackDiagnostics::buffering(int) {}
void PlaybackDiagnostics::cleanup(gint64, GstStateChangeReturn) {}
void PlaybackDiagnostics::clear() {}
void PlaybackDiagnostics::reportQos() {}
#endif
