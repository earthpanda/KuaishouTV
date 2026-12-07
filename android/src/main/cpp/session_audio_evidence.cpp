#include "session_audio_evidence.h"

#include <new>

bool SessionAudioEvidence::attach(GstElement* sink) {
    clear();
    if (!sink) return false;
    GstPad* pad = gst_element_get_static_pad(sink, "sink");
    if (!pad) return false;
    const bool attached = attachPad(pad);
    gst_object_unref(pad);
    return attached;
}

bool SessionAudioEvidence::attachPad(GstPad* pad) {
    clear();
    if (!pad) return false;
    try { state_ = std::make_shared<State>(); }
    catch (...) { return false; }
    auto* context = new (std::nothrow) std::shared_ptr<State>(state_);
    if (!context) { state_.reset(); return false; }
    pad_ = GST_PAD(gst_object_ref(pad));
    probe_ = gst_pad_add_probe(pad_, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH), observe, context, release);
    if (!probe_) {
        delete context;
        gst_object_unref(pad_);
        pad_ = nullptr;
        state_.reset();
        return false;
    }
    return true;
}

GstPadProbeReturn SessionAudioEvidence::observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto& state = **static_cast<std::shared_ptr<State>*>(data);
    if (GST_PAD_PROBE_INFO_TYPE(info) & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (event && GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            state.buffer.store(GST_SEQNUM_INVALID, std::memory_order_release);
            state.segment.store(gst_event_get_seqnum(event), std::memory_order_release);
        } else if (event && GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START) {
            state.segment.store(GST_SEQNUM_INVALID, std::memory_order_release);
            state.buffer.store(GST_SEQNUM_INVALID, std::memory_order_release);
        }
    } else if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        const auto segment = state.segment.load(std::memory_order_acquire);
        if (buffer && GST_BUFFER_PTS_IS_VALID(buffer) &&
            !GST_BUFFER_FLAG_IS_SET(buffer, GST_BUFFER_FLAG_DECODE_ONLY) && segment != GST_SEQNUM_INVALID)
            state.buffer.store(segment, std::memory_order_release);
    }
    return GST_PAD_PROBE_OK;
}

bool SessionAudioEvidence::observed(guint32 sequence) const {
    if (!state_ || sequence == GST_SEQNUM_INVALID) return false;
    return state_->segment.load(std::memory_order_acquire) == sequence &&
        state_->buffer.load(std::memory_order_acquire) == sequence &&
        state_->segment.load(std::memory_order_acquire) == sequence;
}

bool SessionAudioEvidence::observedCurrent() const {
    if (!state_) return false;
    return observed(state_->segment.load(std::memory_order_acquire));
}

void SessionAudioEvidence::clear() {
    if (pad_ && probe_) gst_pad_remove_probe(pad_, probe_);
    if (pad_) gst_object_unref(pad_);
    pad_ = nullptr;
    probe_ = 0;
    state_.reset();
}

void SessionAudioEvidence::release(gpointer data) {
    delete static_cast<std::shared_ptr<State>*>(data);
}
