#include "media_info.h"
#include <gst/tag/tag.h>
#include <sstream>

namespace {
struct Format {
    int width = 0, height = 0, fpsN = 0, fpsD = 0, parN = 1, parD = 1;
    int rotation = 0, sampleRate = 0, channels = 0, videos = 0, audios = 0, texts = 0;
    std::string videoCodec, audioCodec;
};

void read_caps(GstPad* pad, bool video, Format& out) {
    if (!pad) return;
    GstCaps* caps = gst_pad_get_current_caps(pad);
    if (caps && !gst_caps_is_empty(caps) && !gst_caps_is_any(caps)) {
        const GstStructure* structure = gst_caps_get_structure(caps, 0);
        if (video) {
            gst_structure_get_int(structure, "width", &out.width);
            gst_structure_get_int(structure, "height", &out.height);
            gst_structure_get_fraction(structure, "framerate", &out.fpsN, &out.fpsD);
            gst_structure_get_fraction(structure, "pixel-aspect-ratio", &out.parN, &out.parD);
        } else {
            gst_structure_get_int(structure, "rate", &out.sampleRate);
            gst_structure_get_int(structure, "channels", &out.channels);
        }
    }
    if (caps) gst_caps_unref(caps);
    gst_object_unref(pad); // Both get-static-pad and playbin action signals return owned references.
}

std::string codec_name(GstTagList* tags, const char* tag) {
    gchar* text = nullptr;
    if (!tags || !gst_tag_list_get_string(tags, tag, &text)) return {};
    std::string result;
    // Codec labels only. Keep JNI wire ASCII/bounded and exclude tab/newline delimiters.
    for (const unsigned char* p = reinterpret_cast<unsigned char*>(text); *p && result.size() < 96; ++p)
        result += (*p >= 32 && *p < 127 && *p != '\t') ? static_cast<char>(*p) : '?';
    g_free(text);
    return result;
}

void read_stream(GstElement* pipeline, bool video, int index, Format& out) {
    if (index < 0) return;
    GstPad* pad = nullptr;
    g_signal_emit_by_name(pipeline, video ? "get-video-pad" : "get-audio-pad", index, &pad);
    read_caps(pad, video, out);
    GstTagList* tags = nullptr;
    g_signal_emit_by_name(pipeline, video ? "get-video-tags" : "get-audio-tags", index, &tags);
    if (!tags) return;
    if (video) {
        out.videoCodec = codec_name(tags, GST_TAG_VIDEO_CODEC);
        gchar* orientation = nullptr;
        if (gst_tag_list_get_string(tags, GST_TAG_IMAGE_ORIENTATION, &orientation)) {
            if (g_str_has_suffix(orientation, "rotate-90")) out.rotation = 90;
            else if (g_str_has_suffix(orientation, "rotate-180")) out.rotation = 180;
            else if (g_str_has_suffix(orientation, "rotate-270")) out.rotation = 270;
            g_free(orientation);
        }
    } else out.audioCodec = codec_name(tags, GST_TAG_AUDIO_CODEC);
    gst_tag_list_unref(tags);
}
}

std::string playback_media_info(GstElement* pipeline, GstElement* video, GstElement* audio, bool test) {
    Format out;
    if (test) {
        read_caps(video ? gst_element_get_static_pad(video, "sink") : nullptr, true, out);
        read_caps(audio ? gst_element_get_static_pad(audio, "sink") : nullptr, false, out);
        out.videos = out.audios = 1;
        out.videoCodec = out.audioCodec = "raw";
    } else {
        int videoIndex = -1, audioIndex = -1;
        g_object_get(pipeline, "current-video", &videoIndex, "current-audio", &audioIndex,
            "n-video", &out.videos, "n-audio", &out.audios, "n-text", &out.texts, nullptr);
        read_stream(pipeline, true, videoIndex, out);
        read_stream(pipeline, false, audioIndex, out);
    }
    std::ostringstream wire;
    wire << out.width << '\t' << out.height << '\t' << out.fpsN << '\t' << out.fpsD << '\t'
        << out.parN << '\t' << out.parD << '\t' << out.rotation << '\t' << out.sampleRate << '\t'
        << out.channels << '\t' << out.videos << '\t' << out.audios << '\t' << out.texts << '\t'
        << out.videoCodec << '\t' << out.audioCodec;
    return wire.str();
}
