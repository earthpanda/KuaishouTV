#pragma once

#include "session_timeline_map.h"
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <iterator>
#include <utility>
#include <vector>

// Resolves observed compressed buffers against *all* video samples. A
// timestamp/size shared with any other sample is ambiguous even if only one
// of them is marked as a container sync candidate.
class SessionAccessIndex {
public:
    explicit SessionAccessIndex(const std::vector<SessionTimelineMap::Sample>& video) {
        entries_.reserve(video.size());
        for (size_t i = 0; i < video.size(); ++i)
            entries_.push_back({video[i].startNs, video[i].size, i, video[i].randomAccess});
        std::sort(entries_.begin(), entries_.end(), [](const Entry& a, const Entry& b) {
            return a.start < b.start || (a.start == b.start && a.size < b.size);
        });
    }

    bool uniqueSync(int64_t start, uint32_t size, size_t& index) const noexcept {
        const auto begin = std::lower_bound(entries_.begin(), entries_.end(), std::pair<int64_t, uint32_t>{start, size},
            [](const Entry& entry, const auto& key) {
                return entry.start < key.first || (entry.start == key.first && entry.size < key.second);
            });
        if (begin == entries_.end() || begin->start != start || begin->size != size || !begin->sync) return false;
        const auto next = std::next(begin);
        if (next != entries_.end() && next->start == start && next->size == size) return false;
        index = begin->index;
        return true;
    }

private:
    struct Entry { int64_t start; uint32_t size; size_t index; bool sync; };
    std::vector<Entry> entries_;
};
