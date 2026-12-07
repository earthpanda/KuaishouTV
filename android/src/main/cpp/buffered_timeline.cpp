#include "buffered_timeline.h"
#include <algorithm>
#include <exception>
#include <mutex>
#include <vector>

namespace {
struct Interval { GstClockTime start, end; };
constexpr size_t MAX_INTERVALS = 64;
constexpr GstClockTime TIMESTAMP_ROUNDING = 1000; // One microsecond; not a bitrate estimate.

struct Stream {
    std::mutex mutex;
    GWeakRef pad;
    GstSegment segment;
    guint32 sequence = GST_SEQNUM_INVALID;
    bool media = false, typeKnown = false, valid = false, transitioned = false;
    std::vector<Interval> intervals;
    explicit Stream(GstPad* source) {
        intervals.reserve(MAX_INTERVALS + 1);
        g_weak_ref_init(&pad, G_OBJECT(source));
        gst_segment_init(&segment, GST_FORMAT_UNDEFINED);
    }
    ~Stream() { g_weak_ref_clear(&pad); }

    void add(GstBuffer* buffer) {
        if (!valid || !media) return;
        if (GST_BUFFER_FLAG_IS_SET(buffer, GST_BUFFER_FLAG_DISCONT)) intervals.clear();
        const auto pts = GST_BUFFER_PTS(buffer), duration = GST_BUFFER_DURATION(buffer);
        if (!GST_CLOCK_TIME_IS_VALID(pts) || !GST_CLOCK_TIME_IS_VALID(duration) || duration == 0 ||
            pts > GST_CLOCK_TIME_NONE - duration) {
            valid = false;
            intervals.clear();
            return;
        }
        guint64 clippedStart, clippedEnd;
        if (!gst_segment_clip(&segment, GST_FORMAT_TIME, pts, pts + duration, &clippedStart, &clippedEnd)) return;
        const auto start = gst_segment_to_stream_time(&segment, GST_FORMAT_TIME, clippedStart);
        const auto end = gst_segment_to_stream_time(&segment, GST_FORMAT_TIME, clippedEnd);
        if (!GST_CLOCK_TIME_IS_VALID(start) || !GST_CLOCK_TIME_IS_VALID(end) || start >= end) return;
        Interval added{start, end};
        auto it = intervals.begin();
        while (it != intervals.end() && it->end < added.start && added.start - it->end > TIMESTAMP_ROUNDING) ++it;
        while (it != intervals.end() && (it->start <= added.end || it->start - added.end <= TIMESTAMP_ROUNDING)) {
            added.start = std::min(added.start, it->start);
            added.end = std::max(added.end, it->end);
            it = intervals.erase(it);
        }
        intervals.insert(it, added);
        // A fragmented/broken timestamp stream is not represented as a made-up range.
        if (intervals.size() > MAX_INTERVALS) { valid = false; intervals.clear(); }
    }
};

GstPadProbeReturn observe(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto& stream = **static_cast<std::shared_ptr<Stream>*>(data);
    std::lock_guard<std::mutex> lock(stream.mutex);
    const auto type = GST_PAD_PROBE_INFO_TYPE(info);
    if (type & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        switch (GST_EVENT_TYPE(event)) {
            case GST_EVENT_FLUSH_START:
                stream.valid = false; stream.transitioned = true; stream.intervals.clear(); break;
            case GST_EVENT_CAPS: {
                GstCaps* caps = nullptr;
                gst_event_parse_caps(event, &caps);
                const GstStructure* structure = caps && gst_caps_get_size(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
                const char* name = structure ? gst_structure_get_name(structure) : "";
                stream.typeKnown = structure != nullptr;
                stream.media = g_str_has_prefix(name, "video/") || g_str_has_prefix(name, "audio/");
                break;
            }
            case GST_EVENT_SEGMENT: {
                const GstSegment* segment = nullptr;
                gst_event_parse_segment(event, &segment);
                stream.intervals.clear();
                stream.valid = segment && segment->format == GST_FORMAT_TIME && segment->rate > 0;
                const auto next = gst_event_get_seqnum(event);
                if (stream.sequence != GST_SEQNUM_INVALID && stream.sequence != next) stream.transitioned = true;
                stream.sequence = next;
                if (stream.valid) stream.segment = *segment;
                break;
            }
            default: break;
        }
    } else try {
        if (type & GST_PAD_PROBE_TYPE_BUFFER) {
            stream.add(GST_PAD_PROBE_INFO_BUFFER(info));
        } else if (type & GST_PAD_PROBE_TYPE_BUFFER_LIST) {
            GstBufferList* buffers = GST_PAD_PROBE_INFO_BUFFER_LIST(info);
            for (guint i = 0; i < gst_buffer_list_length(buffers); ++i) stream.add(gst_buffer_list_get(buffers, i));
        }
    } catch (const std::exception&) {
        stream.valid = false;
        stream.intervals.clear();
    }
    return GST_PAD_PROBE_OK;
}
}

struct PlaybackBufferedTimeline::Shared {
    std::mutex mutex;
    std::vector<std::shared_ptr<Stream>> streams;
    bool complete = true;
    guint64 version = 0;
    void add(GstPad* pad) {
        if (GST_PAD_DIRECTION(pad) != GST_PAD_SRC) return;
        std::lock_guard<std::mutex> lock(mutex);
        for (auto it = streams.begin(); it != streams.end();) {
            auto* previous = static_cast<GstPad*>(g_weak_ref_get(&(*it)->pad));
            if (!previous) { it = streams.erase(it); ++version; continue; }
            const bool same = previous == pad;
            gst_object_unref(previous);
            if (same) return;
            ++it;
        }
        if (streams.size() >= 32) { complete = false; return; }
        auto stream = std::make_shared<Stream>(pad);
        auto* ref = new std::shared_ptr<Stream>(stream);
        const auto mask = static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_BUFFER_LIST |
            GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH);
        if (!gst_pad_add_probe(pad, mask, observe, ref,
                [](gpointer p) { delete static_cast<std::shared_ptr<Stream>*>(p); })) {
            delete ref;
            complete = false;
            return;
        }
        streams.push_back(std::move(stream));
        ++version;
    }
};

