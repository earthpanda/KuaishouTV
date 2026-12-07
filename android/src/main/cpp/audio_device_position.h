#pragma once

#include <algorithm>
#include <cstdint>

// AAudio counters are stream-relative, including discarded frames. A legacy Android
// backend catches FramesRead up on flush but can leave its timestamp counter behind.
// Never mix those coordinate systems: a fresh timestamp before the flush floor cannot
// identify any new PCM. Once observed, use FramesRead until this stream is recreated.
class PlaybackAudioDevicePosition {
public:
    struct Snapshot {
        int64_t written = 0, played = 0, timeNs = 0;
        int rate = 0;
        bool advancing = false;
    };

    void reset() { floorFrame = floorTime = 0; compatible = true; }
    void flushed(int64_t written, int64_t timeNs) {
        floorFrame = written;
        floorTime = timeNs;
    }
    bool timestampCompatible() const { return compatible; }

    Snapshot sample(int64_t written, int64_t read, int64_t now, int rate,
                    bool advancing, bool hasTimestamp, int64_t frame, int64_t time) {
        Snapshot result{written, read, now, rate, advancing};
        if (advancing && hasTimestamp && time >= floorTime && time <= now) {
            if (frame < floorFrame) compatible = false;
            if (compatible) { result.played = frame; result.timeNs = time; }
        }
        return result;
    }

    static int64_t consumed(const Snapshot& position, int64_t now) {
        const auto elapsed = position.advancing ? std::max<int64_t>(0, now-position.timeNs) : 0;
        return std::clamp<int64_t>(position.played + elapsed*position.rate/1000000000LL,
                                   0, position.written);
    }

    // Recording may commit only frames the device position has actually reached.
    // Extrapolation is useful for the playback clock, but a freshly started stream
    // can report frame zero repeatedly while its output has not started yet.
    static int64_t confirmed(const Snapshot& position) {
        return std::clamp<int64_t>(position.played, 0, position.written);
    }

private:
    int64_t floorFrame = 0, floorTime = 0;
    bool compatible = true;
};
