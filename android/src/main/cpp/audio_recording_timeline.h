#pragma once

#include <algorithm>
#include <cstdint>

// A device frame counter identifies contiguous PCM; successive FramesRead/now samples
// are burst observations, not new presentation timestamps for each PCM slice. Anchor
// once per uninterrupted interval. The sink invalidates that anchor on pause, flush,
// stream replacement or an observed device underrun, preserving actual silent gaps.
// This maps confirmed consumption only and does not control the playback clock.
class PlaybackAudioRecordingTimeline {
public:
    void clear() { anchored = false; lastEnd = 0; }
    void discontinue() { anchored = false; }

    int64_t place(int64_t first, int frames, int rate, int64_t observedTime) {
        if (!anchored || rate != sampleRate || first != nextFrame) {
            originFrame = first;
            originTime = std::max(observedTime, lastEnd);
            sampleRate = rate;
            anchored = true;
        }
        const auto time = originTime + (first-originFrame)*1000000000LL/rate;
        nextFrame = first + frames;
        lastEnd = originTime + (nextFrame-originFrame)*1000000000LL/rate;
        return time;
    }

private:
    bool anchored = false;
    int sampleRate = 0;
    int64_t originFrame = 0, originTime = 0, nextFrame = 0, lastEnd = 0;
};
