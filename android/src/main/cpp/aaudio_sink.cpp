#include "aaudio_sink.h"
#include "audio_device_position.h"
#include "audio_recording_timeline.h"
#include "output_recording.h"

#include <aaudio/AAudio.h>
#include <gst/audio/gstaudiosink.h>
#include <algorithm>
#include <atomic>
#include <mutex>
#include <deque>
#include <new>
#include <vector>
#include <cstdlib>

#if defined(PLAYBACK_DIAGNOSTICS)
#include <android/log.h>
#include <cstdio>
#endif

namespace {
constexpr int64_t WRITE_TIMEOUT_NS = 20 * GST_MSECOND;
constexpr gint64 WRITE_DEADLINE_US = 250 * 1000;
constexpr gint64 STATE_TIMEOUT_US = 100 * 1000;
constexpr unsigned MAX_UNSTABLE_RECOVERIES = 3;

// One callback state belongs to one AAudio stream. It stays alive until that
// stream has closed, so a late callback cannot poison its replacement.
struct AudioCallbackState {
    std::atomic<aaudio_result_t> error{AAUDIO_OK};
};

struct AudioOutput {
    std::mutex mutex;
    // Clock readers must never wait behind blocking PCM writes. Publish a small device
    // position snapshot under a separate lock; no AAudio calls while holding this lock.
    std::mutex positionMutex;
    using Position = PlaybackAudioDevicePosition::Snapshot;
    Position position;
    PlaybackAudioDevicePosition devicePosition; // stream mutex, never the clock reader lock
    AAudioStream* stream = nullptr;
    std::unique_ptr<AudioCallbackState> callback;
    bool reported = false;
    int bytesPerFrame = 0, sampleRate = 0, channels = 0;
    unsigned recoveries = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    unsigned testReopens = 0;
    unsigned testDisconnectsAfterOpen = 0;
#endif
    std::shared_ptr<PlaybackOutputRecording> recording;
    PlaybackAudioRecordingTimeline recordingTimeline; // stream mutex, no separate playback clock
    int32_t recordingXruns = -1;
    struct Pending { int64_t first; int consumed; std::vector<int16_t> pcm; };
    std::deque<Pending> pending; // Only allocated while recording; <= one second of final PCM.
};

struct PlaybackAAudioSink { GstAudioSink parent; AudioOutput* output; };
struct PlaybackAAudioSinkClass { GstAudioSinkClass parent; };
G_DEFINE_TYPE(PlaybackAAudioSink, playback_aaudio_sink, GST_TYPE_AUDIO_SINK)

void publish_position(AudioOutput& output, bool reset = false) {
    AudioOutput::Position position;
    if (!reset && output.stream) { // caller holds stream mutex
        const auto written = AAudioStream_getFramesWritten(output.stream);
        const auto read = AAudioStream_getFramesRead(output.stream);
        const auto rate = AAudioStream_getSampleRate(output.stream);
        const bool advancing = AAudioStream_getState(output.stream) == AAUDIO_STREAM_STATE_STARTED;
        int64_t frame = 0, time = 0;
        const bool hasTimestamp = advancing &&
            AAudioStream_getTimestamp(output.stream, CLOCK_MONOTONIC, &frame, &time) == AAUDIO_OK;
        const bool compatible = output.devicePosition.timestampCompatible();
        position = output.devicePosition.sample(written, read, g_get_monotonic_time()*1000,
                                               rate, advancing, hasTimestamp, frame, time);
#if defined(PLAYBACK_DIAGNOSTICS)
        if (compatible && !output.devicePosition.timestampCompatible())
            __android_log_print(ANDROID_LOG_INFO, "PlaybackAudio",
                "event=timestamp_rejected reason=post_flush_position written=%lld read=%lld timestamp_frame=%lld",
                static_cast<long long>(written), static_cast<long long>(read), static_cast<long long>(frame));
#else
        (void) compatible;
#endif
        if (compatible && !output.devicePosition.timestampCompatible()) output.recordingTimeline.discontinue();
    }
    {
        std::lock_guard<std::mutex> lock(output.positionMutex);
        output.position = position;
    }
    if (reset) { output.pending.clear(); output.recordingTimeline.discontinue(); return; }
    if (!output.recording || !output.stream || position.rate <= 0) return;
    const auto xruns = AAudioStream_getXRunCount(output.stream);
    if (xruns >= 0) {
        if (output.recordingXruns >= 0 && xruns != output.recordingXruns) output.recordingTimeline.discontinue();
        output.recordingXruns = xruns;
    }
    const auto played = PlaybackAudioDevicePosition::confirmed(position);
    const int channels = output.bytesPerFrame/2;
    while (!output.pending.empty()) {
        auto& packet = output.pending.front();
        const int count = packet.pcm.size()/channels;
        const int consumed = std::clamp<int64_t>(played-packet.first, packet.consumed, count);
        if (consumed > packet.consumed) {
            const auto first = packet.first + packet.consumed;
            const auto observed = position.timeNs + (first-position.played)*static_cast<int64_t>(GST_SECOND)/position.rate;
            const auto time = output.recordingTimeline.place(first, consumed-packet.consumed, position.rate, observed);
#if defined(PLAYBACK_DIAGNOSTICS)
            static const bool tracePresentation = std::getenv("PLAYBACK_TEST_PRESENTATION_TRACE") != nullptr;
            if (tracePresentation) {
                __android_log_print(ANDROID_LOG_INFO,"PlaybackRecord",
                    "event=audio_time now_ns=%lld first=%lld frames=%d placed_ns=%lld observed_ns=%lld position_frame=%lld position_ns=%lld advancing=%d",
                    static_cast<long long>(g_get_monotonic_time()*1000),static_cast<long long>(first),consumed-packet.consumed,
                    static_cast<long long>(time),static_cast<long long>(observed),static_cast<long long>(position.played),
                    static_cast<long long>(position.timeNs),position.advancing);
                std::fprintf(stderr,
                    "TEST_AUDIO_TIME now_ns=%lld first=%lld frames=%d placed_ns=%lld observed_ns=%lld position_frame=%lld position_ns=%lld written=%lld advancing=%d\n",
                    static_cast<long long>(g_get_monotonic_time()*1000), static_cast<long long>(first),
                    consumed-packet.consumed, static_cast<long long>(time), static_cast<long long>(observed),
                    static_cast<long long>(position.played), static_cast<long long>(position.timeNs),
                    static_cast<long long>(position.written), position.advancing);
            }
#endif
            output.recording->audio(packet.pcm.data()+packet.consumed*channels,
                consumed-packet.consumed, position.rate, channels, time);
        }
        packet.consumed = consumed;
        if (consumed < count) break;
        output.pending.pop_front();
    }
}

// Never close/restart/post messages on an AAudio callback thread. The writer or
// next control operation observes the current stream's error on its own thread.
void device_error(AAudioStream*, void* data, aaudio_result_t error) {
    static_cast<AudioCallbackState*>(data)->error.store(error, std::memory_order_relaxed);
}

aaudio_result_t device_status(const AudioOutput& output) {
    return output.callback ? output.callback->error.load(std::memory_order_relaxed) : AAUDIO_ERROR_INVALID_STATE;
}

void set_device_status(AudioOutput& output, aaudio_result_t error) {
    if (output.callback) output.callback->error.store(error, std::memory_order_relaxed);
}

void report_error(PlaybackAAudioSink* self, aaudio_result_t result, const char* operation) {
    auto& output = *self->output; // caller holds output.mutex
    if (result >= 0 || output.reported) return;
#if defined(PLAYBACK_DIAGNOSTICS)
    __android_log_print(ANDROID_LOG_ERROR, "PlaybackAudio",
        "event=output_failed operation=%s result=%d", operation, static_cast<int>(result));
#endif
    set_device_status(output, result);
    output.reported = true;
    publish_position(output, true);
    auto* ring = GST_AUDIO_BASE_SINK(self)->ringbuffer;
    if (ring) gst_audio_ring_buffer_set_errored(ring);
    GST_ELEMENT_ERROR(self, RESOURCE, WRITE, ("AAudio output failed"),
        ("operation=%s result=%d (%s)", operation, result, AAudio_convertResultToText(result)));
}

// All device calls are serialized. In particular close cannot race a pending write; the
// GstAudioSink contract additionally joins its writer before unprepare. No callback takes this lock.
aaudio_result_t settle(AudioOutput& output) {
    const gint64 deadline = g_get_monotonic_time() + STATE_TIMEOUT_US;
    while (true) {
        const auto state = AAudioStream_getState(output.stream);
        if (state == AAUDIO_STREAM_STATE_DISCONNECTED) return AAUDIO_ERROR_DISCONNECTED;
        if (state != AAUDIO_STREAM_STATE_STARTING && state != AAUDIO_STREAM_STATE_PAUSING &&
            state != AAUDIO_STREAM_STATE_FLUSHING && state != AAUDIO_STREAM_STATE_STOPPING) return AAUDIO_OK;
        const gint64 remaining = deadline - g_get_monotonic_time();
        if (remaining <= 0) return AAUDIO_ERROR_TIMEOUT;
        aaudio_stream_state_t next;
        const auto result = AAudioStream_waitForStateChange(output.stream, state, &next,
            std::min<gint64>(remaining, 10 * 1000) * 1000);
        if (result < 0 && result != AAUDIO_ERROR_TIMEOUT) return result;
    }
}

// Stream creation is shared by initial negotiation and device replacement.
// Call only while holding output.mutex, outside an AAudio callback.
aaudio_result_t open_device(AudioOutput& output, const char** failedOperation = nullptr) {
    if (failedOperation) *failedOperation = "open";
    std::unique_ptr<AudioCallbackState> callback(new (std::nothrow) AudioCallbackState());
    if (!callback) return AAUDIO_ERROR_NO_MEMORY;
    AAudioStreamBuilder* builder = nullptr;
    auto result = AAudio_createStreamBuilder(&builder);
    AAudioStream* stream = nullptr;
    if (result >= 0) {
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_NONE);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setSampleRate(builder, output.sampleRate);
        AAudioStreamBuilder_setChannelCount(builder, output.channels);
        AAudioStreamBuilder_setBufferCapacityInFrames(builder, output.sampleRate / 10);
        AAudioStreamBuilder_setErrorCallback(builder, device_error, callback.get());
        result = AAudioStreamBuilder_openStream(builder, &stream);
        AAudioStreamBuilder_delete(builder);
    }
    if (result >= 0 && !stream) result = AAUDIO_ERROR_NULL;
    if (result >= 0 && (AAudioStream_getSampleRate(stream) != output.sampleRate ||
        AAudioStream_getChannelCount(stream) != output.channels ||
        AAudioStream_getFormat(stream) != AAUDIO_FORMAT_PCM_I16)) result = AAUDIO_ERROR_INVALID_FORMAT;
    int burst = 0, capacity = 0;
    if (result >= 0) {
        burst = AAudioStream_getFramesPerBurst(stream);
        capacity = AAudioStream_getBufferCapacityInFrames(stream);
        const int frames = std::min(capacity, std::max(2 * burst, output.sampleRate / 50));
        result = AAudioStream_setBufferSizeInFrames(stream, frames);
        if (result < 0 && failedOperation) *failedOperation = "buffer_size";
    }
    if (result < 0) {
        if (stream) AAudioStream_close(stream);
        return result;
    }
    output.stream = stream;
    output.callback = std::move(callback);
#if defined(PLAYBACK_DIAGNOSTICS)
    __android_log_print(ANDROID_LOG_INFO, "PlaybackAudio",
        "event=prepared backend=aaudio rate=%d channels=%d burst_frames=%d buffer_frames=%d capacity_frames=%d",
        output.sampleRate, output.channels, burst, result, capacity);
#endif
    return AAUDIO_OK;
}

