#pragma once
#include <gst/gl/gl.h>
#include <memory>
#include <string>

// One recording owns one bounded worker. Playback callbacks never execute a codec/muxer call.
// The session and JNI lease share ownership; cancellation does not wait on the display thread.
class PlaybackOutputRecording {
public:
    static std::shared_ptr<PlaybackOutputRecording> create(int fd, int width, int height, const std::string& encoder);
    ~PlaybackOutputRecording();
    void video(GstElement* sink, GstGLContext* context, GstSample* sample);
    void audio(const int16_t* data, int frames, int rate, int channels, int64_t presentationNs);
    void composition(bool crop, const uint8_t* rgba, int width, int height, double viewportAspect);
    // Fix the output boundary before detaching audio; already-played PCM can still arrive.
    void beginStop();
    void stop(bool cancel);
    void abort(const char* reason);
    bool done() const;
    std::string status() const;
    // Called by the playback control thread during a graph replacement. Poll
    // until held before destroying the old graph; callbacks already in flight
    // and the recorder's retained samples must have released their GL objects.
    // A false result means not yet held or the recording is no longer active.
    bool holdPlaybackFrames();
    // Call only after the replacement graph is ready to deliver new frames.
    bool resumePlaybackFrames();
private:
    struct Impl;
    explicit PlaybackOutputRecording(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl;
};
