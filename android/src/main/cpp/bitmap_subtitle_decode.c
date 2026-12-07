#include "bitmap_subtitle_decode.h"

#include <libavcodec/avcodec.h>
#include <libavutil/dict.h>
#include <libavutil/mem.h>
#include <string.h>

/* This bridge is linked inside libgstreamer_android with its existing private
 * libavcodec. Only the three bridge functions cross the shared-library boundary. */
#define BRIDGE __attribute__((visibility("default")))
#define MAX_PACKET_BYTES (4 * 1024 * 1024)
#define MAX_CANVAS_PIXELS (4096 * 2160)
#define MAX_OVERLAY_PIXELS (2 * 1024 * 1024)
#define MAX_RECTANGLES 16

struct PlaybackBitmapDecoder {
    AVCodecContext* context;
    AVPacket* packet;
};

static gboolean read_extradata(AVCodecContext* context, const GstStructure* format) {
    const GValue* value = gst_structure_get_value(format, "codec_data");
    if (!value || !GST_VALUE_HOLDS_BUFFER(value)) return TRUE;
    GstBuffer* data = gst_value_get_buffer(value);
    gsize size = data ? gst_buffer_get_size(data) : 0;
    if (!size) return TRUE;
    if (size > 65536) return FALSE;
    context->extradata = av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!context->extradata ||
        gst_buffer_extract(data, 0, context->extradata, size) != size) return FALSE;
    context->extradata_size = (int) size;
    return TRUE;
}

static int set_dvd_palette(AVDictionary** options, const guint32* clut) {
    gchar palette[16 * 7];
    for (guint i = 0; i < 16; ++i) {
        const int y = ((clut[i] >> 16) & 0xff) - 16;
        const int cr = ((clut[i] >> 8) & 0xff) - 128;
        const int cb = (clut[i] & 0xff) - 128;
        const guint r = CLAMP((298 * y + 409 * cr + 128) >> 8, 0, 255);
        const guint g = CLAMP((298 * y - 100 * cb - 208 * cr + 128) >> 8, 0, 255);
        const guint b = CLAMP((298 * y + 516 * cb + 128) >> 8, 0, 255);
        g_snprintf(palette + 7 * i, 7, "%06x", (r << 16) | (g << 8) | b);
        if (i < 15) palette[7 * i + 6] = ',';
    }
    return av_dict_set(options, "palette", palette, 0);
}

BRIDGE PlaybackBitmapDecoder* playback_bitmap_decoder_new(const GstStructure* format, const guint32* dvd_clut) {
    enum AVCodecID id = AV_CODEC_ID_NONE;
    if (gst_structure_has_name(format, "subpicture/x-pgs")) id = AV_CODEC_ID_HDMV_PGS_SUBTITLE;
    else if (gst_structure_has_name(format, "subpicture/x-dvd")) id = AV_CODEC_ID_DVD_SUBTITLE;
    else if (gst_structure_has_name(format, "subpicture/x-dvb")) id = AV_CODEC_ID_DVB_SUBTITLE;
    if (id == AV_CODEC_ID_NONE) return NULL;

    const AVCodec* codec = avcodec_find_decoder(id);
    if (!codec) return NULL;
    PlaybackBitmapDecoder* decoder = g_try_new0(PlaybackBitmapDecoder, 1);
    if (!decoder) return NULL;
    decoder->context = avcodec_alloc_context3(codec);
    decoder->packet = av_packet_alloc();
    if (!decoder->context || !decoder->packet) {
        playback_bitmap_decoder_free(decoder);
        return NULL;
    }
    int width = 0, height = 0;
    gst_structure_get_int(format, "width", &width);
    gst_structure_get_int(format, "height", &height);
    if (width > 0 && height > 0 && (gint64) width * height <= MAX_CANVAS_PIXELS) {
        decoder->context->width = width;
        decoder->context->height = height;
    }
    decoder->context->max_pixels = MAX_CANVAS_PIXELS;
    decoder->context->pkt_timebase = (AVRational){1, AV_TIME_BASE};
    if (!read_extradata(decoder->context, format)) {
        playback_bitmap_decoder_free(decoder);
        return NULL;
    }
    AVDictionary* options = NULL;
    int result = 0;
    if (id == AV_CODEC_ID_DVD_SUBTITLE && dvd_clut && !decoder->context->extradata_size)
        result = set_dvd_palette(&options, dvd_clut);
    if (result >= 0) result = avcodec_open2(decoder->context, codec, &options);
    av_dict_free(&options);
    if (result < 0) {
        playback_bitmap_decoder_free(decoder);
        return NULL;
    }
    return decoder;
}

BRIDGE void playback_bitmap_decoder_free(PlaybackBitmapDecoder* decoder) {
    if (!decoder) return;
    av_packet_free(&decoder->packet);
    avcodec_free_context(&decoder->context);
    g_free(decoder);
}