aaudio_result_t close_device(AudioOutput& output) {
    if (!output.stream) return AAUDIO_OK;
    const auto result = AAudioStream_close(output.stream);
    output.stream = nullptr;
    output.callback.reset();
    return result;
}

// Only the existing audio writer reopens a disconnected stream. No pipeline
// reload or extra thread is needed, and a rapid failure loop is bounded.
aaudio_result_t recover_device(AudioOutput& output) {
    // A stream that consumed 200ms of PCM has recovered. Multiple real route
    // changes after that are independent; immediate reopen/disconnect loops
    // without output progress must still terminate.
    if (output.stream && output.sampleRate > 0 &&
        AAudioStream_getFramesRead(output.stream) >= output.sampleRate / 5) output.recoveries = 0;
    if (output.recoveries >= MAX_UNSTABLE_RECOVERIES) return AAUDIO_ERROR_DISCONNECTED;
    ++output.recoveries;
    publish_position(output); // Commit confirmed consumption before discarding the old device queue.
    auto result = close_device(output);
    output.devicePosition.reset();
    output.recordingXruns = -1;
    publish_position(output, true);
    if (result < 0) return result;
    result = open_device(output);
#if defined(PLAYBACK_DIAGNOSTICS)
    if (result >= 0) {
        ++output.testReopens;
        if (output.testDisconnectsAfterOpen) {
            --output.testDisconnectsAfterOpen;
            set_device_status(output, AAUDIO_ERROR_DISCONNECTED);
        }
    }
    __android_log_print(result < 0 ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO, "PlaybackAudio",
        "event=device_reopen result=%d unstable_attempts=%u", result, output.recoveries);
#endif
    return result;
}

