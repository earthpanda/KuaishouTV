#include "audio_cutover.h"
#include <algorithm>
#include <atomic>
#include <mutex>

namespace {
constexpr const char* CUTOVER = "playback-audio-cutover";
constexpr const char* AUDIO_OUTPUT = "playback-audio-output";
struct Cutover {
    GstPad* firstSink; // Owned reference; no parent/output reference cycle.
    GstPad* input; // Borrowed: this ghost pad owns Cutover's lifetime.
    enum Stage { IDLE, WAIT_STREAM, WAIT_BUFFER };
    std::atomic<Stage> stage{IDLE};
    // Only event forwarding/local cutover; never held by a PCM/preroll push.
    std::recursive_mutex control;
    // Coalesce rate changes until the next serialized audio boundary. The
    // control thread must never flush a concurrent PCM/preroll push.
    std::atomic<bool> rateReset{false};
    guint32 rateSequence = GST_SEQNUM_INVALID; // control mutex
    std::atomic<guint32> resetSequence{GST_SEQNUM_INVALID}; // real seek, not local PCM reset
    // Real FLUSH_START must cancel without waiting for control/stream locks.
    // Only this short handoff is locked, never downstream event delivery.
    enum Flush { OPEN, LOCAL, CANCELLED, OWNER };
    std::mutex flushControl;
    Flush flush = OPEN;
    GstEvent* deferredStart = nullptr;
    bool streamStarted = false; // serialized streaming path only
    GstSegment segment;
    GstEvent* trailingGap = nullptr; // one bounded tail interval; stream thread only
    GstClockTime pcmEnd = GST_CLOCK_TIME_NONE; // current segment, before processors
    Cutover(GstPad* pad, GstPad* ghost) : firstSink(GST_PAD(gst_object_ref(pad))), input(ghost) {
        gst_segment_init(&segment, GST_FORMAT_UNDEFINED);
    }
    ~Cutover() { gst_clear_event(&deferredStart); gst_clear_event(&trailingGap); gst_object_unref(firstSink); }
};

GstEvent* audio_flush(bool start, bool rate) {
    auto* event = start ? gst_event_new_flush_start() : gst_event_new_flush_stop(FALSE);
    // Source-built BaseSink preserves state/latency for this serialized local
    // cutover. Ordinary seeks and lifecycle flushes retain their original semantics.
    gst_structure_set(gst_event_writable_structure(event),
        "playback-audio-cutover", G_TYPE_BOOLEAN, TRUE,
        "playback-audio-rate-reset", G_TYPE_BOOLEAN, rate, nullptr);
    return event;
}

bool reset_output(Cutover& state, bool repeatSegment) {
    // Caller is the output stream task and holds control. FALSE keeps the
    // shared clock and the BaseSink mapping established by the latest rate.
    {
        std::lock_guard<std::mutex> lock(state.flushControl);
        if (state.flush != Cutover::OPEN) return false; // the real seek already owns cancellation
        state.flush = Cutover::LOCAL;
    }
    auto* segment = repeatSegment ? gst_pad_get_sticky_event(state.firstSink, GST_EVENT_SEGMENT, 0) : nullptr;
    const bool start = !state.streamStarted || gst_pad_send_event(state.firstSink, audio_flush(true, repeatSegment));
    const bool stop = !state.streamStarted || gst_pad_send_event(state.firstSink, audio_flush(false, repeatSegment));
    bool cancelled;
    {
        std::lock_guard<std::mutex> lock(state.flushControl);
        cancelled = state.flush == Cutover::CANCELLED;
    }
    // Complete the local STOP even on cancellation: otherwise pads that are
    // already flushing reject the owner's START before it reaches BaseSink.
    // No new PCM is pushed in this interval (we own the ghost stream lock).
    if (cancelled) gst_clear_event(&segment);
    const bool restored = !segment || gst_pad_send_event(state.firstSink, segment);
    GstEvent* ownerStart;
    {
        std::lock_guard<std::mutex> lock(state.flushControl);
        cancelled = state.flush == Cutover::CANCELLED;
        ownerStart = state.deferredStart;
        state.deferredStart = nullptr;
        state.flush = cancelled ? Cutover::OWNER : Cutover::OPEN;
    }
    if (ownerStart) {
        // The control thread has already cancelled the ghost/source. Forward
        // its original event after our local STOP, before releasing the stream
        // boundary. Its serialized FLUSH_STOP cannot overtake this handoff.
        auto* parent = gst_object_get_parent(GST_OBJECT(state.input));
        gst_pad_event_default(state.input, parent, ownerStart);
        if (parent) gst_object_unref(parent);
    }
    if (cancelled) return false; // discard the old PCM/event; cancellation is not STREAM/FAILED
    if (start && stop && restored) return true;
    auto* element = gst_pad_get_parent_element(state.firstSink);
    GST_ELEMENT_ERROR(element, STREAM, FAILED, ("Audio output reset failed"),
        ("flush-start=%d flush-stop=%d segment=%d", start, stop, restored));
    gst_object_unref(element);
    return false;
}

bool reset_rate_at_boundary(Cutover& state) {
    if (!state.rateReset.load(std::memory_order_acquire)) return true;
    std::lock_guard<std::recursive_mutex> lock(state.control);
    if (!state.rateReset.exchange(false, std::memory_order_acq_rel)) return true;
    // A pending track change already discards old PCM and resets at its new
    // STREAM_START. Do not restore the old track's segment in that interval.
    if (state.stage.load(std::memory_order_acquire) == Cutover::WAIT_STREAM) return true;
    gst_clear_event(&state.trailingGap);
    return reset_output(state, true);
}

gboolean audio_event(GstPad* pad, GstObject* parent, GstEvent* event) {
    auto& state = *static_cast<Cutover*>(g_object_get_data(G_OBJECT(parent), CUTOVER));
    if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START) {
        {
            std::lock_guard<std::mutex> lock(state.flushControl);
            if (state.flush == Cutover::LOCAL || state.flush == Cutover::CANCELLED) {
                state.flush = Cutover::CANCELLED;
                gst_event_replace(&state.deferredStart, event);
                gst_event_unref(event);
                return TRUE;
            }
            state.flush = Cutover::OWNER;
        }
        return gst_pad_event_default(pad, parent, event);
    }
    if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
        const gboolean accepted = gst_pad_event_default(pad, parent, event);
        if (accepted) {
            std::lock_guard<std::mutex> lock(state.flushControl);
            state.flush = Cutover::OPEN;
        }
        return accepted;
    }
    if (GST_EVENT_TYPE(event) != GST_EVENT_INSTANT_RATE_CHANGE)
        return gst_pad_event_default(pad, parent, event);
    // This event is deliberately non-serialized in GStreamer. aqueue forwards
    // it on the demux/control thread while STREAM_START can be clearing our
    // processors on the output task. Gate the complete event forwarding and
    // local flush, not just a probe: otherwise it can reach a flushing
    // converter and turn aqueue's event failure into an upstream FLOW_ERROR.
    // Do not take the ghost's stream lock: paused PCM can own it until resume,
    // which must remain possible from the same control thread requesting rate.
    std::lock_guard<std::recursive_mutex> lock(state.control);
    const auto sequence = gst_event_get_seqnum(event);
    const auto resetSequence = state.resetSequence.load(std::memory_order_acquire);
    if (resetSequence != GST_SEQNUM_INVALID && gst_util_seqnum_compare(sequence, resetSequence) <= 0) {
        // A pad can replay its sticky override after a flushing seek. Consume it
        // before the processors and do not schedule another output-local reset.
        gst_event_unref(event);
        return TRUE;
    }
    const gboolean accepted = gst_pad_event_default(pad, parent, event);
    if (accepted && state.rateSequence != sequence) {
        state.rateSequence = sequence;
        state.rateReset.store(true, std::memory_order_release);
    }
    return accepted;
}

