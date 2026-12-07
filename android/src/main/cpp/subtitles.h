#pragma once
#include <gst/gst.h>
#include <gst/app/gstappsink.h>
#include <deque>
#include <mutex>
#include <string>
#include "bitmap_subtitles.h"
#include "external_subtitles.h"

// One track selector for text and bitmap subtitles. Both use video frame timing.
class PlaybackSubtitles {
public:
    static constexpr int MAX_TRACKS = 64;
    static constexpr int EXTERNAL_TRACK = 64;
    struct Cue { gint64 identity = -1, start = -1, end = -1; std::string text; };
    GstElement* create(GstElement* playbin); // owned until clear(), after pipeline NULL
    void bindBitmapOutput(GstElement* videoSink) { bitmap.bindVideo(videoSink); }
    void clear();
    std::string tracks(GstElement* playbin);
    void ready();
    // The pipeline must have stopped the old text branch before this is called.
    // Preserve the confirmed track identity, never expose a default replacement track.
    void resetGraphBindings();
    void restoreGraphTrack(GstElement* playbin);
    void cancelSelection();
    static gint64 outputFramePosition(GstElement* videoSink);
#ifdef PLAYBACK_DIAGNOSTICS
    void testResetGraphBindings();
    bool testRestoreTrack(GstElement* playbin);
    void testConfirmRestoredTrack();
    static gint64 testOutputPosition(GstElement* videoSink);
#endif
    bool injectTimedText(int track, gint64 start, gint64 end, const guint8* data, size_t size);
    bool canShow(int track);
    bool select(GstElement* playbin, gint64 id, int index);
    bool install(GstElement* playbin, gint64 id, const std::string& payload, const std::string& title);
    // 0 waiting/no operation, 1 complete, -1 failed. Control thread only.
    int poll(GstElement* playbin);
    std::string cue(GstElement* videoSink, gint64& start, gint64& end, gint64& framePosition);
    gint64 operation = 0;
    int target = -1;
    int selected = -1;
private:
    static GstFlowReturn sample(GstAppSink*, gpointer);
    static GstFlowReturn preroll(GstAppSink*, gpointer);
    static GstPadProbeReturn input(GstPad*, GstPadProbeInfo*, gpointer);
    static GstPadProbeReturn cutover(GstPad*, GstPadProbeInfo*, gpointer);
    GstFlowReturn accept(GstSample*);
    GstElement* sink = nullptr;
    GstPad* queueSink = nullptr; // text branch only; released after pipeline NULL
    GstPad* cutoverPad = nullptr;
    gulong cutoverProbe = 0;
    std::mutex mutex;
    std::deque<Cue> cues;
    std::string streamId;
    std::string expectedStreamId;
    gint64 deadlineUs = 0;
    bool enabled = false;
    bool restoringGraph = false;
    bool restoreRequested = false;
#ifdef PLAYBACK_DIAGNOSTICS
    bool testRestoringTrack = false;
#endif
    ExternalSubtitles external;
    PlaybackBitmapSubtitles bitmap;
};
