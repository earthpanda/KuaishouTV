#include "subtitles.h"
#include <gst/app/gstappsink.h>
#include <gst/tag/tag.h>
#include <sstream>
#include <cstring>
#include <utility>
#include <android/log.h>

namespace {
std::string encode(const std::string& text) {
    gchar* encoded = g_base64_encode(reinterpret_cast<const guchar*>(text.data()), text.size());
    std::string out(encoded); g_free(encoded); return out;
}
GstStructure* resendEvent(const std::string& stream) {
    return gst_structure_new("playback-resend-cached-text", "stream-id", G_TYPE_STRING,
                             stream.c_str(), nullptr);
}
// Playbin synchronously flushes the text queue while switching its combiner.
// Keep newly selected text buffers out until both halves of that flush return.
// The caller keeps the selector referenced for this scope.
class TextSwitchGate {
public:
    TextSwitchGate(GstElement* selector, bool needed) : selector_(selector), needed_(needed) {
        if (!needed_) return;
#ifdef PLAYBACK_DIAGNOSTICS
        testNames_ = g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_SWITCH_GATE"), "1") == 0;
        active_ = send(testNames_ ? "playback-test-text-switch-begin" : "playback-text-switch-begin");
#else
        active_ = send("playback-text-switch-begin");
#endif
    }
    ~TextSwitchGate() {
        if (!active_) return;
#ifdef PLAYBACK_DIAGNOSTICS
        send(testNames_ ? "playback-test-text-switch-end" : "playback-text-switch-end");
#else
        send("playback-text-switch-end");
#endif
    }
    bool ready() const { return !needed_ || active_; }
    TextSwitchGate(const TextSwitchGate&) = delete;
    TextSwitchGate& operator=(const TextSwitchGate&) = delete;
private:
    bool send(const char* name) {
        return selector_ && gst_element_send_event(selector_,
            gst_event_new_custom(GST_EVENT_CUSTOM_UPSTREAM, gst_structure_new_empty(name)));
    }
    GstElement* selector_;
    bool needed_ = false, active_ = false;
#ifdef PLAYBACK_DIAGNOSTICS
    bool testNames_ = false;
#endif
};
std::string tag(GstTagList* tags, const char* name) {
    gchar* value = nullptr;
    if (!tags || !gst_tag_list_get_string(tags, name, &value)) return {};
    std::string out;
    if (g_utf8_validate(value, -1, nullptr)) {
        const gchar* p = value;
        for (int n = 0; *p && n < 256; ++n) {
            const gchar* next = g_utf8_next_char(p);
            if (g_unichar_iscntrl(g_utf8_get_char(p))) out += ' ';
            else out.append(p, next - p);
            p = next;
        }
    }
    g_free(value); return encode(out);
}
void markup_text(GMarkupParseContext*, const gchar* text, gsize length, gpointer data, GError**) {
    static_cast<std::string*>(data)->append(text, length);
}
std::string text(const gchar* bytes, gsize size, bool markup) {
    if (size > 32768 || !g_utf8_validate(bytes, size, nullptr)) return {};
    std::string raw(bytes, size);
    if (markup) {
        std::string plain;
        GMarkupParser parser{}; parser.text = markup_text;
        auto* context = g_markup_parse_context_new(&parser, G_MARKUP_TREAT_CDATA_AS_TEXT, &plain, nullptr);
        const std::string wrapped = "<cue>" + raw + "</cue>";
        const bool valid = g_markup_parse_context_parse(context, wrapped.data(), wrapped.size(), nullptr) &&
            g_markup_parse_context_end_parse(context, nullptr);
        g_markup_parse_context_free(context);
        if (!valid) return {};
        raw = std::move(plain);
    }
    std::string out;
    const gchar* p = raw.c_str();
    for (int n = 0; *p && n < 4096; ++n) {
        auto ch = g_utf8_get_char(p);
        const gchar* next = g_utf8_next_char(p);
        if (ch == '\n' || ch == '\t' || !g_unichar_iscntrl(ch)) out.append(p, next - p);
        p = next;
    }
    return out;
}
gint64 outputPosition(GstElement* videoSink) {
    if (!videoSink) return -1;
    GstSample* frame = nullptr;
    g_object_get(videoSink, "last-sample", &frame, nullptr);
    if (!frame) return -1;
    auto* buffer = gst_sample_get_buffer(frame);
    const auto* segment = gst_sample_get_segment(frame);
    const auto time = buffer && segment && segment->format == GST_FORMAT_TIME && GST_BUFFER_PTS_IS_VALID(buffer) ?
        gst_segment_to_stream_time(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer)) : GST_CLOCK_TIME_NONE;
    gst_sample_unref(frame);
    return GST_CLOCK_TIME_IS_VALID(time) && time <= G_MAXINT64 ? static_cast<gint64>(time) : -1;
}
}

