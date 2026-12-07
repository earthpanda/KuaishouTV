// Device-native integration test: real qtdemux/AAC decode, coordinated sinks and PCM AFTER
// AudioBaseSink's rate conversion. A silent paced sink replaces the speaker, not the core.
#include "audio_rate_filter.h"
#include "segment_loop.h"
#include "input_uri.h"
#include "audio_tracks.h"
#include "audio_cutover.h"
#include <jni.h>
#include <gst/audio/gstaudiosink.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <map>
#include <string>
#include <thread>
#include <vector>
#include <unistd.h>
#include <fcntl.h>

void run_frame_step_tests(const char* path, int (*audioWrites)());
void run_video_scrub_tests(const char* path, int (*audioWrites)());
void run_buffered_timeline_tests();
void install_playback_event_trace();
void run_audio_cutover_control_test();
void run_audio_cutover_cancellation_test();
void run_audio_cutover_inflight_seek_test();

namespace {
std::mutex captureMutex;
std::vector<gint16> pcm;
std::string pcmCapturePath;
std::atomic<int> flushes{0}, segments{0}, frames{0};
std::atomic<int> rateFlushes{0};
std::atomic<int> rateMappingChecks{0};
std::atomic<int> audioStreamStarts{0};
std::atomic<int> videoFlushes{0};
std::atomic<gint64> audioStreamStartUs{0};
std::atomic<guint64> maximumAudioBlock{0};
constexpr guint64 playbackQueueTime = 3 * GST_SECOND;
constexpr gint64 captureBufferUs = 100000;
constexpr int selectionPollMs = 10;
std::atomic<gint64> lastFrameUs{0}, maximumGapUs{0};
PlaybackSegmentLoop* interval = nullptr; // Test control thread only, as in the real Session.
double loopRate = 1.0;
int continuations = 0;
std::atomic<bool> checkLoopFrames{false};
std::atomic<int> outsideLoopFrames{0};
std::atomic<gint64> expectedStart{0}, expectedEnd{0};
std::atomic<int> invalidTimelines{0}, renderedAudioBuffers{0};
std::atomic<gint64> writerMaxWaitUs{0}, writerTotalWaitUs{0};
std::atomic<int> writerCalls{0};
std::atomic<int> rateTraceBuffers{0}; // Test-only, bounded diagnostics for the complete transition.
void require(bool condition, const char* message);
bool amc_audio() { return std::getenv("PLAYBACK_AMC_AUDIO") != nullptr; }
std::mutex decoderLogMutex;
std::map<std::string, int> decoderNotLinked;
std::atomic<int> traceLines{0};
struct AudioTrace { std::string name; GstSegment segment; bool first = false; GstClockTime lastEnd = GST_CLOCK_TIME_NONE; };

void trace_audio_pad(GstPad* pad, const std::string& name) {
    if (!amc_audio() || g_object_get_data(G_OBJECT(pad), "test-audio-trace")) return;
    g_object_set_data(G_OBJECT(pad), "test-audio-trace", GINT_TO_POINTER(1));
    auto* trace = new AudioTrace{name, {}, false};
    gst_segment_init(&trace->segment, GST_FORMAT_TIME);
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH | GST_PAD_PROBE_TYPE_BUFFER),
        +[](GstPad* pad, GstPadProbeInfo* info, gpointer data) {
            auto& trace = *static_cast<AudioTrace*>(data);
            if (GST_PAD_PROBE_INFO_TYPE(info) & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
                auto* event = GST_PAD_PROBE_INFO_EVENT(info);
                if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
                    gst_event_copy_segment(event, &trace.segment);
                    trace.first = true;
                    if (++traceLines < 350) printf("audio_trace pad=%s segment=%u start=%llu stop=%llu base=%llu time=%llu rate=%.2f wall_us=%lld\n",
                        trace.name.c_str(), gst_event_get_seqnum(event), static_cast<unsigned long long>(trace.segment.start),
                        static_cast<unsigned long long>(trace.segment.stop), static_cast<unsigned long long>(trace.segment.base),
                        static_cast<unsigned long long>(trace.segment.time), trace.segment.rate,
                        static_cast<long long>(g_get_monotonic_time()));
                } else if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
                    guint group = 0; gst_event_parse_group_id(event, &group);
                    if (++traceLines < 350) printf("audio_trace pad=%s stream_start=%u group=%u\n", trace.name.c_str(), gst_event_get_seqnum(event), group);
                } else if (GST_EVENT_TYPE(event) == GST_EVENT_GAP) {
                    GstClockTime start, duration;
                    gst_event_parse_gap(event, &start, &duration);
                    if (GST_CLOCK_TIME_IS_VALID(trace.segment.stop) && start >= trace.segment.stop)
                        return GST_PAD_PROBE_OK; // skip already diagnosed out-of-range flood
                    if (++traceLines < 350) printf("audio_trace pad=%s gap_start=%llu gap_duration=%llu previous_pcm_end=%llu wall_us=%lld\n",
                        trace.name.c_str(), static_cast<unsigned long long>(start), static_cast<unsigned long long>(duration),
                        static_cast<unsigned long long>(trace.lastEnd), static_cast<long long>(g_get_monotonic_time()));
                } else if (GST_EVENT_TYPE(event) == GST_EVENT_EOS || GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP ||
                    GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT_DONE || GST_EVENT_TYPE(event) == GST_EVENT_GAP) {
                    if (++traceLines < 350) printf("audio_trace pad=%s event=%s seq=%u wall_us=%lld\n", trace.name.c_str(), GST_EVENT_TYPE_NAME(event), gst_event_get_seqnum(event), static_cast<long long>(g_get_monotonic_time()));
                    if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT_DONE && GST_PAD_DIRECTION(pad) == GST_PAD_SRC) {
                        auto* parent = gst_pad_get_parent_element(pad);
                        auto* factory = parent ? gst_element_get_factory(parent) : nullptr;
                        const bool amc = factory && g_str_has_prefix(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "amcauddec-");
                        if (parent) gst_object_unref(parent);
                        if (amc) {
                            const auto task = gst_pad_get_task_state(pad);
                            printf("audio_decoder_drained name=%s task=%d\n", trace.name.c_str(), task);
                            require(task == GST_TASK_PAUSED,
                                "drained MediaCodec output task pauses before completion, without another empty 100ms poll");
                        }
                    }
                }
            } else if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
                auto* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
                const auto pts = GST_BUFFER_PTS(buffer);
                trace.lastEnd = GST_CLOCK_TIME_IS_VALID(pts) && GST_BUFFER_DURATION_IS_VALID(buffer) ? pts + GST_BUFFER_DURATION(buffer) : GST_CLOCK_TIME_NONE;
                if (!trace.first) return GST_PAD_PROBE_OK;
                trace.first = false;
                if (++traceLines < 350) printf("audio_trace pad=%s first_pts=%llu running=%llu wall_us=%lld\n", trace.name.c_str(),
                    static_cast<unsigned long long>(pts), static_cast<unsigned long long>(gst_segment_to_running_time(&trace.segment, GST_FORMAT_TIME, pts)), static_cast<long long>(g_get_monotonic_time()));
            }
            return GST_PAD_PROBE_OK;
        }, trace, +[](gpointer data) { delete static_cast<AudioTrace*>(data); });
}

// Test-only observer; keep the default logger and its original errors enabled.
void decoder_log(GstDebugCategory* category, GstDebugLevel level, const gchar*, const gchar*,
    gint, GObject* object, GstDebugMessage* message, gpointer) {
    if (level != GST_LEVEL_ERROR || !object || !GST_IS_ELEMENT(object) ||
        !g_str_equal(gst_debug_category_get_name(category), "amcaudiodec") ||
        !strstr(gst_debug_message_get(message), "Downstream returned not-linked")) return;
    std::lock_guard<std::mutex> lock(decoderLogMutex);
    ++decoderNotLinked[GST_OBJECT_NAME(object)];
}

void pipeline_warning_log(GstDebugCategory* category, GstDebugLevel level, const gchar* file,
    const gchar*, gint line, GObject* object, GstDebugMessage* message, gpointer) {
    if (level > GST_LEVEL_WARNING) return;
    fprintf(stderr, "pipeline_warning category=%s object=%s location=%s:%d %s\n",
        gst_debug_category_get_name(category),
        object && GST_IS_OBJECT(object) ? GST_OBJECT_NAME(object) : "none",
        file, line, gst_debug_message_get(message));
}

void selector_log(GstDebugCategory* category, GstDebugLevel, const gchar*, const gchar*,
    gint, GObject* object, GstDebugMessage* message, gpointer) {
    if (!g_str_equal(gst_debug_category_get_name(category), "input-selector")) return;
    const auto* text = gst_debug_message_get(message);
    if (!strstr(text, "received event") && !strstr(text, "setting active pad") &&
        !strstr(text, "storing sticky event") && !strstr(text, "Cached buffers found")) return;
    printf("selector_trace time_us=%lld object=%s %s\n", static_cast<long long>(g_get_monotonic_time()),
        object && GST_IS_OBJECT(object) ? GST_OBJECT_NAME(object) : "none", gst_debug_message_get(message));
}

// Test-only state snapshots; no private structures or production logging.
void audio_state(GstElement* pipeline, const char* stage) {
    GstState state, pending;
    const auto result = gst_element_get_state(pipeline, &state, &pending, 0);
    gint64 position = -1;
    gst_element_query_position(pipeline, GST_FORMAT_TIME, &position);
    auto* clock = gst_element_get_clock(pipeline);
    const auto running = clock ? gst_clock_get_time(clock) - gst_element_get_base_time(pipeline) : GST_CLOCK_TIME_NONE;
    if (clock) gst_object_unref(clock);
    size_t samples;
    { std::lock_guard<std::mutex> lock(captureMutex); samples = pcm.size(); }
    printf("audio_state stage=%s result=%d state=%s pending=%s position_ms=%.2f running_ms=%.2f samples=%zu writes=%d frames=%d\n",
        stage, result, gst_element_state_get_name(state), gst_element_state_get_name(pending),
        position / double(GST_MSECOND), running / double(GST_MSECOND), samples, writerCalls.load(), frames.load());
    auto* sink = static_cast<GstBaseSink*>(g_object_get_data(G_OBJECT(pipeline), "test-audio-capture"));
    if (!sink) return;
    GST_BASE_SINK_PREROLL_LOCK(sink);
    printf("audio_state stage=%s need_preroll=%d have_preroll=%d playing_async=%d flushing=%d\n",
        stage, sink->need_preroll, sink->have_preroll, sink->playing_async, sink->flushing);
    GST_BASE_SINK_PREROLL_UNLOCK(sink);
    gst_element_get_state(GST_ELEMENT(sink), &state, &pending, 0);
    auto* ring = GST_AUDIO_BASE_SINK(sink)->ringbuffer;
    printf("audio_state stage=%s sink_state=%s sink_pending=%s ring_state=%d ring_done=%d ring_waiting=%d\n",
        stage, gst_element_state_get_name(state), gst_element_state_get_name(pending),
        ring ? g_atomic_int_get(&ring->state) : -1, ring ? g_atomic_int_get(&ring->segdone) : -1,
        ring ? g_atomic_int_get(&ring->waiting) : -1);
}

int audio_decoder_map(GstElement* pipeline, int count, const char* stage) {
    if (!amc_audio()) return 0;
    const int selected = playback_audio_tracks(pipeline).selected;
    int selectedErrors = 0;
    std::vector<std::string> streams;
    for (int index = 0; index < count; ++index) {
        GstPad* pad = nullptr;
        g_signal_emit_by_name(pipeline, "get-audio-pad", index, &pad);
        require(pad != nullptr, "audio selector pad exists");
        gchar* id = gst_pad_get_stream_id(pad);
        require(id != nullptr, "audio selector stream identity exists");
        streams.emplace_back(id);
        trace_audio_pad(pad, "selector-track-" + std::to_string(index));
        g_free(id); gst_object_unref(pad);
    }
    auto* iterator = gst_bin_iterate_recurse(GST_BIN(pipeline));
    GValue item = G_VALUE_INIT;
    std::vector<bool> mapped(count, false);
    while (true) {
        auto result = gst_iterator_next(iterator, &item);
        if (result == GST_ITERATOR_RESYNC) { gst_iterator_resync(iterator); continue; }
        if (result == GST_ITERATOR_DONE) break;
        require(result == GST_ITERATOR_OK, "decoder iteration succeeds");
        auto* element = GST_ELEMENT(g_value_get_object(&item));
        auto* factory = gst_element_get_factory(element);
        const char* klass = factory ? gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS) : "";
        if (klass && strstr(klass, "Decoder") && strstr(klass, "Audio")) {
            const char* name = gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory));
            require(g_str_has_prefix(name, "amcauddec-"), "actual AAC decoder is MediaCodec, no FFmpeg fallback");
            auto* pad = gst_element_get_static_pad(element, "src");
            gchar* id = pad ? gst_pad_get_stream_id(pad) : nullptr;
            const auto found = id ? std::find(streams.begin(), streams.end(), id) : streams.end();
            require(found != streams.end(), "decoder stream maps to catalog track");
            const int index = static_cast<int>(found - streams.begin());
            trace_audio_pad(pad, GST_OBJECT_NAME(element));
            auto* input = gst_element_get_static_pad(element, "sink");
            trace_audio_pad(input, std::string(GST_OBJECT_NAME(element)) + "-input");
            gst_object_unref(input);
            mapped[index] = true;
            int errors = 0;
            { std::lock_guard<std::mutex> lock(decoderLogMutex); errors = decoderNotLinked[GST_OBJECT_NAME(element)]; }
            if (index == selected) selectedErrors += errors;
            printf("amc_audio stage=%s selected=%d track=%d decoder=%s factory=%s not_linked=%d stream=%s\n",
                stage, selected, index, GST_OBJECT_NAME(element), name, errors, id);
            g_free(id); if (pad) gst_object_unref(pad);
        }
        g_value_reset(&item);
    }
    g_value_unset(&item); gst_iterator_free(iterator);
    require(std::all_of(mapped.begin(), mapped.end(), [](bool value) { return value; }),
        "every audio track has an actual MediaCodec decoder");
    return selectedErrors;
}
struct Timeline {
    GstSegment segment;
    GstClockTime lastRunning = GST_CLOCK_TIME_NONE;
    bool audio;
    explicit Timeline(bool isAudio) : audio(isAudio) { gst_segment_init(&segment, GST_FORMAT_TIME); }
};

GstPadProbeReturn timeline(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto& track = *static_cast<Timeline*>(data);
    if (GST_PAD_PROBE_INFO_TYPE(info) & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) track.lastRunning = GST_CLOCK_TIME_NONE;
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            gst_event_copy_segment(event, &track.segment);
            if (!GST_CLOCK_TIME_IS_VALID(track.segment.base)) ++invalidTimelines;
        }
    } else if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        const auto pts = GST_BUFFER_PTS(buffer);
        // Decoder preroll and SoundTouch tail may overlap the boundary. Validate
        // the clipped interval that AudioBaseSink/video sink can actually render.
        guint64 begin, end;
        const auto duration = GST_BUFFER_DURATION_IS_VALID(buffer) ? GST_BUFFER_DURATION(buffer) : 0;
        if (GST_BUFFER_PTS_IS_VALID(buffer) && gst_segment_clip(&track.segment, GST_FORMAT_TIME,
            pts, pts + duration, &begin, &end)) {
            const auto running = gst_segment_to_running_time(&track.segment, GST_FORMAT_TIME, begin);
            if (!GST_CLOCK_TIME_IS_VALID(running) ||
                (GST_CLOCK_TIME_IS_VALID(track.lastRunning) && running + GST_MSECOND < track.lastRunning))
                ++invalidTimelines;
            track.lastRunning = running;
            if (track.audio) ++renderedAudioBuffers;
        }
    }
    return GST_PAD_PROBE_OK;
}