static GstVideoOverlayRectangle* make_rectangle(const AVSubtitleRect* rect) {
    const guint width = (guint) rect->w, height = (guint) rect->h;
    GstBuffer* pixels = gst_buffer_new_allocate(NULL, (gsize) width * height * 4, NULL);
    GstMapInfo map = GST_MAP_INFO_INIT;
    if (!pixels) return NULL;
    if (!gst_buffer_map(pixels, &map, GST_MAP_WRITE)) {
        gst_buffer_unref(pixels);
        return NULL;
    }
    for (guint y = 0; y < height; ++y) {
        const guint8* row = rect->data[0] + (gsize) y * rect->linesize[0];
        guint32* output = (guint32*) map.data + (gsize) y * width;
        for (guint x = 0; x < width; ++x) {
            if (row[x] < rect->nb_colors)
                memcpy(&output[x], rect->data[1] + (gsize) row[x] * 4, 4);
            else output[x] = 0;
        }
    }
    gst_buffer_unmap(pixels, &map);
    if (!gst_buffer_add_video_meta(pixels, GST_VIDEO_FRAME_FLAG_NONE,
            GST_VIDEO_OVERLAY_COMPOSITION_FORMAT_RGB, width, height)) {
        gst_buffer_unref(pixels);
        return NULL;
    }
    GstVideoOverlayRectangle* rectangle =
        gst_video_overlay_rectangle_new_raw(pixels, rect->x, rect->y, width, height, GST_VIDEO_OVERLAY_FORMAT_FLAG_NONE);
    gst_buffer_unref(pixels);
    return rectangle;
}

static gboolean make_overlay(const AVSubtitle* subtitle, PlaybackBitmapFrame* frame) {
    if (subtitle->num_rects > MAX_RECTANGLES || (subtitle->num_rects && !subtitle->rects)) return FALSE;
    gsize total_pixels = 0;
    for (unsigned i = 0; i < subtitle->num_rects; ++i) {
        const AVSubtitleRect* rect = subtitle->rects[i];
        if (!rect || rect->type != SUBTITLE_BITMAP || !rect->data[0] || !rect->data[1] ||
            rect->x < 0 || rect->y < 0 || rect->x > 8192 || rect->y > 8192 ||
            rect->w <= 0 || rect->h <= 0 || rect->w > 4096 || rect->h > 2160 ||
            rect->linesize[0] < rect->w || rect->nb_colors <= 0 || rect->nb_colors > 256)
            return FALSE;
        total_pixels += (gsize) rect->w * rect->h;
        if (total_pixels > MAX_OVERLAY_PIXELS) return FALSE;
    }
    for (unsigned i = 0; i < subtitle->num_rects; ++i) {
        GstVideoOverlayRectangle* rectangle = make_rectangle(subtitle->rects[i]);
        if (!rectangle) return FALSE;
        if (frame->overlay) gst_video_overlay_composition_add_rectangle(frame->overlay, rectangle);
        else frame->overlay = gst_video_overlay_composition_new(rectangle);
        gst_video_overlay_rectangle_unref(rectangle);
    }
    return TRUE;
}

BRIDGE gboolean playback_bitmap_decoder_read(PlaybackBitmapDecoder* decoder,
        GstBuffer* buffer, PlaybackBitmapFrame* frame) {
    *frame = (PlaybackBitmapFrame){0};
    const gsize size = gst_buffer_get_size(buffer);
    if (!size || size > MAX_PACKET_BYTES || !GST_BUFFER_PTS_IS_VALID(buffer) ||
        GST_BUFFER_PTS(buffer) > G_MAXINT64) return FALSE;
    AVPacket* packet = decoder->packet;
    if (av_new_packet(packet, (int) size) < 0) return FALSE;
    if (gst_buffer_extract(buffer, 0, packet->data, size) != size) {
        av_packet_unref(packet);
        return FALSE;
    }
    if (decoder->context->codec_id == AV_CODEC_ID_DVB_SUBTITLE &&
        size > 2 && packet->data[0] == 0x20 && packet->data[2] == 0x0f) {
        // MPEG-TS PES includes data_identifier and subtitle_stream_id before
        // the first segment. libavcodec consumes the segments themselves.
        packet->data += 2;
        packet->size -= 2;
    }
    const gint64 packet_time = (gint64) (GST_BUFFER_PTS(buffer) / GST_USECOND);
    packet->pts = packet_time;
    AVSubtitle subtitle = {0};
    int got = 0;
    const int result = avcodec_decode_subtitle2(decoder->context, &subtitle, &got, packet);
    av_packet_unref(packet);
    gboolean ready = FALSE;
    if (result >= 0 && got && subtitle.format == 0) {
        frame->pts_us = subtitle.pts == AV_NOPTS_VALUE ? packet_time : subtitle.pts;
        frame->start_ms = subtitle.start_display_time;
        frame->end_ms = subtitle.end_display_time;
        frame->width = decoder->context->width > 0 ? (guint) decoder->context->width : 720;
        // Only VobSub can omit the canvas. Resolve its SD height from the video.
        frame->height = decoder->context->height > 0 ? (guint) decoder->context->height :
            (decoder->context->codec_id == AV_CODEC_ID_DVD_SUBTITLE ? 0 : 576);
        ready = make_overlay(&subtitle, frame);
    }
    avsubtitle_free(&subtitle);
    if (!ready && frame->overlay) {
        gst_video_overlay_composition_unref(frame->overlay);
        frame->overlay = NULL;
    }
    return ready;
}
