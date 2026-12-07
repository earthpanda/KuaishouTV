#include "session_qtdemux_probe.h"
#include "../../main/cpp/session_timeline_map.h"
#include "../../main/cpp/session_http_response.h"
#include "../../main/cpp/session_qtdemux_index.h"
#include "../../main/cpp/session_qtdemux_text_index.h"
#include "../../main/cpp/session_text_range_fetch.h"
#include "../../main/cpp/session_text_index.h"
#include "../../main/cpp/session_text_index_capture.h"
#ifdef PLAYBACK_TEST_FETCH_WORKER
#include "../../main/cpp/session_text_fetch_worker.h"
#endif
#include "../../main/cpp/session_avc_access_unit.h"

#include <gst/gst.h>
#include <gst/app/gstappsink.h>
#include <jni.h>
#include <dlfcn.h>
#include <atomic>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

extern "C" GType playback_probe_download_buffer_get_type(void);
extern "C" gboolean playback_probe_snapshot_ranges(gboolean (*)(gpointer, guint64, guint64), gpointer, guint64*);
extern "C" gboolean playback_probe_current_revision(guint64*);
extern "C" void playback_probe_set_phase(unsigned);
extern "C" uint64_t playback_probe_first_read();
extern "C" bool playback_probe_watched_refetched();
extern "C" void playback_probe_watch_range(uint64_t, uint64_t);
extern "C" bool playback_probe_watched_first_hit();
extern "C" bool playback_probe_watched_return_hit();
extern "C" gboolean playback_probe_start_session(void);
extern "C" void playback_probe_stop_session(void);
extern "C" gboolean playback_probe_prepare_request(uint64_t);
extern "C" gboolean playback_probe_response_ready(void);
extern "C" int playback_probe_origin_response(const SessionOriginGuard::Response*);
extern "C" gboolean playback_probe_origin_invalid(void);
extern "C" void playback_probe_bind_element(GstElement*);