void watch_timeline(GstElement* element, const char* padName, bool audio) {
    GstPad* pad = gst_element_get_static_pad(element, padName);
    require(pad != nullptr, "timeline pad available");
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH), timeline,
        new Timeline(audio), [](gpointer data) { delete static_cast<Timeline*>(data); });
    gst_object_unref(pad);
}
struct CaptureSink {
    GstAudioSink parent;
    GstSegment rateMapping;
    GstClock* rateClock; // Identity only; element retains the clock throughout a local reset.
    GstClockTime rateBaseTime;
    bool checkRateMapping;
};
struct CaptureSinkClass { GstAudioSinkClass parent; };
G_DEFINE_TYPE(CaptureSink, capture_sink, GST_TYPE_AUDIO_SINK)

void require(bool condition, const char* message) {
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", message);
        fflush(nullptr);
        // Failure terminates this isolated test process. Do not destroy capture mutexes while
        // GStreamer worker threads are still live and obscure the original assertion.
        std::_Exit(1);
    }
}
gboolean prepare(GstAudioSink*, GstAudioRingBufferSpec* spec) {
    require(GST_AUDIO_INFO_RATE(&spec->info) == 48000 && GST_AUDIO_INFO_CHANNELS(&spec->info) == 1,
        "test requires 48k mono PCM");
    spec->segsize = 480 * sizeof(gint16);
    spec->segtotal = 10;
    return TRUE;
}
gboolean unprepare(GstAudioSink*) { return TRUE; }
gint write_pcm(GstAudioSink*, gpointer data, guint length) {
    {
        std::lock_guard<std::mutex> lock(captureMutex);
        auto* samples = static_cast<gint16*>(data);
        pcm.insert(pcm.end(), samples, samples + length / sizeof(gint16));
    }
    const auto started = g_get_monotonic_time();
    std::this_thread::sleep_for(std::chrono::microseconds(length * 1000000ULL / 96000));
    const auto elapsed = g_get_monotonic_time() - started;
    writerTotalWaitUs += elapsed;
    ++writerCalls;
    auto maximum = writerMaxWaitUs.load();
    while (elapsed > maximum && !writerMaxWaitUs.compare_exchange_weak(maximum, elapsed)) {}
    return length;
}
guint delay(GstAudioSink*) { return 0; }
void noop(GstAudioSink*) {}
gboolean audio_event(GstBaseSink* sink, GstEvent* event) {
    const auto type = GST_EVENT_TYPE(event);
    const auto sequence = gst_event_get_seqnum(event);
    gboolean rateReset = FALSE;
    gst_structure_get_boolean(gst_event_get_structure(event), "playback-audio-rate-reset", &rateReset);
    auto* capture = reinterpret_cast<CaptureSink*>(sink);
    if (type == GST_EVENT_FLUSH_START) {
        capture->checkRateMapping = rateReset;
        if (rateReset) {
            capture->rateMapping = sink->segment;
            capture->rateClock = GST_ELEMENT_CLOCK(sink);
            capture->rateBaseTime = gst_element_get_base_time(GST_ELEMENT(sink));
        }
    }
    if (type == GST_EVENT_FLUSH_START && rateReset) ++rateFlushes;
    if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
        audioStreamStartUs = g_get_monotonic_time();
        ++audioStreamStarts;
    }
    if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START) ++flushes;
    if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) ++segments;
    const auto accepted = GST_BASE_SINK_CLASS(capture_sink_parent_class)->event(sink, event);
    if (type == GST_EVENT_SEGMENT && capture->checkRateMapping) {
        const auto& before = capture->rateMapping;
        const auto& after = sink->segment;
        const bool mappingMatches = accepted && before.rate == after.rate && before.applied_rate == after.applied_rate &&
            before.base == after.base && before.offset == after.offset && before.start == after.start &&
            before.stop == after.stop && before.time == after.time && before.flags == after.flags &&
            capture->rateClock == GST_ELEMENT_CLOCK(sink) &&
            capture->rateBaseTime == gst_element_get_base_time(GST_ELEMENT(sink));
        if (!mappingMatches) {
            printf("rate_reset_mapping accepted=%d rate=%.3f/%.3f applied=%.3f/%.3f base=%llu/%llu offset=%llu/%llu start=%llu/%llu stop=%llu/%llu time=%llu/%llu flags=%u/%u clock=%p/%p base_time=%llu/%llu\n",
                accepted, before.rate, after.rate, before.applied_rate, after.applied_rate,
                static_cast<unsigned long long>(before.base), static_cast<unsigned long long>(after.base),
                static_cast<unsigned long long>(before.offset), static_cast<unsigned long long>(after.offset),
                static_cast<unsigned long long>(before.start), static_cast<unsigned long long>(after.start),
                static_cast<unsigned long long>(before.stop), static_cast<unsigned long long>(after.stop),
                static_cast<unsigned long long>(before.time), static_cast<unsigned long long>(after.time),
                static_cast<unsigned>(before.flags), static_cast<unsigned>(after.flags),
                capture->rateClock, GST_ELEMENT_CLOCK(sink),
                static_cast<unsigned long long>(capture->rateBaseTime),
                static_cast<unsigned long long>(gst_element_get_base_time(GST_ELEMENT(sink))));
        }
        require(mappingMatches,
            "audio PCM reset preserves the latest rate mapping, clipping and shared clock");
        require(GST_AUDIO_BASE_SINK(sink)->next_sample == GST_CLOCK_TIME_NONE,
            "old PCM write alignment is discarded before new audio");
        capture->checkRateMapping = false;
        ++rateMappingChecks;
    }
    if (amc_audio() && (type == GST_EVENT_SEGMENT || type == GST_EVENT_INSTANT_RATE_SYNC_TIME)) {
        GST_OBJECT_LOCK(sink);
        const auto segment = sink->segment;
        GST_OBJECT_UNLOCK(sink);
        printf("audio_sink_segment event=%s seq=%u base=%llu start=%llu stop=%llu position=%llu offset=%llu rate=%.2f\n",
            gst_event_type_get_name(type), sequence, static_cast<unsigned long long>(segment.base),
            static_cast<unsigned long long>(segment.start), static_cast<unsigned long long>(segment.stop),
            static_cast<unsigned long long>(segment.position), static_cast<unsigned long long>(segment.offset), segment.rate);
    }
    return accepted;
}
GstFlowReturn capture_render(GstBaseSink* sink, GstBuffer* buffer) {
    const bool trace = rateTraceBuffers.load() > 0 && rateTraceBuffers.fetch_sub(1) > 0;
    const auto before = GST_AUDIO_BASE_SINK(sink)->next_sample;
    const auto segment = sink->segment;
    const auto started = g_get_monotonic_time();
    const auto result = GST_BASE_SINK_CLASS(capture_sink_parent_class)->render(sink, buffer);
    if (trace) printf("rate_pcm_render pts_ms=%.3f duration_ms=%.3f rate=%.2f base_ms=%.3f offset_ms=%.3f next_before=%llu next_after=%llu elapsed_ms=%.3f\n",
        GST_BUFFER_PTS(buffer) / double(GST_MSECOND), GST_BUFFER_DURATION(buffer) / double(GST_MSECOND),
        segment.rate, segment.base / double(GST_MSECOND), segment.offset / double(GST_MSECOND),
        static_cast<unsigned long long>(before), static_cast<unsigned long long>(GST_AUDIO_BASE_SINK(sink)->next_sample),
        (g_get_monotonic_time() - started) / 1000.0);
    return result;
}
void capture_sink_class_init(CaptureSinkClass* klass) {
    gst_element_class_set_static_metadata(GST_ELEMENT_CLASS(klass), "PCM capture", "Sink/Audio",
        "Paced silent test output", "PlaybackSDK");
    static GstStaticPadTemplate pad = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS,
        GST_STATIC_CAPS("audio/x-raw,format=S16LE,layout=interleaved,rate=48000,channels=1"));
    gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(klass), &pad);
    auto* audio = GST_AUDIO_SINK_CLASS(klass);
    audio->prepare = prepare; audio->unprepare = unprepare; audio->write = write_pcm;
    audio->delay = delay; audio->pause = noop; audio->stop = noop;
    GST_BASE_SINK_CLASS(klass)->event = audio_event;
    GST_BASE_SINK_CLASS(klass)->render = capture_render;
}
void capture_sink_init(CaptureSink* self) {
    self->checkRateMapping = false;
    g_object_set(self, "buffer-time", captureBufferUs, "latency-time", gint64{10000}, nullptr);
    auto* pad = gst_element_get_static_pad(GST_ELEMENT(self), "sink");
    gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, +[](GstPad*, GstPadProbeInfo* info, gpointer) {
        const auto duration = GST_BUFFER_DURATION(GST_PAD_PROBE_INFO_BUFFER(info));
        if (GST_CLOCK_TIME_IS_VALID(duration)) {
            auto maximum = maximumAudioBlock.load();
            while (duration > maximum && !maximumAudioBlock.compare_exchange_weak(maximum, duration)) {}
        }
        return GST_PAD_PROBE_OK;
    }, nullptr, nullptr);
    gst_object_unref(pad);
}
void frame(GstElement*, GstBuffer* buffer, GstPad*, gpointer) {
    ++frames;
    if (checkLoopFrames && GST_BUFFER_PTS_IS_VALID(buffer)) {
        const auto pts = GST_BUFFER_PTS(buffer);
        const auto duration = GST_BUFFER_DURATION_IS_VALID(buffer) ? GST_BUFFER_DURATION(buffer) : 50 * GST_MSECOND;
        if (pts >= static_cast<guint64>(expectedEnd.load()) || pts + duration <= static_cast<guint64>(expectedStart.load()))
            ++outsideLoopFrames;
    }
    const auto now = g_get_monotonic_time(), previous = lastFrameUs.exchange(now);
    if (previous) {
        const auto gap = now - previous;
        auto maximum = maximumGapUs.load();
        while (gap > maximum && !maximumGapUs.compare_exchange_weak(maximum, gap)) {}
    }
}
bool pump(GstElement* pipeline, int milliseconds) {
    GstBus* bus = gst_element_get_bus(pipeline);
    const auto deadline = g_get_monotonic_time() + milliseconds * 1000LL;
    bool eos = false;
    do {
        GstMessage* message = gst_bus_timed_pop(bus, 10 * GST_MSECOND);
        if (!message) continue;
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR) {
            GError* error = nullptr; gchar* debug = nullptr;
            gst_message_parse_error(message, &error, &debug);
            fprintf(stderr, "GStreamer: %s %s\n", error->message, debug ? debug : "");
            fflush(nullptr);
            // As with require(), keep live streaming threads from racing global
            // capture-mutex destruction and masking the original bus error.
            std::_Exit(1);
        }
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_LATENCY)
            gst_bin_recalculate_latency(GST_BIN(pipeline));
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_EOS) eos = true;
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_SEGMENT_DONE && interval) {
            const guint32 expected = interval->sequence;
            GstFormat doneFormat;
            gint64 donePosition;
            gst_message_parse_segment_done(message, &doneFormat, &donePosition);
            const auto requested = g_get_monotonic_time();
            printf("test_segment_continue_begin wall_us=%lld\n", static_cast<long long>(requested));
            const auto next = interval->onDone(pipeline, message);
            printf("test_segment_continue_end wall_us=%lld elapsed_us=%lld\n",
                static_cast<long long>(g_get_monotonic_time()), static_cast<long long>(g_get_monotonic_time() - requested));
            printf("test_segment_done received=%u expected=%u result=%d format=%d stop=%lld requested_stop=%lld\n",
                gst_message_get_seqnum(message), expected, static_cast<int>(next), static_cast<int>(doneFormat),
                static_cast<long long>(donePosition), static_cast<long long>(interval->endMs * GST_MSECOND));
            require(next != PlaybackSegmentLoop::Continuation::FAILED, "segment continuation accepted");
            if (next == PlaybackSegmentLoop::Continuation::QUEUED) ++continuations;
        }
        gst_message_unref(message);
    } while (g_get_monotonic_time() < deadline && !eos);
    gst_object_unref(bus);
    return eos;
}
gint64 position(GstElement* pipeline) {
    gint64 value = -1;
    require(gst_element_query_position(pipeline, GST_FORMAT_TIME, &value), "position query");
    return value;
}
struct Tone { double hz = 0, stablePercent = 0; };

Tone measure_tone(const std::vector<gint16>& samples, double threshold) {
    std::vector<size_t> periods;
    size_t previous = 0;
    bool below = false, havePrevious = false;
    for (size_t i = 0; i < samples.size(); ++i) {
        if (samples[i] < -threshold) below = true;
        else if (samples[i] > threshold && below) {
            if (havePrevious) periods.push_back(i - previous);
            previous = i; havePrevious = true; below = false;
        }
    }
    if (periods.empty()) return {};
    auto middle = periods.begin() + periods.size() / 2;
    std::nth_element(periods.begin(), middle, periods.end());
    const double median = *middle;
    const auto stable = std::count_if(periods.begin(), periods.end(), [median](size_t period) {
        return std::abs(static_cast<double>(period) - median) <= 2;
    });
    const double percent = 100.0 * stable / periods.size();
    // A long quiet interval is not a lower-frequency tone. Mixed old/new pitch
    // is still rejected unless at least 95% of measured periods agree.
    return {percent >= 95 ? 48000.0 / median : 0, percent};
}

void test_tone_measurement() {
    std::vector<gint16> tone(48000), halfPitch(48000), mixed(48000);
    for (size_t i = 0; i < tone.size(); ++i) {
        tone[i] = 4000 * std::sin(2 * G_PI * 440 * i / 48000);
        halfPitch[i] = 4000 * std::sin(2 * G_PI * 220 * i / 48000);
        mixed[i] = i < 24000 ? halfPitch[i] : tone[i];
        if (i >= 12000 && i < 14016) tone[i] = halfPitch[i] = 0; // 42ms gap
    }
    require(std::abs(measure_tone(tone, 400).hz - 440) < 6, "tone frequency is independent of a short quiet gap");
    require(std::abs(measure_tone(halfPitch, 400).hz - 220) < 6, "half-pitch output must remain detectable");
    require(measure_tone(mixed, 400).hz == 0, "mixed old/new pitch must not pass as a stable tone");
    puts("PASS: PCM estimator separates tone, short quiet gaps and mixed-pitch transitions");
}

