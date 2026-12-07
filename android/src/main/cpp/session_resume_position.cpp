#include "session_resume_position.h"

#include <array>
#include <atomic>
#include <new>
#include <utility>

struct SessionResumePosition::ProbeData {
    ProbeData(guint32 sequence, bool isInitial) : expected(sequence), initial(isInitial) {
        gst_segment_init(&segment, GST_FORMAT_UNDEFINED);
        for (auto& position : observed) position.store(-1, std::memory_order_relaxed);
    }
    std::atomic<guint32> expected;
    const bool initial;
    std::atomic<bool> initialInvalidated{false};
    GstSegment segment{}; // Accessed only by the pad's streaming callback.
    std::atomic<guint32> segmentSequence{GST_SEQNUM_INVALID};
    std::atomic<gint64> frameNs{-1};
    std::array<std::atomic<gint64>, 16> observed;
    size_t next = 0; // serialized video pad callback only
};

bool SessionResumePosition::arm(GstElement* video, gint64 targetMs, guint32 sequence) {
    if (!video || targetMs < 0 || sequence == GST_SEQNUM_INVALID) { clear(); return false; }
    return install(video, targetMs, sequence, false);
}

bool SessionResumePosition::armInitial(GstElement* video) {
    if (!video) { clear(); return false; }
    return install(video, 0, GST_SEQNUM_INVALID, true);
}

bool SessionResumePosition::install(GstElement* video, gint64 targetMs, guint32 sequence, bool initial) {
    clear();
    pad_ = gst_element_get_static_pad(video, "sink");
    if (!pad_) return false;
    data_ = new (std::nothrow) ProbeData(sequence, initial);
    if (!data_) { clear(); return false; }
    targetMs_ = targetMs;
    probe_ = gst_pad_add_probe(pad_, static_cast<GstPadProbeType>(
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH |
        GST_PAD_PROBE_TYPE_BUFFER), observe, data_, destroy);
    if (!probe_) { delete data_; data_ = nullptr; clear(); return false; }
    return true;
}

void SessionResumePosition::swap(SessionResumePosition& other) noexcept {
    using std::swap;
    swap(pad_, other.pad_);
    swap(probe_, other.probe_);
    swap(data_, other.data_);
    swap(targetMs_, other.targetMs_);
}

GstPadProbeReturn SessionResumePosition::observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto* self = static_cast<ProbeData*>(data);
    if (GST_PAD_PROBE_INFO_TYPE(info) & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (!event) return GST_PAD_PROBE_OK;
        const auto type = GST_EVENT_TYPE(event);
        if (self->initial && (type == GST_EVENT_FLUSH_START ||
            (type == GST_EVENT_STREAM_START && self->expected.load(std::memory_order_acquire) != GST_SEQNUM_INVALID)))
            self->initialInvalidated.store(true, std::memory_order_release);
        if (type == GST_EVENT_SEGMENT) {
            const GstSegment* segment = nullptr;
            gst_event_parse_segment(event, &segment);
            if (segment) self->segment = *segment;
            const auto sequence = gst_event_get_seqnum(event);
            if (self->initial && !self->initialInvalidated.load(std::memory_order_acquire)) {
                auto expected = self->expected.load(std::memory_order_acquire);
                if (expected == GST_SEQNUM_INVALID && segment && segment->format == GST_FORMAT_TIME &&
                    segment->start == 0 && segment->time == 0)
                    self->expected.store(sequence, std::memory_order_release);
                else if (expected != sequence)
                    self->initialInvalidated.store(true, std::memory_order_release);
            }
            self->segmentSequence.store(sequence, std::memory_order_release);
        }
    } else if ((GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) &&
               !self->initialInvalidated.load(std::memory_order_acquire) &&
               self->segmentSequence.load(std::memory_order_acquire) == self->expected.load(std::memory_order_acquire) &&
               self->segment.format == GST_FORMAT_TIME) {
        GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        if (buffer && GST_BUFFER_PTS_IS_VALID(buffer)) {
            const auto time = gst_segment_to_stream_time(&self->segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer));
            if (GST_CLOCK_TIME_IS_VALID(time) && time <= G_MAXINT64) {
                self->observed[self->next++ % self->observed.size()].store(static_cast<gint64>(time), std::memory_order_release);
                self->frameNs.store(static_cast<gint64>(time), std::memory_order_release);
            }
        }
    }
    return GST_PAD_PROBE_OK;
}

bool SessionResumePosition::observedFrame(gint64 positionNs) const {
    if (!data_ || positionNs < 0 || data_->initialInvalidated.load(std::memory_order_acquire)) return false;
    const auto expected = data_->expected.load(std::memory_order_acquire);
    if (expected == GST_SEQNUM_INVALID || data_->segmentSequence.load(std::memory_order_acquire) != expected)
        return false;
    for (const auto& frame : data_->observed) {
        if (frame.load(std::memory_order_acquire) == positionNs)
            return !data_->initialInvalidated.load(std::memory_order_acquire) &&
                data_->segmentSequence.load(std::memory_order_acquire) == expected;
    }
    return false;
}

guint32 SessionResumePosition::sequence() const {
    if (!data_ || data_->initialInvalidated.load(std::memory_order_acquire)) return GST_SEQNUM_INVALID;
    const auto expected = data_->expected.load(std::memory_order_acquire);
    return expected != GST_SEQNUM_INVALID && data_->segmentSequence.load(std::memory_order_acquire) == expected
        ? expected : GST_SEQNUM_INVALID;
}

bool SessionResumePosition::snapshot(gint64& positionMs) const {
    if (!pad_ || !probe_ || !data_ || targetMs_ < 0) return false;
    const auto frame = data_->frameNs.load(std::memory_order_acquire);
    if (frame < 0) { positionMs = targetMs_; return true; }
    // A later segment belongs to another timeline operation; ask the owner to
    // use its current output rather than reusing this seek's old timestamp.
    if (data_->initialInvalidated.load(std::memory_order_acquire) ||
        data_->segmentSequence.load(std::memory_order_acquire) != data_->expected.load(std::memory_order_acquire)) return false;
    positionMs = frame / GST_MSECOND;
    return true;
}

void SessionResumePosition::clear() {
    if (pad_ && probe_) gst_pad_remove_probe(pad_, probe_);
    if (pad_) gst_object_unref(pad_);
    pad_ = nullptr;
    probe_ = 0;
    data_ = nullptr;
    targetMs_ = -1;
}

void SessionResumePosition::destroy(gpointer data) { delete static_cast<ProbeData*>(data); }
