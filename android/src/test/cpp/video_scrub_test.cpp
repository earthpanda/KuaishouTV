#include "video_scrub.h"
#include "frame_step.h"
#include "input_uri.h"
#include "audio_rate_filter.h"
#include <cstdio>
#include <cstdlib>
#include <vector>
#include <fcntl.h>
#include <unistd.h>

namespace {
void check(bool ok, const char* text) {
    if (!ok) { fprintf(stderr, "FAIL SCRUB: %s\n", text); fflush(nullptr); std::_Exit(1); }
}
struct Fixture {
    GstElement* pipeline = nullptr;
    GstElement* video = nullptr;
    PlaybackSegmentLoop loop;
    PlaybackVideoScrub scrub;
    int fd = -1;
    std::vector<gint64> dispatches;
    std::vector<GstSeekFlags> flags;
    gulong probe = 0;
    GstPad* pad = nullptr;
    static GstPadProbeReturn observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto* self = static_cast<Fixture*>(data);
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEEK) {
            GstSeekFlags flags;
            gst_event_parse_seek(event, nullptr, nullptr, &flags, nullptr, nullptr, nullptr, nullptr);
            self->dispatches.push_back(g_get_monotonic_time());
            self->flags.push_back(flags);
        }
        return GST_PAD_PROBE_OK;
    }
    explicit Fixture(const char* path) {
        pipeline = gst_element_factory_make("playbin", nullptr);
        video = gst_element_factory_make("fakesink", nullptr);
        auto* audio = gst_element_factory_make("captureaudiosink", nullptr);
        check(pipeline && video && audio, "playbin outputs");
        gst_object_ref_sink(video);
        gst_object_ref_sink(audio);
        auto* output = playback_create_audio_output(audio);
        check(output != nullptr, "real audio chain");
        gst_object_ref_sink(output);
        fd = open(path, O_RDONLY | O_CLOEXEC);
        check(fd >= 0, "real fd input");
        const auto uri = playback_uri_for_fd(fd);
        g_object_set(pipeline, "uri", uri.c_str(), "video-sink", video, "audio-sink", output, nullptr);
        gst_object_unref(audio);
        gst_object_unref(output);
        guint options = 0;
        g_object_get(pipeline, "flags", &options, nullptr);
        g_object_set(pipeline, "flags", options & ~((1u << 2) | (1u << 9) | (1u << 10)), nullptr);
        gst_element_set_state(pipeline, GST_STATE_PAUSED);
        check(gst_element_get_state(pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "initial preroll");
        pad = gst_element_get_static_pad(video, "sink");
        probe = gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_EVENT_UPSTREAM, observe, this, nullptr);
    }
    ~Fixture() {
        scrub.clear();
        gst_pad_remove_probe(pad, probe);
        gst_object_unref(pad);
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(pipeline);
        gst_object_unref(video);
        close(fd);
    }
    void pump() {
        auto* bus = gst_element_get_bus(pipeline);
        auto* message = gst_bus_timed_pop(bus, 5 * GST_MSECOND);
        if (message) {
            if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR) {
                GError* error = nullptr; gst_message_parse_error(message, &error, nullptr);
                fprintf(stderr, "SCRUB GStreamer: %s\n", error->message);
                check(false, "pipeline error");
            }
            if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_SEGMENT_DONE)
                check(loop.onDone(pipeline, message) != PlaybackSegmentLoop::Continuation::FAILED, "whole loop continuation");
            if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_LATENCY) gst_bin_recalculate_latency(GST_BIN(pipeline));
            gst_message_unref(message);
        }
        gst_object_unref(bus);
    }
    PlaybackVideoScrub::Progress poll(double rate = 1) {
        pump();
        const auto result = scrub.poll(pipeline, video, &loop, rate);
        if (result == PlaybackVideoScrub::Progress::FAILED)
            fprintf(stderr, "SCRUB_DIAGNOSTIC progress=%d status=%d id=%lld target_ms=%lld\n",
                static_cast<int>(result), static_cast<int>(scrub.status),
                static_cast<long long>(scrub.id), static_cast<long long>(scrub.targetMs));
        check(result != PlaybackVideoScrub::Progress::FAILED, "scrub preroll accepted");
        return result;
    }
    void finish(double rate = 1) {
        while (poll(rate) != PlaybackVideoScrub::Progress::FINISHED) {}
    }
};
}