gboolean prepare(GstAudioSink* sink, GstAudioRingBufferSpec* spec) {
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(sink);
    auto& output = *self->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    output.reported = false;
    output.devicePosition.reset();
    output.recordingXruns = -1;
    output.recoveries = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    output.testReopens = 0;
    output.testDisconnectsAfterOpen = 0;
#endif
    output.sampleRate = GST_AUDIO_INFO_RATE(&spec->info);
    output.channels = GST_AUDIO_INFO_CHANNELS(&spec->info);
    output.bytesPerFrame = GST_AUDIO_INFO_BPF(&spec->info);
    publish_position(output, true);
    const char* operation = "open";
    const auto result = open_device(output, &operation);
    if (result < 0) {
        report_error(self, result, operation);
        return FALSE;
    }
    // 10ms GStreamer segments, 100ms upstream ringbuffer; the device has its own bounded buffer.
    spec->segsize = std::max(1, output.sampleRate / 100) * output.bytesPerFrame;
    spec->segtotal = 10;
    return TRUE;
}

gboolean unprepare(GstAudioSink* sink) {
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(sink);
    auto& output = *self->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    if (!output.stream) return TRUE;
    const gint64 started = g_get_monotonic_time();
    publish_position(output); // Commit consumed PCM before closing; queued/unheard data is discarded.
    const auto result = close_device(output);
    publish_position(output, true);
#if defined(PLAYBACK_DIAGNOSTICS)
    __android_log_print(result < 0 ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO, "PlaybackAudio",
        "event=closed backend=aaudio result=%d elapsed_ms=%" G_GINT64_FORMAT,
        result, (g_get_monotonic_time() - started) / 1000);
#else
    (void) started;
#endif
    report_error(self, result, "close");
    return result >= 0;
}

