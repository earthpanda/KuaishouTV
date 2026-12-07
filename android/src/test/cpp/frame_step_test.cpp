// Actual playbin, H.264 B/VFR decode, GstBaseSink preroll and the paced audio output.
#include "frame_step.h"
#include "segment_loop.h"
#include "input_uri.h"
#include "audio_rate_filter.h"
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <string>
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <atomic>

namespace {
void check(bool ok, const char* text) {
    if (!ok) { fprintf(stderr, "FAIL STEP: %s\n", text); fflush(nullptr); std::_Exit(1); }
}
struct Fixture {
    GstElement* pipeline = nullptr;
    GstElement* video = nullptr;
    PlaybackFrameStep step;
    PlaybackSegmentLoop loop;
    int fd = -1;
    std::atomic<int> prerolls{0}, renders{0};
    int continuations = 0;
    bool eos = false;
    static void preroll(GstElement*, GstBuffer*, GstPad*, gpointer self) { ++static_cast<Fixture*>(self)->prerolls; }
    static void render(GstElement*, GstBuffer*, GstPad*, gpointer self) { ++static_cast<Fixture*>(self)->renders; }
    explicit Fixture(const char* path) {
        pipeline = gst_element_factory_make("playbin", nullptr);
        video = gst_element_factory_make("fakesink", nullptr);
        auto* audio = gst_element_factory_make("captureaudiosink", nullptr);
        check(pipeline && video && audio, "playbin outputs available");
        gst_object_ref_sink(video);
        gst_object_ref_sink(audio);
        g_object_set(video, "sync", TRUE, "signal-handoffs", TRUE, nullptr);
        g_signal_connect(video, "preroll-handoff", G_CALLBACK(preroll), this);
        g_signal_connect(video, "handoff", G_CALLBACK(render), this);
        GstElement* audioOutput = playback_create_audio_output(audio);
        check(audioOutput != nullptr, "real audio compensation chain");
        gst_object_ref_sink(audioOutput);
        fd = open(path, O_RDONLY | O_CLOEXEC);
        check(fd >= 0, "fd input opened");
        const auto uri = playback_uri_for_fd(fd);
        g_object_set(pipeline, "uri", uri.c_str(), "video-sink", video, "audio-sink", audioOutput, nullptr);
        gst_object_unref(audioOutput);
        gst_object_unref(audio);
        guint flags = 0;
        g_object_get(pipeline, "flags", &flags, nullptr);
        g_object_set(pipeline, "flags", flags & ~((1u << 2) | (1u << 9) | (1u << 10)), nullptr);
        gst_element_set_state(pipeline, GST_STATE_PAUSED);
        check(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "initial preroll");
        pump(100);
    }
    ~Fixture() {
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(pipeline);
        gst_object_unref(video);
        close(fd);
    }
    void pump(int ms) {
        auto* bus = gst_element_get_bus(pipeline);
        const auto deadline = g_get_monotonic_time() + ms * 1000;
        do {
            auto* msg = gst_bus_timed_pop(bus, 5 * GST_MSECOND);
            if (!msg) continue;
            if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_ERROR) {
                GError* error = nullptr; gst_message_parse_error(msg, &error, nullptr);
                fprintf(stderr, "STEP GStreamer: %s\n", error->message); check(false, "no pipeline errors");
            }
            if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_EOS) eos = true;
            if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_LATENCY) gst_bin_recalculate_latency(GST_BIN(pipeline));
            if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_SEGMENT_DONE) {
                auto result = loop.onDone(pipeline, msg);
                check(result != PlaybackSegmentLoop::Continuation::FAILED, "loop continuation");
                if (result == PlaybackSegmentLoop::Continuation::QUEUED) ++continuations;
            }
            step.onMessage(msg);
            gst_message_unref(msg);
        } while (g_get_monotonic_time() < deadline);
        gst_object_unref(bus);
    }
    GstClockTime next() {
        check(step.begin(pipeline, video), "step accepted");
        check(!step.begin(pipeline, video), "duplicate step rejected");
        auto progress = PlaybackFrameStep::Progress::WAITING;
        do { pump(5); progress = step.poll(pipeline, video); }
        while (progress == PlaybackFrameStep::Progress::WAITING);
        check(progress == PlaybackFrameStep::Progress::FINISHED, "step completes before deadline");
        GstState state;
        check(gst_element_get_state(pipeline, &state, nullptr, 0) == GST_STATE_CHANGE_SUCCESS && state == GST_STATE_PAUSED,
            "step remains PAUSED");
        return step.framePosition;
    }
};
}