gint64 PlaybackSubtitles::outputFramePosition(GstElement* videoSink) { return outputPosition(videoSink); }

GstElement* PlaybackSubtitles::create(GstElement* playbin) {
    // Sparse inactive text must not be dropped while the paused A/V pipeline prepares.
    // Reuse the existing source-built, bounded selector mode used by audio; selection
    // can then replay the current subtitle without a global seek or a new decoder.
    auto* selector = gst_element_factory_make("input-selector", nullptr);
    if (!selector) return nullptr;
    gst_object_ref_sink(selector);
    gst_util_set_object_arg(G_OBJECT(selector), "sync-mode", "active-segment-clock-cache");
    g_object_set(selector, "sync-streams", TRUE, "cache-buffers", TRUE, nullptr);
    int mode = -1; g_object_get(selector, "sync-mode", &mode, nullptr);
    if (mode != 2) { gst_object_unref(selector); return nullptr; }
    g_object_set(playbin, "text-stream-combiner", selector, nullptr);
    gst_object_unref(selector);
    sink = gst_element_factory_make("appsink", "playback_subtitles");
    if (!sink) return nullptr;
    gst_object_ref_sink(sink);
    auto* caps = gst_caps_from_string("text/x-raw,format=(string){utf8,pango-markup}; "
        PLAYBACK_BITMAP_SUBTITLE_CAPS);
    g_object_set(sink, "caps", caps, "sync", TRUE, "async", FALSE,
        "max-buffers", 2u, "enable-last-sample", FALSE, "wait-on-eos", FALSE, nullptr);
    gst_caps_unref(caps);
    GstAppSinkCallbacks callbacks{};
    callbacks.new_preroll = preroll;
    callbacks.new_sample = sample;
    gst_app_sink_set_callbacks(GST_APP_SINK(sink), &callbacks, this, nullptr);
    auto* pad = gst_element_get_static_pad(sink, "sink");
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM |
        GST_PAD_PROBE_TYPE_EVENT_FLUSH | GST_PAD_PROBE_TYPE_BUFFER), input, this, nullptr);
    gst_object_unref(pad);
    return sink;
}
void PlaybackSubtitles::clear() {
    if (cutoverPad) {
        if (cutoverProbe) gst_pad_remove_probe(cutoverPad, cutoverProbe);
        gst_object_unref(cutoverPad); cutoverPad = nullptr; cutoverProbe = 0;
    }
    if (queueSink) { gst_object_unref(queueSink); queueSink = nullptr; }
    if (sink) { gst_object_unref(sink); sink = nullptr; }
    bitmap.clear();
    std::lock_guard<std::mutex> lock(mutex);
    cues.clear(); streamId.clear(); expectedStreamId.clear();
    external.clear();
    operation = 0; target = selected = -1; enabled = false; deadlineUs = 0;
    restoringGraph = restoreRequested = false;
#ifdef PLAYBACK_DIAGNOSTICS
    testRestoringTrack = false;
#endif
}
void PlaybackSubtitles::ready() {
    if (!sink || queueSink) return;
    auto* parent = gst_object_get_parent(GST_OBJECT(sink));
    auto* queue = parent && GST_IS_BIN(parent) ? gst_bin_get_by_name(GST_BIN(parent), "subqueue") : nullptr;
    if (parent) gst_object_unref(parent);
    if (!queue) return; // text chain has not been constructed yet
    queueSink = gst_element_get_static_pad(queue, "sink");
    gst_object_unref(queue);
    cutoverPad = queueSink ? gst_pad_get_peer(queueSink) : nullptr;
    if (!cutoverPad) {
        if (queueSink) { gst_object_unref(queueSink); queueSink = nullptr; }
        return;
    }
    // Observe on the upstream proxy, which remains active while the queue flushes:
    // a flushing queue sink itself cannot receive the custom flush-finish event.
    cutoverProbe = gst_pad_add_probe(cutoverPad, static_cast<GstPadProbeType>(
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH), cutover, this, nullptr);
}
void PlaybackSubtitles::resetGraphBindings() {
    bitmap.setVisibleStream({});
    bitmap.streamStarted(nullptr);
    if (cutoverPad) {
        if (cutoverProbe) gst_pad_remove_probe(cutoverPad, cutoverProbe);
        gst_object_unref(cutoverPad); cutoverPad = nullptr; cutoverProbe = 0;
    }
    if (queueSink) { gst_object_unref(queueSink); queueSink = nullptr; }
    {
        std::lock_guard<std::mutex> lock(mutex);
        cues.clear(); streamId.clear();
    }
    restoringGraph = selected >= 0 && selected < EXTERNAL_TRACK && !expectedStreamId.empty();
    restoreRequested = false;
#ifdef PLAYBACK_DIAGNOSTICS
    testRestoringTrack = false;
#endif
    if (selected >= 0 && selected < EXTERNAL_TRACK) enabled = false;
}
void PlaybackSubtitles::cancelSelection() {
    bitmap.setVisibleStream({});
    operation = 0;
    target = selected = -1;
    enabled = false;
    deadlineUs = 0;
    restoringGraph = restoreRequested = false;
    expectedStreamId.clear();
    std::lock_guard<std::mutex> lock(mutex);
    cues.clear();
}
void PlaybackSubtitles::restoreGraphTrack(GstElement* playbin) {
    if (!restoringGraph || operation || !playbin) return;
    ready();
    if (!restoreRequested) {
        GstPad* pad = nullptr;
        g_signal_emit_by_name(playbin, "get-text-pad", selected, &pad);
        auto* parent = pad ? gst_pad_get_parent_element(pad) : nullptr;
        gchar* id = pad ? gst_pad_get_stream_id(pad) : nullptr;
        const bool sameTrack = id && expectedStreamId == id;
        g_free(id);
        if (pad) gst_object_unref(pad);
        if (!sameTrack || !parent || !queueSink) {
            if (parent) gst_object_unref(parent);
            return;
        }
        int before = -1;
        g_object_get(playbin, "current-text", &before, nullptr);
        {
            TextSwitchGate gate(parent, before != selected);
            if (!gate.ready()) { gst_object_unref(parent); return; }
            restoreRequested = true;
            g_object_set(playbin, "current-text", selected, nullptr);
        }
        gst_element_send_event(parent, gst_event_new_custom(GST_EVENT_CUSTOM_UPSTREAM,
            resendEvent(expectedStreamId)));
        gst_object_unref(parent);
    }
    int actual = -1;
    g_object_get(playbin, "current-text", &actual, nullptr);
#ifdef PLAYBACK_DIAGNOSTICS
    // The surface probe deliberately withholds confirmation to verify the
    // unknown-subtitle path; this switch is absent from release builds.
    if (g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_SURFACE_NO_CONFIRM"), "1") == 0) return;
#endif
    std::lock_guard<std::mutex> lock(mutex);
    if (actual == selected && !expectedStreamId.empty() && streamId == expectedStreamId) {
        enabled = true;
        bitmap.setVisibleStream(expectedStreamId);
        restoringGraph = false;
        restoreRequested = false;
    }
}
#ifdef PLAYBACK_DIAGNOSTICS
void PlaybackSubtitles::testResetGraphBindings() {
    bitmap.setVisibleStream({});
    bitmap.streamStarted(nullptr);
    // Called only after the diagnostic recovery has reached READY.
    if (cutoverPad) {
        if (cutoverProbe) gst_pad_remove_probe(cutoverPad, cutoverProbe);
        gst_object_unref(cutoverPad); cutoverPad = nullptr; cutoverProbe = 0;
    }
    if (queueSink) { gst_object_unref(queueSink); queueSink = nullptr; }
    std::lock_guard<std::mutex> lock(mutex);
    cues.clear(); streamId.clear(); expectedStreamId.clear();
    enabled = false; testRestoringTrack = false;
    restoringGraph = restoreRequested = false;
}
bool PlaybackSubtitles::testRestoreTrack(GstElement* playbin) {
    if (selected < 0 || selected >= EXTERNAL_TRACK) return false;
    ready();
    GstPad* pad = nullptr;
    g_signal_emit_by_name(playbin, "get-text-pad", selected, &pad);
    auto* parent = pad ? gst_pad_get_parent_element(pad) : nullptr;
    gchar* id = pad ? gst_pad_get_stream_id(pad) : nullptr;
    if (pad) gst_object_unref(pad);
    if (!id || !*id) { g_free(id); if (parent) gst_object_unref(parent); return false; }
    {
        std::lock_guard<std::mutex> lock(mutex);
        expectedStreamId = id;
        testRestoringTrack = true;
    }
    g_free(id);
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=restore_track_before target=%d", selected);
    int before = -1;
    g_object_get(playbin, "current-text", &before, nullptr);
    {
        TextSwitchGate gate(parent, parent && before != selected);
        if (!gate.ready()) { if (parent) gst_object_unref(parent); return false; }
        g_object_set(playbin, "current-text", selected, nullptr);
    }
    if (parent) {
        gst_element_send_event(parent, gst_event_new_custom(GST_EVENT_CUSTOM_UPSTREAM,
            resendEvent(expectedStreamId)));
        gst_object_unref(parent);
    }
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=restore_track_after target=%d", selected);
    return true;
}
void PlaybackSubtitles::testConfirmRestoredTrack() {
    std::lock_guard<std::mutex> lock(mutex);
    if (testRestoringTrack && !expectedStreamId.empty() && streamId == expectedStreamId) {
        enabled = true;
        bitmap.setVisibleStream(expectedStreamId);
        testRestoringTrack = false;
    }
}
gint64 PlaybackSubtitles::testOutputPosition(GstElement* videoSink) { return outputPosition(videoSink); }
#endif
bool PlaybackSubtitles::injectTimedText(int track, gint64 start, gint64 end, const guint8* data, size_t size) {
    if (!enabled || selected != track || track < 0 || track >= EXTERNAL_TRACK || !data ||
        size < 2 || size > 32768 || start < 0 || end <= start) return false;
    const size_t length = (static_cast<size_t>(data[0]) << 8) | data[1];
    if (length > size - 2) return false;
    // Timed text is UTF-8 or BOM-marked UTF-16. Reject other encodings in this
    // rather than guessing when the internal tag library is hidden.
    const gchar* input = reinterpret_cast<const gchar*>(data + 2);
    gchar* decoded = nullptr;
    if (length >= 2 && ((data[2] == 0xfe && data[3] == 0xff) || (data[2] == 0xff && data[3] == 0xfe))) {
        if ((length - 2) % 2 != 0) return false;
        gsize read = 0;
        decoded = g_convert(input + 2, length - 2, "UTF-8", data[2] == 0xfe ? "UTF-16BE" : "UTF-16LE",
                            &read, nullptr, nullptr);
        if (decoded && read != length - 2) { g_free(decoded); return false; }
    } else if (g_utf8_validate(input, length, nullptr)) {
        decoded = g_strndup(input, length);
    }
    if (!decoded) return false;
    Cue value;
    value.identity = start; value.start = start; value.end = end;
    value.text = text(decoded, std::strlen(decoded), false);
    g_free(decoded);
    if (value.text.empty() && length != 0) return false;
    std::lock_guard<std::mutex> lock(mutex);
    for (auto& existing : cues) if (existing.identity == value.identity) {
        existing = std::move(value); return true;
    }
    if (cues.size() == 16) cues.pop_front();
    cues.push_back(std::move(value));
    return true;
}
bool PlaybackSubtitles::canShow(int track) {
    if (!enabled || selected != track || operation || track < 0) return false;
    if (track == EXTERNAL_TRACK) return true;
    std::lock_guard<std::mutex> lock(mutex);
    return !expectedStreamId.empty() && streamId == expectedStreamId;
}
GstPadProbeReturn PlaybackSubtitles::cutover(GstPad*, GstPadProbeInfo* info, gpointer self) {
    auto* state = static_cast<PlaybackSubtitles*>(self);
    auto* event = GST_PAD_PROBE_INFO_EVENT(info);
    if (GST_EVENT_TYPE(event) != GST_EVENT_CUSTOM_DOWNSTREAM_OOB) return GST_PAD_PROBE_OK;
    if (gst_event_has_name(event, "playsink-custom-subtitle-flush")) {
        // The normal subtitleoverlay implements this protocol. A custom sink must
        // unblock its sparse future/preroll wait too, otherwise the full subqueue
        // holds input-selector's reader lock and prevents its pending pad change.
        gst_pad_send_event(state->queueSink, gst_event_new_flush_start());
        return GST_PAD_PROBE_DROP;
    }
    if (gst_event_has_name(event, "playsink-custom-subtitle-flush-finish")) {
        // Active-pad notify precedes the new stream's sticky events/buffers.
        // Resume only this text queue, preserving the A/V clock and video branch.
        gst_pad_send_event(state->queueSink, gst_event_new_flush_stop(FALSE));
        return GST_PAD_PROBE_DROP;
    }
    return GST_PAD_PROBE_OK;
}
GstFlowReturn PlaybackSubtitles::sample(GstAppSink* sink, gpointer self) {
    return static_cast<PlaybackSubtitles*>(self)->accept(gst_app_sink_pull_sample(GST_APP_SINK(sink)));
}
GstFlowReturn PlaybackSubtitles::preroll(GstAppSink* sink, gpointer self) {
    return static_cast<PlaybackSubtitles*>(self)->accept(gst_app_sink_pull_preroll(GST_APP_SINK(sink)));
}
GstFlowReturn PlaybackSubtitles::accept(GstSample* sample) {
    if (!sample) return GST_FLOW_OK;
    auto* buffer = gst_sample_get_buffer(sample);
    const auto* segment = gst_sample_get_segment(sample);
    auto* caps = gst_sample_get_caps(sample);
    if (PlaybackBitmapSubtitles::accepts(caps)) {
        gst_sample_unref(sample);
        return GST_FLOW_OK;
    }
    Cue value;
    if (buffer && segment && segment->format == GST_FORMAT_TIME &&
        GST_BUFFER_PTS_IS_VALID(buffer) && GST_BUFFER_DURATION_IS_VALID(buffer) &&
        GST_BUFFER_PTS(buffer) <= G_MAXINT64 - GST_BUFFER_DURATION(buffer)) {
        guint64 clippedStart = 0, clippedEnd = 0;
        // A seek may begin inside a cue. to_stream_time rejects PTS before segment.start;
        // clip the overlapping interval first rather than losing that entire subtitle.
        if (gst_segment_clip(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer),
                GST_BUFFER_PTS(buffer) + GST_BUFFER_DURATION(buffer), &clippedStart, &clippedEnd)) {
            guint64 identity = 0;
            if (gst_segment_to_stream_time_full(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer), &identity) > 0)
                value.identity = static_cast<gint64>(identity);
            value.start = gst_segment_to_stream_time(segment, GST_FORMAT_TIME, clippedStart);
            value.end = gst_segment_to_stream_time(segment, GST_FORMAT_TIME, clippedEnd);
        }
        GstMapInfo map{};
        if (caps && gst_buffer_get_size(buffer) <= 32768 && gst_buffer_map(buffer, &map, GST_MAP_READ)) {
            const char* format = gst_structure_get_string(gst_caps_get_structure(caps, 0), "format");
            value.text = text(reinterpret_cast<const gchar*>(map.data), map.size,
                g_strcmp0(format, "pango-markup") == 0);
            gst_buffer_unmap(buffer, &map);
        }
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_EMBEDDED_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=sample start_ns=%lld end_ns=%lld text_bytes=%zu",
            static_cast<long long>(value.start), static_cast<long long>(value.end), value.text.size());
