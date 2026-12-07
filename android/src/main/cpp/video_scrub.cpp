#include "video_scrub.h"
#include "frame_step.h"

GstPadProbeReturn PlaybackVideoScrub::observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto* self = static_cast<PlaybackVideoScrub*>(data);
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        auto* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT)
            self->segmentSequence.store(gst_event_get_seqnum(event), std::memory_order_release);
    } else if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        const auto segment = self->segmentSequence.load(std::memory_order_acquire);
        const auto accepted = self->acceptedSequence.load(std::memory_order_acquire);
        if (self->suppressBuffers.load(std::memory_order_acquire) ||
            (accepted != GST_SEQNUM_INVALID && segment != accepted)) return GST_PAD_PROBE_DROP;
        self->bufferSequence.store(segment, std::memory_order_release);
    }
    return GST_PAD_PROBE_OK;
}

void PlaybackVideoScrub::detach() {
    if (pad && probeId) gst_pad_remove_probe(pad, probeId);
    if (pad) gst_object_unref(pad);
    pad = nullptr;
    probeId = 0;
}

void PlaybackVideoScrub::clear() {
    detach();
    id = revision = 0;
    status = IDLE;
    targetMs = -1;
    framePosition = GST_CLOCK_TIME_NONE;
    durationMs = lastDispatchUs = 0;
    pending = finishing = cancelled = inFlight = inFlightFinal = false;
    sequence = GST_SEQNUM_INVALID;
    segmentSequence.store(GST_SEQNUM_INVALID);
    bufferSequence.store(GST_SEQNUM_INVALID);
    acceptedSequence.store(GST_SEQNUM_INVALID);
    suppressBuffers.store(false);
}

bool PlaybackVideoScrub::begin(GstElement* pipeline, GstElement* video, gint64 operation, gint64 duration, gint64 initialMs) {
    return beginInternal(pipeline, video, operation, duration, initialMs, false);
}

bool PlaybackVideoScrub::beginInternal(GstElement* pipeline, GstElement* video, gint64 operation,
                                        gint64 duration, gint64 initialMs, bool graphRecovering) {
    if ((!pipeline && !graphRecovering) || !video || operation <= 0 || duration <= 0 ||
        duration > G_MAXINT64 / GST_MSECOND) return false;
    const bool replacing = active();
    if (replacing && operation <= id) return false;
    if (!replacing) {
        clear();
        pad = gst_element_get_static_pad(video, "sink");
        if (!pad) return false;
        probeId = gst_pad_add_probe(pad, static_cast<GstPadProbeType>(
            GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_BUFFER), observe, this, nullptr);
        if (!probeId) { clear(); return false; }
    }
    suppressBuffers.store(true, std::memory_order_release);
    if (!graphRecovering && gst_element_set_state(pipeline, GST_STATE_PAUSED) == GST_STATE_CHANGE_FAILURE) { clear(); return false; }
    id = operation;
    revision = 0;
    durationMs = duration;
    status = DRAGGING;
    pending = finishing = cancelled = inFlightFinal = false;
    targetMs = -1;
    if (initialMs < 0) {
        gint64 current = GST_CLOCK_TIME_IS_VALID(framePosition) ? static_cast<gint64>(framePosition) : 0;
        if (!graphRecovering) gst_element_query_position(pipeline, GST_FORMAT_TIME, &current);
        initialMs = MAX(gint64{0}, current / GST_MSECOND);
    }
    const bool requested = request(operation, initialMs, false);
    return requested;
}

bool PlaybackVideoScrub::prepareForGraphRecovery() {
    if (!active() || !pad || !probeId) return false;
    inFlight = inFlightFinal = false;
    pending = !cancelled && targetMs >= 0;
    lastDispatchUs = 0;
    sequence = GST_SEQNUM_INVALID;
    segmentSequence.store(GST_SEQNUM_INVALID, std::memory_order_release);
    bufferSequence.store(GST_SEQNUM_INVALID, std::memory_order_release);
    acceptedSequence.store(GST_SEQNUM_INVALID, std::memory_order_release);
    suppressBuffers.store(false, std::memory_order_release);
    framePosition = GST_CLOCK_TIME_NONE;
    return true;
}