PlaybackBufferedTimeline::PlaybackBufferedTimeline() : shared(std::make_shared<Shared>()) {}
PlaybackBufferedTimeline::~PlaybackBufferedTimeline() = default;

void PlaybackBufferedTimeline::attach(GstElement* demuxer) {
    auto* ref = new std::shared_ptr<Shared>(shared);
    g_signal_connect_data(demuxer, "pad-added", G_CALLBACK(+[](GstElement*, GstPad* pad, gpointer data) {
        try { (*static_cast<std::shared_ptr<Shared>*>(data))->add(pad); }
        catch (const std::exception&) {
            auto& state = **static_cast<std::shared_ptr<Shared>*>(data);
            std::lock_guard<std::mutex> lock(state.mutex);
            state.complete = false; // Unknown coverage must not stop playback.
        }
    }), ref, +[](gpointer data, GClosure*) { delete static_cast<std::shared_ptr<Shared>*>(data); }, GConnectFlags(0));
    auto* removedRef = new std::shared_ptr<Shared>(shared);
    g_signal_connect_data(demuxer, "pad-removed", G_CALLBACK(+[](GstElement*, GstPad*, gpointer data) {
        auto& state = **static_cast<std::shared_ptr<Shared>*>(data);
        std::lock_guard<std::mutex> lock(state.mutex);
        // A dynamic track change may replace a stream. Stay unknown for this source
        // until a later load rather than silently omit the changed audio/video track.
        state.complete = false;
        ++state.version;
    }), removedRef, +[](gpointer data, GClosure*) { delete static_cast<std::shared_ptr<Shared>*>(data); }, GConnectFlags(0));
    GstIterator* iterator = gst_element_iterate_src_pads(demuxer);
    GValue item = G_VALUE_INIT;
    while (gst_iterator_next(iterator, &item) == GST_ITERATOR_OK) {
        shared->add(GST_PAD(g_value_get_object(&item)));
        g_value_reset(&item);
    }
    if (G_IS_VALUE(&item)) g_value_unset(&item);
    gst_iterator_free(iterator);
}