double frequency() {
    std::vector<gint16> samples;
    { std::lock_guard<std::mutex> lock(captureMutex); samples.swap(pcm); }
    require(samples.size() > 12000, "enough output PCM for pitch check");
    if (!pcmCapturePath.empty()) {
        FILE* output = fopen(pcmCapturePath.c_str(), "wb");
        require(output != nullptr, "open PCM diagnostic window");
        require(fwrite(samples.data(), sizeof(gint16), samples.size(), output) == samples.size(), "write PCM diagnostic window");
        fclose(output);
    }
    double energy = 0;
    for (size_t i = 1; i < samples.size(); ++i) {
        energy += double(samples[i]) * samples[i];
    }
    require(energy / samples.size() > 10000, "audio is not silent");
    // Codec/loop boundaries can ring around zero and create several false crossings.
    // A complete negative-to-positive excursion rejects that noise; it still detects
    // a doubled/halved tone and does not change the 440 +/- 6 Hz acceptance range.
    const double threshold = std::sqrt(energy / samples.size()) * 0.1;
    const auto tone = measure_tone(samples, threshold);
    const auto nonzero = std::count_if(samples.begin(), samples.end(), [](gint16 value) { return value != 0; });
    size_t quiet = 0, longestQuiet = 0;
    for (auto value : samples) {
        quiet = std::abs(static_cast<int>(value)) <= 1 ? quiet + 1 : 0;
        longestQuiet = std::max(quiet, longestQuiet);
    }
    printf("pcm_window hz=%.2f stable_periods_pct=%.2f samples=%zu nonzero_pct=%.2f rms=%.2f max_quiet_ms=%.2f\n",
        tone.hz, tone.stablePercent, samples.size(), 100.0 * nonzero / samples.size(),
        std::sqrt(energy / samples.size()), longestQuiet / 48.0);
    require(longestQuiet < 12000 && nonzero * 10 > samples.size() * 9, "audio must not contain long or repeated quiet gaps");
    return tone.hz;
}
void clear_capture() { std::lock_guard<std::mutex> lock(captureMutex); pcm.clear(); }

// A sink can already own the next queued segment while the clock is still in
// the preceding one. The rate anchor then extrapolates to a negative media PTS.
void test_deferred_segment_rate() {
    for (const bool afterFlush : {false, true}) {
        auto* sink = gst_element_factory_make("fakesink", "deferred-rate");
        require(sink != nullptr, "deferred-rate sink");
        g_object_set(sink, "async", FALSE, nullptr);
        gst_element_set_state(sink, GST_STATE_PAUSED);
        auto* pad = gst_element_get_static_pad(sink, "sink");
        require(gst_pad_send_event(pad, gst_event_new_stream_start("deferred-rate")), "deferred stream start");
        GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
        segment.base = 4 * GST_SECOND; segment.stop = 16 * GST_SECOND;
        if (afterFlush) {
            require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "segment before flush");
            require(gst_pad_send_event(pad, gst_event_new_flush_start()), "deferred flush start");
            require(gst_pad_send_event(pad, gst_event_new_flush_stop(TRUE)), "deferred flush stop");
        }
        const auto empty = GST_BASE_SINK(sink)->segment;
        require(empty.format == GST_FORMAT_UNDEFINED, "no segment before stream or after reset flush");
        gst_element_send_event(sink, gst_event_new_instant_rate_sync_time(2, GST_SECOND, GST_SECOND));
        gst_element_send_event(sink, gst_event_new_instant_rate_sync_time(0.5, 2 * GST_SECOND, 3 * GST_SECOND));
        require(gst_segment_is_equal(&empty, &GST_BASE_SINK(sink)->segment),
            "time sync must not transform an undefined segment or read an uninitialized position");
        GstSegment bytes; gst_segment_init(&bytes, GST_FORMAT_BYTES);
        bytes.stop = 4096;
        require(gst_pad_send_event(pad, gst_event_new_segment(&bytes)), "non-time segment before time data");
        require(gst_segment_is_equal(&bytes, &GST_BASE_SINK(sink)->segment), "byte offsets must not receive a TIME mapping");
        gst_element_send_event(sink, gst_event_new_instant_rate_sync_time(0.5, 2 * GST_SECOND, 3 * GST_SECOND));
        require(gst_segment_is_equal(&bytes, &GST_BASE_SINK(sink)->segment), "sync during byte segment stays deferred");
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "first time segment after deferred rate");
        const auto adjusted = GST_BASE_SINK(sink)->segment;
        require(adjusted.rate == 0.5 && adjusted.base == 4 * GST_SECOND &&
            gst_segment_to_running_time(&adjusted, GST_FORMAT_TIME, GST_SECOND) == 6 * GST_SECOND,
            "late first segment uses the latest rate and shared clock anchors");
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "repeated deferred segment");
        require(gst_segment_is_equal(&adjusted, &GST_BASE_SINK(sink)->segment), "repeat preserves deferred mapping");
        require(gst_pad_send_event(pad, gst_event_new_flush_start()), "reset deferred rate flush start");
        require(gst_pad_send_event(pad, gst_event_new_flush_stop(TRUE)), "reset deferred rate flush stop");
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "fresh time segment");
        require(GST_BASE_SINK(sink)->segment.rate == 1 && GST_BASE_SINK(sink)->segment.base == segment.base,
            "reset-time flush cancels old deferred rate");
        gst_object_unref(pad); gst_element_set_state(sink, GST_STATE_NULL); gst_object_unref(sink);
    }
    puts("PASS: instant rate before first/post-flush segment preserves latest anchors, repeats and reset");
}

void test_rate_reset_sequence() {
    // Explicit numbers cover wrap-around without advancing the process-global
    // sequence generator or depending on streaming-thread timing.
    for (const bool wrap : {false, true}) {
        const guint32 oldSequence = wrap ? 0xfffffff0u : 2000u;
        const guint32 flushSequence = wrap ? 0xfffffff8u : 2001u;
        const guint32 nextSequence = wrap ? 5u : 2002u;
        auto* sink = gst_element_factory_make("fakesink", "reset-rate");
        auto* bus = gst_bus_new();
        require(sink && bus, "rate reset fixture");
        gst_element_set_bus(sink, bus);
        g_object_set(sink, "async", FALSE, nullptr);
        gst_element_set_state(sink, GST_STATE_PAUSED);
        auto* pad = gst_element_get_static_pad(sink, "sink");
        require(gst_pad_send_event(pad, gst_event_new_stream_start("reset-rate")), "rate reset stream");
        GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
        segment.stop = 16 * GST_SECOND;
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "initial reset-rate segment");
        const auto sync = [sink](guint32 sequence, double multiplier) {
            auto* event = gst_event_new_instant_rate_sync_time(multiplier, 0, 0);
            gst_event_set_seqnum(event, sequence);
            gst_element_send_event(sink, event);
        };
        const auto rate = [pad](guint32 sequence, double multiplier) {
            auto* event = gst_event_new_instant_rate_change(multiplier, GST_SEGMENT_FLAG_NONE);
            gst_event_set_seqnum(event, sequence);
            require(gst_pad_send_event(pad, event), "rate notification accepted");
        };
        const auto flush = [pad](guint32 sequence, bool resetTime) {
            auto* start = gst_event_new_flush_start(); gst_event_set_seqnum(start, sequence);
            auto* stop = gst_event_new_flush_stop(resetTime); gst_event_set_seqnum(stop, sequence);
            require(gst_pad_send_event(pad, start), "rate reset flush start");
            require(gst_pad_send_event(pad, stop), "rate reset flush stop");
        };
        sync(oldSequence, 2);
        require(GST_BASE_SINK(sink)->segment.rate == 2, "old override is active before seek");
        flush(flushSequence, true);
        // Real pads replay INSTANT_RATE_CHANGE before the new seek's SEGMENT;
        // an old broadcast can also arrive before this sink's new TIME mapping.
        rate(oldSequence, 2); sync(oldSequence, 2);
        require(GST_BASE_SINK(sink)->segment.format == GST_FORMAT_UNDEFINED,
            "obsolete sync does not create a post-flush mapping");
        auto* request = gst_bus_pop_filtered(bus, GST_MESSAGE_INSTANT_RATE_REQUEST);
        require(request == nullptr, "obsolete sticky rate must not request pipeline coordination");
        segment.rate = 2;
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "seek already contains latest 2x");
        require(GST_BASE_SINK(sink)->segment.rate == 2 && GST_BASE_SINK(sink)->segment.base == 0,
            "old override must not turn the new 2x segment into 4x");
        rate(oldSequence, 2); sync(oldSequence, 2);
        require(GST_BASE_SINK(sink)->segment.rate == 2, "late obsolete events remain cancelled after TIME");
        // A legitimate newer sync can precede this sink's first segment.
        flush(flushSequence, true);
        sync(nextSequence, 0.5);
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "new timeline accepts deferred latest sync");
        const auto adjusted = GST_BASE_SINK(sink)->segment;
        require(adjusted.rate == 1, "newer deferred rate applies once, also across seqnum wrap");
        flush(nextSequence + 1, false);
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "local PCM reset repeats segment");
        require(gst_segment_is_equal(&adjusted, &GST_BASE_SINK(sink)->segment),
            "reset-time false retains rate mapping and anchors");
        sync(nextSequence, 0.5);
        require(GST_BASE_SINK(sink)->segment.rate == 1, "local reset does not cancel valid sync");
        gst_object_unref(pad); gst_element_set_state(sink, GST_STATE_NULL);
        gst_element_set_bus(sink, nullptr); gst_object_unref(sink); gst_object_unref(bus);
    }
    puts("PASS: real flushing seek cancels old sticky rate/sync, preserving new and local-reset mappings");
}

void test_audio_rate_reset_sequence() {
    for (const bool standaloneFilter : {false, true}) {
        auto* sink = gst_element_factory_make("fakesink", nullptr);
        require(sink != nullptr, "audio reset sink");
        gst_object_ref_sink(sink);
        g_object_set(sink, "async", FALSE, "sync", FALSE, nullptr);
        GstElement* output;
        GstElement* pitch = nullptr;
        if (standaloneFilter) {
            output = gst_bin_new(nullptr);
            pitch = playback_create_audio_rate_filter();
            require(pitch != nullptr, "standalone rate compensation");
            gst_bin_add_many(GST_BIN(output), pitch, sink, nullptr);
            require(gst_element_link(pitch, sink), "standalone compensation link");
            auto* first = gst_element_get_static_pad(pitch, "sink");
            gst_element_add_pad(output, gst_ghost_pad_new("sink", first));
            gst_object_unref(first);
            gst_object_ref(pitch);
        } else {
            output = playback_create_audio_output(sink);
            require(output != nullptr, "production output rate owner");
            auto* iterator = gst_bin_iterate_elements(GST_BIN(output));
            GValue item = G_VALUE_INIT;
            while (gst_iterator_next(iterator, &item) == GST_ITERATOR_OK) {
                auto* element = GST_ELEMENT(g_value_get_object(&item));
                if (g_object_class_find_property(G_OBJECT_GET_CLASS(element), "output-rate"))
                    pitch = GST_ELEMENT(gst_object_ref(element));
                g_value_reset(&item);
            }
            g_value_unset(&item); gst_iterator_free(iterator);
            require(pitch != nullptr, "output owns actual rate compensation");
        }
        gst_element_set_state(output, GST_STATE_PAUSED);
        auto* input = gst_element_get_static_pad(output, "sink");
        require(gst_pad_send_event(input, gst_event_new_stream_start("audio-reset-rate")), "audio reset stream");
        auto* caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
        require(gst_pad_send_event(input, gst_event_new_caps(caps)), "audio reset caps");
        gst_caps_unref(caps);
        GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
        require(gst_pad_send_event(input, gst_event_new_segment(&segment)), "audio initial segment");
        const auto oldSequence = gst_util_seqnum_next();
        const auto rate = [input](guint32 sequence, double multiplier) {
            auto* event = gst_event_new_instant_rate_change(multiplier, GST_SEGMENT_FLAG_NONE);
            gst_event_set_seqnum(event, sequence);
            require(gst_pad_send_event(input, event), "audio rate notification handled");
        };
        rate(oldSequence, 2);
        gfloat value = 0; // GstPlaybackPitch exposes G_TYPE_FLOAT, not double.
        g_object_get(pitch, "pitch", &value, nullptr);
        require(value == 0.5, "old 2x has actual pitch compensation");
        const auto resetSequence = gst_util_seqnum_next();
        auto* start = gst_event_new_flush_start(); gst_event_set_seqnum(start, resetSequence);
        auto* stop = gst_event_new_flush_stop(TRUE); gst_event_set_seqnum(stop, resetSequence);
        require(gst_pad_send_event(input, start) && gst_pad_send_event(input, stop), "audio real seek reset");
        rate(oldSequence, 2); // replay before the seek segment
        segment.rate = 2;
        require(gst_pad_send_event(input, gst_event_new_segment(&segment)), "audio new segment already contains 2x");
        rate(oldSequence, 2); // replay after the segment
        g_object_get(pitch, "pitch", &value, nullptr);
        require(value == 0.5 && GST_BASE_SINK(sink)->segment.rate == 2,
            "cancelled rate must not alter pitch or double the sink rate");
        rate(gst_util_seqnum_next(), 0.5);
        g_object_get(pitch, "pitch", &value, nullptr);
        require(value == 1, "new audio rate after seek remains functional");
        gst_object_unref(input); gst_element_set_state(output, GST_STATE_NULL);
        gst_object_unref(pitch); gst_object_unref(sink); gst_object_unref(output);
    }
    puts("PASS: audio output gate and standalone pitch reject obsolete overrides after real seek");
}