void run_frame_step_tests(const char* path, int (*audioWrites)()) {
    // Headless capture validates decoding/order, not hardware texture display.
    for (const auto* name : {"avdec_h264", "avdec_aac"}) {
        auto* factory = gst_element_factory_find(name);
        check(factory != nullptr, "software fixture decoder available");
        gst_plugin_feature_set_rank(GST_PLUGIN_FEATURE(factory), GST_RANK_PRIMARY + 10000);
        gst_object_unref(factory);
    }
    const std::string source = std::string(path) + ".steps.mp4";
    std::vector<guint64> expected;
    FILE* pts = fopen((source + ".pts").c_str(), "r");
    check(pts != nullptr, "ffprobe PTS reference available");
    unsigned long long value;
    while (fscanf(pts, "%llu", &value) == 1) expected.push_back(value);
    fclose(pts);
    check(expected.size() > 25, "VFR B-frame fixture has enough frames");
    {
        Fixture f(source.c_str());
        const auto before = audioWrites();
        const int initialPrerolls = f.prerolls;
        printf("initial pts=%llu expected=%llu prerolls=%d\n",
            static_cast<unsigned long long>(PlaybackFrameStep::displayedPosition(f.video)),
            static_cast<unsigned long long>(expected.front()), f.prerolls.load());
        check(std::llabs(static_cast<gint64>(PlaybackFrameStep::displayedPosition(f.video) - expected.front())) < 2000,
            "initial output matches first ffprobe frame");
        for (size_t i = 1; i < expected.size(); ++i) {
            const auto actual = f.next();
            printf("step=%zu pts_ns=%llu expected_ns=%llu prerolls=%d\n", i,
                static_cast<unsigned long long>(actual), static_cast<unsigned long long>(expected[i]), f.prerolls.load());
            check(std::llabs(static_cast<gint64>(actual) - static_cast<gint64>(expected[i])) < 2000, "one actual decoded frame per click");
            check(f.step.status == PlaybackFrameStep::COMPLETE, "not prematurely at EOF");
        }
        f.next();
        check(f.step.status == PlaybackFrameStep::END_OF_MEDIA && !f.step.begin(f.pipeline, f.video), "EOF retained and repeated step refused");
        check(f.prerolls - initialPrerolls == static_cast<int>(expected.size()) - 1 && f.renders == 0,
            "exactly one new preroll per frame, never PLAYING render");
        f.pump(100);
        check(audioWrites() == before, "no audio device writes while stepping");
        f.step.clear();
        check(gst_element_seek_simple(f.pipeline, GST_FORMAT_TIME,
            static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE), 0), "replay from EOF");
        f.eos = false;
        gst_element_set_state(f.pipeline, GST_STATE_PLAYING);
        f.pump(500);
        check(f.renders >= 5 && audioWrites() > before && !f.eos, "resume/replay outputs video and audio");
    }
    for (const bool whole : {false, true}) {
        Fixture f(source.c_str());
        const auto start = whole ? 0 : 325;
        const auto end = whole ? 1966 : 925;
        check(f.loop.configure(f.pipeline, start, end, 2, whole), "configure paused loop at 2x");
        f.pump(150);
        check(gst_element_get_state(f.pipeline, nullptr, nullptr, GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "loop preroll ready");
        int wraps = 0;
        auto previous = PlaybackFrameStep::displayedPosition(f.video);
        const auto before = audioWrites();
        for (int i = 0; i < (whole ? 80 : 32); ++i) {
            auto actual = f.next();
            check(f.step.status == PlaybackFrameStep::COMPLETE, "loop step never ends");
            check(actual >= static_cast<guint64>(start) * GST_MSECOND && actual < static_cast<guint64>(end) * GST_MSECOND,
                "loop preroll remains in interval");
            if (actual < previous) ++wraps;
            previous = actual;
        }
        check(wraps >= 2 && f.continuations >= 2 && !f.eos && audioWrites() == before, "paused loop wraps with no sound");
        printf("step_loop whole=%d wraps=%d continuations=%d\n", whole, wraps, f.continuations);
        f.step.clear();
        gst_element_set_state(f.pipeline, GST_STATE_PLAYING);
        f.pump(600);
        check(f.renders > 5 && audioWrites() > before, "loop resume at 2x");
    }
    puts("PASS: frame steps match ffprobe VFR/B frames, paused silent output, EOF replay and loop boundaries");
}
