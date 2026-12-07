#include "audio_tracks.h"
#include "audio_cutover.h"
#include <gst/tag/tag.h>
#include <sstream>

namespace {
std::string tag_wire(GstTagList* tags, const char* key) {
    gchar* text = nullptr;
    if (!tags || !gst_tag_list_get_string(tags, key, &text)) return {};
    std::string bounded;
    // JNI NewStringUTF is modified UTF-8; an ASCII base64 envelope also preserves emoji/Chinese.
    const gchar* p = text;
    for (int i = 0; *p && i < 256; ++i) {
        const gunichar ch = g_utf8_get_char_validated(p, -1);
        if (ch == static_cast<gunichar>(-1) || ch == static_cast<gunichar>(-2)) break;
        const gchar* next = g_utf8_next_char(p);
        if (g_unichar_iscntrl(ch)) bounded += ' ';
        else bounded.append(p, next - p);
        p = next;
    }
    g_free(text);
    gchar* encoded = g_base64_encode(reinterpret_cast<const guchar*>(bounded.data()), bounded.size());
    std::string result(encoded);
    g_free(encoded);
    return result;
}
}

PlaybackAudioTracks playback_audio_tracks(GstElement* playbin) {
    PlaybackAudioTracks out;
    if (!playbin) return out;
    int count = 0;
    g_object_get(playbin, "n-audio", &count, "current-audio", &out.selected, nullptr);
    if (count < 0 || count > PlaybackAudioTracks::MAX_TRACKS) { out.selected = -1; return out; }
    std::ostringstream wire;
    for (int i = 0; i < count; ++i) {
        GstTagList* tags = nullptr;
        g_signal_emit_by_name(playbin, "get-audio-tags", i, &tags);
        if (i) wire << '\n';
        wire << i << '\t' << tag_wire(tags, GST_TAG_TITLE) << '\t'
            << tag_wire(tags, GST_TAG_LANGUAGE_CODE) << '\t' << tag_wire(tags, GST_TAG_AUDIO_CODEC);
        if (tags) gst_tag_list_unref(tags);
    }
    if (out.selected < 0 || out.selected >= count) out.selected = -1;
    out.wire = wire.str();
    return out;
}

bool PlaybackAudioSelection::begin(GstElement* playbin, gint64 operationId, int target) {
    if (!playbin || active() || operationId <= 0) return false;
    int count = 0;
    g_object_get(playbin, "n-audio", &count, nullptr);
    if (target < 0 || target >= count || count > PlaybackAudioTracks::MAX_TRACKS) return false;
    id = operationId;
    index = target;
    deadlineUs = 0; // A paused hardware decoder may commit the selection only on resume.
    result = WAIT;
    // No retry: input-selector holds a pending active pad until its stream thread commits.
    g_object_set(playbin, "current-audio", target, nullptr);
    return true;
}

PlaybackAudioSelection::Result PlaybackAudioSelection::poll(GstElement* playbin) {
    if (!active() || !playbin) return FAILED;
    if (result != WAIT) return result;
    int actual = -1;
    g_object_get(playbin, "current-audio", &actual, nullptr);
    // playbin updates this only in combiner_active_pad_changed, not in its property setter.
    if (actual == index && !playback_audio_cutover_pending(playbin)) return result = COMPLETE;
    GstState state = GST_STATE_NULL;
    if (gst_element_get_state(playbin, &state, nullptr, 0) == GST_STATE_CHANGE_FAILURE) {
        playback_cancel_audio_cutover(playbin);
        return result = FAILED;
    }
    if (state != GST_STATE_PLAYING) { deadlineUs = 0; return WAIT; }
    if (!deadlineUs) deadlineUs = g_get_monotonic_time() + 3 * G_USEC_PER_SEC;
    if (g_get_monotonic_time() >= deadlineUs) {
        playback_cancel_audio_cutover(playbin);
        return result = FAILED;
    }
    return WAIT;
}