namespace {
void check(bool ok, const char* message) {
    if (!ok) {
        std::fprintf(stderr, "FAIL qtdemux index: %s\n", message);
        std::fflush(nullptr);
        std::_Exit(1); // Streaming threads may still be using test globals.
    }
}
struct TextSample { guint64 offset; guint32 size; guint trackId; std::string streamId; gint64 start; gint64 end; };
struct Context {
    const char* output = nullptr;
    bool network = false;
    bool guarded = false;
    bool productionIndex = false;
    decltype(&playback_session_qtdemux_index) index = nullptr;
    decltype(&playback_session_qtdemux_text_index) textIndex = nullptr;
    std::atomic<bool> invoked{false};
    std::atomic<bool> done{false};
    std::atomic<bool> success{false};
    std::atomic<unsigned> video{0};
    std::atomic<unsigned> audio{0};
    std::atomic<unsigned> caches{0};
    std::atomic<gint64> extractionUs{0};
    std::atomic<unsigned> timelineRanges{0};
    std::atomic<unsigned> videoFrames{0};
    std::atomic<bool> chunkWaiting{false};
    std::atomic<unsigned> chunkStartFrames{0};
    std::atomic<guint64> videoPts{GST_CLOCK_TIME_NONE};
    std::atomic<unsigned> headers{0};
    std::atomic<bool> guardFailed{false};
    bool observeAvc = false;
    std::atomic<bool> avcObserved{false};
    std::atomic<bool> avcMatched{false};
    std::atomic<unsigned> avcPhaseMask{0};
    std::atomic<unsigned> avcMismatches{0};
    std::vector<SessionTimelineMap::Sample> videoSamples;
    std::vector<SessionTimelineMap::Sample> audioSamples;
    std::vector<TextSample> textSamples;
    std::shared_ptr<SessionTextIndexCapture> textCapture;
};
const char* header(const GstStructure* headers, const char* name) {
    if (!headers) return nullptr;
    for (gint i = 0; i < gst_structure_n_fields(headers); ++i) {
        const gchar* field = gst_structure_nth_field_name(headers, i);
        if (g_ascii_strcasecmp(field, name) == 0) return gst_structure_get_string(headers, field);
    }
    return nullptr;
}
GstPadProbeReturn guardSource(GstPad*, GstPadProbeInfo* info, gpointer user) {
    auto& context = *static_cast<Context*>(user);
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_UPSTREAM) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEEK) {
            gdouble rate = 0;
            GstFormat format = GST_FORMAT_UNDEFINED;
            GstSeekFlags flags = GST_SEEK_FLAG_NONE;
            GstSeekType startType = GST_SEEK_TYPE_NONE, stopType = GST_SEEK_TYPE_NONE;
            gint64 start = -1, stop = -1;
            gst_event_parse_seek(event, &rate, &format, &flags, &startType, &start, &stopType, &stop);
            if (format == GST_FORMAT_BYTES && startType == GST_SEEK_TYPE_SET && start >= 0 &&
                !playback_probe_prepare_request(static_cast<uint64_t>(start))) context.guardFailed = true;
        }
    }
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        const GstStructure* structure = gst_event_get_structure(GST_PAD_PROBE_INFO_EVENT(info));
        if (structure && gst_structure_has_name(structure, "http-headers")) {
            const GstStructure* request = gst_value_get_structure(gst_structure_get_value(structure, "request-headers"));
            const GstStructure* response = gst_value_get_structure(gst_structure_get_value(structure, "response-headers"));
            unsigned status = 0;
            gst_structure_get_uint(structure, "http-status-code", &status);
            const char* range = header(request, "Range");
            const char* contentRange = header(response, "Content-Range");
            const char* etag = header(response, "ETag");
            const char* encoding = header(response, "Content-Encoding");
            SessionOriginGuard::Response facts{};
            const bool valid = SessionHttpResponse::parse(status, range ? range : "", contentRange ? contentRange : "",
                                                           etag ? etag : "", encoding ? encoding : "", facts);
            if (!valid) {
                playback_probe_origin_invalid();
                context.guardFailed = true;
            } else if (playback_probe_origin_response(&facts) != static_cast<int>(SessionOriginGuard::Result::Accept)) {
                context.guardFailed = true;
            }
            ++context.headers;
        }
    }
    if ((GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER) &&
        (context.guardFailed || !playback_probe_response_ready()))
        return GST_PAD_PROBE_DROP;
    return GST_PAD_PROBE_OK;
}
void observeSource(GstElement*, GstElement* source, gpointer user) {
    auto& context = *static_cast<Context*>(user);
    if (!playback_probe_prepare_request(0)) context.guardFailed = true;
    GstPad* pad = gst_element_get_static_pad(source, "src");
    if (!pad) return;
    gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
        GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_UPSTREAM), guardSource, user, nullptr);
    gst_object_unref(pad);
}
void countVideo(GstElement*, GstBuffer* buffer, GstPad*, gpointer user) {
    auto& context = *static_cast<Context*>(user);
    context.videoPts = GST_BUFFER_PTS(buffer);
    ++context.videoFrames;
}
struct Sink { FILE* file; Context* context; };
gboolean saveTextSample(gpointer user, guint trackId, const gchar* streamId,
                        guint64 offset, guint32 size, gint64 start, gint64 end) {
    auto* samples = static_cast<std::vector<TextSample>*>(user);
    try { samples->push_back({offset, size, trackId, streamId, start, end}); } catch (...) { return FALSE; }
    return TRUE;
}
struct TextSelection { std::vector<TextSample>* samples; gint64 target; SessionTextIndex* index; std::vector<std::string>* streams; };
struct TextLookup { const TextSample* expected; gint64 target; unsigned matches; };
struct CursorComparison { SessionTextIndex* index; size_t matches = 0; };
gboolean appendCursorSample(gpointer data, guint track, const gchar* stream, guint64 offset,
                            guint32 size, gint64 start, gint64 end) {
    auto* index = static_cast<SessionTextIndex*>(data);
    return stream && index->append(track, stream, {offset, size, start, end, track});
}
gboolean compareCursorSample(gpointer data, guint track, const gchar* stream, guint64 offset,
                             guint32 size, gint64 start, gint64 end) {
    auto* comparison = static_cast<CursorComparison*>(data);
    SessionTextIndex::Sample sample{};
    if (!stream || comparison->index->find(1, stream, start, sample) != SessionTextIndex::Result::Found ||
        sample.trackId != track || sample.offset != offset || sample.size != size ||
        sample.startNs != start || sample.endNs != end) return FALSE;
    ++comparison->matches;
    return TRUE;
}
struct BufferedTextTrack { guint id; std::string stream; std::vector<SessionTextIndex::Sample> samples; };
gboolean bufferTextSample(gpointer user, guint trackId, const gchar* streamId,
                          guint64 offset, guint32 size, gint64 start, gint64 end) {
    auto* tracks = static_cast<std::vector<BufferedTextTrack>*>(user);
    if (!streamId) return FALSE;
    try {
        if (tracks->empty() || tracks->back().id != trackId)
            tracks->push_back({trackId, streamId, {}});
        if (tracks->back().stream != streamId) return FALSE;
        tracks->back().samples.push_back({offset, size, start, end, trackId});
        return TRUE;
    } catch (...) { return FALSE; }
}
gboolean lookupTextSample(gpointer user, guint trackId, const gchar* streamId,
                          guint64 offset, guint32 size, gint64 start, gint64 end) {
    auto* lookup = static_cast<TextLookup*>(user);
    const auto& expected = *lookup->expected;
    if (trackId != expected.trackId || g_strcmp0(streamId, expected.streamId.c_str()) != 0 ||
        start > lookup->target || lookup->target >= end) return TRUE;
    if (offset != expected.offset || size != expected.size || start != expected.start || end != expected.end)
        return FALSE;
    ++lookup->matches;
    return lookup->matches == 1;
}
gboolean selectTextSample(gpointer user, guint trackId, const gchar* streamId,
                          guint64 offset, guint32 size, gint64 start, gint64 end) {
    auto* selection = static_cast<TextSelection*>(user);
    if (!selection->index->append(trackId, streamId ? streamId : "", {offset, size, start, end, trackId})) {
        if (std::getenv("PLAYBACK_TEST_TEXT_INDEX_REJECTION"))
            std::fprintf(stderr, "TEXT_INDEX_APPEND_REJECT track=%u offset=%llu size=%u start=%lld end=%lld\n",
                trackId, static_cast<unsigned long long>(offset), size,
                static_cast<long long>(start), static_cast<long long>(end));
        return FALSE;
    }
    try {
        const std::string stream(streamId);
        if (std::find(selection->streams->begin(), selection->streams->end(), stream) == selection->streams->end())
            selection->streams->push_back(stream);
    } catch (...) { return FALSE; }
    return start <= selection->target && selection->target < end ?
        saveTextSample(selection->samples, trackId, streamId, offset, size, start, end) : TRUE;
}
gboolean saveSample(gpointer user, gchar kind, guint64 offset, guint32 size,
                    gint64 start, gint64 end, gboolean key) {
    auto& sink = *static_cast<Sink*>(user);
    try {
        auto& samples = kind == 'V' ? sink.context->videoSamples : sink.context->audioSamples;
        samples.push_back({offset, size, start, end, key != FALSE});
    } catch (...) { return FALSE; }
    if (kind == 'V') ++sink.context->video; else ++sink.context->audio;
    return std::fprintf(sink.file, "%c %llu %u %lld %lld %d\n", kind,
                        static_cast<unsigned long long>(offset), size,
                        static_cast<long long>(start), static_cast<long long>(end), key ? 1 : 0) > 0;
}
gboolean saveRange(gpointer user, guint64 start, guint64 end) {
    try {
        static_cast<std::vector<SessionTimelineMap::ByteRange>*>(user)->push_back({start, end});
        return TRUE;
    } catch (...) { return FALSE; }
}
GstPadProbeReturn collectOnBuffer(GstPad* pad, GstPadProbeInfo*, gpointer user) {
    auto& context = *static_cast<Context*>(user);
    if (context.invoked.exchange(true)) return GST_PAD_PROBE_REMOVE;
    // Run on the demuxer's streaming thread, avoiding a concurrent walk of
    // its private, lazily populated sample table.
    GstElement* element = gst_pad_get_parent_element(pad);
    FILE* file = std::fopen(context.output, "w");
    if (element && file) {
        if (context.textCapture && std::getenv("PLAYBACK_TEST_TEXT_CHUNK_CAPTURE") && !context.textCapture->snapshot()) {
            if (!context.chunkWaiting.exchange(true)) context.chunkStartFrames = context.videoFrames.load();
            std::fclose(file);
            gst_object_unref(element);
            context.invoked = false;
            return GST_PAD_PROBE_OK;
        }
        if (context.textCapture && std::getenv("PLAYBACK_TEST_TEXT_CHUNK_CAPTURE") && context.chunkWaiting.load()) {
            std::printf("TEXT_CHUNK_VIDEO_FRAMES start=%u completed=%u\n",
                context.chunkStartFrames.load(), context.videoFrames.load());
        }
        if (std::getenv("PLAYBACK_TEST_TEXT_CURSOR")) {
            SessionTextIndex cursorIndex(1);
            PlaybackSessionTextCursor cursor{};
            PlaybackSessionTextCursorResult result = PLAYBACK_TEXT_CURSOR_MORE;
            gint64 maxUs = 0;
            unsigned chunks = 0;
            while (result == PLAYBACK_TEXT_CURSOR_MORE && chunks < 1000) {
                const gint64 started = g_get_monotonic_time();
                result = playback_probe_qtdemux_text_cursor(element, &cursor, 256, appendCursorSample, &cursorIndex);
                maxUs = std::max(maxUs, g_get_monotonic_time() - started);
                ++chunks;
            }
            if (result == PLAYBACK_TEXT_CURSOR_NOT_READY) {
                std::fclose(file);
                gst_object_unref(element);
                context.invoked = false;
                return GST_PAD_PROBE_OK;
            }
            const bool built = cursorIndex.seal(result == PLAYBACK_TEXT_CURSOR_COMPLETE);
            CursorComparison comparison{&cursorIndex};
            const bool equivalent = built && context.textIndex && context.textIndex(element, compareCursorSample, &comparison) &&
                comparison.matches == cursorIndex.sampleCount();
            check(equivalent, "incremental text index matches every sample in the full walk");
            std::printf("TEXT_CURSOR_TIMING chunks=%u samples=%zu max_us=%lld budget=256\n",
                chunks, comparison.matches, static_cast<long long>(maxUs));
            std::puts("PASS incremental text cursor matches full index");
        }
        Sink sink{file, &context};
        const gint64 start = g_get_monotonic_time();
        context.success = context.index(element, saveSample, &sink);
        context.extractionUs = g_get_monotonic_time() - start;
        if (context.success && std::getenv("PLAYBACK_TEST_TEXT_INDEX")) {
            const char* position = std::getenv("PLAYBACK_TEST_TEXT_POSITION_MS");
            const char* expected = std::getenv("PLAYBACK_TEST_TEXT_EXPECTED_COUNT");
            const gint64 target = position ? g_ascii_strtoll(position, nullptr, 10) * GST_MSECOND : -1;
            SessionTextIndex index(1);
            std::vector<std::string> streams;
            TextSelection selection{&context.textSamples, target, &index, &streams};
            const bool indexed = context.textIndex && context.textIndex(element, selectTextSample, &selection);
            const bool sealed = index.seal(indexed);
            if (std::getenv("PLAYBACK_TEST_TEXT_INDEX_REJECTION") &&
                (!indexed || !sealed || streams.size() != 2 ||
                 !expected || context.textSamples.size() != g_ascii_strtoull(expected, nullptr, 10)))
                std::fprintf(stderr, "TEXT_INDEX_RESULT entry=%d indexed=%d sealed=%d streams=%zu matches=%zu expected=%s target=%lld\n",
                    context.textIndex != nullptr, indexed, sealed, streams.size(), context.textSamples.size(), expected ? expected : "missing",
                    static_cast<long long>(target));
            context.success = position && expected && sealed && streams.size() == 2 &&
                context.textSamples.size() == g_ascii_strtoull(expected, nullptr, 10);
            if (context.success) {
                for (const auto& stream : streams) {
                    SessionTextIndex::Sample selected{};
                    const auto found = index.find(1, stream, target, selected);
                    const auto actual = std::find_if(context.textSamples.begin(), context.textSamples.end(),
                        [&](const TextSample& value) { return value.streamId == stream; });
                    if ((actual == context.textSamples.end() && found != SessionTextIndex::Result::Gap) ||
                        (actual != context.textSamples.end() && (found != SessionTextIndex::Result::Found ||
                         selected.offset != actual->offset || selected.size != actual->size)) ||
                        index.find(2, stream, target, selected) != SessionTextIndex::Result::Unknown) {
                        context.success = false; break;
                    }
                }
            }
            if (context.success) {
                for (const auto& sample : context.textSamples)
                    std::printf("TEXT_SAMPLE track=%u stream=%s offset=%llu size=%u start_ns=%lld end_ns=%lld\n",
                        sample.trackId, sample.streamId.c_str(), static_cast<unsigned long long>(sample.offset), sample.size,
                        static_cast<long long>(sample.start), static_cast<long long>(sample.end));
                std::printf("PASS text sample lookup count=%zu\n", context.textSamples.size());
            }
            if (context.success && std::getenv("PLAYBACK_TEST_TEXT_LOOKUP_TIMING")) {
                for (const auto& sample : context.textSamples) {
                    TextLookup lookup{&sample, target, 0};
                    const gint64 lookupStart = g_get_monotonic_time();
                    const bool found = context.textIndex(element, lookupTextSample, &lookup);
                    const gint64 elapsed = g_get_monotonic_time() - lookupStart;
                    if (!found || lookup.matches != 1) { context.success = false; break; }
                    std::printf("TEXT_LOOKUP_TIMING track=%u elapsed_us=%lld\n", sample.trackId,
                        static_cast<long long>(elapsed));
                }
            }
            if (context.success && std::getenv("PLAYBACK_TEST_TEXT_BUFFER_TIMING")) {
                std::vector<BufferedTextTrack> tracks;
                const gint64 bufferStart = g_get_monotonic_time();
                const bool buffered = context.textIndex(element, bufferTextSample, &tracks);
                const gint64 bufferElapsed = g_get_monotonic_time() - bufferStart;
                const gint64 buildStart = g_get_monotonic_time();
                SessionTextIndex bufferedIndex(1);
                bool built = buffered;
                size_t count = 0;
                for (const auto& track : tracks) {
                    for (const auto& sample : track.samples) {
                        if (!bufferedIndex.append(track.id, track.stream, sample)) { built = false; break; }
                        ++count;
                    }
                    if (!built) break;
                }
                built = bufferedIndex.seal(built);
                const gint64 buildElapsed = g_get_monotonic_time() - buildStart;
                for (const auto& sample : context.textSamples) {
                    SessionTextIndex::Sample selected{};
                    if (!built || bufferedIndex.find(1, sample.streamId, target, selected) != SessionTextIndex::Result::Found ||
                        selected.offset != sample.offset || selected.size != sample.size) { built = false; break; }
                }
                if (!built) context.success = false;
                else std::printf("TEXT_BUFFER_TIMING samples=%zu buffer_us=%lld build_us=%lld\n", count,
                    static_cast<long long>(bufferElapsed), static_cast<long long>(buildElapsed));
            }
        }
        if (context.success && context.network) {
            try {
                std::vector<SessionTimelineMap::ByteRange> cached;
                guint64 snapshotRevision = 0, currentRevision = 0;
                if (!playback_probe_snapshot_ranges(saveRange, &cached, &snapshotRevision)) context.success = false;
                else {
                    const auto ranges = SessionTimelineMap::calculate(
                        context.videoSamples, &context.audioSamples, 1, cached);
                    context.timelineRanges = ranges.size();
                    if (!playback_probe_current_revision(&currentRevision)) context.success = false;
                    std::printf("CACHE_REVISION snapshot=%llu current=%llu stale=%d\n",
                                static_cast<unsigned long long>(snapshotRevision),
                                static_cast<unsigned long long>(currentRevision), snapshotRevision != currentRevision);
                    for (const auto& range : ranges)
                        std::printf("CACHE_TIME start_ns=%lld end_ns=%lld\n",
                                    static_cast<long long>(range.startNs), static_cast<long long>(range.endNs));
                    std::fflush(stdout);
                }
            } catch (...) { context.success = false; }
        }
    }
    if (file) std::fclose(file);
    if (element) gst_object_unref(element);
    if (!context.success && std::getenv("PLAYBACK_TEST_TEXT_INDEX")) {
        context.videoSamples.clear(); context.audioSamples.clear(); context.textSamples.clear();
        context.video = 0; context.audio = 0; context.invoked = false;
        return GST_PAD_PROBE_OK; // Other text pads may not have published stream IDs yet.
    }
    context.done = true;
    return GST_PAD_PROBE_REMOVE;
}
struct AvcObservation {
    Context* context;
    GstSegment segment;
    bool hasSegment = false;
    explicit AvcObservation(Context* owner) : context(owner) { gst_segment_init(&segment, GST_FORMAT_TIME); }
};
void destroyAvcObservation(gpointer user) { delete static_cast<AvcObservation*>(user); }
GstPadProbeReturn observeAvcBuffer(GstPad* pad, GstPadProbeInfo* info, gpointer user) {
    auto& observation = *static_cast<AvcObservation*>(user);
    auto& context = *observation.context;
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            const GstSegment* segment = nullptr;
            gst_event_parse_segment(event, &segment);
            observation.hasSegment = segment && segment->format == GST_FORMAT_TIME;
            if (observation.hasSegment) gst_segment_copy_into(segment, &observation.segment);
        }
        return GST_PAD_PROBE_OK;
    }
    GstCaps* caps = gst_pad_get_current_caps(pad);
    if (!caps || gst_caps_is_empty(caps)) { if (caps) gst_caps_unref(caps); return GST_PAD_PROBE_OK; }
    const GstStructure* structure = gst_caps_get_structure(caps, 0);
    if (!structure || !gst_structure_has_name(structure, "video/x-h264")) {
        gst_caps_unref(caps);
        return GST_PAD_PROBE_REMOVE;
    }
    if (!context.done.load()) { gst_caps_unref(caps); return GST_PAD_PROBE_OK; }
    GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
    if (!buffer || GST_BUFFER_FLAG_IS_SET(buffer, GST_BUFFER_FLAG_DELTA_UNIT)) {
        gst_caps_unref(caps);
        return GST_PAD_PROBE_OK;
    }
    const char* format = gst_structure_get_string(structure, "stream-format");
    const GValue* value = gst_structure_get_value(structure, "codec_data");
    GstBuffer* config = value && GST_VALUE_HOLDS_BUFFER(value) ? gst_value_get_buffer(value) : nullptr;
    GstMapInfo configMap{};
    unsigned width = 0;
    if (format && g_str_equal(format, "avc") && config && gst_buffer_map(config, &configMap, GST_MAP_READ)) {
        width = SessionAvcAccessUnit::nalLengthBytes(configMap.data, configMap.size);
        gst_buffer_unmap(config, &configMap);
    }
    GstMapInfo map{};
    auto classification = SessionAvcAccessUnit::Result::Unknown;
    if (width && buffer && gst_buffer_map(buffer, &map, GST_MAP_READ)) {
        classification = SessionAvcAccessUnit::classify(map.data, map.size, width);
        gst_buffer_unmap(buffer, &map);
    }
    size_t matches = 0;
    const guint64 pts = buffer ? GST_BUFFER_PTS(buffer) : GST_CLOCK_TIME_NONE;
    const guint64 streamTime = observation.hasSegment && pts != GST_CLOCK_TIME_NONE ?
        gst_segment_to_stream_time(&observation.segment, GST_FORMAT_TIME, pts) : GST_CLOCK_TIME_NONE;
    const size_t size = buffer ? gst_buffer_get_size(buffer) : 0;
    for (const auto& sample : context.videoSamples)
        if (streamTime != GST_CLOCK_TIME_NONE && sample.startNs >= 0 &&
            static_cast<guint64>(sample.startNs) == streamTime && sample.size == size && sample.randomAccess) ++matches;
    const bool matched = width == 4 && classification == SessionAvcAccessUnit::Result::Idr && matches == 1;
    if (!context.avcObserved.load()) context.avcMatched = matched;
    if (classification == SessionAvcAccessUnit::Result::Idr && streamTime != GST_CLOCK_TIME_NONE && !matched)
        ++context.avcMismatches;
    if (matched && streamTime == 20 * GST_SECOND) context.avcPhaseMask.fetch_or(1);
    if (matched && streamTime == 220 * GST_SECOND) context.avcPhaseMask.fetch_or(2);
    std::printf("AVC_OBSERVE pts_ns=%llu stream_ns=%llu segment_start_ns=%llu segment_time_ns=%llu bytes=%zu length_width=%u classification=%d index_matches=%zu\n",
        static_cast<unsigned long long>(pts), static_cast<unsigned long long>(streamTime),
        static_cast<unsigned long long>(observation.segment.start), static_cast<unsigned long long>(observation.segment.time),
        size, width, static_cast<int>(classification), matches);
    std::fflush(stdout);
    context.avcObserved = true;
    gst_caps_unref(caps);
    return GST_PAD_PROBE_OK;
}
void onPad(GstElement*, GstPad* pad, gpointer user) {
    gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, collectOnBuffer, user, nullptr);
    if (static_cast<Context*>(user)->observeAvc) {
        auto* observation = new AvcObservation(static_cast<Context*>(user));
        gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
            GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM), observeAvcBuffer, observation, destroyAvcObservation);
    }
}
void onElement(GstBin*, GstBin*, GstElement* element, gpointer user) {
    auto& context = *static_cast<Context*>(user);
    if (G_TYPE_CHECK_INSTANCE_TYPE(element, playback_probe_download_buffer_get_type())) {
        ++context.caches;
        playback_probe_bind_element(element);
    }
    auto* factory = gst_element_get_factory(element);
    const bool productionDemux = context.productionIndex && factory &&
        g_strcmp0(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "qtdemux") == 0;
    if (productionDemux || (!context.productionIndex &&
        G_TYPE_CHECK_INSTANCE_TYPE(element, playback_probe_qtdemux_get_type()))) {
        if (context.textCapture) context.textCapture->attach(element);
        g_signal_connect(element, "pad-added", G_CALLBACK(onPad), user);
    }
}