aaudio_result_t write_device(AudioOutput& output, GstAudioRingBuffer* ring, gpointer data,
                            guint length, int64_t& firstFrame) {
    if (!output.stream) return AAUDIO_ERROR_INVALID_STATE;
    auto result = device_status(output);
    auto state = AAudioStream_getState(output.stream);
    if (result >= 0 && (state == AAUDIO_STREAM_STATE_PAUSING || state == AAUDIO_STREAM_STATE_FLUSHING ||
        state == AAUDIO_STREAM_STATE_STOPPING)) {
        result = settle(output);
        state = AAudioStream_getState(output.stream);
    }
    if (result >= 0 && state != AAUDIO_STREAM_STATE_STARTED && state != AAUDIO_STREAM_STATE_STARTING) {
        result = AAudioStream_requestStart(output.stream);
    }
    if (result >= 0) {
        firstFrame = output.recording ? AAudioStream_getFramesWritten(output.stream) : 0;
        // STARTING needs PCM to make progress on the legacy AAudio backend. Do not wait for
        // STARTED before priming it. A zero write is ordinary backpressure: this device may
        // consume 50ms bursts, larger than one interruptible 20ms slice. Wait for capacity
        // with a total deadline, checking cancellation between slices, never a busy retry.
        const gint64 deadline = g_get_monotonic_time() + WRITE_DEADLINE_US;
        do {
            result = AAudioStream_write(output.stream, data, length / output.bytesPerFrame, WRITE_TIMEOUT_NS);
            if (result != 0 || g_atomic_int_get(&ring->state) != GST_AUDIO_RING_BUFFER_STATE_STARTED) break;
            const auto deviceError = device_status(output);
            if (deviceError < 0) { result = deviceError; break; }
            if (g_get_monotonic_time() >= deadline) { result = AAUDIO_ERROR_TIMEOUT; break; }
        } while (true);
    }
    return result;
}