#endif
    gst_sample_unref(sample);
#ifdef PLAYBACK_DIAGNOSTICS
    // Isolated fallback verifier: force a distant current cue to require an
    // independent read even if the cache fed the original sample to playbin.
    if (g_strcmp0(g_getenv("PLAYBACK_TEST_DROP_DISTANT_CUE"), "1") == 0 &&
        value.start >= static_cast<gint64>(200 * GST_SECOND)) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=distant_cue_dropped_for_test");
        return GST_FLOW_OK;
    }
#endif
    if (value.start >= 0 && value.end > value.start) {
        std::lock_guard<std::mutex> lock(mutex);
        for (auto& cue : cues) if (cue.identity == value.identity && cue.identity >= 0) {
            cue = std::move(value); return GST_FLOW_OK;
        }
        if (cues.size() == 16) cues.pop_front();
        cues.push_back(std::move(value));
    }
    return GST_FLOW_OK;
}
GstPadProbeReturn PlaybackSubtitles::input(GstPad* pad, GstPadProbeInfo* info, gpointer self) {
    auto* state = static_cast<PlaybackSubtitles*>(self);
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) {
        auto* caps = gst_pad_get_current_caps(pad);
        if (PlaybackBitmapSubtitles::accepts(caps))
            state->bitmap.accept(pad, GST_PAD_PROBE_INFO_BUFFER(info), caps);
        if (caps) gst_caps_unref(caps);
        return GST_PAD_PROBE_OK;
    }
    auto* event = GST_PAD_PROBE_INFO_EVENT(info);
    if (GST_EVENT_TYPE(event) == GST_EVENT_CUSTOM_DOWNSTREAM_STICKY &&
        gst_event_has_name(event, "application/x-gst-dvd")) {
        const auto* data = gst_event_get_structure(event);
        if (g_strcmp0(gst_structure_get_string(data, "event"), "dvd-spu-clut-change") == 0)
            state->bitmap.setDvdPalette(data);
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (GST_EVENT_TYPE(event) == GST_EVENT_GAP &&
        g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_DROP_GAP"), "1") == 0) {
        gboolean placeholder = FALSE;
        const auto* structure = gst_event_get_structure(event);
        if (structure && gst_structure_get_boolean(structure, "playback-placeholder-gap", &placeholder) && placeholder) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=placeholder_gap_dropped_for_test");
            return GST_PAD_PROBE_DROP;
        }
    }
