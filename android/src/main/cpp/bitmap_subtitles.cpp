#include "bitmap_subtitles.h"

#include <algorithm>
#include <utility>

namespace {
constexpr size_t MAX_CUES = 3;

GstClockTime toStreamTime(const GstSegment* segment, GstClockTime position) {
    return gst_segment_to_stream_time(segment, GST_FORMAT_TIME, position);
}

GstClockTime displayTime(gint64 ptsUs, guint offsetMs) {
    if (ptsUs < 0 || static_cast<guint64>(ptsUs) > (G_MAXINT64 - offsetMs * GST_MSECOND) / GST_USECOND)
        return GST_CLOCK_TIME_NONE;
    return static_cast<guint64>(ptsUs) * GST_USECOND + offsetMs * GST_MSECOND;
}
}

PlaybackBitmapSubtitles::~PlaybackBitmapSubtitles() { clear(); }

bool PlaybackBitmapSubtitles::accepts(const GstCaps* caps) {
    if (!caps || !gst_caps_is_fixed(caps)) return false;
    const auto* structure = gst_caps_get_structure(caps, 0);
    return gst_structure_has_name(structure, "subpicture/x-pgs") ||
        gst_structure_has_name(structure, "subpicture/x-dvd") ||
        gst_structure_has_name(structure, "subpicture/x-dvb");
}

void PlaybackBitmapSubtitles::bindVideo(GstElement* videoSink) {
    if (!videoSink || output) return;
    // glimagesink wraps glimagesinkelement in an upload/conversion bin. Attach
    // after conversion at the sink that consumes overlay composition metadata.
    GstElement* renderer = nullptr;
    g_object_get(videoSink, "sink", &renderer, nullptr);
    if (!renderer) return;
    output = gst_element_get_static_pad(renderer, "sink");
    gst_object_unref(renderer);
    if (output) probe = gst_pad_add_probe(output, GST_PAD_PROBE_TYPE_BUFFER, present, this, nullptr);
}

void PlaybackBitmapSubtitles::clear() {
    if (output) {
        if (probe) gst_pad_remove_probe(output, probe);
        gst_object_unref(output);
        output = nullptr;
        probe = 0;
    }
    std::lock_guard<std::mutex> lock(mutex);
    visibleStream.clear();
    streamId.clear();
    hasDvdPalette = false;
    resetLocked();
}

void PlaybackBitmapSubtitles::resetLocked() {
    hasVisibleCue.store(false, std::memory_order_relaxed);
    cues.clear();
    playback_bitmap_decoder_free(decoder);
    decoder = nullptr;
    gst_clear_caps(&format);
}

void PlaybackBitmapSubtitles::resetStream() {
    std::lock_guard<std::mutex> lock(mutex);
    resetLocked();
}

void PlaybackBitmapSubtitles::streamStarted(const char* id) {
    std::lock_guard<std::mutex> lock(mutex);
    resetLocked();
    if (!id || streamId != id) hasDvdPalette = false;
    streamId = id ? id : "";
}

void PlaybackBitmapSubtitles::setDvdPalette(const GstStructure* event) {
    std::array<guint32, 16> palette;
    for (size_t i = 0; i < palette.size(); ++i) {
        char key[8];
        g_snprintf(key, sizeof(key), "clut%02u", static_cast<unsigned>(i));
        gint entry = 0;
        if (!gst_structure_get_int(event, key, &entry)) return;
        palette[i] = static_cast<guint32>(entry);
    }
    std::lock_guard<std::mutex> lock(mutex);
    if (!hasDvdPalette || dvdPalette != palette) {
        dvdPalette = palette;
        hasDvdPalette = true;
        resetLocked();
    }
}

void PlaybackBitmapSubtitles::setVisibleStream(const std::string& id) {
    std::lock_guard<std::mutex> lock(mutex);
    visibleStream = id;
    updateVisibilityLocked();
}

void PlaybackBitmapSubtitles::updateVisibilityLocked() {
    hasVisibleCue.store(!visibleStream.empty() && visibleStream == streamId && !cues.empty(),
        std::memory_order_relaxed);
}

