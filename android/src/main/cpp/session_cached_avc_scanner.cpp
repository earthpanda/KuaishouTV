#include "session_cached_avc_scanner.h"
#include "session_avc_access_unit.h"

#include <algorithm>
#include <limits>

SessionCachedAvcScanner::SessionCachedAvcScanner(
    const std::vector<SessionTimelineMap::Sample>& video,
    const std::vector<SessionTimelineMap::Sample>& audio,
    unsigned nalLengthBytes, size_t maxSampleBytes) : width_(nalLengthBytes) {
    if ((width_ != 1 && width_ != 2 && width_ != 4) || !maxSampleBytes || video.empty()) return;
    struct Span { uint64_t start, end; size_t index; bool candidate; };
    std::vector<Span> spans;
    spans.reserve(video.size() + audio.size());
    const auto append = [&](const auto& samples, bool isVideo) {
        for (size_t i = 0; i < samples.size(); ++i) {
            const auto& sample = samples[i];
            if (!sample.size || sample.offset > std::numeric_limits<uint64_t>::max() - sample.size) return false;
            spans.push_back({sample.offset, sample.offset + sample.size, i,
                             isVideo && sample.randomAccess && sample.size <= maxSampleBytes});
        }
        return true;
    };
    if (!append(video, true) || !append(audio, false)) return;
    std::sort(spans.begin(), spans.end(), [](const Span& a, const Span& b) {
        return a.start < b.start || (a.start == b.start && a.end < b.end);
    });
    uint64_t maxPreviousEnd = 0;
    for (size_t i = 0; i < spans.size(); ++i) {
        const auto& span = spans[i];
        const bool overlapsPrevious = i && maxPreviousEnd > span.start;
        const bool overlapsNext = i + 1 < spans.size() && spans[i + 1].start < span.end;
        if (span.candidate && !overlapsPrevious && !overlapsNext)
            candidates_.push_back({span.start, span.end, span.index});
        maxPreviousEnd = std::max(maxPreviousEnd, span.end);
    }
    valid_ = true;
}

void SessionCachedAvcScanner::consume(uint64_t offset, const uint8_t* data, size_t size,
                                      std::vector<size_t>& idrSamples) {
    if (!valid_ || !data || !size || offset > std::numeric_limits<uint64_t>::max() - size) return;
    const uint64_t end = offset + size;
    size_t cursor = 0;
    if (active_) {
        const uint64_t expected = current_.start + partial_.size();
        if (offset > expected || end <= expected) {
            active_ = false;
            partial_.clear();
        } else {
            cursor = static_cast<size_t>(expected - offset);
        }
    }
    while (cursor < size) {
        if (!active_) {
            const uint64_t position = offset + cursor;
            const auto next = std::lower_bound(candidates_.begin(), candidates_.end(), position,
                [](const Candidate& candidate, uint64_t value) { return candidate.start < value; });
            if (next == candidates_.end() || next->start >= end) break;
            current_ = *next;
            cursor = static_cast<size_t>(current_.start - offset);
            partial_.clear();
            partial_.reserve(static_cast<size_t>(current_.end - current_.start));
            active_ = true;
        }
        const size_t remaining = static_cast<size_t>(current_.end - current_.start) - partial_.size();
        const size_t count = std::min(remaining, size - cursor);
        partial_.insert(partial_.end(), data + cursor, data + cursor + count);
        cursor += count;
        if (partial_.size() == current_.end - current_.start) {
            if (SessionAvcAccessUnit::classify(partial_.data(), partial_.size(), width_) ==
                SessionAvcAccessUnit::Result::Idr) idrSamples.push_back(current_.index);
            partial_.clear();
            active_ = false;
        }
    }
}