void test_future_segment_rate() {
    struct Example { double baseRate, multiplier; guint64 start, expectedBase, nextBase; };
    for (const auto example : {Example{2, 0.5, 0, 3 * GST_SECOND, 7 * GST_SECOND},
                              Example{1, 2, 1325 * GST_MSECOND, 1500 * GST_MSECOND, 2500 * GST_MSECOND}}) {
        auto* sink = gst_element_factory_make("fakesink", nullptr);
        require(sink != nullptr, "future-segment sink");
        g_object_set(sink, "async", FALSE, nullptr);
        gst_element_set_state(sink, GST_STATE_PAUSED);
        auto* pad = gst_element_get_static_pad(sink, "sink");
        require(gst_pad_send_event(pad, gst_event_new_stream_start("future-rate")), "future stream start");
        GstSegment segment;
        gst_segment_init(&segment, GST_FORMAT_TIME);
        segment.rate = example.baseRate; segment.base = 2 * GST_SECOND;
        segment.start = segment.position = segment.time = example.start;
        segment.stop = example.start + GST_SECOND;
        segment.flags = GST_SEGMENT_FLAG_SEGMENT;
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "future segment");
        // No upstream peer: send_event's forwarding result is irrelevant; inspect
        // the actual BaseSink segment changed by its own event handler.
        gst_element_send_event(sink, gst_event_new_instant_rate_sync_time(example.multiplier, GST_SECOND, GST_SECOND));
        const auto adjusted = GST_BASE_SINK(sink)->segment;
        printf("future_segment rate=%.2f base_ms=%llu start_ms=%llu stop_ms=%llu\n", adjusted.rate,
            static_cast<unsigned long long>(adjusted.base / GST_MSECOND),
            static_cast<unsigned long long>(adjusted.start / GST_MSECOND),
            static_cast<unsigned long long>(adjusted.stop / GST_MSECOND));
        require(adjusted.rate == example.baseRate * example.multiplier && adjusted.base == example.expectedBase &&
            adjusted.start == segment.start && adjusted.stop == segment.stop && adjusted.time == segment.time &&
            adjusted.flags == segment.flags,
            "future segment adopts new rate without clamping the earlier clock anchor");
        segment.base = 4 * GST_SECOND;
        require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "next future segment");
        require(GST_BASE_SINK(sink)->segment.rate == example.baseRate * example.multiplier &&
            GST_BASE_SINK(sink)->segment.base == example.nextBase,
            "next segment preserves the same rate/time transform");
        gst_object_unref(pad); gst_element_set_state(sink, GST_STATE_NULL); gst_object_unref(sink);
    }
    puts("PASS: rate anchor before queued segment and following segment continuity");

    auto* sink = gst_element_factory_make("fakesink", nullptr);
    require(sink != nullptr, "past-segment sink");
    g_object_set(sink, "async", FALSE, nullptr);
    gst_element_set_state(sink, GST_STATE_PAUSED);
    auto* pad = gst_element_get_static_pad(sink, "sink");
    require(gst_pad_send_event(pad, gst_event_new_stream_start("past-rate")), "past stream start");
    GstSegment segment;
    gst_segment_init(&segment, GST_FORMAT_TIME);
    segment.rate = 2; segment.stop = GST_SECOND; segment.flags = GST_SEGMENT_FLAG_SEGMENT;
    require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "past segment");
    gst_element_send_event(sink, gst_event_new_instant_rate_sync_time(0.5, GST_SECOND, GST_SECOND));
    const auto adjusted = GST_BASE_SINK(sink)->segment;
    require(adjusted.rate == 1 && adjusted.base == GST_SECOND && adjusted.offset == 2 * GST_SECOND &&
        adjusted.stop == segment.stop && adjusted.flags == segment.flags,
        "late clock anchor must not be clamped back to segment stop");
    gst_object_unref(pad); gst_element_set_state(sink, GST_STATE_NULL); gst_object_unref(sink);
    puts("PASS: rate anchor past queued segment preserves the clock mapping");

    for (const guint64 offset : {guint64{0}, guint64{200 * GST_MSECOND}}) {
        auto* repeated = gst_element_factory_make("fakesink", nullptr);
        require(repeated != nullptr, "repeated-segment sink");
        g_object_set(repeated, "async", FALSE, nullptr);
        gst_element_set_state(repeated, GST_STATE_PAUSED);
        auto* input = gst_element_get_static_pad(repeated, "sink");
        require(gst_pad_send_event(input, gst_event_new_stream_start("audio-track-rate")), "repeated stream start");
        GstSegment original;
        gst_segment_init(&original, GST_FORMAT_TIME);
        original.base = 300 * GST_MSECOND; original.stop = 16 * GST_SECOND;
        original.offset = offset;
        require(gst_pad_send_event(input, gst_event_new_segment(&original)), "initial audio segment");
        gst_element_send_event(repeated, gst_event_new_instant_rate_sync_time(2, GST_SECOND, GST_SECOND));
        const auto before = gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 5 * GST_SECOND);
        require(before == (3150 * GST_MSECOND - offset / 2), "initial 2x mapping matches shared clock anchor");
        for (const guint64 position : {5 * GST_SECOND, 7 * GST_SECOND}) {
            original.position = position; // input-selector updates sticky position on a track switch.
            require(gst_pad_send_event(input, gst_event_new_segment(&original)), "repeated audio segment accepted");
            require(gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 5 * GST_SECOND) == before,
                "repeated segment with advanced position must preserve the same clock mapping");
        }
        original.base = 16 * GST_SECOND; original.position = 0; original.offset = 0;
        require(gst_pad_send_event(input, gst_event_new_segment(&original)), "loop after repeated audio segment");
        require(GST_BASE_SINK(repeated)->segment.base == 8500 * GST_MSECOND && GST_BASE_SINK(repeated)->segment.rate == 2,
            "loop after track switch keeps correct time mapping");
        gst_object_unref(input); gst_element_set_state(repeated, GST_STATE_NULL); gst_object_unref(repeated);
    }
    puts("PASS: repeated audio segment positions and following loop retain the instant-rate clock mapping");
    for (const double rate : {0.5, 1.0, 2.0}) {
        auto* repeated = gst_element_factory_make("fakesink", nullptr);
        require(repeated != nullptr, "multi-rate repeated-segment sink");
        g_object_set(repeated, "async", FALSE, nullptr);
        gst_element_set_state(repeated, GST_STATE_PAUSED);
        auto* input = gst_element_get_static_pad(repeated, "sink");
        require(gst_pad_send_event(input, gst_event_new_stream_start("repeat-after-rate")), "multi-rate stream");
        GstSegment original; gst_segment_init(&original, GST_FORMAT_TIME);
        original.base = 300 * GST_MSECOND; original.stop = 16 * GST_SECOND;
        require(gst_pad_send_event(input, gst_event_new_segment(&original)), "multi-rate initial segment");
        gst_element_send_event(repeated, gst_event_new_instant_rate_sync_time(2, GST_SECOND, GST_SECOND));
        const auto media = gst_segment_position_from_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 3 * GST_SECOND);
        const auto upstream = gst_segment_to_running_time(&original, GST_FORMAT_TIME, media);
        require(GST_CLOCK_TIME_IS_VALID(media) && GST_CLOCK_TIME_IS_VALID(upstream), "multi-rate anchor is valid");
        gst_element_send_event(repeated, gst_event_new_instant_rate_sync_time(rate, 3 * GST_SECOND, upstream));
        const auto expected = gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 10 * GST_SECOND);
        const auto stop = gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, original.stop);
        for (const guint64 position : {6 * GST_SECOND, 10 * GST_SECOND}) {
            original.position = position;
            require(gst_pad_send_event(input, gst_event_new_segment(&original)), "repeat after changing speed");
            require(gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 10 * GST_SECOND) == expected,
                "repeated segment preserves accumulated timing after 2x to 0.5x/1x/2x");
        }
        original.base += original.stop; original.position = 0;
        require(gst_pad_send_event(input, gst_event_new_segment(&original)), "true loop after multiple speed changes");
        require(gst_segment_to_running_time(&GST_BASE_SINK(repeated)->segment, GST_FORMAT_TIME, 0) == stop,
            "true next segment remains continuous after repeated-segment rate changes");
        gst_object_unref(input); gst_element_set_state(repeated, GST_STATE_NULL); gst_object_unref(repeated);
    }
    puts("PASS: repeated segments after 2x-to-0.5x/1x/2x preserve accumulated clock correction and following loop");
}

void test_mute(GstElement* pipeline) {
    GstElement* volume = gst_bin_get_by_name(GST_BIN(pipeline), "gain");
    require(volume != nullptr, "same volume element used by playback");
    const int baseFrames = frames, baseAudio = renderedAudioBuffers, baseFlushes = flushes;
    const int baseContinuations = continuations;
    g_object_set(volume, "mute", TRUE, nullptr);
    require(!pump(pipeline, 400), "mute settles without EOS");
    clear_capture();
    require(!pump(pipeline, 2000), "muted loop keeps advancing");
    {
        std::lock_guard<std::mutex> lock(captureMutex);
        require(pcm.size() >= 48000 && std::all_of(pcm.begin(), pcm.end(), [](gint16 sample) {
            return std::abs(static_cast<int>(sample)) <= 1;
        }), "mute outputs silence, not stopped PCM");
    }
    require(frames - baseFrames >= 45 && renderedAudioBuffers - baseAudio > 15 &&
        continuations > baseContinuations && flushes == baseFlushes && invalidTimelines == 0,
        "muting changes neither timeline nor segment loop/flush behavior");
    g_object_set(volume, "mute", FALSE, nullptr);
    require(!pump(pipeline, 400), "unmute settles");
    clear_capture();
    require(!pump(pipeline, 1000) && std::abs(frequency() - 440) < 6, "unmute restores continuous tone");
    gst_object_unref(volume);
    puts("PASS: mute/unmute during loop retains video, PCM, valid timestamps and no flushing");
}

void test_loop_rates(GstElement* pipeline) {
    for (const double rate : {2.0, 1.0, 0.5, 1.5, 1.0}) {
        require(playback_request_instant_rate(pipeline, rate), "change speed during active loop");
        loopRate = rate;
        require(!pump(pipeline, 650), "loop rate transition must not EOS");
        const int baseFrames = frames, baseAudio = renderedAudioBuffers, baseFlushes = flushes;
        const int baseCycles = continuations;
        lastFrameUs = 0; maximumGapUs = 0;
        writerMaxWaitUs = 0; writerTotalWaitUs = 0; writerCalls = 0;
        const auto start = g_get_monotonic_time();
        require(!pump(pipeline, 8000), "changed speed stays active across multiple loop boundaries");
        const double seconds = (g_get_monotonic_time() - start) / 1000000.0;
        const double fps = (frames.load() - baseFrames) / seconds;
        printf("loop_rate=%.2f cycles=%d fps=%.2f max_gap_ms=%.2f audio_buffers=%d invalid_timeline=%d flush_delta=%d writer_max_wait_ms=%.2f writer_mean_wait_ms=%.2f\n",
            rate, continuations - baseCycles, fps, maximumGapUs.load() / 1000.0,
            renderedAudioBuffers.load() - baseAudio, invalidTimelines.load(), flushes.load() - baseFlushes,
            writerMaxWaitUs.load() / 1000.0, writerTotalWaitUs.load() / (1000.0 * std::max(1, writerCalls.load())));
        require(continuations - baseCycles >= 2 && std::abs(fps - 24 * rate) < 24 * rate * 0.15 &&
            maximumGapUs < 250000 && flushes == baseFlushes && renderedAudioBuffers > baseAudio && invalidTimelines == 0,
            "latest rate persists with no long boundary wait or double speed");
        clear_capture();
        require(!pump(pipeline, 1000) && std::abs(frequency() - 440) < 6,
            "pitch compensation survives non-flushing loops at the latest rate");
    }
    puts("PASS: active loop 2x/1x/0.5x/1.5x/1x across repeated boundaries, correct cadence and pitch");
}

void change(GstElement* pipeline, double rate, bool paused = false) {
    const int beforeFlushes = flushes, beforeSegments = segments;
    const int beforeRateFlushes = rateFlushes, beforeVideoFlushes = videoFlushes;
    const auto beforePosition = position(pipeline), started = g_get_monotonic_time();
    maximumGapUs = 0;
    require(playback_request_instant_rate(pipeline, rate), "instant-rate request accepted");
    const auto commandUs = g_get_monotonic_time() - started;
    require(commandUs < 300000, "rate command must not block for rebuffering");
    if (paused) {
        pump(pipeline, 200);
        require(std::abs(position(pipeline) - beforePosition) < 100 * GST_MSECOND,
            "paused rate change must not move position");
        gst_element_set_state(pipeline, GST_STATE_PLAYING);
        lastFrameUs = 0;
    }
    pump(pipeline, 650); // drain bounded PCM and SoundTouch transition before spectral check
    clear_capture();
    const auto p0 = position(pipeline), t0 = g_get_monotonic_time();
    const int f0 = frames;
    pump(pipeline, 1000);
    const auto p1 = position(pipeline), t1 = g_get_monotonic_time();
    const double slope = double(p1 - p0) / ((t1 - t0) * 1000.0);
    double hz = frequency();
    // A non-serialized rate event cannot retroactively change PCM already in
    // SoundTouch/the sink. Measure and bound this transition instead of treating
    // its mixed-frequency window as the steady-state output pitch.
    int additionalSettleMs = 0;
    while (std::abs(hz - 440) >= 6 && additionalSettleMs < 2000) {
        printf("rate_transition rate=%.2f mixed_hz=%.2f additional_settle_ms=%d\n",
            rate, hz, additionalSettleMs);
        clear_capture();
        require(!pump(pipeline, 1000), "rate transition must not EOS");
        hz = frequency();
        additionalSettleMs += 1000;
    }
    printf("rate=%.2f command_ms=%.2f slope=%.3f hz=%.2f video_frames=%d max_gap_ms=%.2f flush_delta=%d segment_delta=%d\n",
        rate, commandUs / 1000.0, slope, hz, frames.load() - f0, maximumGapUs.load() / 1000.0,
        flushes.load() - beforeFlushes, segments.load() - beforeSegments);
    fflush(stdout);
    require(p0 >= beforePosition - 50 * GST_MSECOND && p1 > p0, "position must not rewind or freeze");
    require(std::abs(slope - rate) < 0.15, "media position advances at requested speed");
    require(std::abs(hz - 440) < 6, "output tone must retain its pitch");
    require(frames - f0 > 8 && maximumGapUs < 250000, "video presentation remains continuous");
    require(flushes - beforeFlushes == rateFlushes - beforeRateFlushes &&
        segments - beforeSegments == rateFlushes - beforeRateFlushes && videoFlushes == beforeVideoFlushes,
        "rate resets only audio output; no video/source flush or new source segment");
}

void test_loop(GstElement* pipeline) {
    PlaybackSegmentLoop loop;
    require(!PlaybackSegmentLoop::valid(-1, 1000) && !PlaybackSegmentLoop::valid(0, 499) &&
        !PlaybackSegmentLoop::valid(0, G_MAXINT64), "native range guards");
    require(loop.configure(pipeline, 1325, 2325, 1.0), "configure non-keyframe interval");
    interval = &loop;
    loopRate = 1;
    const guint32 stale = loop.sequence;
    require(!pump(pipeline, 500), "loop must not EOS during preparation");
    auto* oldDone = gst_message_new_segment_done(GST_OBJECT(pipeline), GST_FORMAT_TIME, 2325 * GST_MSECOND);
    gst_message_set_seqnum(oldDone, stale);
    const int baselineFlushes = flushes, baselineFrames = frames;
    const int baselineAudio = renderedAudioBuffers;
    expectedStart = 1325 * GST_MSECOND; expectedEnd = 2325 * GST_MSECOND;
    outsideLoopFrames = 0; checkLoopFrames = true;
    lastFrameUs = 0; maximumGapUs = 0; clear_capture();
    require(!pump(pipeline, 11500), "twelve cycles without EOS");
    checkLoopFrames = false;
    require(continuations >= 10 && frames - baselineFrames >= 240, "at least ten rendered cycles");
    require(loop.sequence != stale &&
        loop.onDone(pipeline, oldDone) == PlaybackSegmentLoop::Continuation::IGNORED, "ignore old completion after confirmed cycles");
    require(outsideLoopFrames == 0, "all rendered video buffers overlap the requested interval");
    require(flushes == baselineFlushes && maximumGapUs < 250000, "continuations do not flush or stall video");
    require(std::abs(frequency() - 440) < 6, "loop audio output retains the tone");
    require(invalidTimelines == 0 && renderedAudioBuffers - baselineAudio >= 100,
        "valid continuous A/V running-time and PCM across all loops");
    printf("loop_cycles_queued=%d video_frames=%d max_gap_ms=%.2f outside=%d continuation_flushes=%d\n",
        continuations, frames.load() - baselineFrames, maximumGapUs.load() / 1000.0,
        outsideLoopFrames.load(), flushes.load() - baselineFlushes);
    test_mute(pipeline);
    test_loop_rates(pipeline);
    gst_element_set_state(pipeline, GST_STATE_PAUSED);
    require(gst_element_get_state(pipeline, nullptr, nullptr, 2 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "loop pause settles");
    const auto before = position(pipeline);
    const int pausedFrames = frames;
    pump(pipeline, 400);
    require(std::abs(position(pipeline) - before) < 100 * GST_MSECOND && frames == pausedFrames, "paused loop stays still");
    require(playback_request_instant_rate(pipeline, 2.0), "paused loop instant speed");
    loopRate = 2.0;
    gst_element_set_state(pipeline, GST_STATE_PLAYING);
    require(!pump(pipeline, 2500), "loop continues at changed speed");
    require(loop.configure(pipeline, 4321, 4821, loopRate), "replace with minimum interval");
    require(!pump(pipeline, 3000), "short loop at 2x");
    // Same stop-reset semantics as explicit seek/clear in the SDK. NONE would retain B.
    require(gst_element_seek(pipeline, 2.0, GST_FORMAT_TIME,
        static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
        GST_SEEK_TYPE_SET, 5 * GST_SECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE), "leave loop");
    loop.clear();
    require(loop.onDone(pipeline, oldDone) == PlaybackSegmentLoop::Continuation::IGNORED, "cleared completion cannot restart loop");
    gst_message_unref(oldDone);
    interval = nullptr;
    require(!pump(pipeline, 1500) && position(pipeline) > 7 * GST_SECOND, "cleared B does not truncate full playback");
    printf("PASS: segment loops, non-keyframe clipping, ten cycles, audio, no continuation flush, pause, speed, replace, stale messages and clear\n");
}
} // namespace