void run_video_scrub_tests(const char* path, int (*audioWrites)()) {
    for (const auto* name : {"avdec_h264", "avdec_aac"}) {
        auto* factory = gst_element_factory_find(name);
        check(factory != nullptr, "fixture decoders");
        gst_plugin_feature_set_rank(GST_PLUGIN_FEATURE(factory), GST_RANK_PRIMARY + 10000);
        gst_object_unref(factory);
    }
    for (const double rate : {0.5, 1.0, 2.0}) {
        Fixture f(path);
        const int audioBefore = audioWrites();
        check(f.scrub.begin(f.pipeline, f.video, 1, 60000), "start drag");
        check(!f.scrub.begin(f.pipeline, f.video, 1, 60000), "duplicate gesture id rejected");
        for (int i = 0; i < 5000; ++i) check(f.scrub.request(1, (i * 997) % 58000, false), "replace pending target");
        f.poll(rate); // Submit at most one preview before replacing it with the final position.
        check(!f.scrub.request(2, 1200, false), "old/different gesture rejected");
        check(f.scrub.request(1, 1373, true), "final target admitted");
        check(!f.scrub.request(1, 4000, false), "late pointer cannot replace final target");
        f.finish(rate);
        check(f.scrub.status == PlaybackVideoScrub::COMPLETE, "final completion");
        check(f.scrub.framePosition >= 1300 * GST_MSECOND && f.scrub.framePosition <= 1450 * GST_MSECOND, "actual final frame near requested non-keyframe");
        check(f.dispatches.size() <= 2 && !f.flags.empty(), "thousands of moves do not queue thousands of seeks");
        check((f.flags.back() & GST_SEEK_FLAG_ACCURATE) && !(f.flags.back() & GST_SEEK_FLAG_KEY_UNIT), "final seek always accurate");
        check(audioWrites() == audioBefore, "no audio writes during paused scrub");
        printf("scrub_rate=%.1f moves=5000 seeks=%zu final_ns=%llu\n", rate, f.dispatches.size(),
            static_cast<unsigned long long>(f.scrub.framePosition));
        check(f.scrub.cancel(1) && f.scrub.status == PlaybackVideoScrub::IDLE,
            "cancel crossing final completion still acknowledges this operation");
        check(!f.scrub.cancel(2), "old operation cannot cancel a different gesture");
    }
    {
        Fixture f(path);
        check(f.scrub.begin(f.pipeline, f.video, 10, 60000), "superseded gesture start");
        f.poll();
        check(f.scrub.request(10, 8000, false), "old target accepted");
        const auto deadline = g_get_monotonic_time() + G_USEC_PER_SEC;
        while (f.dispatches.size() < 2 && g_get_monotonic_time() < deadline) f.poll();
        check(f.dispatches.size() >= 2, "old target was dispatched");
        check(f.scrub.begin(f.pipeline, f.video, 11, 60000), "new gesture supersedes in-flight seek");
        check(!f.scrub.request(10, 5000, false), "old gesture cannot update new target");
        check(f.scrub.request(11, 10123, true), "new final target accepted");
        f.finish();
        check(f.scrub.id == 11 && f.scrub.status == PlaybackVideoScrub::COMPLETE &&
            f.scrub.framePosition >= 10050 * GST_MSECOND && f.scrub.framePosition < 10200 * GST_MSECOND,
            "new gesture completes with its actual frame");
    }
    {
        Fixture f(path);
        check(gst_element_set_state(f.pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start playback before drag");
        check(gst_element_get_state(f.pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "playing before drag");
        check(f.scrub.begin(f.pipeline, f.video, 30, 60000) && f.scrub.request(30, 4000, true),
            "seek immediately during playing-to-paused transition");
        f.finish();
        check(f.scrub.status == PlaybackVideoScrub::COMPLETE && f.scrub.framePosition >= 3900 * GST_MSECOND &&
            f.scrub.framePosition <= 4100 * GST_MSECOND, "playing-to-paused drag reaches target frame");
    }
    {
        Fixture f(path);
        // Prevent preroll without blocking the control thread, as with a slow network source.
        const auto drop = gst_pad_add_probe(f.pad, GST_PAD_PROBE_TYPE_BUFFER,
            [](GstPad*, GstPadProbeInfo*, gpointer) { return GST_PAD_PROBE_DROP; }, nullptr, nullptr);
        check(drop != 0, "install delayed-frame fixture");
        check(f.scrub.begin(f.pipeline, f.video, 50, 60000) && f.scrub.request(50, 8000, false), "start pending target");
        const auto first = g_get_monotonic_time();
        puts("SCRUB_DIAGNOSTIC stage=waiting_first_target"); fflush(stdout);
        while (g_get_monotonic_time() < first + 3 * G_USEC_PER_SEC) f.poll();
        check(f.scrub.request(50, 16000, false, 1), "replace slow target");
        const auto intermediate = g_get_monotonic_time();
        while (g_get_monotonic_time() < intermediate + G_USEC_PER_SEC) f.poll();
        // An intermediate move may have been coalesced in the mailbox: a newer
        // revision at the same numeric position is still a new user target.
        check(f.scrub.request(50, 16000, false, 3), "replace coalesced round trip to same target");
        const auto latest = g_get_monotonic_time();
        puts("SCRUB_DIAGNOSTIC stage=waiting_replacement"); fflush(stdout);
        while (g_get_monotonic_time() < latest + 2 * G_USEC_PER_SEC) f.poll();
        check(f.scrub.request(50, 16000, true, 3), "release at unchanged target");
        while (g_get_monotonic_time() < latest + 5800000) f.poll();
        check(f.scrub.status == PlaybackVideoScrub::SETTLING,
            "latest target is still waiting after five seconds");
        gst_pad_remove_probe(f.pad, drop);
        check(f.scrub.begin(f.pipeline, f.video, 51, 60000) && f.scrub.request(51, 12000, true, 1),
            "replace a still-waiting operation with a new target");
        f.finish();
        check(f.scrub.status == PlaybackVideoScrub::COMPLETE && f.scrub.framePosition >= 11900 * GST_MSECOND &&
            f.scrub.framePosition <= 12100 * GST_MSECOND, "replacement produces the new target frame");
        puts("scrub_wait_and_replace=PASS waiting_over_5s=1 same_target_release=1");
    }
    {
        Fixture f(path);
        check(f.scrub.begin(f.pipeline, f.video, 3, 60000), "preview throttle start");
        const auto end = g_get_monotonic_time() + 850000;
        int moves = 0;
        while (g_get_monotonic_time() < end) {
            check(f.scrub.request(3, (++moves * 977) % 58000, false), "fast backwards/forwards target");
            f.poll();
        }
        for (size_t i = 1; i < f.dispatches.size(); ++i)
            check(f.dispatches[i] - f.dispatches[i - 1] >= 100000, "preview dispatch interval at least 100ms");
        check(f.scrub.cancel(3), "cancel pending and in-flight preview");
        f.finish();
        GstState state;
        check(f.scrub.status == PlaybackVideoScrub::IDLE &&
            gst_element_get_state(f.pipeline, &state, nullptr, 0) == GST_STATE_CHANGE_SUCCESS && state == GST_STATE_PAUSED,
            "cancel settles paused");
        printf("scrub_throttle moves=%d seeks=%zu\n", moves, f.dispatches.size());
    }
    {
        Fixture f(path);
        check(f.loop.configure(f.pipeline, 0, 60000, 2, true), "whole loop configured");
        check(gst_element_get_state(f.pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS, "loop preroll");
        check(f.scrub.begin(f.pipeline, f.video, 4, 60000) && f.scrub.request(4, 10123, true), "whole loop final target");
        f.finish(2);
        check(f.loop.active() && f.loop.wholeVideo && f.loop.segmentRate == 2, "whole loop and effective rate retained");
        check(f.scrub.framePosition >= 10050 * GST_MSECOND && f.scrub.framePosition < 10200 * GST_MSECOND, "whole loop final frame");
        f.scrub.clear();
        check(f.scrub.status == PlaybackVideoScrub::IDLE && !f.scrub.active(), "teardown clears callback ownership");
    }
    {
        Fixture f(path);
        puts("SCRUB_LOOP_DEFERRED stage=configure_near_end"); fflush(stdout);
        check(f.loop.configure(f.pipeline, 0, 60000, 2, true, 59000), "near-end whole loop configured");
        check(gst_element_get_state(f.pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "near-end loop preroll");
        auto done = [&](guint32 seq) {
            auto* message = gst_message_new_segment_done(GST_OBJECT(f.pipeline), GST_FORMAT_TIME, 60000 * GST_MSECOND);
            gst_message_set_seqnum(message, seq);
            return message;
        };
        const auto firstSequence = f.loop.sequence;
        auto* completion = done(firstSequence);
        check(f.loop.onDone(f.pipeline, completion, true) == PlaybackSegmentLoop::Continuation::DEFERRED,
            "current segment completion waits for scrub preroll");
        gst_message_unref(completion);
        puts("SCRUB_LOOP_DEFERRED stage=replace_target"); fflush(stdout);
        check(f.loop.configure(f.pipeline, 0, 60000, 2, true, 30000), "new target replaces old segment");
        check(f.loop.resumeDeferred(f.pipeline) == PlaybackSegmentLoop::Continuation::IGNORED,
            "old completion cannot resume a replacement target");
        check(gst_element_get_state(f.pipeline, nullptr, nullptr, 3 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
            "replacement loop preroll");
        completion = done(firstSequence);
        check(f.loop.onDone(f.pipeline, completion, true) == PlaybackSegmentLoop::Continuation::IGNORED,
            "late completion from an old segment is ignored");
        gst_message_unref(completion);
        const auto currentSequence = f.loop.sequence;
        completion = done(currentSequence);
        check(f.loop.onDone(f.pipeline, completion, true) == PlaybackSegmentLoop::Continuation::DEFERRED &&
            f.loop.sequence == currentSequence, "matching completion is held once");
        check(f.loop.onDone(f.pipeline, completion, true) == PlaybackSegmentLoop::Continuation::DEFERRED,
            "duplicate completion remains bounded before teardown");
        f.loop.clear();
        check(f.loop.resumeDeferred(f.pipeline) == PlaybackSegmentLoop::Continuation::IGNORED,
            "teardown discards pending completion");
        gst_message_unref(completion);
        puts("SCRUB_LOOP_DEFERRED stage=teardown"); fflush(stdout);
        puts("scrub_loop_deferred=PASS replacement=1 duplicate=1 teardown=1");
    }
    puts("PASS: video scrub coalesces moves, serializes/rate-limits seeks, confirms final preroll, stays silent, cancels and retains whole loop");
}
