#pragma once
#include <cstddef>
#include <cstdint>
#include <map>
#include <string>
#include <string_view>
#include <vector>

// Experimental per-source index. Build on the demux streaming thread, publish
// only after seal(true), then read on the session control thread. Unknown and
// a known interval without a subtitle are intentionally distinct.
class SessionTextIndex {
public:
    struct Sample { uint64_t offset; uint32_t size; int64_t startNs; int64_t endNs; uint32_t trackId; };
    enum class Result { Found, Gap, Unknown };
    explicit SessionTextIndex(uint64_t generation) : generation_(generation) {}
    SessionTextIndex(const SessionTextIndex&) = delete;
    SessionTextIndex& operator=(const SessionTextIndex&) = delete;
    bool append(uint32_t trackId, std::string_view streamId, const Sample& sample);
    bool seal(bool extractionSucceeded);
    Result find(uint64_t generation, const std::string& streamId, int64_t positionNs, Sample& sample) const;
    std::size_t sampleCount() const { return count_; }
private:
    struct Track { uint32_t id; std::vector<Sample> samples; };
    uint64_t generation_;
    std::size_t count_ = 0;
    bool valid_ = true;
    bool sealed_ = false;
    std::map<std::string, Track, std::less<>> tracks_;
    // A demuxer normally emits all samples of one track together. Map entries
    // remain stable across insertions, so reuse the last lookup without copying
    // the (often long) stream ID for every sample.
    const std::string* lastStream_ = nullptr;
    Track* lastTrack_ = nullptr;
};