GstElement* create_pipeline(const char* path) {
    // Mirror JNI ownership and retain the caller's independent file position.
    const int original = open(path, O_RDONLY | O_CLOEXEC);
    require(original >= 0 && lseek(original, 73, SEEK_SET) == 73, "open and position fixture descriptor");
    const int fd = fcntl(original, F_DUPFD_CLOEXEC, 0);
    close(original);
    require(fd >= 0, "duplicate fixture descriptor");
    const auto uri = playback_uri_for_fd(fd);
    require(uri.find("playbackfd://") == 0, "regular fd uses authorized random-access input");
    GError* error = nullptr;
    GstElement* pipeline = gst_parse_launch(
        "playbackfdsrc name=source ! qtdemux name=d "
        "d.video_0 ! queue ! h264parse ! avdec_h264 ! fakesink name=video sync=true signal-handoffs=true "
        "d.audio_0 ! queue ! aacparse ! avdec_aac ! audioconvert ! audioresample ! volume name=gain", &error);
    if (error) fprintf(stderr, "parse: %s\n", error->message);
    GstElement* video = pipeline ? gst_bin_get_by_name(GST_BIN(pipeline), "video") : nullptr;
    auto* audio = GST_ELEMENT(g_object_new(capture_sink_get_type(), nullptr));
    gst_object_ref_sink(audio);
    auto* output = playback_create_audio_output(audio);
    require(pipeline && !error && video && output, "native plugins and production audio output available");
    g_signal_connect(video, "handoff", G_CALLBACK(frame), nullptr);
    auto* videoPad = gst_element_get_static_pad(video, "sink");
    gst_pad_add_probe(videoPad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH), +[](GstPad*, GstPadProbeInfo* info, gpointer) {
            if (GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info)) == GST_EVENT_FLUSH_START) ++videoFlushes;
            return GST_PAD_PROBE_OK;
        }, nullptr, nullptr);
    gst_object_unref(videoPad);
    watch_timeline(video, "sink", false);
    gst_object_unref(video);
    GstElement* source = gst_bin_get_by_name(GST_BIN(pipeline), "source");
    require(gst_uri_handler_set_uri(GST_URI_HANDLER(source), uri.c_str(), nullptr), "bind authorized input URI");
    g_object_set_data_full(G_OBJECT(pipeline), "owned-input-fd", new int(fd), [](gpointer data) {
        auto* descriptor = static_cast<int*>(data);
        require(lseek(*descriptor, 0, SEEK_CUR) == 73, "random-access playback preserves caller file offset");
        close(*descriptor); delete descriptor;
    });
    gst_object_unref(source);
    // The rate/loop integration fixture must use the whole production output,
    // including its old-PCM discard policy, rather than a standalone pitch node.
    GstElement* gain = gst_bin_get_by_name(GST_BIN(pipeline), "gain");
    require(gst_bin_add(GST_BIN(pipeline), output) && gst_element_link(gain, output),
        "link decoded audio to production output");
    watch_timeline(audio, "sink", true);
    gst_object_unref(gain); gst_object_unref(audio);
    return pipeline;
}

// Keep playbin's real queues/stream synchronizer. The direct demux pipeline above
// cannot detect seconds of old-pitch PCM queued AFTER the former audio-filter.
GstElement* create_playbin_capture(const char* path) {
    traceLines = 0;
    auto* pipeline = gst_element_factory_make("playbin", nullptr);
    auto* video = gst_element_factory_make("fakesink", nullptr);
    auto* audio = GST_ELEMENT(g_object_new(capture_sink_get_type(), nullptr));
    require(pipeline && video && audio, "playbin capture elements");
    g_object_set_data(G_OBJECT(pipeline), "test-audio-capture", audio);
    gst_object_ref_sink(video); gst_object_ref_sink(audio);
    auto* output = playback_create_audio_output(audio);
    require(output != nullptr, "production audio output bin");
    require(playback_configure_audio_selector(pipeline), "production clock-synchronized audio selector");
    gst_object_ref_sink(output);
    g_object_set(video, "sync", TRUE, "signal-handoffs", TRUE, nullptr);
    auto* videoPad = gst_element_get_static_pad(video, "sink");
    gst_pad_add_probe(videoPad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH), +[](GstPad*, GstPadProbeInfo* info, gpointer) {
            if (GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info)) == GST_EVENT_FLUSH_START) ++videoFlushes;
            return GST_PAD_PROBE_OK;
        }, nullptr, nullptr);
    gst_object_unref(videoPad);
    if (amc_audio()) {
        auto* pad = gst_element_get_static_pad(audio, "sink");
        trace_audio_pad(pad, "pcm-output"); gst_object_unref(pad);
        pad = gst_element_get_static_pad(video, "sink");
        trace_audio_pad(pad, "video-output"); gst_object_unref(pad);
    }
    g_signal_connect(video, "handoff", G_CALLBACK(frame), nullptr);
    g_signal_connect(pipeline, "element-setup", G_CALLBACK(+[](GstElement*, GstElement* element, gpointer) {
        auto* factory = gst_element_get_factory(element);
        const char* name = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : "";
        if (g_str_equal(name, "queue") || g_str_equal(name, "queue2") || g_str_equal(name, "multiqueue"))
            g_object_set(element, "max-size-bytes", guint{16 * 1024 * 1024}, "max-size-time", playbackQueueTime, nullptr);
        playback_configure_audio_queue(element);
        if (g_str_equal(name, "queue") && g_str_equal(GST_OBJECT_NAME(element), "aqueue") && amc_audio()) {
            for (const auto* direction : {"sink", "src"}) {
                auto* pad = gst_element_get_static_pad(element, direction);
                trace_audio_pad(pad, std::string("aqueue-") + direction);
                gst_object_unref(pad);
            }
        }
    }), nullptr);
    // The AMC mode leaves audio ranks at production defaults and verifies the actual factory.
    // Video remains software/fakesink in this isolated PCM test, not hardware/GPU validation.
    for (const auto* name : {"avdec_h264", "avdec_aac"}) {
        if (amc_audio() && g_str_equal(name, "avdec_aac")) continue;
        auto* factory = gst_element_factory_find(name);
        require(factory != nullptr, "playbin software test decoder");
        gst_plugin_feature_set_rank(GST_PLUGIN_FEATURE(factory), GST_RANK_PRIMARY + 10000);
        gst_object_unref(factory);
    }
    const int original = open(path, O_RDONLY | O_CLOEXEC);
    require(original >= 0, "playbin fixture open");
    const int fd = fcntl(original, F_DUPFD_CLOEXEC, 0);
    close(original);
    require(fd >= 0, "playbin fixture duplicate");
    g_object_set_data_full(G_OBJECT(pipeline), "owned-input-fd", new int(fd), [](gpointer data) {
        close(*static_cast<int*>(data)); delete static_cast<int*>(data);
    });
    guint flags = 0;
    g_object_get(pipeline, "flags", &flags, nullptr);
    flags &= ~((1u << 2) | (1u << 9) | (1u << 10));
    const auto uri = playback_uri_for_fd(fd);
    g_object_set(pipeline, "uri", uri.c_str(), "video-sink", video, "audio-sink", output, "flags", flags, nullptr);
    gst_object_unref(video); gst_object_unref(audio); gst_object_unref(output);
    return pipeline;
}

void test_playbin_rate_transition(const char* path) {
    auto* pipeline = create_playbin_capture(path);
    gst_element_set_state(pipeline, GST_STATE_PLAYING);
    require(!pump(pipeline, 1000), "prepare playbin capture");
    PlaybackSegmentLoop loop;
    interval = &loop;
    for (const double baseRate : {1.0, 2.0}) {
        require(loop.configure(pipeline, 1325, 2325, baseRate), "configure playbin interval");
        require(!pump(pipeline, 500), "settle playbin interval");
        require(playback_request_instant_rate(pipeline, 2), "playbin 2x");
        require(!pump(pipeline, 3000), "fill real playbin queues at 2x");
        clear_capture();
        require(!pump(pipeline, 1000) && std::abs(frequency() - 440) < 6, "playbin 2x pitch");
        const int beforeFlushes = flushes;
        const int beforeRateFlushes = rateFlushes, beforeVideoFlushes = videoFlushes;
        maximumGapUs = 0; lastFrameUs = 0;
        require(playback_request_instant_rate(pipeline, 1), "playbin 2x to 1x");
        require(!pump(pipeline, 350), "bound algorithm/device-rate transition");
        clear_capture();
        require(!pump(pipeline, 600), "capture first normal-rate audio window");
        const auto hz = frequency();
        printf("playbin_base_rate=%.1f transition_settle_ms=350 first_window_hz=%.2f flush_delta=%d\n",
            baseRate, hz, flushes.load() - beforeFlushes);
        require(std::abs(hz - 440) < 6, "normal pitch returns before several loop iterations");
        clear_capture();
        const int beforeFrames = frames;
        require(!pump(pipeline, 2500), "normal playback survives further boundaries");
        size_t quiet = 0, longestQuiet = 0;
        {
            std::lock_guard<std::mutex> lock(captureMutex);
            require(pcm.size() > 96000, "continued real output PCM");
            for (auto value : pcm) {
                quiet = std::abs(static_cast<int>(value)) <= 1 ? quiet + 1 : 0;
                longestQuiet = std::max(quiet, longestQuiet);
            }
        }
        printf("playbin_base_rate=%.1f max_quiet_ms=%.2f video_frames=%d max_gap_ms=%.2f\n",
            baseRate, longestQuiet / 48.0, frames.load() - beforeFrames, maximumGapUs.load() / 1000.0);
        require(longestQuiet < 12000 && frames - beforeFrames >= 45 && maximumGapUs < 250000 &&
            flushes == beforeFlushes + 1 && rateFlushes == beforeRateFlushes + 1 && videoFlushes == beforeVideoFlushes,
            "no multi-loop silence or video stall; only one audio PCM reset on return to 1x");
    }
    interval = nullptr;
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(pipeline);
    puts("PASS: real playbin queues, base 1x/2x, prompt 2x-to-1x pitch recovery and continued PCM");
}

// Unlike the steady-state spectral windows above, never discard the first
// buffers after a rate request: those buffers contain the reported silence.
void test_complete_rate_transitions(const char* path) {
    auto* pipeline = create_playbin_capture(path);
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "start complete rate transition fixture");
    require(!pump(pipeline, 1800), "rate transition fixture prepares");
    if (amc_audio()) audio_decoder_map(pipeline, 1, "complete-rate-transition");
    const int beforeFlushes = flushes;
    const int beforeRateFlushes = rateFlushes;
    const int beforeMappingChecks = rateMappingChecks;
    const int beforeVideoFlushes = videoFlushes;
    int requests = 0;
    for (const double rate : {2.0, 1.0, 0.5, 1.0, 2.0, 0.5, 1.0}) {
        clear_capture();
        require(!pump(pipeline, 200), "capture audio before rate change");
        const int beforeSegments = segments;
        rateTraceBuffers = 12;
        const auto started = g_get_monotonic_time();
        require(playback_request_instant_rate(pipeline, rate), "complete rate transition accepted");
        require(!pump(pipeline, 2400), "capture entire rate transition without EOS");
        size_t quiet = 0, longestQuiet = 0, nonzero = 0, samples = 0;
        {
            std::lock_guard<std::mutex> lock(captureMutex);
            samples = pcm.size();
            for (const auto value : pcm) {
                quiet = std::abs(static_cast<int>(value)) <= 1 ? quiet + 1 : 0;
                longestQuiet = std::max(quiet, longestQuiet);
                nonzero += value != 0;
            }
        }
        printf("complete_rate_transition rate=%.2f elapsed_ms=%.2f samples=%zu max_quiet_ms=%.2f nonzero_pct=%.2f flush_delta=%d segment_delta=%d\n",
            rate, (g_get_monotonic_time() - started) / 1000.0, samples, longestQuiet / 48.0,
            samples ? 100.0 * nonzero / samples : 0, flushes.load() - beforeFlushes, segments.load() - beforeSegments);
        ++requests;
        // The user explicitly permits silence over discarded PCM. Preserve the
        // complete measurement; require the actual local reset and recovery,
        // rather than discarding the transient or relaxing steady-state checks.
        require(samples > 96000 && nonzero > 24000,
            "complete rate transition captures both discarded interval and recovered PCM");
        require(rateFlushes == beforeRateFlushes + requests &&
            rateMappingChecks == beforeMappingChecks + requests &&
            flushes == beforeFlushes + requests && segments == beforeSegments + 1 && videoFlushes == beforeVideoFlushes,
            "each rate change discards old audio PCM once, with no video/source flush or seek");
        clear_capture();
        require(!pump(pipeline, 1000) && std::abs(frequency() - 440) < 6,
            "complete transition retains steady-state pitch");
    }
    // Exercise the PAUSED -> PLAYING window repeatedly, with the same output
    // and clock: a queued rate reset must not block its own control-thread resume.
    PlaybackSegmentLoop loop;
    require(loop.configure(pipeline, 1325, 2325, 1.0), "prepare paused-rate loop");
    interval = &loop;
    require(!pump(pipeline, 500), "paused-rate loop prepares");
    for (const double rate : {2.0, 0.5, 1.0, 2.0, 0.5, 1.0, 2.0, 0.5, 1.0}) {
        require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE &&
            gst_element_get_state(pipeline, nullptr, nullptr, 2 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "pause output before rate reset");
        const int localResets = rateFlushes, localMappings = rateMappingChecks;
        const auto pausedPosition = position(pipeline), started = g_get_monotonic_time();
        require(playback_request_instant_rate(pipeline, rate) &&
            g_get_monotonic_time() - started < 300000, "paused rate does not block resume");
        require(!pump(pipeline, 50) && std::abs(position(pipeline) - pausedPosition) < 100 * GST_MSECOND,
            "paused rate keeps media position");
        require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE &&
            !pump(pipeline, 700), "resume with pending rate reset");
        require(rateFlushes == localResets + 1 && rateMappingChecks == localMappings + 1,
            "paused rate resets old PCM once on resume and retains the latest mapping");
    }
    require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE &&
        gst_element_get_state(pipeline, nullptr, nullptr, 2 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS &&
        playback_request_instant_rate(pipeline, 2.0), "prepare pending rate before normal seek");
    interval = nullptr;
    loop.clear();
    const gboolean normalSeekAccepted = gst_element_seek(pipeline, 1.0, GST_FORMAT_TIME,
        static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
        GST_SEEK_TYPE_SET, 5 * GST_SECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
    GstState seekState = GST_STATE_VOID_PENDING, seekPending = GST_STATE_VOID_PENDING;
    const GstStateChangeReturn seekResult = normalSeekAccepted ?
        gst_element_get_state(pipeline, &seekState, &seekPending, 2 * GST_SECOND) : GST_STATE_CHANGE_FAILURE;
    printf("paused_rate_normal_seek accepted=%d result=%d state=%s pending=%s\n", normalSeekAccepted,
        seekResult, gst_element_state_get_name(seekState), gst_element_state_get_name(seekPending));
    require(normalSeekAccepted && seekResult == GST_STATE_CHANGE_SUCCESS,
        "normal seek replaces pending rate while paused");
    const int afterSeekResets = rateFlushes;
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE &&
        !pump(pipeline, 650), "resume after normal seek cancels pending rate");
    clear_capture();
    require(!pump(pipeline, 1000) && std::abs(frequency() - 440) < 6 &&
        rateFlushes == afterSeekResets, "no stale rate reset after seek; normal audio recovers");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(pipeline);
    puts("PASS: normal seek cancels a pending paused audio rate reset");
    puts("PASS: repeated paused rate resets preserve resume, position and latest mapping");
    puts("PASS: complete rate transitions discard old PCM, preserve video and recover correct audio");
}