#endif
    if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_START || GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
#ifdef PLAYBACK_DIAGNOSTICS
        if (g_getenv("PLAYBACK_TEST_EMBEDDED_TRACE"))
            __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=%s", GST_EVENT_TYPE_NAME(event));
#endif
        std::lock_guard<std::mutex> lock(state->mutex);
        state->cues.clear();
        if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
            const gchar* id = nullptr; gst_event_parse_stream_start(event, &id);
            state->streamId = id ? id : "";
            state->bitmap.streamStarted(id);
        } else state->bitmap.resetStream();
    }
    return GST_PAD_PROBE_OK;
}
std::string PlaybackSubtitles::tracks(GstElement* playbin) {
    int count = 0; g_object_get(playbin, "n-text", &count, nullptr);
    if (count < 0 || count > MAX_TRACKS) return {};
    std::ostringstream out;
    for (int i = 0; i < count; ++i) {
        GstTagList* tags = nullptr; g_signal_emit_by_name(playbin, "get-text-tags", i, &tags);
        if (i) out << '\n';
        out << i << '\t' << tag(tags, GST_TAG_TITLE) << '\t' << tag(tags, GST_TAG_LANGUAGE_CODE)
            << '\t' << tag(tags, GST_TAG_SUBTITLE_CODEC);
        if (tags) gst_tag_list_unref(tags);
    }
    if (external.available()) {
        if (count) out << '\n';
        out << EXTERNAL_TRACK << '\t' << encode(external.title) << "\t\t" << encode("SubRip") << "\texternal";
    }
    return out.str();
}
bool PlaybackSubtitles::install(GstElement* playbin, gint64 id, const std::string& payload, const std::string& title) {
    if (operation || id <= 0 || !external.install(payload, title)) return false;
    return select(playbin, id, EXTERNAL_TRACK);
}
bool PlaybackSubtitles::select(GstElement* playbin, gint64 id, int index) {
    ready();
    int count = 0; g_object_get(playbin, "n-text", &count, nullptr);
    const bool isExternal = index == EXTERNAL_TRACK && external.available();
    if (operation || id <= 0 || index < -1 || (!isExternal && index >= count) || count > MAX_TRACKS) return false;
    restoringGraph = restoreRequested = false;
    operation = id; target = index; deadlineUs = 0;
    bitmap.setVisibleStream({});
    enabled = false; selected = -1; expectedStreamId.clear();
    if (index == -1) return true; // Disable output only: no reconfiguration of the A/V pipeline.
    if (isExternal) { selected = index; enabled = true; return true; }
    GstPad* pad = nullptr; g_signal_emit_by_name(playbin, "get-text-pad", index, &pad);
    auto* parent = pad ? gst_pad_get_parent_element(pad) : nullptr;
    int before = -1; g_object_get(playbin, "current-text", &before, nullptr);
#if defined(PLAYBACK_DIAGNOSTICS)
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitles", "select_request target=%d before=%d pad=%s combiner=%s",
        index, before, pad ? GST_OBJECT_NAME(pad) : "none", parent ? G_OBJECT_TYPE_NAME(parent) : "none");