bool PlaybackVideoScrub::beginDuringGraphRecovery(GstElement* video, gint64 operation, gint64 duration,
                                                  gint64 initialMs, bool oldGraphStopped) {
    if (!beginInternal(nullptr, video, operation, duration, initialMs, true)) return false;
    return !oldGraphStopped || prepareForGraphRecovery();
}
bool PlaybackVideoScrub::request(gint64 operation, gint64 positionMs, bool final, gint64 requestedRevision) {
    if (operation != id || status != DRAGGING || requestedRevision < revision ||
        positionMs < 0 || positionMs > G_MAXINT64 / GST_MSECOND)
        return false;
    const auto target = MIN(positionMs, durationMs - 1);
    const bool changed = target != targetMs || requestedRevision != revision;
    if (!changed && !final) return true;
    targetMs = target;
    revision = requestedRevision;
    pending = true;
    suppressBuffers.store(true, std::memory_order_release);
    if (final) {
        finishing = true;
        status = SETTLING;
    }
    return true;
}

bool PlaybackVideoScrub::cancel(gint64 operation) {
    // A main-thread cancel can cross the completion callback in transit. The same operation
    // still owns cancellation until the next begin/clear, even after native preroll finished.
    const bool settling = active();
    if (operation != id || (!settling && status != COMPLETE)) return false;
    pending = finishing = false;
    cancelled = true;
    status = settling ? SETTLING : IDLE;
    suppressBuffers.store(false, std::memory_order_release);
    return true;
}

PlaybackVideoScrub::Progress PlaybackVideoScrub::poll(GstElement* pipeline, GstElement* video,
    PlaybackSegmentLoop* loop, double rate) {
    if (!active() || !pipeline || !video) return Progress::FAILED;
    const auto now = g_get_monotonic_time();
    GstState state = GST_STATE_NULL;
    GstState pendingState = GST_STATE_VOID_PENDING;
    const auto change = gst_element_get_state(pipeline, &state, &pendingState, 0);
    const bool ready = change == GST_STATE_CHANGE_SUCCESS && state == GST_STATE_PAUSED;
    // PLAYING -> PAUSED may also need a preroll. Since obsolete buffers are
    // suppressed, do not wait for that preroll before sending the new seek.
    const bool pausing = change == GST_STATE_CHANGE_ASYNC && state >= GST_STATE_PAUSED &&
        pendingState == GST_STATE_PAUSED;
    bool updated = false;
    if (pending && (ready || pausing || inFlight) &&
        (finishing || now - lastDispatchUs >= 100 * 1000)) {
        // A new FLUSH seek cancels the previous source/decoder work; the sink probe
        // discards buffers that do not belong to the latest seek sequence.
        bufferSequence.store(GST_SEQNUM_INVALID, std::memory_order_release);
        segmentSequence.store(GST_SEQNUM_INVALID, std::memory_order_release);
        const auto next = gst_util_seqnum_next();
        acceptedSequence.store(next, std::memory_order_release);
        suppressBuffers.store(false, std::memory_order_release);
        bool accepted = false;
        if (loop && loop->active() && loop->wholeVideo) {
            accepted = loop->configure(pipeline, 0, loop->endMs, rate, true, targetMs, finishing, next);
        } else {
            const auto flags = static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH |
                (finishing ? GST_SEEK_FLAG_ACCURATE : (GST_SEEK_FLAG_KEY_UNIT | GST_SEEK_FLAG_SNAP_NEAREST)));
            auto* event = gst_event_new_seek(rate, GST_FORMAT_TIME, flags,
                GST_SEEK_TYPE_SET, targetMs * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
            gst_event_set_seqnum(event, next);
            accepted = gst_element_send_event(pipeline, event);
        }
        if (!accepted) {
            suppressBuffers.store(true, std::memory_order_release);
            return Progress::FAILED;
        }
        sequence = next;
        pending = false;
        inFlight = true;
        inFlightFinal = finishing;
        lastDispatchUs = g_get_monotonic_time();
        return Progress::WAITING;
    }
    if (inFlight) {
        if (!ready || bufferSequence.load(std::memory_order_acquire) != sequence)
            return Progress::WAITING;
        const auto actual = PlaybackFrameStep::displayedPosition(video);
        if (!GST_CLOCK_TIME_IS_VALID(actual)) return Progress::WAITING;
        framePosition = actual;
        inFlight = false;
        updated = true;
        if (inFlightFinal && !cancelled) {
            status = COMPLETE;
            detach();
            return Progress::FINISHED;
        }
    }
    if (cancelled && ready) {
        status = IDLE;
        detach();
        return Progress::FINISHED;
    }
    return updated ? Progress::UPDATED : Progress::WAITING;
}