bool select_audio(GstElement* pipeline, int index, double outputRate = 1) {
    const bool changed = playback_audio_tracks(pipeline).selected != index;
    const int before = audioStreamStarts;
    const auto started = g_get_monotonic_time();
    PlaybackAudioSelection selection;
    if (!selection.begin(pipeline, 1, index)) return false;
    while (selection.poll(pipeline) == PlaybackAudioSelection::WAIT) pump(pipeline, selectionPollMs);
    if (selection.poll(pipeline) != PlaybackAudioSelection::COMPLETE) return false;
    printf("audio_selector_ack target=%d elapsed_ms=%.2f\n", index,
        (g_get_monotonic_time() - started) / 1000.0);
    GstState state = GST_STATE_NULL;
    gst_element_get_state(pipeline, &state, nullptr, 0);
    if (state != GST_STATE_PLAYING) return true; // Paused selection must not force audio output.
    if (!changed) return true; // No new STREAM_START is expected for the same track.
    require(outputRate >= 0.5 && outputRate <= 2, "selected audio output rate is valid");
    require(audioStreamStarts > before, "selection completion includes the new stream output boundary");
    const auto elapsed = audioStreamStartUs.load() - started;
    printf("audio_selector_to_output_ms=%.2f output_rate=%.2f\n", elapsed / 1000.0, outputRate);
    require(elapsed >= 0 && elapsed < 500000, "new selected stream reaches output within 500ms");
    return true;
}

double recent_tone() {
    std::vector<gint16> tail;
    { std::lock_guard<std::mutex> lock(captureMutex);
        if (pcm.size() >= 4800) tail.assign(pcm.end() - 4800, pcm.end()); }
    return tail.empty() ? 0 : measure_tone(tail, 400).hz;
}

void test_audio_tail_gap_order() {
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* sink = gst_element_factory_make("fakesink", nullptr);
    require(pipeline && sink, "tail GAP ordering fixture");
    gst_object_ref_sink(sink);
    g_object_set(sink, "async", FALSE, "sync", FALSE, nullptr);
    auto* output = playback_create_audio_output(sink);
    require(output != nullptr, "tail GAP uses production audio output");
    gst_object_unref(sink);
    gst_bin_add(GST_BIN(pipeline), output);
    auto* ghost = gst_element_get_static_pad(output, "sink");
    auto* target = gst_ghost_pad_get_target(GST_GHOST_PAD(ghost));
    auto* source = gst_pad_new("tail-gap-source", GST_PAD_SRC);
    require(target && source && gst_pad_link(source, ghost) == GST_PAD_LINK_OK, "tail GAP input link");
    std::string order;
    gst_pad_add_probe(target, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM),
        +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
            auto& order = *static_cast<std::string*>(data);
            if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) order += 'B';
            else {
                const auto type = GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info));
                if (type == GST_EVENT_GAP) order += 'G';
                if (type == GST_EVENT_SEGMENT_DONE) order += 'D';
            }
            return GST_PAD_PROBE_OK;
        }, &order, nullptr);
    gst_pad_set_active(source, TRUE);
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "tail GAP fixture starts");
    require(gst_pad_push_event(source, gst_event_new_stream_start("tail-gap")), "tail GAP stream");
    auto* caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
    require(gst_pad_push_event(source, gst_event_new_caps(caps)), "tail GAP caps"); gst_caps_unref(caps);
    GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
    segment.start = GST_SECOND; segment.stop = 2 * GST_SECOND;
    require(gst_pad_push_event(source, gst_event_new_segment(&segment)), "tail GAP segment");
    const auto push = [&](GstClockTime pts, GstClockTime duration = 10 * GST_MSECOND) {
        auto* buffer = gst_buffer_new_allocate(nullptr, gst_util_uint64_scale(duration, 48000 * sizeof(float), GST_SECOND), nullptr);
        gst_buffer_memset(buffer, 0, 0, gst_buffer_get_size(buffer));
        GST_BUFFER_PTS(buffer) = pts; GST_BUFFER_DURATION(buffer) = duration;
        require(gst_pad_push(source, buffer) == GST_FLOW_OK, "tail PCM accepted");
    };
    push(1700 * GST_MSECOND);
    require(gst_pad_push_event(source, gst_event_new_gap(1800 * GST_MSECOND, 200 * GST_MSECOND)), "early tail GAP accepted");
    require(order == "B", "tail GAP must not overtake decoder PCM still in flight");
    push(1710 * GST_MSECOND);
    require(gst_pad_push_event(source, gst_event_new_segment_done(GST_FORMAT_TIME, 2 * GST_SECOND)), "tail segment drained");
    require(order == "BBGD", "remaining PCM precedes tail GAP and segment completion");
    require(gst_pad_push_event(source, gst_event_new_gap(1800 * GST_MSECOND, 200 * GST_MSECOND)), "second pending tail");
    require(gst_pad_push_event(source, gst_event_new_flush_start()) &&
        gst_pad_push_event(source, gst_event_new_flush_stop(TRUE)), "real seek clears pending tail");
    require(gst_pad_push_event(source, gst_event_new_segment(&segment)) && order == "BBGD",
        "cancelled tail never leaks into a new seek segment");
    order.clear();
    push(1700 * GST_MSECOND);
    require(gst_pad_push_event(source, gst_event_new_gap(1800 * GST_MSECOND, 200 * GST_MSECOND)), "covered tail GAP accepted");
    push(1800 * GST_MSECOND, 200 * GST_MSECOND);
    require(gst_pad_push_event(source, gst_event_new_segment_done(GST_FORMAT_TIME, 2 * GST_SECOND)) && order == "BBD",
        "PCM covering a deferred tail removes the obsolete GAP instead of waiting at B");
    require(gst_pad_push_event(source, gst_event_new_segment(&segment)), "partially covered tail starts a new segment");
    GstClockTime remaining[2] = {GST_CLOCK_TIME_NONE, GST_CLOCK_TIME_NONE};
    gst_pad_add_probe(target, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
        +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
            auto* event = GST_PAD_PROBE_INFO_EVENT(info);
            auto* seen = static_cast<GstClockTime*>(data);
            if (GST_EVENT_TYPE(event) == GST_EVENT_GAP) gst_event_parse_gap(event, seen, seen + 1);
            return GST_PAD_PROBE_OK;
        }, remaining, nullptr);
    order.clear();
    push(1800 * GST_MSECOND, 100 * GST_MSECOND);
    require(gst_pad_push_event(source, gst_event_new_gap(1800 * GST_MSECOND, 200 * GST_MSECOND)), "partially covered GAP accepted");
    require(gst_pad_push_event(source, gst_event_new_segment_done(GST_FORMAT_TIME, 2 * GST_SECOND)) &&
        order == "BGD" && remaining[0] == 1900 * GST_MSECOND && remaining[1] == 100 * GST_MSECOND,
        "only the uncovered tail interval is forwarded, preserving genuine missing audio");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_pad_unlink(source, ghost); gst_pad_set_active(source, FALSE);
    gst_object_unref(source); gst_object_unref(target); gst_object_unref(ghost); gst_object_unref(pipeline);
    puts("PASS: async decoder tail PCM precedes GAP/completion and real flush cancels pending tail");
}

void test_audio_cutover_preroll_state() {
    auto* element = gst_element_factory_make("fakesink", nullptr);
    require(element != nullptr, "local flush transition fixture");
    require(gst_element_set_state(element, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE,
        "local flush fixture prepares pause");
    auto* sink = GST_BASE_SINK(element);
    auto* pad = gst_element_get_static_pad(element, "sink");
    require(gst_pad_send_event(pad, gst_event_new_stream_start("resume-preroll")), "resume fixture stream");
    GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
    require(gst_pad_send_event(pad, gst_event_new_segment(&segment)), "resume fixture segment");
    std::thread streaming([pad] {
        auto* buffer = gst_buffer_new_allocate(nullptr, 16, nullptr);
        GST_BUFFER_PTS(buffer) = 0; GST_BUFFER_DURATION(buffer) = 10 * GST_MSECOND;
        require(gst_pad_chain(pad, buffer) == GST_FLOW_OK, "resume fixture preroll buffer released");
    });
    require(gst_element_get_state(element, nullptr, nullptr, GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
        "local flush fixture has an actual paused preroll");
    // Exercise the real class transition before GstElement commits public state:
    // a streaming callback can run in this exact window during resume.
    require(GST_ELEMENT_GET_CLASS(element)->change_state(element, GST_STATE_CHANGE_PAUSED_TO_PLAYING)
        == GST_STATE_CHANGE_SUCCESS && !sink->need_preroll, "resume class callback has released preroll");
    streaming.join();
    for (const bool start : {true, false}) {
        auto* event = start ? gst_event_new_flush_start() : gst_event_new_flush_stop(FALSE);
        gst_structure_set(gst_event_writable_structure(event), "playback-audio-cutover", G_TYPE_BOOLEAN, TRUE, nullptr);
        require(gst_pad_send_event(pad, event), "local flush accepted in resume commit window");
    }
    printf("cutover_preroll_window public_state=%s need_preroll=%d playing_async=%d\n",
        gst_element_state_get_name(GST_STATE(element)), sink->need_preroll, sink->playing_async);
    require(!sink->need_preroll && !sink->playing_async,
        "local audio flush preserves the actual preroll decision during state commit");
    require(gst_pad_send_event(pad, gst_event_new_flush_start()) &&
        gst_pad_send_event(pad, gst_event_new_flush_stop(TRUE)) && sink->need_preroll && sink->playing_async,
        "ordinary flush retains its original asynchronous preroll behavior");
    gst_object_unref(pad);
    gst_element_set_state(element, GST_STATE_NULL); gst_object_unref(element);
    puts("PASS: local audio flush retains preroll state across resume commit window");
}

void test_audio_gap_clipping() {
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* selector = gst_element_factory_make("input-selector", nullptr);
    auto* sink = gst_element_factory_make("fakesink", nullptr);
    require(pipeline && selector && sink, "audio GAP fixture");
    gst_util_set_object_arg(G_OBJECT(selector), "sync-mode", "active-segment-clock-cache");
    g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
    gst_bin_add_many(GST_BIN(pipeline), selector, sink, nullptr);
    require(gst_element_link(selector, sink), "audio GAP output link");
    auto* input = gst_element_request_pad_simple(selector, "sink_%u");
    auto* source = gst_pad_new("gap-source", GST_PAD_SRC);
    require(input && source && gst_pad_link(source, input) == GST_PAD_LINK_OK, "audio GAP input link");
    gst_pad_set_active(source, TRUE);
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "audio GAP fixture starts");
    struct Seen { GstClockTime start, duration; guint32 sequence; };
    std::vector<Seen> seen;
    auto* output = gst_element_get_static_pad(sink, "sink");
    gst_pad_add_probe(output, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_GAP) {
            Seen item{};
            gst_event_parse_gap(event, &item.start, &item.duration);
            item.sequence = gst_event_get_seqnum(event);
            static_cast<std::vector<Seen>*>(data)->push_back(item);
        }
        return GST_PAD_PROBE_OK;
    }, &seen, nullptr);
    require(gst_pad_push_event(source, gst_event_new_stream_start("gap-clipping")), "audio GAP stream");
    GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
    segment.start = GST_SECOND; segment.stop = 2 * GST_SECOND;
    require(gst_pad_push_event(source, gst_event_new_segment(&segment)), "audio GAP segment");
    const std::vector<Seen> gaps{{0, 500 * GST_MSECOND, 100}, {800 * GST_MSECOND, 400 * GST_MSECOND, 101},
        {1400 * GST_MSECOND, 100 * GST_MSECOND, 102}, {1800 * GST_MSECOND, 400 * GST_MSECOND, 103},
        {2 * GST_SECOND, 100 * GST_MSECOND, 104}, {2100 * GST_MSECOND, GST_CLOCK_TIME_NONE, 105}};
    for (const auto& gap : gaps) {
        auto* event = gst_event_new_gap(gap.start, gap.duration);
        gst_event_set_seqnum(event, gap.sequence);
        require(gst_pad_push_event(source, event), "GAP accepted including discarded out-of-range events");
    }
    require(seen.size() == 3 && seen[0].start == GST_SECOND && seen[0].duration == 200 * GST_MSECOND &&
        seen[1].start == 1400 * GST_MSECOND && seen[1].duration == 100 * GST_MSECOND &&
        seen[2].start == 1800 * GST_MSECOND && seen[2].duration == 200 * GST_MSECOND,
        "only GAP intervals inside the segment reach the output, with intersections clipped");
    require(seen[0].sequence == 101 && seen[1].sequence == 102 && seen[2].sequence == 103,
        "GAP clipping preserves sequence identity");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_pad_unlink(source, input); gst_element_release_request_pad(selector, input);
    gst_object_unref(input); gst_pad_set_active(source, FALSE); gst_object_unref(source);
    gst_object_unref(output); gst_object_unref(pipeline);
    puts("PASS: audio GAPs are clipped to the playable segment before output queueing");
}

