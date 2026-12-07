#pragma once

#include <gst/gst.h>
#include <atomic>
#include <memory>

// Tracks whether decoded audio entered an output sink in a particular
// segment. This is not evidence of speaker emission or sample fidelity.
class SessionAudioEvidence {
public:
    bool attach(GstElement* sink);
    bool attachPad(GstPad* pad);
    bool observed(guint32 sequence) const;
    // For an initial graph, audio/video can receive different segment IDs.
    // A later audio segment or flush immediately invalidates older evidence.
    bool observedCurrent() const;
    void clear();
    ~SessionAudioEvidence() { clear(); }

private:
    struct State {
        std::atomic<guint32> segment{GST_SEQNUM_INVALID};
        std::atomic<guint32> buffer{GST_SEQNUM_INVALID};
    };
    static GstPadProbeReturn observe(GstPad*, GstPadProbeInfo*, gpointer);
    static void release(gpointer);
    GstPad* pad_ = nullptr;
    gulong probe_ = 0;
    std::shared_ptr<State> state_;
};
