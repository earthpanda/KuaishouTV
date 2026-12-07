#include "audio_rate_filter.h"
#include "audio_cutover.h"
#include <gst/gst.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <mutex>
#include <thread>

namespace {
void check(bool condition, const char* message) {
    if (condition) return;
    fprintf(stderr, "FAIL: %s\n", message);
    fflush(nullptr);
    std::_Exit(1); // Never destruct fixture locks while a stream task is running.
}
struct Gate {
    std::mutex mutex;
    std::condition_variable changed;
    bool initialStream = false, flushHeld = false, release = false;
    bool rateEntered = false, rateReturned = false, accepted = false;
    bool seekEntered = false, seekReturned = false, seekAccepted = false;
    unsigned seekDelivered = 0;
    bool syncEntered = false, syncReturned = false, syncAccepted = false;
    unsigned syncDelivered = 0;
    guint32 syncSequence = 0;
    unsigned delivered = 0;
    guint32 sequence = 0;
};
struct FlushGate {
    std::mutex mutex;
    std::condition_variable changed;
    GstEventType heldType;
    guint32 oldSegment = 0;
    bool armed = false, held = false, release = false, startReturned = false;
    bool startAccepted = false, realStarted = false;
    unsigned rendered = 0, staleSegments = 0;
};
template<typename Predicate>
void wait(Gate& gate, Predicate predicate, const char* message) {
    std::unique_lock<std::mutex> lock(gate.mutex);
    check(gate.changed.wait_for(lock, std::chrono::seconds(2), predicate), message);
}
template<typename Predicate>
void wait(FlushGate& gate, Predicate predicate, const char* message) {
    std::unique_lock<std::mutex> lock(gate.mutex);
    check(gate.changed.wait_for(lock, std::chrono::seconds(2), predicate), message);
}

bool flushing(GstPad* pad) {
    GST_OBJECT_LOCK(pad);
    const bool result = GST_PAD_IS_FLUSHING(pad);
    GST_OBJECT_UNLOCK(pad);
    return result;
}

void test_flush_cancels_local_reset(GstEventType heldType, bool rateReset) {
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* sink = gst_element_factory_make("fakesink", nullptr);
    gst_object_ref_sink(sink);
    g_object_set(sink, "async", FALSE, "sync", FALSE, nullptr);
    auto* output = playback_create_audio_output(sink);
    check(pipeline && output, "flush cancellation uses production output");
    gst_bin_add(GST_BIN(pipeline), output);
    auto* ghost = gst_element_get_static_pad(output, "sink");
    auto* first = gst_ghost_pad_get_target(GST_GHOST_PAD(ghost));
    auto* last = gst_element_get_static_pad(sink, "sink");
    auto* source = gst_pad_new("flush-cancel-source", GST_PAD_SRC);
    check(source && gst_pad_link(source, ghost) == GST_PAD_LINK_OK && gst_pad_set_active(source, TRUE),
        "flush cancellation fixture source");
    FlushGate gate;
    gate.heldType = heldType;
    const auto mask = static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH | GST_PAD_PROBE_TYPE_BUFFER);
    gst_pad_add_probe(first, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto& gate = *static_cast<FlushGate*>(data);
        if (!(GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM)) return GST_PAD_PROBE_OK;
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        gboolean local = FALSE;
        const auto* structure = gst_event_get_structure(event);
        const bool reset = structure && gst_structure_get_boolean(structure, "playback-audio-cutover", &local) && local;
        std::unique_lock<std::mutex> lock(gate.mutex);
        if (gate.armed && !gate.held && GST_EVENT_TYPE(event) == gate.heldType &&
            (reset || (gate.heldType == GST_EVENT_SEGMENT && gst_event_get_seqnum(event) == gate.oldSegment))) {
            gate.held = true;
            gate.changed.notify_all();
            check(gate.changed.wait_for(lock, std::chrono::seconds(2), [&gate] { return gate.release; }),
                "release local reset cancellation window");
        }
        return GST_PAD_PROBE_OK;
    }, &gate, nullptr);
    gst_pad_add_probe(last, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto& gate = *static_cast<FlushGate*>(data);
        std::lock_guard<std::mutex> lock(gate.mutex);
        if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) ++gate.rendered;
        else {
            auto* event = GST_PAD_PROBE_INFO_EVENT(info);
            gboolean local = FALSE;
            const auto* structure = gst_event_get_structure(event);
            if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START &&
                !(structure && gst_structure_get_boolean(structure, "playback-audio-cutover", &local) && local))
                gate.realStarted = true;
            if (gate.realStarted && GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT &&
                gst_event_get_seqnum(event) == gate.oldSegment) ++gate.staleSegments;
        }
        gate.changed.notify_all();
        return GST_PAD_PROBE_OK;
    }, &gate, nullptr);
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "flush cancellation fixture starts");
    check(gst_pad_push_event(source, gst_event_new_stream_start("flush-cancel")), "flush cancellation initial stream");
    auto* caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
    check(gst_pad_push_event(source, gst_event_new_caps(caps)), "flush cancellation initial caps");
    gst_caps_unref(caps);
    GstSegment segment;
    gst_segment_init(&segment, GST_FORMAT_TIME);
    auto* initial = gst_event_new_segment(&segment);
    gate.oldSegment = gst_event_get_seqnum(initial);
    check(gst_pad_push_event(source, initial), "flush cancellation initial segment");
    check(gst_pad_push_event(source, rateReset ? gst_event_new_instant_rate_change(2.0, GST_SEGMENT_FLAG_NONE)
        : gst_event_new_custom(GST_EVENT_CUSTOM_DOWNSTREAM_OOB,
            gst_structure_new_empty("playsink-custom-audio-flush"))), "flush cancellation pending local reset");
    gate.armed = true;
    const auto pcm = [](GstClockTime pts) {
        auto* buffer = gst_buffer_new_allocate(nullptr, 48000 * sizeof(float), nullptr);
        gst_buffer_memset(buffer, 0, 0, gst_buffer_get_size(buffer));
        GST_BUFFER_PTS(buffer) = pts;
        GST_BUFFER_DURATION(buffer) = GST_SECOND;
        return buffer;
    };
    std::thread streaming([source, rateReset, &pcm] {
        if (rateReset) {
            const auto flow = gst_pad_push(source, pcm(0));
            check(flow == GST_FLOW_OK || flow == GST_FLOW_FLUSHING, "cancelled old PCM is discarded without flow error");
        } else {
            // STREAM_START triggers the same local output reset for a track
            // switch, without replaying the old track's SEGMENT.
            gst_pad_push_event(source, gst_event_new_stream_start("cancelled-new-track"));
        }
    });
    wait(gate, [&gate] { return gate.held; }, "hold local reset at selected cancellation boundary");
    const auto sequence = gst_util_seqnum_next();
    std::thread cancellation([source, sequence, &gate] {
        auto* start = gst_event_new_flush_start();
        gst_event_set_seqnum(start, sequence);
        const bool accepted = gst_pad_push_event(source, start);
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.startAccepted = accepted;
        gate.startReturned = true;
        gate.changed.notify_all();
    });
    wait(gate, [&gate] { return gate.startReturned; }, "real flush-start returns without waiting for local reset");
    {
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.release = true;
        gate.changed.notify_all();
    }
    cancellation.join();
    streaming.join();
    auto* bus = gst_element_get_bus(pipeline);
    auto* error = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR);
    printf("cutover_cancel reason=%s held=%s accepted=%d real_delivered=%d first_flushing=%d sink_flushing=%d rendered=%u stale_segments=%u error=%d\n",
        rateReset ? "rate" : "track", gst_event_type_get_name(heldType), gate.startAccepted, gate.realStarted, flushing(first), flushing(last),
        gate.rendered, gate.staleSegments, error != nullptr);
    fflush(nullptr);
    check(gate.startAccepted && gate.realStarted, "real flush-start reaches sink after cancelling local reset");
    check(flushing(ghost) && flushing(first) && flushing(last), "local flush-stop cannot revoke real flush-start");
    check(!gate.rendered && !gate.staleSegments && !error, "cancelled reset emits neither stale PCM/segment nor false playback error");
    auto* stop = gst_event_new_flush_stop(TRUE);
    gst_event_set_seqnum(stop, sequence);
    check(gst_pad_push_event(source, stop), "owner completes real flush");
    segment.start = segment.position = 5 * GST_SECOND;
    check(gst_pad_push_event(source, gst_event_new_segment(&segment)) &&
        gst_pad_push(source, pcm(segment.start)) == GST_FLOW_OK, "new seek segment and PCM recover after cancellation");
    check(gate.rendered > 0 && !flushing(first) && !flushing(last), "new PCM reaches non-flushing output");
    error = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR);
    check(!error, "flush cancellation and recovery leave no pipeline error");
    gst_object_unref(bus);
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_pad_unlink(source, ghost);
    gst_pad_set_active(source, FALSE);
    for (auto* pad : {source, ghost, first, last}) gst_object_unref(pad);
    gst_object_unref(sink);
    gst_object_unref(pipeline);
}
}

