#pragma once

#include "bitmap_subtitle_decode.h"
#include <array>
#include <atomic>
#include <deque>
#include <memory>
#include <mutex>
#include <string>

/** One playbin's bitmap decoder, frame timeline and GPU output binding. */
class PlaybackBitmapSubtitles {
public:
    ~PlaybackBitmapSubtitles();
    void bindVideo(GstElement* videoSink);
    void clear();
    void resetStream();
    void streamStarted(const char* id);
    void setVisibleStream(const std::string& id);
    void setDvdPalette(const GstStructure* event);
    void accept(GstPad* pad, GstBuffer* buffer, GstCaps* caps);
    static bool accepts(const GstCaps* caps);

private:
    using Overlay = std::unique_ptr<GstVideoOverlayComposition, decltype(&gst_video_overlay_composition_unref)>;
    struct Cue {
        GstClockTime start;
        GstClockTime end;
        guint width;
        guint height;
        bool pgs;
        Overlay overlay;
        Overlay scaled{nullptr, gst_video_overlay_composition_unref};
        guint scaledWidth = 0, scaledHeight = 0;
    };
    static GstPadProbeReturn present(GstPad* pad, GstPadProbeInfo* info, gpointer user);
    void presentFrame(GstPad* pad, GstPadProbeInfo* info);
    void resetLocked();
    void updateVisibilityLocked();
    static Overlay scale(const Cue& cue, guint width, guint height);

    std::mutex mutex;
    std::atomic<bool> hasVisibleCue{false};
    GstPad* output = nullptr;
    gulong probe = 0;
    std::string streamId, visibleStream;
    GstCaps* format = nullptr;
    std::array<guint32, 16> dvdPalette{};
    bool hasDvdPalette = false;
    PlaybackBitmapDecoder* decoder = nullptr;
    std::deque<Cue> cues;
};