GstPadProbeReturn cutover(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto& state = *static_cast<Cutover*>(data);
    const auto type = GST_PAD_PROBE_INFO_TYPE(info);
    if (type & (GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_BUFFER_LIST)) {
        auto stage = state.stage.load(std::memory_order_acquire);
        if (stage == Cutover::WAIT_STREAM) return GST_PAD_PROBE_DROP; // old PCM, not silence
        if (stage == Cutover::WAIT_BUFFER) {
            // STREAM_START/CAPS/SEGMENT have traversed the entire output already.
            state.stage.compare_exchange_strong(stage, Cutover::IDLE);
        }
        if (!reset_rate_at_boundary(state)) return GST_PAD_PROBE_DROP;
        const auto observe = [&state](GstBuffer* buffer) {
            const auto pts = GST_BUFFER_PTS(buffer), duration = GST_BUFFER_DURATION(buffer);
            if (GST_CLOCK_TIME_IS_VALID(pts) && GST_CLOCK_TIME_IS_VALID(duration) &&
                duration < GST_CLOCK_TIME_NONE - pts)
                state.pcmEnd = GST_CLOCK_TIME_IS_VALID(state.pcmEnd) ? std::max(state.pcmEnd, pts + duration) : pts + duration;
        };
        if (type & GST_PAD_PROBE_TYPE_BUFFER) observe(GST_PAD_PROBE_INFO_BUFFER(info));
        else {
            auto* list = GST_PAD_PROBE_INFO_BUFFER_LIST(info);
            for (guint i = 0; i < gst_buffer_list_length(list); ++i) observe(gst_buffer_list_get(list, i));
        }
        return GST_PAD_PROBE_OK;
    }
    auto* event = GST_PAD_PROBE_INFO_EVENT(info);
    if (!event) return GST_PAD_PROBE_OK;
    if (GST_EVENT_TYPE(event) == GST_EVENT_CUSTOM_DOWNSTREAM_OOB) {
        const auto* structure = gst_event_get_structure(event);
        if (structure && gst_structure_has_name(structure, "playsink-custom-audio-flush")) {
            // OOB crosses aqueue immediately. Do not flush from this control-thread
            // callback: a concurrent push could otherwise propagate FLUSHING upstream.
            state.stage.store(Cutover::WAIT_STREAM, std::memory_order_release);
            return GST_PAD_PROBE_DROP;
        }
        if (structure && gst_structure_has_name(structure, "playsink-custom-audio-flush-finish"))
            return GST_PAD_PROBE_DROP; // active-pad notify is earlier than output commit
    } else if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
        gst_clear_event(&state.trailingGap);
        state.pcmEnd = GST_CLOCK_TIME_NONE;
        gst_segment_init(&state.segment, GST_FORMAT_UNDEFINED);
        if (state.stage.load(std::memory_order_acquire) == Cutover::WAIT_STREAM) {
            // Rate events must see either side of this complete local flush.
            // Ordinary lifecycle flushes bypass this gate so they can cancel IO.
            std::lock_guard<std::recursive_mutex> lock(state.control);
            // Same aqueue source task as every PCM push: no old render is in flight.
            // Bypass this ghost probe and clear converters, SoundTouch and ring/device.
            // FALSE retains the pipeline clock and BaseSink instant-rate anchors.
            if (!reset_output(state, false)) return GST_PAD_PROBE_DROP;
            state.rateReset.store(false, std::memory_order_release);
            auto expected = Cutover::WAIT_STREAM;
            state.stage.compare_exchange_strong(expected, Cutover::WAIT_BUFFER);
        }
        state.streamStarted = true;
    } else if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
        // A real seek/stop belongs to the owner. Local cutover flushes bypass this pad.
        gboolean resetTime = TRUE;
        gst_event_parse_flush_stop(event, &resetTime);
        if (resetTime) state.resetSequence.store(gst_event_get_seqnum(event), std::memory_order_release);
        gst_clear_event(&state.trailingGap);
        state.pcmEnd = GST_CLOCK_TIME_NONE;
        gst_segment_init(&state.segment, GST_FORMAT_UNDEFINED);
        state.stage.store(Cutover::IDLE, std::memory_order_release);
        state.rateReset.store(false, std::memory_order_release);
    }
    // Old serialized completion events must not wait for their future stop time
    // or drain discarded processor tails before the new stream can arrive.
    if (GST_EVENT_IS_SERIALIZED(event) && GST_EVENT_TYPE(event) != GST_EVENT_STREAM_START &&
        state.stage.load(std::memory_order_acquire) == Cutover::WAIT_STREAM)
        return GST_PAD_PROBE_DROP;

    const auto eventType = GST_EVENT_TYPE(event);
    // Completion/GAP can be the next boundary when a decoder has already
    // supplied its last buffer. Never wait for another buffer past EOF.
    if (GST_EVENT_IS_SERIALIZED(event) && eventType != GST_EVENT_STREAM_START &&
        eventType != GST_EVENT_FLUSH_STOP && !reset_rate_at_boundary(state))
        return GST_PAD_PROBE_DROP;
    if (eventType == GST_EVENT_GAP && state.segment.format == GST_FORMAT_TIME &&
        GST_CLOCK_TIME_IS_VALID(state.segment.stop)) {
        GstClockTime start, duration;
        gst_event_parse_gap(event, &start, &duration);
        if (GST_CLOCK_TIME_IS_VALID(start) && start < state.segment.stop &&
            (!GST_CLOCK_TIME_IS_VALID(duration) || duration >= state.segment.stop - start)) {
            // Async audio decoders can forward a tail GAP before their final PCM.
            // Forwarding it now makes the sink wait until B and strands that PCM.
            // Keep one tail interval until SEGMENT_DONE/EOS confirms decoder drain.
            if (!state.trailingGap) state.trailingGap = gst_event_ref(event);
            else {
                GstClockTime previous;
                gst_event_parse_gap(state.trailingGap, &previous, nullptr);
                if (start < previous) {
                    state.trailingGap = gst_event_make_writable(state.trailingGap);
                    gst_structure_set(gst_event_writable_structure(state.trailingGap),
                        "timestamp", G_TYPE_UINT64, start, "duration", G_TYPE_UINT64,
                        state.segment.stop - start, nullptr);
                }
            }
            return GST_PAD_PROBE_DROP;
        }
    }
    if (state.trailingGap && (eventType == GST_EVENT_SEGMENT_DONE ||
        eventType == GST_EVENT_EOS || eventType == GST_EVENT_SEGMENT)) {
        auto* gap = state.trailingGap;
        state.trailingGap = nullptr;
        GstClockTime start, duration;
        gst_event_parse_gap(gap, &start, &duration);
        if (GST_CLOCK_TIME_IS_VALID(state.pcmEnd) && state.pcmEnd > start) {
            // A decoder may subsequently provide PCM covering the alleged gap.
            // Replaying that obsolete GAP would wait until B and prevent the
            // next segment from priming even though audio already covers B.
            if (state.pcmEnd >= state.segment.stop) gst_clear_event(&gap);
            else {
                gap = gst_event_make_writable(gap);
                gst_structure_set(gst_event_writable_structure(gap), "timestamp", G_TYPE_UINT64,
                    state.pcmEnd, "duration", G_TYPE_UINT64, state.segment.stop - state.pcmEnd, nullptr);
            }
        }
        if (gap && !gst_pad_send_event(state.firstSink, gap)) {
            auto* element = gst_pad_get_parent_element(state.firstSink);
            GST_ELEMENT_ERROR(element, STREAM, FAILED, ("Audio tail GAP delivery failed"), (nullptr));
            gst_object_unref(element);
            return GST_PAD_PROBE_DROP;
        }
    }
    if (eventType == GST_EVENT_SEGMENT) {
        gst_event_copy_segment(event, &state.segment);
        state.pcmEnd = GST_CLOCK_TIME_NONE;
    }
    return GST_PAD_PROBE_OK;
}
}