gint write_audio(GstAudioSink* sink, gpointer data, guint length) {
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(sink);
    auto& output = *self->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    auto* ring = GST_AUDIO_BASE_SINK(sink)->ringbuffer;
    // pause/stop changes ring state before calling the device. Unblock the base writer;
    // it owns the current segment and handles the interrupted transfer.
    if (!ring || g_atomic_int_get(&ring->state) != GST_AUDIO_RING_BUFFER_STATE_STARTED) return 0;
    int64_t firstFrame = 0;
    auto result = write_device(output, ring, data, length, firstFrame);
    while (result == AAUDIO_ERROR_DISCONNECTED) {
        set_device_status(output, result);
        if (g_atomic_int_get(&ring->state) != GST_AUDIO_RING_BUFFER_STATE_STARTED) return 0;
        result = recover_device(output);
        if (result < 0) break;
        if (g_atomic_int_get(&ring->state) != GST_AUDIO_RING_BUFFER_STATE_STARTED) return 0;
        result = write_device(output, ring, data, length, firstFrame);
    }
    if (result == AAUDIO_ERROR_DISCONNECTED &&
        g_atomic_int_get(&ring->state) != GST_AUDIO_RING_BUFFER_STATE_STARTED) {
        set_device_status(output, result);
        return 0;
    }
    if (result < 0) {
        report_error(self, result, "write");
        return -1;
    }
    try { if (result > 0 && output.recording && !output.recording->done()) {
        if (output.pending.size() >= 100) {
#if defined(PLAYBACK_DIAGNOSTICS)
            int64_t frame=0, stamp=0;
            const auto timestamp=AAudioStream_getTimestamp(output.stream,CLOCK_MONOTONIC,&frame,&stamp);
            size_t frames=0;for(const auto& packet:output.pending)frames+=packet.pcm.size()/(output.bytesPerFrame/2)-packet.consumed;
            __android_log_print(ANDROID_LOG_ERROR,"PlaybackRecord",
                "event=aaudio_backlog packets=%zu frames=%zu first=%lld consumed=%d written=%lld read=%lld timestamp_result=%d timestamp_frame=%lld timestamp_age_ms=%lld rate=%d state=%d",
                output.pending.size(),frames,static_cast<long long>(output.pending.front().first),output.pending.front().consumed,
                static_cast<long long>(AAudioStream_getFramesWritten(output.stream)),static_cast<long long>(AAudioStream_getFramesRead(output.stream)),
                timestamp,static_cast<long long>(frame),static_cast<long long>((g_get_monotonic_time()*1000-stamp)/GST_MSECOND),
                AAudioStream_getSampleRate(output.stream),AAudioStream_getState(output.stream));
#endif
            output.recording->abort("AAudio recording backlog exceeded one second"); output.pending.clear();
        } else {
            auto* pcm = static_cast<const int16_t*>(data);
            output.pending.push_back({firstFrame,0,std::vector<int16_t>(pcm,pcm+result*output.bytesPerFrame/2)});
        }
    }
    publish_position(output);
    } catch (const std::exception&) {
        if (output.recording) output.recording->abort("recording PCM allocation failed");
        output.pending.clear();
    }
    return result * output.bytesPerFrame;
}

guint delay(GstAudioSink* sink) {
    auto& output = *reinterpret_cast<PlaybackAAudioSink*>(sink)->output;
    AudioOutput::Position position;
    {
        std::lock_guard<std::mutex> lock(output.positionMutex);
        position = output.position;
    }
    // The device timestamp is in CLOCK_MONOTONIC. Interpolate its consumption between writer
    // snapshots (including devices with 50ms bursts), capped at actually submitted frames.
    return static_cast<guint>(std::clamp<int64_t>(position.written -
        PlaybackAudioDevicePosition::consumed(position, g_get_monotonic_time()*1000), 0, G_MAXUINT));
}

void pause(GstAudioSink* sink) {
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(sink);
    auto& output = *self->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    if (!output.stream || device_status(output) < 0) return;
    aaudio_result_t result = AAUDIO_OK;
    const auto state = AAudioStream_getState(output.stream);
    if (state == AAUDIO_STREAM_STATE_STARTED || state == AAUDIO_STREAM_STATE_STARTING) {
        result = AAudioStream_requestPause(output.stream);
        if (result >= 0) result = settle(output);
    } else result = settle(output);
    // A route change while pausing is recovered on the next actual write.
    // It must not start a new stream while the user/focus intent is paused.
    if (result == AAUDIO_ERROR_DISCONNECTED) set_device_status(output, result);
    else report_error(self, result, "pause");
    if (result >= 0) publish_position(output);
    output.recordingTimeline.discontinue(); // Resuming must keep the pause's wall-clock duration.
}