void test_audio_history_bounds() {
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* selector = gst_element_factory_make("input-selector", nullptr);
    auto* sink = gst_element_factory_make("fakesink", nullptr);
    require(pipeline && selector && sink, "audio history bound fixture");
    gst_util_set_object_arg(G_OBJECT(selector), "sync-mode", "active-segment-clock-cache");
    g_object_set(selector, "sync-streams", TRUE, "cache-buffers", TRUE, nullptr);
    g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
    gst_bin_add_many(GST_BIN(pipeline), selector, sink, nullptr);
    require(gst_element_link(selector, sink), "history fixture output link");
    auto* active = gst_element_request_pad_simple(selector, "sink_%u");
    auto* inactive = gst_element_request_pad_simple(selector, "sink_%u");
    auto* first = gst_pad_new("active-source", GST_PAD_SRC);
    auto* second = gst_pad_new("inactive-source", GST_PAD_SRC);
    require(active && inactive && gst_pad_link(first, active) == GST_PAD_LINK_OK &&
        gst_pad_link(second, inactive) == GST_PAD_LINK_OK, "history fixture inputs link");
    gst_pad_set_active(first, TRUE); gst_pad_set_active(second, TRUE);
    g_object_set(selector, "active-pad", active, nullptr);
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "history pipeline playing without speaker output");
    int stream = 0;
    for (auto* pad : {first, second}) {
        const auto name = "history-" + std::to_string(++stream);
        require(gst_pad_push_event(pad, gst_event_new_stream_start(name.c_str())), "history stream start");
        auto* caps = gst_caps_from_string("audio/x-raw,format=S16LE,rate=48000,channels=1,layout=interleaved");
        require(gst_pad_push_event(pad, gst_event_new_caps(caps)), "history caps");
        gst_caps_unref(caps);
        GstSegment segment; gst_segment_init(&segment, GST_FORMAT_TIME);
        require(gst_pad_push_event(pad, gst_event_new_segment(&segment)), "history segment");
    }
    auto* head = gst_buffer_new_allocate(nullptr, 16, nullptr);
    GST_BUFFER_PTS(head) = 120 * GST_SECOND; GST_BUFFER_DURATION(head) = 20 * GST_MSECOND;
    require(gst_pad_push(first, head) == GST_FLOW_OK, "active decode head advances for inactive prefetch");
    std::atomic<bool> expired{false};
    auto* pausedSample = gst_buffer_new_allocate(nullptr, 16, nullptr);
    GST_BUFFER_PTS(pausedSample) = gst_element_get_current_running_time(pipeline);
    GST_BUFFER_DURATION(pausedSample) = 50 * GST_MSECOND;
    gst_mini_object_weak_ref(GST_MINI_OBJECT(pausedSample), +[](gpointer data, GstMiniObject*) {
        static_cast<std::atomic<bool>*>(data)->store(true);
    }, &expired);
    require(gst_pad_push(second, pausedSample) == GST_FLOW_OK && !expired,
        "inactive audio at current clock time is retained");
    require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE &&
        gst_element_get_state(pipeline, nullptr, nullptr, GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
        "history fixture pauses");
    require(!pump(pipeline, 250), "paused history fixture has no EOS");
    auto* future = gst_buffer_new_allocate(nullptr, 16, nullptr);
    GST_BUFFER_PTS(future) = 60 * GST_SECOND; GST_BUFFER_DURATION(future) = GST_SECOND;
    require(gst_pad_push(second, future) == GST_FLOW_OK && !expired,
        "paused wall time never expires current media history");
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "history fixture resumes with pipeline base time");
    std::atomic<int> retained{0};
    for (int i = 0; i < 500; ++i) {
        auto* buffer = gst_buffer_new_allocate(nullptr, 96000, nullptr);
        GST_BUFFER_PTS(buffer) = 60 * GST_SECOND; GST_BUFFER_DURATION(buffer) = GST_SECOND;
        ++retained;
        gst_mini_object_weak_ref(GST_MINI_OBJECT(buffer), +[](gpointer data, GstMiniObject*) {
            --*static_cast<std::atomic<int>*>(data);
        }, &retained);
        require(gst_pad_push(second, buffer) == GST_FLOW_OK, "inactive history accepts bounded prefetch");
        require(retained <= 64 && retained * 96000 <= 4 * 1024 * 1024,
            "inactive history remains bounded even with repeated future timestamps");
    }
    printf("audio_history retained=%d bytes=%d\n", retained.load(), retained.load() * 96000);
    require(retained > 0, "inactive prefetch is retained, not silently disabled");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    require(retained == 0 && expired, "stop releases every retained inactive buffer");
    gst_pad_unlink(first, active); gst_pad_unlink(second, inactive);
    gst_element_release_request_pad(selector, active); gst_element_release_request_pad(selector, inactive);
    gst_object_unref(active); gst_object_unref(inactive);
    gst_pad_set_active(first, FALSE); gst_pad_set_active(second, FALSE);
    gst_object_unref(first); gst_object_unref(second); gst_object_unref(pipeline);
    puts("PASS: inactive audio history is bounded by count/bytes and released on stop");
}

// This is deliberately independent of the historical 3s queue-budget check above.
// Observe real PCM AFTER AudioBaseSink rate conversion, not just selector/stream events.
void test_prompt_audio_switch(const char* base) {
    const auto path = std::string(base) + ".tracks.mkv";
    for (const double rate : {1.0, 0.5, 2.0}) {
        auto* pipeline = create_playbin_capture(path.c_str());
        gst_element_set_state(pipeline, GST_STATE_PLAYING);
        require(!pump(pipeline, 1000), "prepare prompt-cutover fixture");
        audio_decoder_map(pipeline, 2, "prompt-ready");
        PlaybackSegmentLoop loop;
        interval = &loop; loopRate = rate; continuations = 0;
        require(loop.configure(pipeline, 500, 4500, 1), "prompt audio switch retains A-B range");
        require(!pump(pipeline, 300), "settle A-B segment");
        require(playback_request_instant_rate(pipeline, rate), "prompt switch rate accepted");
        require(!pump(pipeline, 800), "settle rate before cutover");
        auto* clock = gst_element_get_clock(pipeline);
        require(clock != nullptr, "cutover clock exists");
        for (int index : {1, 0, 1}) {
            const int beforeVideoFlushes = videoFlushes, beforeFlushes = flushes;
            const int beforeFrames = frames, beforeInvalid = invalidTimelines;
            const auto beforeBaseTime = gst_element_get_base_time(pipeline);
            maximumGapUs = 0; lastFrameUs = g_get_monotonic_time();
            clear_capture();
            const auto started = g_get_monotonic_time();
            const auto clockBefore = gst_clock_get_time(clock);
            const auto positionBefore = position(pipeline);
            PlaybackAudioSelection selection;
            require(selection.begin(pipeline, 1, index), "prompt selection accepted");
            bool heard = false;
            double hz = 0;
            while (g_get_monotonic_time() - started < 500000) {
                require(!pump(pipeline, 10), "no unexpected EOS during prompt switch");
                hz = recent_tone();
                if (std::abs(hz - (index ? 880 : 440)) < 10 &&
                    selection.poll(pipeline) == PlaybackAudioSelection::COMPLETE) { heard = true; break; }
            }
            const auto elapsed = g_get_monotonic_time() - started;
            printf("audio_cutover rate=%.2f target=%d new_pcm_ms=%.2f hz=%.2f audio_flushes=%d video_flushes=%d\n",
                rate, index, elapsed / 1000.0, hz, flushes.load() - beforeFlushes, videoFlushes.load() - beforeVideoFlushes);
            if (!heard) {
                std::lock_guard<std::mutex> lock(captureMutex);
                double energy = 0;
                for (auto value : pcm) energy += double(value) * value;
                printf("cutover_failure samples=%zu rms=%.2f clock_delta_ms=%.2f before_position_ms=%.2f after_position_ms=%.2f\n",
                    pcm.size(), pcm.empty() ? 0 : std::sqrt(energy / pcm.size()),
                    (gst_clock_get_time(clock) - clockBefore) / double(GST_MSECOND),
                    positionBefore / double(GST_MSECOND), position(pipeline) / double(GST_MSECOND));
                auto* file = fopen((std::string(base) + ".cutover-failed.pcm").c_str(), "wb");
                if (file) { fwrite(pcm.data(), sizeof(gint16), pcm.size(), file); fclose(file); }
            }
            require(heard, "100ms stable new-track PCM within 500ms of request (no old queued tail)");
            require(flushes == beforeFlushes + 1 && videoFlushes == beforeVideoFlushes,
                "cutover flushes audio once and never video");
            auto* afterClock = gst_element_get_clock(pipeline);
            require(afterClock == clock, "audio cutover preserves pipeline clock identity");
            require(gst_element_get_base_time(pipeline) == beforeBaseTime,
                "audio cutover preserves the video clock origin");
            gst_object_unref(afterClock);
            clear_capture();
            require(!pump(pipeline, 700) && std::abs(frequency() - (index ? 880 : 440)) < 10,
                "new-track PCM stays continuous and preserves pitch after prompt cutover");
            require(frames > beforeFrames && maximumGapUs < 250000 && invalidTimelines == beforeInvalid,
                "video and audio timeline remain valid during prompt cutover");
            const int beforeNoop = flushes;
            require(select_audio(pipeline, index, rate) && flushes == beforeNoop, "same track is a no-op without flush");
        }
        require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE &&
            gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "prompt switch fixture pauses");
        require(!pump(pipeline, 100), "settle paused writer");
        const int pausedWrites = writerCalls, pausedFrames = frames;
        printf("cutover_pause position_ms=%.2f clock_running_ms=%.2f\n", position(pipeline) / double(GST_MSECOND),
            gst_element_get_current_running_time(pipeline) / double(GST_MSECOND));
        PlaybackAudioSelection paused;
        require(paused.begin(pipeline, 2, 0), "paused prompt request accepted");
        require(!pump(pipeline, 250) && writerCalls == pausedWrites && frames == pausedFrames,
            "paused selection never starts audio or video");
        clear_capture();
        const auto resumed = g_get_monotonic_time();
        gst_element_set_state(pipeline, GST_STATE_PLAYING);
        while (g_get_monotonic_time() - resumed < 500000 &&
            (std::abs(recent_tone() - 440) >= 10 || paused.poll(pipeline) != PlaybackAudioSelection::COMPLETE))
            require(!pump(pipeline, 10), "resume pending audio switch");
        printf("audio_cutover_paused rate=%.2f new_pcm_ms=%.2f hz=%.2f\n", rate,
            (g_get_monotonic_time() - resumed) / 1000.0, recent_tone());
        if (std::abs(recent_tone() - 440) >= 10) {
            std::lock_guard<std::mutex> lock(captureMutex);
            auto* file = fopen((std::string(base) + ".paused-failed.pcm").c_str(), "wb");
            if (file) { fwrite(pcm.data(), sizeof(gint16), pcm.size(), file); fclose(file); }
            printf("cutover_resume_failure samples=%zu position_ms=%.2f clock_running_ms=%.2f pending=%d result=%d\n",
                pcm.size(), position(pipeline) / double(GST_MSECOND), gst_element_get_current_running_time(pipeline) / double(GST_MSECOND),
                playback_audio_cutover_pending(pipeline), paused.poll(pipeline));
        }
        require(std::abs(recent_tone() - 440) < 10 && paused.poll(pipeline) == PlaybackAudioSelection::COMPLETE,
            "paused new track becomes audible within 500ms of resume");
        gst_object_unref(clock);
        interval = nullptr;
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(pipeline);
    }
    puts("PASS: prompt audio-only cutover real PCM at 0.5x/1x/2x preserves video, clock, loops and pitch");
}

void test_audio_tracks(const char* base) {
    for (const auto suffix : {".silent.mp4", ".single.mp4", ".tracks.mkv"}) {
        const auto path = std::string(base) + suffix;
        auto* pipeline = create_playbin_capture(path.c_str());
        require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE, "audio fixture paused");
        require(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "audio fixture preroll");
        const auto tracks = playback_audio_tracks(pipeline);
        const int count = g_str_equal(suffix, ".silent.mp4") ? 0 : g_str_equal(suffix, ".single.mp4") ? 1 : 2;
        require(static_cast<int>(std::count(tracks.wire.begin(), tracks.wire.end(), '\n')) +
            (tracks.wire.empty() ? 0 : 1) == count, "zero/single/multiple track count");
        require(!select_audio(pipeline, -1) && !select_audio(pipeline, count), "invalid track rejected");
        audio_decoder_map(pipeline, count, "preroll");
        if (count == 2) {
            gchar* chinese = g_base64_encode(reinterpret_cast<const guchar*>(u8"中文原声"), strlen(u8"中文原声"));
            require(tracks.wire.find(chinese) != std::string::npos, "Chinese title remains lossless");
            g_free(chinese);
            if (amc_audio()) {
                require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
                    "play initial default MediaCodec track");
                require(!pump(pipeline, 1000), "settle default MediaCodec output");
                const int errors = audio_decoder_map(pipeline, count, "default-before-pcm");
                clear_capture();
                require(!pump(pipeline, 700) && std::abs(frequency() - 440) < 10,
                    "actual default MediaCodec output is 440 Hz");
                require(audio_decoder_map(pipeline, count, "default-after-pcm") == errors,
                    "selected default decoder has no not-linked during PCM window");
                require(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE,
                    "pause default track before paused-selection regression");
                require(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
                    "default MediaCodec track paused");
            }
            PlaybackSegmentLoop loop;
            interval = &loop;
            loopRate = 1;
            continuations = 0;
            require(loop.configure(pipeline, 500, 4500, 1), "audio selection retains A-B loop");
            require(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
                "loop preroll before paused audio selection");
            audio_state(pipeline, "loop-prerolled");
            PlaybackAudioSelection pausedSelection;
            require(pausedSelection.begin(pipeline, 1, 1), "request audio while paused without playing");
            gst_element_set_state(pipeline, GST_STATE_PLAYING);
            while (pausedSelection.poll(pipeline) == PlaybackAudioSelection::WAIT) pump(pipeline, 10);
            require(pausedSelection.poll(pipeline) == PlaybackAudioSelection::COMPLETE, "paused selection confirmed on resume");
            audio_state(pipeline, "paused-switch-confirmed");
            require(!pump(pipeline, 700), "settle initial switch");
            audio_state(pipeline, "paused-switch-settled");
            clear_capture();
            require(!pump(pipeline, 700), "paused-switch capture continues");
            audio_state(pipeline, "paused-switch-pcm");
            require(std::abs(frequency() - 880) < 10, "actual second-track output is 880 Hz");
            audio_decoder_map(pipeline, count, "paused-switch-output");
            require(playback_request_instant_rate(pipeline, 2), "audio selection at 2x");
            for (int index : {0, 1, 0}) {
                const int beforeFrames = frames;
                require(select_audio(pipeline, index, 2), "switch audio during playback");
                require(!pump(pipeline, 2700), "complete first loop after track transition");
                const int errors = audio_decoder_map(pipeline, count, "live-switch-before-pcm");
                clear_capture();
                require(!pump(pipeline, 1600), "capture steady selected output over loop");
                const auto hz = frequency();
                printf("audio_track=%d output_hz=%.2f video_frames=%d loops=%d\n", index, hz, frames.load()-beforeFrames, continuations);
                require(std::abs(hz - (index == 0 ? 440 : 880)) < 10, "selected-track PCM and preserved pitch at 2x");
                require(frames - beforeFrames >= 20 && loop.active(), "video and loop continue across audio switches");
                require(audio_decoder_map(pipeline, count, "live-switch-output") == errors,
                    "selected decoder has no not-linked during steady PCM window");
            }
            g_object_set(pipeline, "volume", 0.35, "mute", TRUE, nullptr);
            require(select_audio(pipeline, 1, 2), "switch muted track");
            gboolean muted = FALSE; double volume = 0;
            g_object_get(pipeline, "mute", &muted, "volume", &volume, nullptr);
            require(muted && std::abs(volume - 0.35) < 0.001, "audio selection retains independent mute/gain");
            require(!pump(pipeline, 300), "muted switch continues");
            interval = nullptr;
        }
        const auto stopped = g_get_monotonic_time();
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(pipeline);
        require(g_get_monotonic_time() - stopped < G_USEC_PER_SEC, "track fixture releases promptly");
    }
    puts("PASS: audio catalog, Chinese tags, paused/live selection, actual PCM, 2x pitch, A-B, mute and release");
}