GstStructure* identityHeaders(const char* uri, unsigned status, const char* range,
                              const char* contentRange, const char* etag, const char* length) {
    auto* request = gst_structure_new_empty("request-headers");
    auto* response = gst_structure_new_empty("response-headers");
    if (range) gst_structure_set(request, "Range", G_TYPE_STRING, range, nullptr);
    if (contentRange) gst_structure_set(response, "Content-Range", G_TYPE_STRING, contentRange, nullptr);
    if (etag) gst_structure_set(response, "ETag", G_TYPE_STRING, etag, nullptr);
    if (length) gst_structure_set(response, "Content-Length", G_TYPE_STRING, length, nullptr);
    auto* result = gst_structure_new("http-headers", "uri", G_TYPE_STRING, uri,
        "http-status-code", G_TYPE_UINT, status, "request-headers", GST_TYPE_STRUCTURE, request,
        "response-headers", GST_TYPE_STRUCTURE, response, nullptr);
    gst_structure_free(request); gst_structure_free(response);
    return result;
}
void probeTextOrigin(const char* uri) {
    SessionTextOrigin origin(uri);
    auto* response = identityHeaders(uri, 200, nullptr, nullptr, "\"version-1\"", "1000");
    check(origin.observe(response) && origin.ready() && origin.size() == 1000 &&
          origin.etag() == "\"version-1\"", "source identity from full HTTP response");
    gst_structure_free(response);
    origin.requireNewResponse();
    check(!origin.ready(), "rebuilt source must not inherit old response readiness");
    response = identityHeaders("http://unrelated.invalid/other", 200, nullptr, nullptr, "\"version-1\"", "1000");
    check(!origin.observe(response) && !origin.ready(), "unrelated response cannot validate rebuilt source");
    gst_structure_free(response);
    response = identityHeaders(uri, 206, "bytes=100-199", "bytes 100-199/1000", "\"version-1\"", "100");
    check(origin.observe(response) && origin.ready(), "matching response revalidates rebuilt source");
    gst_structure_free(response);
    origin.requireNewResponse();
    response = identityHeaders(uri, 206, "bytes=200-299", "bytes 200-299/1000", "\"version-2\"", "100");
    check(!origin.observe(response) && !origin.ready() && origin.changed(), "changed rebuilt source invalidates identity");
    gst_structure_free(response);
    SessionTextOrigin bad(uri);
    response = identityHeaders(uri, 200, nullptr, nullptr, "W/\"version-1\"", "1000");
    check(!bad.observe(response) && !bad.ready(), "weak validator cannot establish text identity");
    gst_structure_free(response);
    SessionTextOrigin downgraded(uri);
    response = identityHeaders(uri, 200, nullptr, nullptr, "\"version-1\"", "1000");
    check(downgraded.observe(response), "strong identity before rebuild");
    gst_structure_free(response);
    downgraded.requireNewResponse();
    response = identityHeaders(uri, 200, nullptr, nullptr, "W/\"version-1\"", "1000");
    check(!downgraded.observe(response) && !downgraded.ready() && !downgraded.changed(),
          "weak rebuilt response is unknown, not a confirmed source change");
    gst_structure_free(response);
    SessionTextOrigin overflow(uri);
    response = identityHeaders(uri, 200, nullptr, nullptr, "\"version-1\"", "18446744073709551616");
    check(!overflow.observe(response) && !overflow.ready(), "overflow entity length is rejected");
    gst_structure_free(response);
    std::puts("PASS text origin identity validation");
}