GstElement* playback_create_audio_output_bin() {
    return gst_bin_new(AUDIO_OUTPUT);
}

gboolean playback_send_audio_control(GstElement* pipeline, GstEvent* event) {
    bool ordered = GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_SYNC_TIME;
    if (GST_EVENT_TYPE(event) == GST_EVENT_SEEK) {
        GstSeekFlags flags;
        gst_event_parse_seek(event, nullptr, nullptr, &flags, nullptr, nullptr, nullptr, nullptr);
        ordered = !(flags & GST_SEEK_FLAG_FLUSH);
    }
    // Acquire before gst_element_send_event takes any element STATE_LOCK.
    // Taking this lock inside a bin vfunc would invert it against a downstream
    // rate notification that synchronously requests pipeline rate coordination.
    // Real flushing seeks/lifecycle events bypass it to interrupt streaming/IO.
    GstElement* output = nullptr;
    if (ordered && g_object_get_data(G_OBJECT(pipeline), CUTOVER))
        output = GST_ELEMENT(gst_object_ref(pipeline));
    else if (ordered && GST_IS_BIN(pipeline))
        output = gst_bin_get_by_name(GST_BIN(pipeline), AUDIO_OUTPUT);
    auto* state = output ? static_cast<Cutover*>(g_object_get_data(G_OBJECT(output), CUTOVER)) : nullptr;
    gboolean accepted;
    if (state) {
        std::lock_guard<std::recursive_mutex> lock(state->control);
        accepted = gst_element_send_event(pipeline, event);
    } else accepted = gst_element_send_event(pipeline, event);
    if (output) gst_object_unref(output);
    return accepted;
}

