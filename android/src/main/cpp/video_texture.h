#pragma once
#include <gst/gl/gl.h>

// Used on the GL display thread. OES is mutable, so convert before handing
// a frame to another thread. Already stable 2D samples are returned by ref.
class PlaybackVideoTexture {
public:
    PlaybackVideoTexture() = default;
    ~PlaybackVideoTexture();
    PlaybackVideoTexture(const PlaybackVideoTexture&) = delete;
    PlaybackVideoTexture& operator=(const PlaybackVideoTexture&) = delete;

    GstSample* retain2D(GstGLContext* context, GstSample* sample);

private:
    GstGLColorConvert* converter_ = nullptr;
};