#ifdef PLAYBACK_TEST_FETCH_WORKER
void probeTextRangeWorker(const char* uri, const std::vector<TextSample>& samples) {
    using Worker = SessionTextFetchWorker;
    check(samples.size() == 2, "two text samples available for worker");
    const char* totalText = std::getenv("PLAYBACK_TEST_TEXT_TOTAL");
    check(totalText && *totalText, "fixture length supplied to worker");
    const uint64_t total = g_ascii_strtoull(totalText, nullptr, 10);
    Worker worker(makeSessionTextFetchTransport());
    auto request = [&](const TextSample& sample) {
        return Worker::Request{uri, "\"fixture-v1\"", total, sample.offset, sample.size};
    };
    auto waitResult = [&](uint64_t revision) {
        Worker::Result result;
        const gint64 deadline = g_get_monotonic_time() + 8 * G_TIME_SPAN_SECOND;
        do {
            result = worker.snapshot();
            if (result.revision == revision && result.status != Worker::Status::Pending) break;
            g_usleep(10 * 1000);
        } while (g_get_monotonic_time() < deadline);
        return result;
    };
    const char* fault = std::getenv("PLAYBACK_TEST_TEXT_RANGE_FAULT");
    TextSample sample = samples[0];
    auto revision = worker.start(request(sample));
    check(revision != 0, "start worker request");
    if (fault && (g_str_equal(fault, "stall") || g_str_equal(fault, "replace"))) {
        // The controlled server withholds the first range response body for 3s.
        g_usleep(500 * 1000);
        check(worker.snapshot().status == Worker::Status::Pending, "first worker request remains pending");
        const gint64 started = g_get_monotonic_time();
        if (g_str_equal(fault, "stall")) {
            worker.cancel();
            check(g_get_monotonic_time() - started < 500 * 1000, "cancel returns without waiting for network teardown");
            worker.shutdown();
            check(worker.snapshot().status == Worker::Status::Idle, "cancelled request has no result");
            std::printf("PASS cancelled stalled text range elapsed_ms=%lld\n", static_cast<long long>((g_get_monotonic_time() - started) / 1000));
            return;
        }
        sample = samples[1];
        revision = worker.start(request(sample));
        check(revision != 0 && g_get_monotonic_time() - started < 500 * 1000,
            "replacement returns without waiting for network teardown");
    }
    auto result = waitResult(revision);
    if (fault && !g_str_equal(fault, "replace")) {
        const bool inconsistent = g_str_equal(fault, "changed-etag") ||
            g_str_equal(fault, "ignored-changed-etag") || g_str_equal(fault, "length-conflict");
        check(result.revision == revision && result.status == (inconsistent ? Worker::Status::Inconsistent : Worker::Status::Rejected) &&
              result.data.empty(), "worker classifies unsafe response without publishing bytes");
        if (inconsistent) std::puts("PASS detected inconsistent text response");
        else std::printf("PASS rejected text range fault=%s\n", fault);
        worker.shutdown();
        return;
    }
    check(result.revision == revision && result.status == Worker::Status::Complete && result.data.size() == sample.size,
        "worker delivered exact sample");
    if (fault && g_str_equal(fault, "replace")) {
        const auto expected = result.data;
        g_usleep(3200 * 1000);
        result = worker.snapshot();
        check(result.revision == revision && result.status == Worker::Status::Complete && result.data == expected,
            "late original response cannot replace newer sample");
    }
    std::printf("TEXT_RANGE offset=%llu size=%u hex=", static_cast<unsigned long long>(sample.offset), sample.size);
    for (auto byte : result.data) std::printf("%02x", byte);
    std::puts(fault && g_str_equal(fault, "replace") ? "\nPASS replaced stalled text range" : "\nPASS isolated bounded text range");
    worker.shutdown();
}
#endif

