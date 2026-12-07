#pragma once

#include <gst/gst.h>
#include <mutex>

// Private debug instrumentation. Sink-pad arrivals precede scheduling/output and never prove
// display scanout or speaker emission. No pixel copies, Java events or additional worker threads.
class PlaybackDiagnostics {
public:
    void begin(gint64 generation, int mode, int effect, bool test);
    void attach(GstElement* video, GstElement* audio);
    void sample(GstElement* pipeline, double rate, int buffering);
    void qos(GstMessage* message);
    void marker(const char* event, gint64 positionMs = -1, double rate = 1);
    void surfaceChange(const char* stage, bool hadWindow, bool hasWindow, bool keepGraph,
                       bool cached, bool prepared, bool wantsPlay, gint64 startedUs);
    void buffering(int percentage);
    void cleanup(gint64 startedUs, GstStateChangeReturn result);
    void clear();

private:
    struct Input {
        GstPad* pad = nullptr;
        gulong probe = 0;
        GstSegment segment{};
        guint32 segmentId = 0;
        GstClockTime pts = GST_CLOCK_TIME_NONE;
        GstClockTime running = GST_CLOCK_TIME_NONE;
        gint64 arrivalUs = 0;
        guint64 buffers = 0;
        bool hasSegment = false;
        bool firstBufferPending = false;
        bool forceSegmentLog = true;
        gint64 lastSegmentLogUs = 0;
        guint suppressedSegments = 0;
        bool instantOverride = false;
        guint32 rateId = GST_SEQNUM_INVALID;
        gint64 rateRequestUs = 0;
    };
    struct ProbeContext { PlaybackDiagnostics* owner; Input* input; };
    struct Qos {
        guint64 messages = 0;
        guint64 reportedMessages = 0;
        gint64 jitterNs = 0;
        gint64 arrivalUs = 0;
        guint64 processed = 0;
        guint64 dropped = 0;
        GstFormat format = GST_FORMAT_UNDEFINED;
    };
    static GstPadProbeReturn observe(GstPad*, GstPadProbeInfo*, gpointer);
    void addProbe(GstElement*, Input&, ProbeContext&);
    void reportQos();
    std::mutex mutex_;
    Input video_, audio_;
    ProbeContext videoContext_{this, &video_}, audioContext_{this, &audio_};
    Qos videoQos_, audioQos_, otherQos_;
    gint64 generation_ = 0;
    guint64 traceId_ = 0;
    gint64 loadStartedUs_ = 0;
    gint64 lastLogUs_ = 0;
    gint64 lastBufferLogUs_ = 0;
    int lastBufferPercentage_ = -1;
    guint bufferMessages_ = 0;
    bool active_ = false;
};