void PlaybackBitmapSubtitles::accept(GstPad* pad, GstBuffer* buffer, GstCaps* caps) {
    // Decode on arrival at the bounded subtitle queue's sink output. This
    // also covers preroll, before appsink waits for the presentation clock.
    auto* segmentEvent = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
    if (!segmentEvent) return;
    GstSegment segment{};
    gst_event_copy_segment(segmentEvent, &segment);
    gst_event_unref(segmentEvent);
    if (segment.format != GST_FORMAT_TIME) return;
    std::lock_guard<std::mutex> lock(mutex);
    if (!format || !gst_caps_is_equal(format, caps) || GST_BUFFER_IS_DISCONT(buffer)) {
        resetLocked();
        format = gst_caps_ref(caps);
        decoder = playback_bitmap_decoder_new(gst_caps_get_structure(format, 0),
            hasDvdPalette ? dvdPalette.data() : nullptr);
    }
    PlaybackBitmapFrame frame{};
    if (!decoder || !playback_bitmap_decoder_read(decoder, buffer, &frame)) return;
    Overlay overlay(frame.overlay, gst_video_overlay_composition_unref);
    const auto start = displayTime(frame.pts_us, frame.start_ms);
    if (!GST_CLOCK_TIME_IS_VALID(start)) return;
    auto end = frame.end_ms > frame.start_ms && frame.end_ms != G_MAXUINT ?
        displayTime(frame.pts_us, frame.end_ms) : GST_CLOCK_TIME_NONE;
    const auto duration = GST_BUFFER_DURATION(buffer);
    if (overlay && !GST_CLOCK_TIME_IS_VALID(end) && duration > 0 && duration <= G_MAXINT64 &&
        start <= G_MAXINT64 - duration)
        end = start + duration;
    GstClockTime clippedStart = 0, clippedEnd = GST_CLOCK_TIME_NONE;
    // A display set with no rectangles cancels the previous picture from
    // this point onward, including when seek clips the start of the clear.
    if (!gst_segment_clip(&segment, GST_FORMAT_TIME, start, overlay ? end : GST_CLOCK_TIME_NONE,
            &clippedStart, &clippedEnd)) {
        return;
    }
    const auto streamStart = toStreamTime(&segment, clippedStart);
    if (!GST_CLOCK_TIME_IS_VALID(streamStart)) return;
    const auto streamEnd = GST_CLOCK_TIME_IS_VALID(clippedEnd) ?
        toStreamTime(&segment, clippedEnd) : GST_CLOCK_TIME_NONE;
    // Replace duplicates from preroll and the selector's bounded replay.
    auto existing = std::find_if(cues.begin(), cues.end(), [&](const Cue& cue) { return cue.start == streamStart; });
    const bool pgs = gst_structure_has_name(gst_caps_get_structure(caps, 0), "subpicture/x-pgs");
    Cue cue{streamStart, streamEnd, frame.width, frame.height, pgs, std::move(overlay)};
    if (existing == cues.end()) {
        cues.push_back(std::move(cue));
        if (cues.size() > MAX_CUES) cues.pop_front();
    } else *existing = std::move(cue);
    updateVisibilityLocked();
}

PlaybackBitmapSubtitles::Overlay PlaybackBitmapSubtitles::scale(const Cue& cue, guint width, guint height) {
    Overlay overlay(nullptr, gst_video_overlay_composition_unref);
    const guint canvasHeight = cue.height ? cue.height : (height == 480 || height == 240 ? 480 : 576);
    const guint rectangles = gst_video_overlay_composition_n_rectangles(cue.overlay.get());
    const guint lowerThird = canvasHeight - canvasHeight / 3;
    gint offset = 0;
    if (cue.pgs) {
        gint highestTop = G_MAXINT;
        gint lowestEdge = 0;
        for (guint i = 0; i < rectangles; ++i) {
            auto* rectangle = gst_video_overlay_composition_get_rectangle(cue.overlay.get(), i);
            gint x = 0, y = 0; guint w = 0, h = 0;
            gst_video_overlay_rectangle_get_render_rectangle(rectangle, &x, &y, &w, &h);
            if (static_cast<guint>(y) >= lowerThird) {
                highestTop = std::min(highestTop, y);
                lowestEdge = std::max(lowestEdge, y + static_cast<gint>(h));
            }
        }
        // Align the lower subtitle block as a whole, using its source canvas.
        if (lowestEdge) {
            const gint targetBottom = static_cast<gint>(canvasHeight - canvasHeight / 25);
            offset = std::max(-highestTop, targetBottom - lowestEdge);
        }
    }
    if (cue.width == width && canvasHeight == height && !offset) {
        overlay.reset(gst_video_overlay_composition_ref(cue.overlay.get()));
        return overlay;
    }
    for (guint i = 0; i < rectangles; ++i) {
        auto* rectangle = gst_video_overlay_composition_get_rectangle(cue.overlay.get(), i);
        gint x = 0, y = 0; guint w = 0, h = 0;
        gst_video_overlay_rectangle_get_render_rectangle(rectangle, &x, &y, &w, &h);
        if (static_cast<guint>(y) >= lowerThird) y += offset;
        const auto left = gst_util_uint64_scale_round(x, width, cue.width);
        const auto top = gst_util_uint64_scale_round(y, height, canvasHeight);
        const auto right = gst_util_uint64_scale_round(static_cast<guint64>(x) + w, width, cue.width);
        const auto bottom = gst_util_uint64_scale_round(static_cast<guint64>(y) + h, height, canvasHeight);
        if (right <= left || bottom <= top || right > G_MAXINT || bottom > G_MAXINT) continue;
        auto* resized = gst_video_overlay_rectangle_copy(rectangle);
        gst_video_overlay_rectangle_set_render_rectangle(resized, left, top, right - left, bottom - top);
        if (overlay) gst_video_overlay_composition_add_rectangle(overlay.get(), resized);
        else overlay.reset(gst_video_overlay_composition_new(resized));
        gst_video_overlay_rectangle_unref(resized);
    }
    return overlay;
}

