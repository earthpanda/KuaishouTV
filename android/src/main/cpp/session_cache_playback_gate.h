#pragma once

#include "session_timeline_map.h"
#include <cmath>
#include <cstdint>
#include <vector>

// A cache range can supplement downloadbuffer's queue watermark only when it
// covers the confirmed displayed frame with enough media for the current rate.
// Hysteresis avoids pausing at the same threshold used to start playback.
class SessionCachePlaybackGate {
public:
    static bool hasRunway(const std::vector<SessionTimelineMap::TimeRange>& ranges,
                          int64_t frameNs, double rate, bool continuing, int64_t durationNs) {
        if (frameNs < 0 || !std::isfinite(rate) || rate <= 0) return false;
        // The control loop checks every 500 ms. Keep at least 1.5 seconds of
        // playback time while running so a rate change is observed before the
        // currently verified range is exhausted.
        const double requiredNs = (continuing ? 1'500'000'000.0 : 2'000'000'000.0) * rate;
        for (const auto& range : ranges) {
            if (range.startNs <= frameNs && frameNs < range.endNs) {
                if (durationNs > 0 && range.endNs >= durationNs) return true;
                return static_cast<double>(range.endNs - frameNs) >= requiredNs;
            }
        }
        return false;
    }
};