void playback_configure_audio_queue(GstElement* element) {
    auto* factory = gst_element_get_factory(element);
    if (!factory || !g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "queue") ||
        !g_str_equal(GST_OBJECT_NAME(element), "aqueue")) return;
    // At 2x this stages 160ms of real playback: enough for the observed ~100ms
    // MediaCodec segment drain plus SoundTouch priming. An 80ms media queue
    // leaves only 40ms at 2x and starves the next segment. The output gate still
    // discards old PCM/events on selection instead of playing this reserve.
    g_object_set(element, "max-size-buffers", guint{16}, "max-size-time", guint64{320 * GST_MSECOND}, nullptr);
}

bool playback_configure_audio_selector(GstElement* playbin) {
    auto* selector = gst_element_factory_make("input-selector", nullptr);
    if (!selector) return false;
    gst_object_ref_sink(selector);
    // The source-built opt-in mode preserves demux prefetch while retaining
    // inactive PCM at audible time. Pure clock waiting starves A-B prefetch.
    gst_util_set_object_arg(G_OBJECT(selector), "sync-mode", "active-segment-clock-cache");
    g_object_set(selector, "sync-streams", TRUE, "cache-buffers", TRUE, nullptr);
    int mode = -1;
    g_object_get(selector, "sync-mode", &mode, nullptr);
    if (mode != 2) { gst_object_unref(selector); return false; } // locked 1.28.8 opt-in enum
    g_object_set(playbin, "audio-stream-combiner", selector, nullptr);
    gst_object_unref(selector);
    return true;
}

