#include "audio_rate_filter.h"
#include "audio_cutover.h"

#include <cmath>
#include <initializer_list>
#include <mutex>

extern "C" GType playback_pitch_get_type();

namespace {
struct RateState {
    // INSTANT_RATE_CHANGE is non-serialized and may overlap a SEGMENT/streaming callback.
    // Never access Session here. State is destroyed with the pad probe after streaming stops.
    std::mutex mutex;
    double segmentRate = 1.0;
    double instantMultiplier = 1.0;
    guint32 resetSequence = GST_SEQNUM_INVALID;
};

GstPadProbeReturn compensate(GstPad* pad, GstPadProbeInfo* info, gpointer data) {
    GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
    if (!event) return GST_PAD_PROBE_OK;
    GstElement* pitch = gst_pad_get_parent_element(pad);
    if (!pitch) return GST_PAD_PROBE_OK;
    auto& state = *static_cast<RateState*>(data);
    bool obsolete = false;
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
            gboolean resetTime = TRUE;
            gst_event_parse_flush_stop(event, &resetTime);
            if (resetTime) {
                state.instantMultiplier = 1.0;
                const auto sequence = gst_event_get_seqnum(event);
                if (state.resetSequence == GST_SEQNUM_INVALID ||
                    gst_util_seqnum_compare(sequence, state.resetSequence) > 0)
                    state.resetSequence = sequence;
            }
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            const GstSegment* segment = nullptr;
            gst_event_parse_segment(event, &segment);
            if (segment && segment->format == GST_FORMAT_TIME && segment->rate > 0) {
                state.segmentRate = segment->rate;
                // Keep tempo=rate=1 in SoundTouch, preserve timestamps/duration, and forward
                // the original segment rate. Otherwise pitch would also apply tempo on a
                // normal seek, followed by a second speed conversion in the audio sink.
                g_object_set(pitch, "output-rate", state.segmentRate,
                    "pitch", 1.0 / (state.segmentRate * state.instantMultiplier), nullptr);
            }
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_INSTANT_RATE_CHANGE) {
            // Non-serialized sticky rate notifications survive a pad flush. Their
            // multiplier belongs to the preceding segment, not the new seek rate.
            obsolete = state.resetSequence != GST_SEQNUM_INVALID &&
                gst_util_seqnum_compare(gst_event_get_seqnum(event), state.resetSequence) <= 0;
            double multiplier = 1.0;
            gst_event_parse_instant_rate_change(event, &multiplier, nullptr);
            const double rate = state.segmentRate * multiplier;
            if (!obsolete && std::isfinite(rate) && rate >= 0.5 && rate <= 2.0) {
                state.instantMultiplier = multiplier;
                // AudioBaseSink converts PCM to its coordinated playback rate. Compensate
                // its pitch change, without changing buffer PTS or creating a second clock.
                // Already queued PCM/SoundTouch samples finish through the bounded output;
                // this is not a promise of an identical audio/video sample boundary.
                g_object_set(pitch, "pitch", 1.0 / rate, nullptr);
            }
        }
    }
    gst_object_unref(pitch);
    return obsolete ? GST_PAD_PROBE_DROP : GST_PAD_PROBE_OK;
}
} // namespace

GstElement* playback_create_audio_rate_filter() {
    GstElement* pitch = GST_ELEMENT(g_object_new(playback_pitch_get_type(), nullptr));
    if (!pitch) return nullptr;
    GstPad* pad = gst_element_get_static_pad(pitch, "sink");
    if (!pad) { gst_object_unref(pitch); return nullptr; }
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH), compensate, new RateState(),
        [](gpointer data) { delete static_cast<RateState*>(data); });
    gst_object_unref(pad);
    return pitch;
}

GstElement* playback_create_audio_output(GstElement* sink) {
    if (!sink || g_object_is_floating(sink) || GST_OBJECT_PARENT(sink)) return nullptr;
    GstElement* output = playback_create_audio_output_bin();
    GstElement* convertIn = gst_element_factory_make("audioconvert", nullptr);
    GstElement* pitch = playback_create_audio_rate_filter();
    GstElement* convertOut = gst_element_factory_make("audioconvert", nullptr);
    GstElement* resample = gst_element_factory_make("audioresample", nullptr);
    if (!output || !convertIn || !pitch || !convertOut || !resample) {
        for (auto* element : {output, convertIn, pitch, convertOut, resample})
            if (element) gst_object_unref(element);
        return nullptr;
    }
    // The caller already owns a non-floating reference. gst_bin_add's set_parent
    // takes the bin's reference; an extra ref here would outlive both owners and
    // retain the sink's propagated GL context after stop/source replacement.
    gst_bin_add_many(GST_BIN(output), convertIn, pitch, convertOut, resample, sink, nullptr);
    if (!gst_element_link_many(convertIn, pitch, convertOut, resample, sink, nullptr)) {
        gst_object_unref(output);
        return nullptr;
    }
    GstPad* pad = gst_element_get_static_pad(convertIn, "sink");
    GstPad* ghost = pad ? gst_ghost_pad_new("sink", pad) : nullptr;
    if (pad) gst_object_unref(pad);
    if (!ghost || !gst_element_add_pad(output, ghost)) {
        if (ghost) gst_object_unref(ghost);
        gst_object_unref(output);
        return nullptr;
    }
    pad = gst_element_get_static_pad(convertIn, "sink");
    playback_install_audio_cutover(output, pad);
    gst_object_unref(pad);
    return output;
}

gboolean playback_request_instant_rate(GstElement* pipeline, double rate) {
    if (!pipeline || !std::isfinite(rate) || rate < 0.5 || rate > 2.0) return FALSE;
    return playback_send_audio_control(pipeline,
        gst_event_new_seek(rate, GST_FORMAT_TIME, GST_SEEK_FLAG_INSTANT_RATE_CHANGE,
            GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE, GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE));
}
