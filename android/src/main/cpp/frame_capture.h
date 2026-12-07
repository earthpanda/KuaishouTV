#pragma once
#include <gst/gst.h>
#include <atomic>
#include <string>
#include <vector>

struct PlaybackCaptureRequest {
    gint64 generation = 0, id = 0;
    std::atomic<bool> cancelled{false};
};

struct PlaybackCapturedFrame {
    gint width = 0, height = 0;
    gint64 positionNs = -1;
    std::string detail; // PAR, orientation and the sample's affine transform, or a stable failure code.
    std::vector<guint8> rgba;
};

// Control thread only. Retains exactly one last-sample while its owning GL thread reads it.
PlaybackCapturedFrame playback_capture_frame(GstElement* video, const PlaybackCaptureRequest& request);