void playback_install_audio_cutover(GstElement* output, GstPad* firstSink) {
    auto* pad = gst_element_get_static_pad(output, "sink");
    auto* state = new Cutover(firstSink, pad);
    g_object_set_data(G_OBJECT(output), CUTOVER, state); // lifetime is owned by ghost pad
    gst_pad_set_event_function(pad, audio_event);
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH | GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_BUFFER_LIST),
        cutover, state, +[](gpointer data) { delete static_cast<Cutover*>(data); });
    gst_object_unref(pad);
}

bool playback_audio_cutover_pending(GstElement* playbin) {
    GstElement* output = nullptr;
    g_object_get(playbin, "audio-sink", &output, nullptr);
    if (!output) return false;
    auto* state = static_cast<Cutover*>(g_object_get_data(G_OBJECT(output), CUTOVER));
    const bool pending = state && state->stage.load(std::memory_order_acquire) != Cutover::IDLE;
    gst_object_unref(output);
    return pending;
}

void playback_cancel_audio_cutover(GstElement* playbin) {
    GstElement* output = nullptr;
    g_object_get(playbin, "audio-sink", &output, nullptr);
    if (!output) return;
    auto* state = static_cast<Cutover*>(g_object_get_data(G_OBJECT(output), CUTOVER));
    if (state) state->stage.store(Cutover::IDLE, std::memory_order_release);
    gst_object_unref(output);
}