GstPadProbeReturn PlaybackBitmapSubtitles::present(GstPad* pad, GstPadProbeInfo* info, gpointer user) {
    static_cast<PlaybackBitmapSubtitles*>(user)->presentFrame(pad, info);
    return GST_PAD_PROBE_OK;
}

void PlaybackBitmapSubtitles::presentFrame(GstPad* pad, GstPadProbeInfo* info) {
    auto* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
    if (!hasVisibleCue.load(std::memory_order_relaxed) || !buffer || !GST_BUFFER_PTS_IS_VALID(buffer)) return;
    const auto* metadata = gst_buffer_get_video_meta(buffer);
    GstVideoInfo frameInfo{};
    if (!metadata) {
        auto* caps = gst_pad_get_current_caps(pad);
        if (!caps) return;
        const bool valid = gst_video_info_from_caps(&frameInfo, caps);
        gst_caps_unref(caps);
        if (!valid) return;
    }
    const guint width = metadata ? metadata->width : GST_VIDEO_INFO_WIDTH(&frameInfo);
    const guint height = metadata ? metadata->height : GST_VIDEO_INFO_HEIGHT(&frameInfo);
    if (!width || !height) return;
    auto* event = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
    if (!event) return;
    const GstSegment* segment = nullptr;
    gst_event_parse_segment(event, &segment);
    const auto time = segment && segment->format == GST_FORMAT_TIME ?
        toStreamTime(segment, GST_BUFFER_PTS(buffer)) : GST_CLOCK_TIME_NONE;
    gst_event_unref(event);
    if (!GST_CLOCK_TIME_IS_VALID(time)) return;

    Overlay overlay(nullptr, gst_video_overlay_composition_unref);
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (!hasVisibleCue.load(std::memory_order_relaxed)) return;
        Cue* chosen = nullptr;
        for (auto& cue : cues)
            if (cue.start <= time && (!chosen || cue.start > chosen->start)) chosen = &cue;
        if (!chosen || !chosen->overlay || !chosen->width ||
            (GST_CLOCK_TIME_IS_VALID(chosen->end) && time >= chosen->end)) return;
        if (chosen->scaledWidth != width || chosen->scaledHeight != height) {
            chosen->scaled = scale(*chosen, width, height);
            chosen->scaledWidth = width;
            chosen->scaledHeight = height;
        }
        if (chosen->scaled) overlay.reset(gst_video_overlay_composition_ref(chosen->scaled.get()));
    }
    if (overlay) {
        // gst_buffer_make_writable shares the GL texture. Composition is metadata only.
        buffer = gst_buffer_make_writable(buffer);
        GST_PAD_PROBE_INFO_DATA(info) = buffer;
        if (!buffer) return;
        // The compositor needs dimensions even if the allocator omitted VideoMeta.
        if (!metadata && !gst_buffer_add_video_meta_full(buffer, GST_VIDEO_FRAME_FLAG_NONE,
                GST_VIDEO_INFO_FORMAT(&frameInfo), width, height, GST_VIDEO_INFO_N_PLANES(&frameInfo),
                frameInfo.offset, frameInfo.stride)) return;
        gst_buffer_add_video_overlay_composition_meta(buffer, overlay.get());
    }
}
