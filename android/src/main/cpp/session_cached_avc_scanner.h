#pragma once

#include "session_timeline_map.h"
#include <cstddef>
#include <cstdint>
#include <vector>

// Single-worker scanner for identity-validated source bytes. Only complete,
// non-overlapping container sync samples can produce an IDR observation.
// Discontinuity, dropped writes or unknown data leave a sample unconfirmed.
class SessionCachedAvcScanner {
public:
    struct Candidate { uint64_t start, end; size_t index; };
    SessionCachedAvcScanner(const std::vector<SessionTimelineMap::Sample>& video,
                            const std::vector<SessionTimelineMap::Sample>& audio,
                            unsigned nalLengthBytes, size_t maxSampleBytes);
    bool valid() const noexcept { return valid_; }
    const std::vector<Candidate>& candidates() const noexcept { return candidates_; }
    void consume(uint64_t offset, const uint8_t* data, size_t size, std::vector<size_t>& idrSamples);

private:
    std::vector<Candidate> candidates_;
    unsigned width_ = 0;
    bool valid_ = false, active_ = false;
    Candidate current_{};
    std::vector<uint8_t> partial_;
};