#endif
    gchar* stream = pad ? gst_pad_get_stream_id(pad) : nullptr;
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_EMBEDDED_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=select_stream_id_returned target=%d found=%d", index, stream && *stream);
#endif
    if (stream) expectedStreamId = stream;
    g_free(stream); if (pad) gst_object_unref(pad);
    if (expectedStreamId.empty()) { if (parent) gst_object_unref(parent); operation = 0; return false; }
#ifdef PLAYBACK_DIAGNOSTICS
    if (g_getenv("PLAYBACK_TEST_EMBEDDED_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=select_property_begin target=%d", index);
#endif
    {
        TextSwitchGate gate(parent, parent && before != index);
        if (!gate.ready()) {
            if (parent) gst_object_unref(parent);
            operation = 0; expectedStreamId.clear();
            return false;
        }
        g_object_set(playbin, "current-text", index, nullptr);
    }
#if defined(PLAYBACK_DIAGNOSTICS)
    if (g_getenv("PLAYBACK_TEST_EMBEDDED_TRACE"))
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitleTest", "event=select_property_returned target=%d", index);
#endif
    if (parent) {
        gst_element_send_event(parent, gst_event_new_custom(GST_EVENT_CUSTOM_UPSTREAM,
            resendEvent(expectedStreamId)));
        GstPad* active = nullptr; g_object_get(parent, "active-pad", &active, nullptr);
#if defined(PLAYBACK_DIAGNOSTICS)
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSubtitles", "select_queued target=%d active=%s",
            index, active ? GST_OBJECT_NAME(active) : "none");
#endif
        if (active) gst_object_unref(active);
        gst_object_unref(parent);
    }
    return true;
}
int PlaybackSubtitles::poll(GstElement* playbin) {
    if (!operation) return 0;
    if (target == -1 || target == EXTERNAL_TRACK) return 1;
    int actual = -1; g_object_get(playbin, "current-text", &actual, nullptr);
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (actual == target && streamId == expectedStreamId) {
            selected = target;
            enabled = true;
            bitmap.setVisibleStream(expectedStreamId);
            return 1;
        }
    }
    GstState state = GST_STATE_NULL;
    if (gst_element_get_state(playbin, &state, nullptr, 0) == GST_STATE_CHANGE_FAILURE) return -1;
    if (state != GST_STATE_PLAYING) { deadlineUs = 0; return 0; }
    if (!deadlineUs) deadlineUs = g_get_monotonic_time() + 3 * G_USEC_PER_SEC;
    if (g_get_monotonic_time() < deadlineUs) return 0;
    {
        std::lock_guard<std::mutex> lock(mutex);
        __android_log_print(ANDROID_LOG_WARN, "PlaybackSubtitles", "selection_timeout target=%d actual=%d stream_match=%d cues=%zu",
            target, actual, streamId == expectedStreamId, cues.size());
    }
    return -1;
}
std::string PlaybackSubtitles::cue(GstElement* videoSink, gint64& start, gint64& end, gint64& framePosition) {
    start = end = framePosition = -1;
    if (!enabled || !videoSink) return {};
    // Use the actual output frame, including PAUSED preroll/step/scrub and loop segment mapping.
    // GstSample references metadata only: no video map, copying, readback or alternate clock.
    const gint64 position = outputPosition(videoSink);
    framePosition = position;
    if (selected == EXTERNAL_TRACK) return encode(external.at(position, start, end));
    std::string result;
    std::lock_guard<std::mutex> lock(mutex);
    // A later stream-start can replace the output after an earlier confirmation.
    // Never label another stream's samples as the selected embedded track.
    if (expectedStreamId.empty() || streamId != expectedStreamId) return {};
    for (const auto& cue : cues) if (position >= cue.start && position < cue.end && !cue.text.empty()) {
        if (!result.empty()) result += '\n';
        if (result.size() + cue.text.size() > 16384) break;
        result += cue.text;
        start = start < 0 ? cue.start : std::min(start, cue.start);
        end = std::max(end, cue.end);
    }
    return encode(result);
}