bool PlaybackBufferedTimeline::range(gint64 positionNs, Range& result) const try {
    if (positionNs < 0) return false;
    std::vector<std::shared_ptr<Stream>> streams;
    guint64 version = 0;
    {
        std::lock_guard<std::mutex> lock(shared->mutex);
        if (!shared->complete) return false;
        streams = shared->streams;
        version = shared->version;
    }
    guint count = 0;
    guint32 seq = GST_SEQNUM_INVALID;
    bool differentSequences = false, transitioned = false;
    GstClockTime begin = static_cast<GstClockTime>(positionNs), end = GST_CLOCK_TIME_NONE;
    for (const auto& stream : streams) {
        auto* pad = static_cast<GstPad*>(g_weak_ref_get(&stream->pad));
        if (!pad) continue;
        const bool linked = gst_pad_is_linked(pad);
        gst_object_unref(pad);
        if (!linked) continue;
        std::lock_guard<std::mutex> streamLock(stream->mutex);
        if (!stream->typeKnown) return false;
        if (!stream->media) continue;
        if (!stream->valid || stream->sequence == GST_SEQNUM_INVALID) return false;
        if (seq != GST_SEQNUM_INVALID && seq != stream->sequence) differentSequences = true;
        else if (seq == GST_SEQNUM_INVALID) seq = stream->sequence;
        transitioned |= stream->transitioned;
        const auto it = std::find_if(stream->intervals.begin(), stream->intervals.end(),
            [positionNs](const Interval& interval) { return interval.end > static_cast<GstClockTime>(positionNs); });
        if (it == stream->intervals.end()) return false;
        begin = std::max(begin, it->start);
        end = std::min(end, it->end);
        ++count;
    }
    if (!count || (differentSequences && transitioned) || end == GST_CLOCK_TIME_NONE || begin >= end || end > G_MAXINT64)
        return false;
    { std::lock_guard<std::mutex> lock(shared->mutex); if (!shared->complete || shared->version != version) return false; }
    result = {static_cast<gint64>(begin), static_cast<gint64>(end), differentSequences ? GST_SEQNUM_INVALID : seq};
    return true;
} catch (const std::exception&) { return false; }

std::string PlaybackBufferedTimeline::debug() const try {
    std::vector<std::shared_ptr<Stream>> streams;
    { std::lock_guard<std::mutex> lock(shared->mutex); streams = shared->streams; }
    std::string text;
    for (const auto& stream : streams) {
        auto* pad = static_cast<GstPad*>(g_weak_ref_get(&stream->pad));
        if (!pad) continue;
        const bool linked = gst_pad_is_linked(pad);
        gst_object_unref(pad);
        std::lock_guard<std::mutex> lock(stream->mutex);
        gchar* entry = g_strdup_printf(" linked=%d known=%d media=%d valid=%d seq=%u chunks=%zu first_ms=%lld last_ms=%lld;",
            linked, stream->typeKnown, stream->media, stream->valid, stream->sequence, stream->intervals.size(),
            stream->intervals.empty() ? -1LL : static_cast<long long>(stream->intervals.front().start / GST_MSECOND),
            stream->intervals.empty() ? -1LL : static_cast<long long>(stream->intervals.back().end / GST_MSECOND));
        if (entry) { text += entry; g_free(entry); }
        if (text.size() > 1000) break;
    }
    return text;
} catch (const std::exception&) { return "diagnostic-unavailable"; }

void PlaybackBufferedTimeline::clear() {
    std::lock_guard<std::mutex> lock(shared->mutex);
    for (const auto& stream : shared->streams) {
        std::lock_guard<std::mutex> streamLock(stream->mutex);
        stream->valid = false;
        stream->transitioned = true;
        stream->intervals.clear();
    }
}

void PlaybackBufferedTimeline::disable() {
    std::lock_guard<std::mutex> lock(shared->mutex);
    shared->complete = false;
}