void run_audio_cutover_cancellation_test() {
    for (const auto type : {GST_EVENT_FLUSH_START, GST_EVENT_FLUSH_STOP, GST_EVENT_SEGMENT})
        test_flush_cancels_local_reset(type, true);
    for (const auto type : {GST_EVENT_FLUSH_START, GST_EVENT_FLUSH_STOP})
        test_flush_cancels_local_reset(type, false);
    puts("PASS: real flushing seek cancels local rate/track audio reset at start, stop and segment boundaries");
}

// Hold a non-serialized rate notification inside the output's internal proxy,
// then start a newer real flushing seek. The event has already entered the
// SDK output handler, as in the observed 0.5x cache seek failure.
void run_audio_cutover_inflight_seek_test() {
    struct Race {
        std::mutex mutex;
        std::condition_variable changed;
        guint32 rateSequence = 0;
        bool held = false, release = false, returned = false, stopReturned = false, stopAccepted = false;
        GstFlowReturn flow = GST_FLOW_ERROR;
        unsigned delivered = 0;
        std::atomic<unsigned> busErrors{0};
    };
    for (bool finishFlushEarly : {false, true}) for (bool newerRate : {false, true}) {
        auto* pipeline = gst_pipeline_new(nullptr);
        auto* queue = gst_element_factory_make("queue", "inflight-race-queue");
        auto* sink = gst_element_factory_make("fakesink", nullptr);
        check(pipeline && queue && sink, "in-flight rate/seek fixture elements");
        gst_object_ref_sink(sink);
        g_object_set(sink, "async", FALSE, "sync", FALSE, nullptr);
        auto* output = playback_create_audio_output(sink);
        check(output != nullptr, "in-flight fixture uses production audio output");
        gst_bin_add_many(GST_BIN(pipeline), queue, output, nullptr);
        check(gst_element_link(queue, output), "queue connects to production output");
        auto* input = gst_element_get_static_pad(queue, "sink");
        auto* ghost = gst_element_get_static_pad(output, "sink");
        auto* proxy = GST_PAD(gst_proxy_pad_get_internal(GST_PROXY_PAD(ghost)));
        auto* last = gst_element_get_static_pad(sink, "sink");
        auto* source = gst_pad_new("rate-seek-race-source", GST_PAD_SRC);
        check(input && ghost && proxy && last && source && gst_pad_link(source, input) == GST_PAD_LINK_OK &&
              gst_pad_set_active(source, TRUE), "in-flight fixture pads");
        check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
              "in-flight fixture starts");
        check(gst_pad_push_event(source, gst_event_new_stream_start("rate-seek-race")), "initial stream");
        auto* caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
        check(gst_pad_push_event(source, gst_event_new_caps(caps)), "initial caps");
        gst_caps_unref(caps);
        GstSegment segment;
        gst_segment_init(&segment, GST_FORMAT_TIME);
        check(gst_pad_push_event(source, gst_event_new_segment(&segment)), "initial segment");
        Race race;
        auto* fixtureBus = gst_element_get_bus(pipeline);
        gst_bus_set_sync_handler(fixtureBus, +[](GstBus*, GstMessage* message, gpointer data) -> GstBusSyncReply {
            if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR)
                ++static_cast<Race*>(data)->busErrors;
            return GST_BUS_PASS;
        }, &race, nullptr);
        const auto firstSequence = gst_util_seqnum_next();
        const auto secondSequence = gst_util_seqnum_next();
        race.rateSequence = newerRate ? secondSequence : firstSequence;
        const auto seekSequence = newerRate ? firstSequence : secondSequence;
        const auto mask = static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
                                                       GST_PAD_PROBE_TYPE_EVENT_FLUSH);
        gst_pad_add_probe(proxy, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
            auto& state = *static_cast<Race*>(data);
            auto* event = GST_PAD_PROBE_INFO_EVENT(info);
            if (GST_EVENT_TYPE(event) != GST_EVENT_INSTANT_RATE_CHANGE ||
                gst_event_get_seqnum(event) != state.rateSequence) return GST_PAD_PROBE_OK;
            std::unique_lock<std::mutex> lock(state.mutex);
            state.held = true;
            state.changed.notify_all();
            check(state.changed.wait_for(lock, std::chrono::seconds(2), [&state] { return state.release; }),
                  "release in-flight rate gate");
            return GST_PAD_PROBE_OK;
        }, &race, nullptr);
        gst_pad_add_probe(last, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
            auto& state = *static_cast<Race*>(data);
            auto* event = GST_PAD_PROBE_INFO_EVENT(info);
            if (GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_CHANGE &&
                gst_event_get_seqnum(event) == state.rateSequence) ++state.delivered;
            return GST_PAD_PROBE_OK;
        }, &race, nullptr);
        std::thread rate([input, queue, &race] {
            auto* event = gst_event_new_instant_rate_change(0.5, GST_SEGMENT_FLAG_NONE);
            gst_event_set_seqnum(event, race.rateSequence);
            const auto handler = GST_PAD_EVENTFULLFUNC(input);
            check(handler != nullptr, "queue exposes its flow-returning event handler");
            const auto flow = handler(input, GST_OBJECT(queue), event);
            std::lock_guard<std::mutex> lock(race.mutex);
            race.flow = flow;
            race.returned = true;
            race.changed.notify_all();
        });
        {
            std::unique_lock<std::mutex> lock(race.mutex);
            check(race.changed.wait_for(lock, std::chrono::seconds(2), [&race] { return race.held; }),
                  "rate event enters the selected output boundary");
        }
        auto* start = gst_event_new_flush_start();
        gst_event_set_seqnum(start, seekSequence);
        check(gst_pad_push_event(source, start), "newer seek begins while rate is in flight");
        std::thread stopThread;
        if (finishFlushEarly) {
            stopThread = std::thread([source, seekSequence, &race] {
                auto* stop = gst_event_new_flush_stop(TRUE);
                gst_event_set_seqnum(stop, seekSequence);
                const bool accepted = gst_pad_push_event(source, stop);
                std::lock_guard<std::mutex> lock(race.mutex);
                race.stopAccepted = accepted;
                race.stopReturned = true;
                race.changed.notify_all();
            });
            std::unique_lock<std::mutex> lock(race.mutex);
            race.changed.wait_for(lock, std::chrono::milliseconds(200), [&race] { return race.stopReturned; });
        }
        {
            std::lock_guard<std::mutex> lock(race.mutex);
            race.release = true;
            race.changed.notify_all();
        }
        rate.join();
        if (stopThread.joinable()) stopThread.join();
        printf("inflight_rate_seek boundary=proxy newer=%d early_stop=%d flow=%s delivered=%u\n",
               newerRate, finishFlushEarly, gst_flow_get_name(race.flow), race.delivered);
        fflush(nullptr);
        if (finishFlushEarly) {
            check(race.stopAccepted, "concurrent seek completes its flush");
            if (!newerRate) check(race.delivered == 0, "old rate cannot reach output after the new flush");
            check(race.flow == GST_FLOW_FLUSHING || race.flow == GST_FLOW_OK,
                  "concurrent flush completion cannot produce a fatal flow error");
        } else {
            check(race.flow == GST_FLOW_FLUSHING && race.delivered == 0,
                  "seek interruption returns flushing instead of a fatal event flow error");
            auto* stop = gst_event_new_flush_stop(TRUE);
            gst_event_set_seqnum(stop, seekSequence);
            check(gst_pad_push_event(source, stop), "newer seek completes its flush");
        }
        segment.start = segment.position = GST_SECOND;
        check(gst_pad_push_event(source, gst_event_new_segment(&segment)), "new seek segment reaches output");
        auto* pcm = gst_buffer_new_allocate(nullptr, 48000 * sizeof(float), nullptr);
        gst_buffer_memset(pcm, 0, 0, gst_buffer_get_size(pcm));
        GST_BUFFER_PTS(pcm) = GST_SECOND;
        GST_BUFFER_DURATION(pcm) = GST_SECOND;
        check(gst_pad_push(source, pcm) == GST_FLOW_OK, "new segment PCM continues after race");
        auto* bus = gst_element_get_bus(pipeline);
        auto* error = gst_bus_timed_pop_filtered(bus, 200 * GST_MSECOND, GST_MESSAGE_ERROR);
        if (error) {
            GError* detail = nullptr;
            gchar* debug = nullptr;
            gst_message_parse_error(error, &detail, &debug);
            fprintf(stderr, "inflight_rate_seek_error newer=%d early_stop=%d message=%s detail=%s\n",
                    newerRate, finishFlushEarly, detail ? detail->message : "unknown", debug ? debug : "");
            g_clear_error(&detail);
            g_free(debug);
            gst_message_unref(error);
        }
        check(!error, "in-flight race has no pipeline error");
        gst_object_unref(bus);
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_bus_set_sync_handler(fixtureBus, nullptr, nullptr, nullptr);
        gst_object_unref(fixtureBus);
        check(race.busErrors.load() == 0, "in-flight race posts no pipeline error through shutdown");
        gst_pad_unlink(source, input);
        gst_pad_set_active(source, FALSE);
        for (auto* pad : {source, input, ghost, proxy, last}) gst_object_unref(pad);
        gst_object_unref(sink);
        gst_object_unref(pipeline);
    }
    // A real downstream failure with no concurrent seek must remain fatal.
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* queue = gst_element_factory_make("queue", "rejecting-event-queue");
    auto* reject = gst_pad_new("rejecting-event-sink", GST_PAD_SINK);
    check(pipeline && queue && reject, "unrelated event failure fixture");
    gst_pad_set_event_function(reject, +[](GstPad*, GstObject*, GstEvent* event) -> gboolean {
        const bool flush = GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START ||
                           GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP;
        gst_event_unref(event);
        return flush;
    });
    check(gst_pad_set_active(reject, TRUE), "activate rejecting sink");
    gst_bin_add(GST_BIN(pipeline), queue);
    auto* output = gst_element_get_static_pad(queue, "src");
    auto* input = gst_element_get_static_pad(queue, "sink");
    check(output && input && gst_pad_link(output, reject) == GST_PAD_LINK_OK,
          "link rejecting sink to queue");
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
          "start unrelated failure fixture");
    const auto handler = GST_PAD_EVENTFULLFUNC(input);
    check(handler != nullptr, "unrelated failure uses queue handler");
    const auto failure = handler(input, GST_OBJECT(queue),
        gst_event_new_instant_rate_change(0.5, GST_SEGMENT_FLAG_NONE));
    check(failure == GST_FLOW_ERROR, "downstream rejection without a flush remains an error");
    check(handler(input, GST_OBJECT(queue), gst_event_new_flush_start()) == GST_FLOW_OK,
          "downstream accepts a flush before shutdown");
    check(gst_element_set_state(pipeline, GST_STATE_NULL) != GST_STATE_CHANGE_FAILURE,
          "queue stops during an unfinished flush");
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
          "queue restarts after an unfinished flush");
    const auto restartedFailure = handler(input, GST_OBJECT(queue),
        gst_event_new_instant_rate_change(0.5, GST_SEGMENT_FLAG_NONE));
    printf("queue_restart_after_flush flow=%s\n", gst_flow_get_name(restartedFailure));
    check(restartedFailure == GST_FLOW_ERROR,
          "an old unfinished flush must not hide a new downstream error after restart");
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_pad_unlink(output, reject);
    gst_pad_set_active(reject, FALSE);
    for (auto* pad : {input, output, reject}) gst_object_unref(pad);
    gst_object_unref(pipeline);
    puts("PASS: queue reports a flushing interruption for a rate event already entering audio output");
}

