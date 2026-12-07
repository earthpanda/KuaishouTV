#include "session_text_index.h"
#include <algorithm>
#include <limits>

bool SessionTextIndex::append(uint32_t trackId, std::string_view streamId, const Sample& sample) {
    if (!valid_ || sealed_ || !generation_ || !trackId || streamId.empty() || streamId.size() > 1024 ||
        sample.trackId != trackId || sample.size < 2 || sample.size > 32768 ||
        sample.offset > std::numeric_limits<uint64_t>::max() - sample.size ||
        sample.startNs < 0 || sample.endNs <= sample.startNs || count_ >= 100000) {
        valid_ = false; return false;
    }
    try {
        Track* track = lastStream_ && *lastStream_ == streamId ? lastTrack_ : nullptr;
        if (!track) {
            auto it = tracks_.find(streamId);
            if (it == tracks_.end()) {
                if (tracks_.size() >= 64) { valid_ = false; return false; }
                for (const auto& existing : tracks_) if (existing.second.id == trackId) { valid_ = false; return false; }
                it = tracks_.emplace(std::string(streamId), Track{trackId, {}}).first;
            }
            lastStream_ = &it->first;
            lastTrack_ = track = &it->second;
        }
        if (track->id != trackId || (!track->samples.empty() && sample.startNs < track->samples.back().endNs)) {
            valid_ = false; return false;
        }
        track->samples.push_back(sample);
        ++count_;
        return true;
    } catch (...) { valid_ = false; return false; }
}

bool SessionTextIndex::seal(bool extractionSucceeded) {
    if (sealed_) return false;
    sealed_ = true;
    valid_ = valid_ && extractionSucceeded && !tracks_.empty();
    if (!valid_) tracks_.clear();
    return valid_;
}

SessionTextIndex::Result SessionTextIndex::find(uint64_t generation, const std::string& streamId,
                                                int64_t positionNs, Sample& sample) const {
    if (!sealed_ || !valid_ || generation != generation_ || positionNs < 0) return Result::Unknown;
    const auto track = tracks_.find(streamId);
    if (track == tracks_.end()) return Result::Unknown;
    const auto& samples = track->second.samples;
    auto next = std::upper_bound(samples.begin(), samples.end(), positionNs,
        [](int64_t time, const Sample& value) { return time < value.startNs; });
    if (next == samples.begin()) return Result::Gap;
    --next;
    if (positionNs >= next->endNs) return Result::Gap;
    sample = *next;
    return Result::Found;
}