void test_amc_eof_and_whole_loop(const char* base) {
    // MediaCodec's drain EOS is private to the decoder. A natural media EOS
    // must still finish normally, for both single- and multiple-track sources.
    if (!std::getenv("PLAYBACK_AMC_WHOLE_ONLY")) for (const auto* suffix : {".single.mp4", ".tracks.mkv"}) {
        auto* pipeline = create_playbin_capture((std::string(base) + suffix).c_str());
        require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
            "MediaCodec natural-EOS source starts");
        require(!pump(pipeline, 1000), "natural-EOS source initially continues");
        clear_capture();
        require(!pump(pipeline, 700) && std::abs(frequency() - 440) < 10,
            "natural-EOS source has actual default audio");
        audio_decoder_map(pipeline, g_str_equal(suffix, ".single.mp4") ? 1 : 2, "natural-eos-playing");
        require(pump(pipeline, 18000), "single/multiple audio streams reach natural EOS");
        const auto stopped = g_get_monotonic_time();
        gst_element_set_state(pipeline, GST_STATE_NULL); gst_object_unref(pipeline);
        require(g_get_monotonic_time() - stopped < G_USEC_PER_SEC, "EOS source releases promptly");
        printf("PASS: MediaCodec natural EOS suffix=%s\n", suffix);
    }
    auto* pipeline = create_playbin_capture((std::string(base) + ".tracks.mkv").c_str());
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "whole-loop source starts");
    require(!pump(pipeline, 1000), "whole-loop source prepares");
    audio_decoder_map(pipeline, 2, "whole-loop-prepared");
    gint64 duration = -1;
    require(gst_element_query_duration(pipeline, GST_FORMAT_TIME, &duration) && duration > 2 * GST_SECOND,
        "whole-loop source duration available");
    PlaybackSegmentLoop loop;
    interval = &loop;
    continuations = 0;
    require(loop.configure(pipeline, 0, duration / GST_MSECOND, 1, true, duration / GST_MSECOND - 300),
        "enable whole loop near actual EOF");
    require(!pump(pipeline, 2000), "whole loop crosses first EOF");
    clear_capture();
    require(!pump(pipeline, 700) && std::abs(frequency() - 440) < 10,
        "whole loop keeps actual audio after EOF");
    require(playback_request_instant_rate(pipeline, 2), "whole loop supports 2x");
    require(select_audio(pipeline, 1, 2), "select alternate track in 2x whole loop");
    require(!pump(pipeline, 2700), "settle whole-loop audio switch");
    clear_capture();
    require(!pump(pipeline, 1600) && std::abs(frequency() - 880) < 10,
        "whole-loop alternate-track PCM has correct preserved pitch");
    require(playback_request_instant_rate(pipeline, 1), "whole loop returns to 1x");
    require(!pump(pipeline, 350), "bound whole-loop return-to-1x transition");
    clear_capture();
    require(!pump(pipeline, 600) && std::abs(frequency() - 880) < 10,
        "whole-loop audio immediately retains correct pitch after 2x to 1x");
    require(select_audio(pipeline, 0), "switch back to default whole-loop track");
    require(!pump(pipeline, 2700), "settle return to default whole-loop track");
    clear_capture();
    require(!pump(pipeline, 1600) && std::abs(frequency() - 440) < 10,
        "whole-loop default-track PCM recovers without reload or seek");
    // Faster cutover removes the old queue-drain wait from the sequence above.
    // Its fixed observation windows can now end just before the second EOF.
    // Observe that actual boundary, within one full 1x media duration plus the
    // same 2s scheduling margin used by the natural-EOS fixture; keep both the
    // minimum continuation count and the runaway-loop upper bound unchanged.
    gint64 position = -1;
    gst_element_query_position(pipeline, GST_FORMAT_TIME, &position);
    printf("whole_loop_boundary_wait count=%d position_ms=%lld duration_ms=%lld\n",
        continuations, static_cast<long long>(position / GST_MSECOND),
        static_cast<long long>(duration / GST_MSECOND));
    const auto boundaryDeadline = g_get_monotonic_time() + duration / GST_USECOND + 2 * G_USEC_PER_SEC;
    while (continuations < 2 && g_get_monotonic_time() < boundaryDeadline)
        require(!pump(pipeline, 20), "whole loop continues until its actual second EOF");
    require(continuations >= 2 && continuations <= 5, "whole-loop segment count stays bounded");
    interval = nullptr;
    const auto stopped = g_get_monotonic_time();
    gst_element_set_state(pipeline, GST_STATE_NULL); gst_object_unref(pipeline);
    require(g_get_monotonic_time() - stopped < G_USEC_PER_SEC, "whole-loop source releases promptly");
    puts("PASS: MediaCodec whole-video EOF, actual switched PCM, 2x-to-1x and release");
}

void test_video_loop(const char* path) {
    GstElement* pipeline = create_pipeline(path);
    gst_element_set_state(pipeline, GST_STATE_PAUSED);
    require(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "short source prepared");
    gint64 duration = -1;
    require(gst_element_query_duration(pipeline, GST_FORMAT_TIME, &duration), "short duration available");
    PlaybackSegmentLoop loop;
    loopRate = 1;
    continuations = 0;
    require(loop.configure(pipeline, 0, duration / GST_MSECOND, 1, true, duration / GST_MSECOND - 500), "enable whole video at current playhead");
    interval = &loop;
    gst_element_set_state(pipeline, GST_STATE_PLAYING);
    require(!pump(pipeline, 1000), "whole video wraps the actual EOF");
    const int baseFlushes = flushes, baseFrames = frames, baseAudio = renderedAudioBuffers;
    lastFrameUs = 0; maximumGapUs = 0;
    require(!pump(pipeline, 20000), "whole video keeps playing across ten EOF boundaries");
    require(continuations >= 10 && frames - baseFrames >= 450 && flushes == baseFlushes && maximumGapUs < 250000,
        "whole video continues without flush or video stall");
    require(continuations < 20 && invalidTimelines == 0 && renderedAudioBuffers - baseAudio >= 150,
        "whole loop has no runaway seeks and audio continues in every segment");
    printf("whole_video_ms=%lld cycles_queued=%d video_frames=%d audio_buffers=%d invalid_timeline=%d max_gap_ms=%.2f flush_delta=%d\n",
        static_cast<long long>(duration / GST_MSECOND), continuations, frames.load() - baseFrames,
        renderedAudioBuffers.load() - baseAudio, invalidTimelines.load(),
        maximumGapUs.load() / 1000.0, flushes.load() - baseFlushes);
    test_mute(pipeline);
    test_loop_rates(pipeline);
    require(loop.configure(pipeline, 0, duration / GST_MSECOND, 1, true, 500), "seek retains whole-video loop");
    require(!pump(pipeline, 2400) && loop.wholeVideo, "whole-video seek keeps wrapping");
    require(gst_element_seek(pipeline, 1, GST_FORMAT_TIME,
        static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
        GST_SEEK_TYPE_SET, 500 * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE), "disable whole video loop");
    loop.clear(); interval = nullptr;
    require(pump(pipeline, 3000), "disabled whole-video loop reaches natural EOS");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(pipeline);
    puts("PASS: whole-video EOF loops, no continuation flush, seek and disable");
}

int run_test(int argc, char** argv, bool loopsOnly) {
    require(argc == 2, "usage: instant_rate_test /absolute/path/to/60s-440Hz.mp4");
    gst_init(nullptr, nullptr);
    if (std::getenv("PLAYBACK_EVENT_TRACE")) install_playback_event_trace();
    gst_debug_set_default_threshold(GST_LEVEL_WARNING);
    gst_debug_add_log_function(pipeline_warning_log, nullptr, nullptr);
    run_audio_cutover_control_test();
    run_audio_cutover_cancellation_test();
    run_audio_cutover_inflight_seek_test();
    if (std::getenv("PLAYBACK_CUTOVER_ONLY")) {
        puts("PASS: isolated audio cutover and seek concurrency");
        return 0;
    }
    if (std::getenv("PLAYBACK_SELECTOR_TRACE")) {
        gst_debug_set_threshold_for_name("input-selector", GST_LEVEL_DEBUG);
        gst_debug_add_log_function(selector_log, nullptr, nullptr);
    }
    test_tone_measurement();
    test_deferred_segment_rate();
    test_rate_reset_sequence();
    test_audio_rate_reset_sequence();
    test_future_segment_rate();
    test_audio_cutover_preroll_state();
    int pipes[2];
    require(pipe(pipes) == 0, "create non-regular input");
    require(playback_uri_for_fd(pipes[0]).find("fd://") == 0, "pipe remains streaming fd input");
    close(pipes[0]); close(pipes[1]);
    gst_element_register(nullptr, "captureaudiosink", GST_RANK_NONE, capture_sink_get_type());
    if (amc_audio()) {
        gst_debug_set_threshold_for_name("amcaudiodec", GST_LEVEL_ERROR);
        gst_debug_add_log_function(decoder_log, nullptr, nullptr);
    }
    if (std::getenv("PLAYBACK_RATE_TRANSITIONS_ONLY")) {
        test_complete_rate_transitions(argv[1]);
        return 0;
    }
    if (std::getenv("PLAYBACK_AUDIO_ONLY")) {
        if (!std::getenv("PLAYBACK_AMC_WHOLE_ONLY")) {
            if (!std::getenv("PLAYBACK_AUDIO_TRACKS_ONLY")) {
                test_audio_tail_gap_order();
                test_audio_gap_clipping();
                test_audio_history_bounds();
                test_prompt_audio_switch(argv[1]);
            }
            test_audio_tracks(argv[1]);
        }
        if (amc_audio() && !std::getenv("PLAYBACK_AUDIO_TRACKS_ONLY")) {
            test_amc_eof_and_whole_loop(argv[1]);
            gst_debug_remove_log_function(decoder_log);
            puts("PASS: MediaCodec audio factories mapped to tracks and actual selected PCM verified");
        }
        return 0;
    }
    if (std::getenv("PLAYBACK_SCRUB_ONLY")) {
        run_buffered_timeline_tests();
        run_video_scrub_tests(argv[1], [] { return writerCalls.load(); });
        return 0;
    }
    if (std::getenv("PLAYBACK_STEPS_ONLY")) {
        run_frame_step_tests(argv[1], [] { return writerCalls.load(); });
        return 0;
    }
    GstElement* pipeline = create_pipeline(argv[1]);
    require(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start");
    pump(pipeline, 1500);
    if (!loopsOnly) {
    for (const auto rate : {1.0, 2.0, 0.5, 1.5, 1.0, 2.0}) change(pipeline, rate);
    gst_element_set_state(pipeline, GST_STATE_PAUSED);
    require(gst_element_get_state(pipeline, nullptr, nullptr, 2 * GST_SECOND) != GST_STATE_CHANGE_FAILURE, "pause");
    change(pipeline, 0.5, true);
    require(gst_element_seek(pipeline, 1.5, GST_FORMAT_TIME,
        static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
        GST_SEEK_TYPE_SET, 20 * GST_SECOND, GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE), "seek at non-unit rate");
    pump(pipeline, 800);
    lastFrameUs = 0;
    change(pipeline, 2.0); // multiplier relative to seek's 1.5 segment, not prior override
    change(pipeline, 1.0);
    }
    test_loop(pipeline);
    require(gst_element_seek(pipeline, 1.0, GST_FORMAT_TIME,
        static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
        GST_SEEK_TYPE_SET, 59 * GST_SECOND, GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE), "seek near EOS");
    require(pump(pipeline, 4000), "natural EOS");
    const auto stopped = g_get_monotonic_time();
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(pipeline);
    require(g_get_monotonic_time() - stopped < 1000000, "release deadline");
    puts(loopsOnly ? "PASS: loops, natural EOS and release" : "PASS: instant rates, PCM pitch, continuous video, pause, seek, EOS and release");
    test_video_loop((std::string(argv[1]) + ".short.mp4").c_str());
    test_playbin_rate_transition(argv[1]);
    return 0;
}

extern "C" JNIEXPORT jint JNICALL Java_com_ai_playback_ratetest_NativeRateTest_run(JNIEnv* env, jclass, jstring path, jboolean loopsOnly) {
    const char* input = env->GetStringUTFChars(path, nullptr);
    const std::string output = std::string(input) + ".result.log";
    pcmCapturePath = std::string(input) + ".last.pcm";
    require(freopen(output.c_str(), "w", stdout) != nullptr, "open test result log");
    dup2(fileno(stdout), STDERR_FILENO);
    setvbuf(stdout, nullptr, _IOLBF, 0);
    char name[] = "instant_rate_test";
    char* argv[]{name, const_cast<char*>(input)};
    const int result = run_test(2, argv, loopsOnly);
    fflush(stdout);
    env->ReleaseStringUTFChars(path, input);
    return result;
}

// Optional test-process trace goes to a file rather than Android's vendor-limited
// log buffer. Never linked into the SDK, and never changes device log properties.
extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_ratetest_NativeRateTest_traceResources(JNIEnv* env, jclass, jstring path) {
    const char* value = env->GetStringUTFChars(path, nullptr);
    FILE* file = fopen(value, "w");
    env->ReleaseStringUTFChars(path, value);
    require(file != nullptr, "open resource reference test trace");
    setvbuf(file, nullptr, _IOLBF, 0);
    gst_debug_add_log_function(+[](GstDebugCategory* category, GstDebugLevel, const gchar*,
        const gchar*, gint, GObject* object, GstDebugMessage* message, gpointer data) {
        const char* name = gst_debug_category_get_name(category);
        const char* type = object ? G_OBJECT_TYPE_NAME(object) : "";
        if (g_str_equal(name, "GST_REFCOUNTING") && (!object ||
            (!GST_IS_ELEMENT(object) && !g_str_has_prefix(type, "GstGL")))) return;
        fprintf(static_cast<FILE*>(data), "%s object=%p type=%s name=%s %s\n", name, object, type,
            object && GST_IS_OBJECT(object) ? GST_OBJECT_NAME(object) : "", gst_debug_message_get(message));
    }, file, +[](gpointer p) { fclose(static_cast<FILE*>(p)); });
    gst_debug_set_threshold_for_name("GST_REFCOUNTING", GST_LEVEL_TRACE);
    gst_debug_set_threshold_for_name("gldisplay", GST_LEVEL_TRACE);
}

extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_ratetest_NativeRateTest_traceSubtitles(JNIEnv* env, jclass, jstring path) {
    const char* value = env->GetStringUTFChars(path, nullptr);
    FILE* file = fopen(value, "w");
    env->ReleaseStringUTFChars(path, value);
    require(file != nullptr, "open subtitle selector test trace");
    setvbuf(file, nullptr, _IOLBF, 0);
    gst_debug_remove_log_function(nullptr);
    gst_debug_add_log_function(gst_debug_log_default, file, +[](gpointer p) { fclose(static_cast<FILE*>(p)); });
    gst_debug_set_threshold_for_name("input-selector", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("playbin", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("matroskademux", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("amcviddec", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("amcvideodec", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("videodecoder", GST_LEVEL_LOG);
    gst_debug_set_threshold_for_name("decodebin", GST_LEVEL_DEBUG);
    gst_debug_set_threshold_for_name("streamsynchronizer", GST_LEVEL_DEBUG);
}

extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_ratetest_NativeRateTest_traceControls(JNIEnv* env, jclass, jstring path) {
    const char* value = env->GetStringUTFChars(path, nullptr);
    FILE* file = fopen(value, "w");
    env->ReleaseStringUTFChars(path, value);
    require(file != nullptr, "open isolated basesink trace");
    setvbuf(file, nullptr, _IOLBF, 0);
    gst_debug_remove_log_function(nullptr);
    gst_debug_add_log_function(gst_debug_log_default, file, +[](gpointer p) { fclose(static_cast<FILE*>(p)); });
    gst_debug_set_threshold_for_name("basesink", GST_LEVEL_DEBUG);
    for (const char* category : {"souphttpsrc", "qtdemux", "queue", "streamsynchronizer", "amcaudiodec", "pitch", "playbin"})
        gst_debug_set_threshold_for_name(category, GST_LEVEL_DEBUG);
}
