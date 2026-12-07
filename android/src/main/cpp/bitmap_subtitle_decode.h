#pragma once

#include <gst/video/video-overlay-composition.h>

G_BEGIN_DECLS

#define PLAYBACK_BITMAP_SUBTITLE_CAPS "subpicture/x-pgs; subpicture/x-dvd; subpicture/x-dvb"

typedef struct PlaybackBitmapDecoder PlaybackBitmapDecoder;
typedef struct {
    GstVideoOverlayComposition* overlay; /* caller owns reference; NULL is an explicit clear */
    gint64 pts_us;
    guint start_ms;
    guint end_ms;
    guint width;
    guint height;
} PlaybackBitmapFrame;

/* dvd_clut optionally points to 16 packed Y/Cr/Cb entries from the demuxer. */
PlaybackBitmapDecoder* playback_bitmap_decoder_new(const GstStructure* format, const guint32* dvd_clut);
void playback_bitmap_decoder_free(PlaybackBitmapDecoder* decoder);
/* FALSE means this packet produced no display update. */
gboolean playback_bitmap_decoder_read(PlaybackBitmapDecoder* decoder, GstBuffer* packet, PlaybackBitmapFrame* frame);

G_END_DECLS
