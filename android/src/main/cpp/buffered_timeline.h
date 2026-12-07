#pragma once
#include <gst/gst.h>
#include <memory>
#include <string>

// Tracks media-time coverage of buffers actually emitted by a demuxer. This is
// forward pipeline data, not a reusable cache or a byte/bitrate estimate.
class PlaybackBufferedTimeline {
public:
    struct Range { gint64 startNs = -1, endNs = -1; guint32 sequence = GST_SEQNUM_INVALID; };
    PlaybackBufferedTimeline();
    ~PlaybackBufferedTimeline();
    void attach(GstElement* demuxer);
    bool range(gint64 positionNs, Range& result) const;
    std::string debug() const;
    void clear();
    void disable();
private:
    struct Shared;
    std::shared_ptr<Shared> shared;
};