void flush(GstAudioSink* sink) {
    pause(sink);
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(sink);
    auto& output = *self->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    if (!output.stream || device_status(output) < 0) return;
    const auto state = AAudioStream_getState(output.stream);
    if (state == AAUDIO_STREAM_STATE_PAUSED || state == AAUDIO_STREAM_STATE_FLUSHED) {
        auto result = AAudioStream_requestFlush(output.stream);
        if (result >= 0) result = settle(output);
        report_error(self, result, "flush");
        if (result >= 0) {
            output.devicePosition.flushed(AAudioStream_getFramesWritten(output.stream), g_get_monotonic_time()*1000);
            publish_position(output, true);
        }
    }
}

void finalize(GObject* object) {
    auto* self = reinterpret_cast<PlaybackAAudioSink*>(object);
    delete self->output;
    G_OBJECT_CLASS(playback_aaudio_sink_parent_class)->finalize(object);
}

void playback_aaudio_sink_class_init(PlaybackAAudioSinkClass* klass) {
    auto* element = GST_ELEMENT_CLASS(klass);
    gst_element_class_set_static_metadata(element, "Playback AAudio output", "Sink/Audio",
        "Bounded Android PCM output using GStreamer's audio clock and writer", "PlaybackSDK");
    static GstStaticPadTemplate pad = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS,
        GST_STATIC_CAPS("audio/x-raw,format=(string)S16LE,layout=(string)interleaved,"
            "rate=(int)[8000,48000],channels=(int)[1,2]"));
    gst_element_class_add_static_pad_template(element, &pad);
    auto* audio = GST_AUDIO_SINK_CLASS(klass);
    audio->prepare = prepare;
    audio->unprepare = unprepare;
    audio->write = write_audio;
    audio->delay = delay;
    audio->pause = pause;
    audio->stop = flush;
    // A subclass must not mutate the extension pointer inherited from GstAudioSink.
    static GstAudioSinkClassExtension extension{flush};
    audio->extension = &extension;
    G_OBJECT_CLASS(klass)->finalize = finalize;
}

void playback_aaudio_sink_init(PlaybackAAudioSink* self) {
    self->output = new AudioOutput();
    g_object_set(self, "buffer-time", gint64{100000}, "latency-time", gint64{10000}, nullptr);
}
} // namespace

gboolean playback_register_aaudio_sink() {
    return gst_element_register(nullptr, "playbackaaudiosink", GST_RANK_NONE, playback_aaudio_sink_get_type());
}

void playback_aaudio_record(GstElement* sink, std::shared_ptr<PlaybackOutputRecording> recording) {
    if (!sink || !G_TYPE_CHECK_INSTANCE_TYPE(sink, playback_aaudio_sink_get_type())) return;
    auto& output = *reinterpret_cast<PlaybackAAudioSink*>(sink)->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    publish_position(output);
    output.pending.clear();
    output.recording = std::move(recording);
    output.recordingTimeline.clear();
    output.recordingXruns = -1;
}

#ifdef PLAYBACK_DIAGNOSTICS
gboolean playback_aaudio_test_error(GstElement* sink, int error, unsigned disconnectsAfterOpen) {
    if (!sink || !G_TYPE_CHECK_INSTANCE_TYPE(sink, playback_aaudio_sink_get_type()) || error >= 0) return FALSE;
    auto& output = *reinterpret_cast<PlaybackAAudioSink*>(sink)->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    if (!output.stream || !output.callback) return FALSE;
    output.testDisconnectsAfterOpen = disconnectsAfterOpen;
    set_device_status(output, error);
    return TRUE;
}

gboolean playback_aaudio_test_snapshot(GstElement* sink, int64_t* written, int64_t* read, unsigned* recoveries) {
    if (!sink || !G_TYPE_CHECK_INSTANCE_TYPE(sink, playback_aaudio_sink_get_type())) return FALSE;
    auto& output = *reinterpret_cast<PlaybackAAudioSink*>(sink)->output;
    std::lock_guard<std::mutex> lock(output.mutex);
    if (!output.stream || !output.callback) return FALSE;
    *written = AAudioStream_getFramesWritten(output.stream);
    *read = AAudioStream_getFramesRead(output.stream);
    *recoveries = output.testReopens;
    return TRUE;
}
#endif