void probeTextRange(const char* uri, const std::vector<TextSample>& samples) {
#ifdef PLAYBACK_TEST_FETCH_WORKER
    if (std::getenv("PLAYBACK_TEST_TEXT_WORKER")) { probeTextRangeWorker(uri, samples); return; }
#endif
    probeTextOrigin(uri);
    check(samples.size() == 2, "two text samples available");
    TextSample textSample = samples[0];
    const char* totalText = std::getenv("PLAYBACK_TEST_TEXT_TOTAL");
    check(totalText && *totalText, "fixture length supplied to range probe");
    SessionTextRangeFetch fetch;
    SessionTextRangeFetch::Request request{uri, "\"fixture-v1\"", g_ascii_strtoull(totalText, nullptr, 10),
        textSample.offset, textSample.size};
    auto weakRequest = request;
    weakRequest.strongEtag = "W/\"fixture-v1\"";
    check(!fetch.start(std::move(weakRequest)), "weak source identity cannot start an independent request");
    check(fetch.start(std::move(request)), "start bounded text request");
    const char* fault = std::getenv("PLAYBACK_TEST_TEXT_RANGE_FAULT");
    auto status = SessionTextRangeFetch::Status::Pending;
    const gint64 deadline = g_get_monotonic_time() + 8 * G_TIME_SPAN_SECOND;
    while (status == SessionTextRangeFetch::Status::Pending && g_get_monotonic_time() < deadline) {
        status = fetch.poll();
        if (fault && (g_str_equal(fault, "stall") || g_str_equal(fault, "replace")) && fetch.headersAccepted()) break;
        if (status == SessionTextRangeFetch::Status::Pending) g_usleep(10 * 1000);
    }
    if (fault && g_str_equal(fault, "replace")) {
        check(status == SessionTextRangeFetch::Status::Pending && fetch.headersAccepted(), "first text request is stalled");
        textSample = samples[1];
        SessionTextRangeFetch::Request replacement{uri, "\"fixture-v1\"", g_ascii_strtoull(totalText, nullptr, 10),
            textSample.offset, textSample.size};
        check(fetch.start(std::move(replacement)), "replace stalled text request");
        status = SessionTextRangeFetch::Status::Pending;
        const gint64 replacementDeadline = g_get_monotonic_time() + 8 * G_TIME_SPAN_SECOND;
        while (status == SessionTextRangeFetch::Status::Pending && g_get_monotonic_time() < replacementDeadline) {
            status = fetch.poll();
            if (status == SessionTextRangeFetch::Status::Pending) g_usleep(10 * 1000);
        }
        check(status == SessionTextRangeFetch::Status::Complete && fetch.data().size() == textSample.size,
              "replacement text request completes");
        const auto expected = fetch.data();
        g_usleep(3200 * 1000);
        check(fetch.poll() == SessionTextRangeFetch::Status::Complete && fetch.data() == expected,
              "cancelled old response cannot replace newer result");
        std::printf("TEXT_RANGE offset=%llu size=%u hex=", static_cast<unsigned long long>(textSample.offset), textSample.size);
        for (auto byte : fetch.data()) std::printf("%02x", byte);
        std::puts("\nPASS replaced stalled text range");
        return;
    }
    if (fault && g_str_equal(fault, "stall")) {
        check(status == SessionTextRangeFetch::Status::Pending && fetch.headersAccepted(), "stalled text response has valid headers");
        g_usleep(200 * 1000);
        const gint64 stopStarted = g_get_monotonic_time();
        fetch.cancel();
        const gint64 elapsed = g_get_monotonic_time() - stopStarted;
        check(elapsed < 2 * G_TIME_SPAN_SECOND, "cancel stalled text request promptly");
        check(fetch.poll() == SessionTextRangeFetch::Status::Idle && fetch.data().empty(),
              "cancelled stalled response must not publish subtitle data");
        std::printf("PASS cancelled stalled text range elapsed_ms=%lld\n", static_cast<long long>(elapsed / 1000));
        return;
    }
    if (fault && *fault) {
        const bool inconsistent = g_str_equal(fault, "changed-etag") ||
            g_str_equal(fault, "ignored-changed-etag") || g_str_equal(fault, "length-conflict");
        const auto expected = inconsistent ?
            SessionTextRangeFetch::Status::Inconsistent : SessionTextRangeFetch::Status::Rejected;
        check(status == expected && fetch.data().empty(),
              "bad or changed range response must be classified before accepting any sample");
        if (inconsistent) std::puts("PASS detected inconsistent text response");
        else std::printf("PASS rejected text range fault=%s\n", fault);
        return;
    }
    check(status == SessionTextRangeFetch::Status::Complete && fetch.data().size() == textSample.size,
          "bounded response has exact sample length");
    std::printf("TEXT_RANGE offset=%llu size=%u hex=", static_cast<unsigned long long>(textSample.offset), textSample.size);
    for (auto byte : fetch.data()) std::printf("%02x", byte);
    std::puts("\nPASS isolated bounded text range");
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SessionQTDemuxProbe_nativeRun(JNIEnv* env, jclass, jstring input, jstring output) {
    const char* inputPath = env->GetStringUTFChars(input, nullptr);
    const char* outputPath = env->GetStringUTFChars(output, nullptr);
    check(inputPath && outputPath, "arguments");
    gst_init(nullptr, nullptr);
    const bool productionIndex = std::getenv("PLAYBACK_TEST_PRODUCTION_INDEX") != nullptr;
    GstRegistry* registry = gst_registry_get();
    GstPluginFeature* original = nullptr;
    if (!productionIndex) {
        original = gst_registry_lookup_feature(registry, "qtdemux");
        if (original) { gst_registry_remove_feature(registry, original); gst_object_unref(original); }
        check(gst_element_register(nullptr, "qtdemux", GST_RANK_PRIMARY, playback_probe_qtdemux_get_type()),
              "register isolated MP4 demuxer");
    }
    const bool network = std::strncmp(inputPath, "http://", 7) == 0;
    if (network) {
        original = gst_registry_lookup_feature(registry, "downloadbuffer");
        if (original) { gst_registry_remove_feature(registry, original); gst_object_unref(original); }
        check(gst_element_register(nullptr, "downloadbuffer", GST_RANK_NONE,
                                   playback_probe_download_buffer_get_type()), "register isolated cache");
    }
    GstElement* player = gst_element_factory_make("playbin", nullptr);
    GstElement* video = gst_element_factory_make("fakesink", nullptr);
    GstElement* audio = gst_element_factory_make("fakesink", nullptr);
    check(player && video && audio, "create player and fake outputs");
    Context context; context.output = outputPath; context.network = network;
    if (std::getenv("PLAYBACK_TEST_TEXT_CAPTURE")) context.textCapture = std::make_shared<SessionTextIndexCapture>(1);
    context.observeAvc = std::getenv("PLAYBACK_TEST_AVC_OBSERVE") != nullptr;
    context.productionIndex = productionIndex;
    context.index = productionIndex ? reinterpret_cast<decltype(context.index)>(
        dlsym(RTLD_DEFAULT, "playback_session_qtdemux_index")) : playback_probe_qtdemux_index;
    if (std::getenv("PLAYBACK_TEST_TEXT_INDEX"))
        context.textIndex = productionIndex ? reinterpret_cast<decltype(context.textIndex)>(
            dlsym(RTLD_DEFAULT, "playback_session_qtdemux_text_index")) : playback_probe_qtdemux_text_index;
    check(context.index != nullptr, "requested index entry exists in loaded artifact");
    context.guarded = network && std::getenv("PLAYBACK_TEST_GUARDED");
    if (context.guarded) {
        check(playback_probe_start_session(), "create guarded cache session");
        g_signal_connect(player, "source-setup", G_CALLBACK(observeSource), &context);
    }
    g_signal_connect(player, "deep-element-added", G_CALLBACK(onElement), &context);
    g_object_set(video, "signal-handoffs", TRUE, nullptr);
    g_signal_connect(video, "handoff", G_CALLBACK(countVideo), &context);
    g_object_set(video, "sync", TRUE, nullptr);
    g_object_set(audio, "sync", TRUE, nullptr);
    gchar* uri = network ? g_strdup(inputPath) : gst_filename_to_uri(inputPath, nullptr);
    check(uri, "create local file URI");
    if (network) {
        guint flags = 0;
        g_object_get(player, "flags", &flags, nullptr);
        g_object_set(player, "flags", flags | (1u << 7), nullptr);
    }
    g_object_set(player, "uri", uri, "video-sink", video, "audio-sink", audio, nullptr);
    g_free(uri);
    check(gst_element_set_state(player, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE, "start playback");
    GstBus* bus = gst_element_get_bus(player);
    if (std::getenv("PLAYBACK_TEST_TEXT_CHUNK_STOP")) {
        const gint64 pendingDeadline = g_get_monotonic_time() + 10 * G_TIME_SPAN_SECOND;
        while (context.videoFrames.load() < 2 && g_get_monotonic_time() < pendingDeadline) g_usleep(10 * 1000);
        check(context.videoFrames.load() >= 2 && context.textCapture && !context.textCapture->snapshot(),
              "video must advance while subtitle capture remains unpublished");
        std::weak_ptr<SessionTextIndexCapture> owner = context.textCapture;
        const gint64 started = g_get_monotonic_time();
        check(gst_element_set_state(player, GST_STATE_NULL) != GST_STATE_CHANGE_FAILURE, "stop pending text capture");
        gst_object_unref(bus);
        gst_object_unref(player);
        context.textCapture.reset();
        const gint64 released = g_get_monotonic_time() - started;
        check(owner.expired() && released < 3 * G_TIME_SPAN_SECOND, "pending capture must release without waiting for indexing");
        env->ReleaseStringUTFChars(input, inputPath);
        env->ReleaseStringUTFChars(output, outputPath);
        std::printf("PASS stopped pending text capture frames=%u release_us=%lld\n",
            context.videoFrames.load(), static_cast<long long>(released));
        std::fflush(stdout);
        return 0;
    }
    const gint64 deadline = g_get_monotonic_time() + 20 * G_TIME_SPAN_SECOND;
    while (!context.done.load() && g_get_monotonic_time() < deadline) {
        GstMessage* message = gst_bus_timed_pop_filtered(bus, 100 * GST_MSECOND,
            static_cast<GstMessageType>(GST_MESSAGE_ERROR | GST_MESSAGE_EOS));
        if (message) { gst_message_unref(message); check(false, "playback error or EOS before index"); }
    }
    const bool done = context.done.load();
    const bool success = context.success.load();
    check(done && success && context.video && context.audio, "extract complete audio/video index");
    if (context.textCapture) {
        std::shared_ptr<const SessionTextIndex> snapshot;
        const char* position = std::getenv("PLAYBACK_TEST_TEXT_POSITION_MS");
        const gint64 target = position ? g_ascii_strtoll(position, nullptr, 10) * GST_MSECOND : -1;
        const gint64 captureDeadline = g_get_monotonic_time() + 5 * G_TIME_SPAN_SECOND;
        while (!(snapshot = context.textCapture->snapshot()) && g_get_monotonic_time() < captureDeadline)
            g_usleep(10 * 1000);
        check(snapshot && context.textSamples.size() == 2, "capture source-owned text index");
        for (const auto& expected : context.textSamples) {
            SessionTextIndex::Sample result{};
            check(snapshot->find(1, expected.streamId, target, result) == SessionTextIndex::Result::Found &&
                  result.offset == expected.offset && result.size == expected.size &&
                  snapshot->find(2, expected.streamId, target, result) == SessionTextIndex::Result::Unknown,
                  "captured index matches track and source identity");
        }
        std::puts("PASS captured source-owned text index");
    }
    if (network && std::getenv("PLAYBACK_TEST_TEXT_RANGE")) {
        check(context.textSamples.size() == 2, "text samples available for bounded request");
        const bool whilePlaying = std::getenv("PLAYBACK_TEST_TEXT_RANGE_PLAYBACK") != nullptr;
        if (whilePlaying) {
            const gint64 initialDeadline = g_get_monotonic_time() + 15 * G_TIME_SPAN_SECOND;
            while (!context.videoFrames.load() && g_get_monotonic_time() < initialDeadline)
                g_usleep(10 * 1000);
            check(context.videoFrames.load() > 0, "main video has started before seek");
            const unsigned previous = context.videoFrames.load();
            check(gst_element_seek_simple(player, GST_FORMAT_TIME,
                static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
                220 * GST_SECOND), "seek main video independently of subtitle request");
            const gint64 frameDeadline = g_get_monotonic_time() + 15 * G_TIME_SPAN_SECOND;
            while (g_get_monotonic_time() < frameDeadline &&
                   (context.videoFrames.load() <= previous || context.videoPts.load() < 220 * GST_SECOND ||
                    context.videoPts.load() >= 223 * GST_SECOND)) g_usleep(10 * 1000);
            check(context.videoFrames.load() > previous && context.videoPts.load() >= 220 * GST_SECOND &&
                  context.videoPts.load() < 223 * GST_SECOND, "main video reaches requested position");
        }
        const unsigned beforeRange = context.videoFrames.load();
        probeTextRange(inputPath, context.textSamples);
        if (whilePlaying) {
            const gint64 advanceDeadline = g_get_monotonic_time() + 3 * G_TIME_SPAN_SECOND;
            while (g_get_monotonic_time() < advanceDeadline && context.videoFrames.load() <= beforeRange)
                g_usleep(10 * 1000);
            check(context.videoFrames.load() > beforeRange, "main video continues after independent subtitle request");
            std::puts("PASS main video seek and independent subtitle request");
        }
    }
    if (context.observeAvc) {
        const gint64 observeDeadline = g_get_monotonic_time() + 3 * G_TIME_SPAN_SECOND;
        while (!context.avcObserved.load() && g_get_monotonic_time() < observeDeadline) g_usleep(10 * 1000);
        check(context.avcObserved && context.avcMatched, "encoded AVC IDR matches exactly one index sample");
        std::puts("PASS AVC encoded buffer matches container index");
    }
    check(!network || context.caches > 0, "network playback used isolated download cache");
    const bool phases = network && std::getenv("PLAYBACK_TEST_PHASES");
    // In the slow-source phase test the very first decoded buffer can precede
    // completion of an entire GOP, so an empty initial range is valid there.
    if (!phases) check(!network || context.timelineRanges > 0, "actual cached snapshot produces a candidate timeline");
    if (phases) {
        const gint64 firstFrameDeadline = g_get_monotonic_time() + 20 * G_TIME_SPAN_SECOND;
        while (!context.videoFrames.load() && g_get_monotonic_time() < firstFrameDeadline) {
            GstMessage* msg = gst_bus_timed_pop_filtered(bus, 100 * GST_MSECOND,
                static_cast<GstMessageType>(GST_MESSAGE_ERROR | GST_MESSAGE_EOS));
            if (msg) { gst_message_unref(msg); check(false, "playback error before test seeks"); }
        }
        check(context.videoFrames.load() > 0, "initial video frame observed before seeks");
        auto seek = [&](int target) {
            const unsigned previous = context.videoFrames.load();
            check(gst_element_seek_simple(player, GST_FORMAT_TIME,
                  static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
                  gint64(target) * GST_SECOND), "seek to test position");
            const gint64 limit = g_get_monotonic_time() + 20 * G_TIME_SPAN_SECOND;
            while (g_get_monotonic_time() < limit) {
                GstMessage* msg = gst_bus_timed_pop_filtered(bus, 100 * GST_MSECOND,
                    static_cast<GstMessageType>(GST_MESSAGE_ERROR | GST_MESSAGE_EOS));
                if (msg) { gst_message_unref(msg); check(false, "playback error during test seek"); }
                const auto pts = context.videoPts.load();
                if (context.videoFrames.load() > previous && pts != GST_CLOCK_TIME_NONE &&
                    pts >= guint64(target) * GST_SECOND && pts < guint64(target + 3) * GST_SECOND) return;
            }
            check(false, "target video frame not observed");
        };
        auto snapshot = [&]() {
            for (unsigned attempt = 0; attempt < 12; ++attempt) {
                std::vector<SessionTimelineMap::ByteRange> bytes;
                guint64 revision = 0;
                check(playback_probe_snapshot_ranges(saveRange, &bytes, &revision), "read real cache ranges");
                auto ranges = SessionTimelineMap::calculate(context.videoSamples, &context.audioSamples, 1, bytes);
                guint64 current = 0;
                check(playback_probe_current_revision(&current), "read cache revision");
                std::printf("PHASE_SNAPSHOT revision=%llu current=%llu\n", static_cast<unsigned long long>(revision),
                            static_cast<unsigned long long>(current));
                if (revision != current) { g_usleep(50 * 1000); continue; }
                for (const auto& range : ranges)
                    std::printf("PHASE_RANGE start_ns=%lld end_ns=%lld\n", static_cast<long long>(range.startNs),
                                static_cast<long long>(range.endNs));
                std::fflush(stdout);
                return ranges;
            }
            check(false, "no stable cache snapshot during mapping");
            return std::vector<SessionTimelineMap::TimeRange>{};
        };
        auto includes = [](const std::vector<SessionTimelineMap::TimeRange>& ranges, int seconds) {
            const gint64 point = gint64(seconds) * GST_SECOND;
            for (const auto& range : ranges) if (range.startNs <= point && range.endNs > point) return true;
            return false;
        };
        const SessionTimelineMap::Sample* watched = nullptr;
        for (const auto& sample : context.videoSamples)
            if (sample.randomAccess && sample.startNs == 20'000'000'000LL) { watched = &sample; break; }
        check(watched != nullptr, "fixture has an independent video sample at A");
        playback_probe_watch_range(watched->offset, watched->offset + watched->size);
        playback_probe_set_phase(1);
        seek(20);
        check(playback_probe_watched_first_hit(), "observe the selected A sample in cache");
        g_usleep(2 * G_USEC_PER_SEC);
        check(includes(snapshot(), 20), "A snapshot includes target");
        playback_probe_set_phase(2);
        seek(220);
        g_usleep(2 * G_USEC_PER_SEC);
        const auto both = snapshot();
        check(includes(both, 20) && includes(both, 220), "A and B coexist in actual cache snapshot");
        playback_probe_set_phase(3);
        seek(20);
        check(playback_probe_watched_return_hit() && !playback_probe_watched_refetched(),
              "returning to A uses the selected cached sample without refetching it");
        if (context.observeAvc)
            check(context.avcPhaseMask == 3 && context.avcMismatches == 0,
                  "IDR samples across both seeks match their container index");
        std::puts("PASS cache snapshot A-B-A");
    }
    check(!context.guarded || (context.headers >= 2 && !context.guardFailed),
          "stable source identity is verified across requests");
    gst_element_set_state(player, GST_STATE_NULL);
    if (context.guarded) playback_probe_stop_session();
    gst_object_unref(bus);
    gst_object_unref(player);
    env->ReleaseStringUTFChars(input, inputPath);
    env->ReleaseStringUTFChars(output, outputPath);
    std::printf("PASS qtdemux index: video=%u audio=%u extraction_us=%lld\n", context.video.load(),
                context.audio.load(), static_cast<long long>(context.extractionUs.load()));
    std::fflush(stdout);
    return 0;
}