void run_audio_cutover_control_test() {
    auto* pipeline = gst_pipeline_new(nullptr);
    auto* queue = gst_element_factory_make("queue", "cutover-queue");
    auto* sink = gst_element_factory_make("fakesink", nullptr);
    check(pipeline && queue && sink, "cutover/control fixture elements");
    gst_object_ref_sink(sink);
    bool sinkDestroyed = false;
    g_object_weak_ref(G_OBJECT(sink), +[](gpointer data, GObject*) {
        *static_cast<bool*>(data) = true;
    }, &sinkDestroyed);
    g_object_set(sink, "async", FALSE, "sync", FALSE, nullptr);
    auto* output = playback_create_audio_output(sink);
    check(output != nullptr, "cutover/control uses production audio output");
    gst_bin_add_many(GST_BIN(pipeline), queue, output, nullptr);
    check(gst_element_link(queue, output), "cutover/control queue link");
    auto* ghost = gst_element_get_static_pad(output, "sink");
    auto* first = gst_ghost_pad_get_target(GST_GHOST_PAD(ghost));
    auto* last = gst_element_get_static_pad(sink, "sink");
    auto* input = gst_element_get_static_pad(queue, "sink");
    auto* source = gst_pad_new("cutover-source", GST_PAD_SRC);
    check(ghost && first && last && input && source && gst_pad_link(source, input) == GST_PAD_LINK_OK,
        "cutover/control fixture pads");
    Gate gate;
    g_object_set_data(G_OBJECT(source), "cutover-gate", &gate);
    gst_pad_set_event_function(source, +[](GstPad* pad, GstObject* parent, GstEvent* event) -> gboolean {
        const auto type = GST_EVENT_TYPE(event);
        if (type != GST_EVENT_SEEK && type != GST_EVENT_INSTANT_RATE_SYNC_TIME)
            return gst_pad_event_default(pad, parent, event);
        auto& gate = *static_cast<Gate*>(g_object_get_data(G_OBJECT(pad), "cutover-gate"));
        std::lock_guard<std::mutex> lock(gate.mutex);
        if (type == GST_EVENT_SEEK) ++gate.seekDelivered;
        if (type == GST_EVENT_INSTANT_RATE_SYNC_TIME && gst_event_get_seqnum(event) == gate.syncSequence)
            ++gate.syncDelivered;
        gate.changed.notify_all();
        gst_event_unref(event);
        return TRUE;
    });
    gate.sequence = gst_util_seqnum_next();
    gate.syncSequence = gst_util_seqnum_next();
    const auto mask = static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH);
    gst_pad_add_probe(first, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto& gate = *static_cast<Gate*>(data);
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        gboolean local = FALSE;
        const auto* structure = gst_event_get_structure(event);
        if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START && structure &&
            gst_structure_get_boolean(structure, "playback-audio-cutover", &local) && local) {
            std::unique_lock<std::mutex> lock(gate.mutex);
            gate.flushHeld = true;
            gate.changed.notify_all();
            check(gate.changed.wait_for(lock, std::chrono::seconds(2), [&gate] { return gate.release; }),
                "release controlled local-flush window");
        }
        return GST_PAD_PROBE_OK;
    }, &gate, nullptr);
    gst_pad_add_probe(ghost, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto& gate = *static_cast<Gate*>(data);
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_CHANGE) {
            std::lock_guard<std::mutex> lock(gate.mutex);
            if (gst_event_get_seqnum(event) == gate.sequence) {
                gate.rateEntered = true;
                gate.changed.notify_all();
            }
        }
        return GST_PAD_PROBE_OK;
    }, &gate, nullptr);
    gst_pad_add_probe(last, mask, +[](GstPad*, GstPadProbeInfo* info, gpointer data) {
        auto& gate = *static_cast<Gate*>(data);
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        std::lock_guard<std::mutex> lock(gate.mutex);
        if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) gate.initialStream = true;
        if (GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_CHANGE && gst_event_get_seqnum(event) == gate.sequence)
            ++gate.delivered;
        gate.changed.notify_all();
        return GST_PAD_PROBE_OK;
    }, &gate, nullptr);
    gst_pad_set_active(source, TRUE);
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "cutover/control fixture starts");
    check(gst_pad_push_event(source, gst_event_new_stream_start("old-track")), "initial audio stream");
    auto* caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
    check(gst_pad_push_event(source, gst_event_new_caps(caps)), "initial audio caps");
    gst_caps_unref(caps);
    GstSegment segment;
    gst_segment_init(&segment, GST_FORMAT_TIME);
    check(gst_pad_push_event(source, gst_event_new_segment(&segment)), "initial audio segment");
    wait(gate, [&gate] { return gate.initialStream; }, "initial stream reaches output");
    check(gst_pad_push_event(source, gst_event_new_custom(GST_EVENT_CUSTOM_DOWNSTREAM_OOB,
        gst_structure_new_empty("playsink-custom-audio-flush"))), "mark audio cutover");
    check(gst_pad_push_event(source, gst_event_new_stream_start("new-track")), "enqueue new audio stream");
    wait(gate, [&gate] { return gate.flushHeld; }, "hold actual output-local flush");
    std::thread continuation([output, &gate] {
        {
            std::lock_guard<std::mutex> lock(gate.mutex);
            gate.seekEntered = true;
            gate.changed.notify_all();
        }
        const bool accepted = playback_send_audio_control(output, gst_event_new_seek(1.0, GST_FORMAT_TIME,
            GST_SEEK_FLAG_SEGMENT, GST_SEEK_TYPE_SET, GST_SECOND, GST_SEEK_TYPE_SET, 2 * GST_SECOND));
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.seekAccepted = accepted;
        gate.seekReturned = true;
        gate.changed.notify_all();
    });
    wait(gate, [&gate] { return gate.seekEntered; }, "loop continuation enters controlled reset window");
    std::thread synchronization([output, &gate] {
        {
            std::lock_guard<std::mutex> lock(gate.mutex);
            gate.syncEntered = true;
            gate.changed.notify_all();
        }
        auto* event = gst_event_new_instant_rate_sync_time(1.0, 0, 0);
        gst_event_set_seqnum(event, gate.syncSequence);
        const bool accepted = playback_send_audio_control(output, event);
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.syncAccepted = accepted;
        gate.syncReturned = true;
        gate.changed.notify_all();
    });
    wait(gate, [&gate] { return gate.syncEntered; }, "rate synchronization enters controlled reset window");
    std::thread control([input, &gate] {
        auto* event = gst_event_new_instant_rate_change(2.0, GST_SEGMENT_FLAG_NONE);
        gst_event_set_seqnum(event, gate.sequence);
        const bool accepted = gst_pad_send_event(input, event);
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.accepted = accepted;
        gate.rateReturned = true;
        gate.changed.notify_all();
    });
    wait(gate, [&gate] { return gate.rateEntered; }, "concurrent rate event reaches output boundary");
    {
        std::unique_lock<std::mutex> lock(gate.mutex);
        // Give the old implementation time to return FLUSHING. A correct gate
        // waits for the fixture's flush; success requires real downstream delivery,
        // not a timing threshold or merely a successful queue acknowledgement.
        gate.changed.wait_for(lock, std::chrono::milliseconds(100), [&gate] { return gate.rateReturned; });
        gate.release = true;
        gate.changed.notify_all();
    }
    wait(gate, [&gate] { return gate.rateReturned; }, "rate completes after local flush");
    control.join();
    wait(gate, [&gate] { return gate.seekReturned; }, "loop continuation completes after local flush");
    continuation.join();
    wait(gate, [&gate] { return gate.syncReturned; }, "rate synchronization completes after local flush");
    synchronization.join();
    {
        std::lock_guard<std::mutex> lock(gate.mutex);
        printf("cutover_control accepted=%d delivered=%u\n", gate.accepted, gate.delivered);
        check(gate.accepted && gate.delivered >= 1, "concurrent rate survives cutover and reaches sink");
        printf("cutover_continuation accepted=%d delivered=%u\n", gate.seekAccepted, gate.seekDelivered);
        check(gate.seekAccepted && gate.seekDelivered == 1,
            "concurrent loop continuation survives audio reset and reaches source exactly once");
        printf("cutover_rate_sync accepted=%d delivered=%u\n", gate.syncAccepted, gate.syncDelivered);
        check(gate.syncAccepted && gate.syncDelivered == 1,
            "concurrent rate synchronization survives audio reset and reaches source exactly once");
    }
    // A paused preroll owns the ghost's stream lock until PLAYING. The new
    // event gate must not wait for that lock, or rate would block its own resume.
    caps = gst_caps_from_string("audio/x-raw,format=F32LE,rate=48000,channels=1,layout=interleaved");
    check(gst_pad_push_event(source, gst_event_new_caps(caps)), "new audio stream caps");
    gst_caps_unref(caps);
    check(gst_pad_push_event(source, gst_event_new_segment(&segment)), "new audio stream segment");
    g_object_set(sink, "async", TRUE, nullptr);
    check(gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE,
        "prepare actual paused output preroll");
    // Supply enough PCM to pass SoundTouch's priming latency and actually reach
    // BaseSink; a 10ms input alone does not produce a paused output preroll.
    auto* buffer = gst_buffer_new_allocate(nullptr, 48000 * sizeof(float), nullptr);
    gst_buffer_memset(buffer, 0, 0, gst_buffer_get_size(buffer));
    GST_BUFFER_PTS(buffer) = 0;
    GST_BUFFER_DURATION(buffer) = GST_SECOND;
    check(gst_pad_push(source, buffer) == GST_FLOW_OK, "enqueue actual paused preroll PCM");
    check(gst_element_get_state(pipeline, nullptr, nullptr, GST_SECOND) == GST_STATE_CHANGE_SUCCESS,
        "output has an actual paused preroll");
    {
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.rateReturned = false;
        gate.accepted = false;
        gate.sequence = gst_util_seqnum_next();
        gate.delivered = 0; // Sticky events may legitimately be replayed by pads.
    }
    std::thread pausedRate([input, &gate] {
        auto* event = gst_event_new_instant_rate_change(1.0, GST_SEGMENT_FLAG_NONE);
        gst_event_set_seqnum(event, gate.sequence);
        const bool accepted = gst_pad_send_event(input, event);
        std::lock_guard<std::mutex> lock(gate.mutex);
        gate.accepted = accepted;
        gate.rateReturned = true;
        gate.changed.notify_all();
    });
    wait(gate, [&gate] { return gate.rateReturned; }, "paused rate completes before resume");
    pausedRate.join();
    {
        std::lock_guard<std::mutex> lock(gate.mutex);
        check(gate.accepted && gate.delivered >= 1, "paused rate reaches sink without resuming");
    }
    check(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE,
        "resume after paused rate");
    auto* bus = gst_element_get_bus(pipeline);
    auto* error = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR);
    check(error == nullptr, "cutover/control has no queue flow error");
    gst_object_unref(bus);
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_pad_unlink(source, input);
    gst_pad_set_active(source, FALSE);
    for (auto* pad : {source, input, ghost, first, last}) gst_object_unref(pad);
    gst_object_unref(sink);
    gst_object_unref(pipeline);
    check(sinkDestroyed, "audio sink finalizes after caller and output bin release their references");
    puts("PASS: immediate rate and output-local audio cutover are ordered without losing control events");
}
