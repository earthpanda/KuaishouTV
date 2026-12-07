#pragma once
#include <gst/gst.h>
#include <string>

// Control-thread-only playbin selection. No new pipeline, clock, decoder thread or pixel access.
struct PlaybackAudioTracks {
    static constexpr int MAX_TRACKS = 64;
    int selected = -1;
    std::string wire;
};
PlaybackAudioTracks playback_audio_tracks(GstElement* playbin);
// One property request; input-selector commits asynchronously on its streaming path.
struct PlaybackAudioSelection {
    enum Result { WAIT, COMPLETE, FAILED };
    gint64 id = 0;
    int index = -1;
    gint64 deadlineUs = 0;
    Result result = WAIT;
    bool begin(GstElement* playbin, gint64 operationId, int target);
    Result poll(GstElement* playbin);
    void clear() { id = 0; index = -1; deadlineUs = 0; result = WAIT; }
    bool active() const { return id != 0; }
};
