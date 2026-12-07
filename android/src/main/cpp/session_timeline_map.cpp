#include "session_timeline_map.h"

#include <algorithm>
#include <limits>
#include <utility>

namespace {
using Map = SessionTimelineMap;
constexpr size_t kMaxSamples = 1'000'000;

bool sampleValid(const Map::Sample& sample, bool allowNegative) {
    return sample.size && sample.offset <= std::numeric_limits<uint64_t>::max() - sample.size &&
           (allowNegative || sample.startNs >= 0) && sample.endNs > sample.startNs;
}

bool contains(const std::vector<Map::ByteRange>& cached, const Map::Sample& sample) {
    auto it = std::upper_bound(cached.begin(), cached.end(), sample.offset,
        [](uint64_t offset, const Map::ByteRange& range) { return offset < range.start; });
    if (it == cached.begin()) return false;
    --it;
    return it->start <= sample.offset && it->end >= sample.offset + sample.size;
}

bool audioCovered(const std::vector<Map::Sample>& audio,
                  const std::vector<Map::ByteRange>& cached, int64_t start, int64_t end,
                  size_t preroll, bool allowBeginning = false,
                  std::vector<Map::ByteRange>* proof = nullptr,
                  size_t maxProof = std::numeric_limits<size_t>::max()) {
    auto it = std::lower_bound(audio.begin(), audio.end(), start,
        [](const Map::Sample& sample, int64_t position) { return sample.endNs <= position; });
    auto prior = it;
    for (size_t i = 0; i < preroll; ++i) {
        if (prior == audio.begin()) {
            if (allowBeginning) break;
            return false;
        }
        --prior;
        if (!contains(cached, *prior)) return false;
        if (proof) {
            if (proof->size() >= maxProof) return false;
            proof->push_back({prior->offset, prior->offset + prior->size});
        }
    }
    int64_t covered = start;
    for (; it != audio.end() && it->startNs < end; ++it) {
        if (it->startNs > covered || !contains(cached, *it)) return false;
        if (proof) {
            if (proof->size() >= maxProof) return false;
            proof->push_back({it->offset, it->offset + it->size});
        }
        covered = std::max(covered, it->endNs);
        if (covered >= end) return true;
    }
    return false;
}

std::vector<Map::TimeRange> merge(std::vector<Map::TimeRange> ranges) {
    std::sort(ranges.begin(), ranges.end(), [](const Map::TimeRange& a, const Map::TimeRange& b) {
        return a.startNs < b.startNs;
    });
    std::vector<Map::TimeRange> result;
    for (const auto& span : ranges) {
        if (!result.empty() && span.startNs <= result.back().endNs)
            result.back().endNs = std::max(result.back().endNs, span.endNs);
        else result.push_back(span);
    }
    return result;
}
}

std::vector<SessionTimelineMap::TimeRange> SessionTimelineMap::calculate(
    const std::vector<Sample>& video, const std::vector<Sample>* audio,
    size_t audioPrerollSamples, const std::vector<ByteRange>& cached,
    const std::vector<uint8_t>* confirmedAccess, std::vector<TimeRange>* initialPlayback,
    std::vector<TimeRange>* continuationPlayback, std::vector<Evidence>* evidence) {
    if (initialPlayback) initialPlayback->clear();
    if (continuationPlayback) continuationPlayback->clear();
    if (evidence) evidence->clear();
    if (video.empty() || video.size() > kMaxSamples || audioPrerollSamples > 1024 ||
        (audio && (audio->empty() || audio->size() > kMaxSamples)) ||
        (confirmedAccess && confirmedAccess->size() != video.size()))
        return {};
    for (size_t i = 0; i < cached.size(); ++i) {
        if (cached[i].end <= cached[i].start || (i && cached[i - 1].end >= cached[i].start)) return {};
    }
    if (!std::all_of(video.begin(), video.end(), [](const Sample& sample) { return sampleValid(sample, false); })) return {};
    if (audio) {
        for (size_t i = 0; i < audio->size(); ++i) {
            if (!sampleValid((*audio)[i], true) || (i && (*audio)[i - 1].endNs > (*audio)[i].startNs)) return {};
        }
    }

    std::vector<TimeRange> result;
    std::vector<TimeRange> playableVideo;
    TimeRange initialSpan{};
    bool hasInitialSpan = false;
    // Bound both storage and the amount of work later done by the control
    // thread. Overflow means unavailable coverage, never an approximation.
    constexpr size_t kMaxEvidenceGops = 4096, kMaxEvidenceRanges = 8192;
    size_t evidenceRanges = 0;
    bool evidenceOverflow = false;
    size_t begin = 0;
    while (begin < video.size()) {
        if (!video[begin].randomAccess) { ++begin; continue; }
        size_t end = begin + 1;
        while (end < video.size() && !video[end].randomAccess) ++end;
        if (confirmedAccess && !(*confirmedAccess)[begin]) { begin = end; continue; }
        std::vector<TimeRange> presentation;
        presentation.reserve(end - begin);
        bool allCached = true;
        for (size_t i = begin; i < end; ++i) {
            if (!contains(cached, video[i]) || video[i].startNs < video[begin].startNs ||
                (end < video.size() && video[i].endNs > video[end].startNs)) {
                allCached = false; break;
            }
            presentation.push_back({video[i].startNs, video[i].endNs});
        }
        if (allCached) {
            std::sort(presentation.begin(), presentation.end(), [](const TimeRange& a, const TimeRange& b) {
                return a.startNs < b.startNs;
            });
            TimeRange span = presentation.front();
            for (const auto& part : presentation) {
                if (part.startNs > span.endNs) { allCached = false; break; }
                span.endNs = std::max(span.endNs, part.endNs);
            }
            if (allCached) {
                if (initialPlayback || continuationPlayback) playableVideo.push_back(span);
                std::vector<ByteRange> proof;
                const bool regularAudio = !audio || audioCovered(*audio, cached, span.startNs, span.endNs,
                    audioPrerollSamples, false, evidence && !evidenceOverflow ? &proof : nullptr);
                if (regularAudio) {
                    result.push_back(span);
                    if (evidence && !evidenceOverflow) {
                        for (size_t i = begin; i < end; ++i)
                            proof.push_back({video[i].offset, video[i].offset + video[i].size});
                        std::sort(proof.begin(), proof.end(), [](const ByteRange& a, const ByteRange& b) {
                            return a.start < b.start || (a.start == b.start && a.end < b.end);
                        });
                        std::vector<ByteRange> combined;
                        for (const auto& part : proof) {
                            // Never include unrelated bytes: their eviction
                            // should not withdraw an otherwise usable GOP.
                            if (!combined.empty() && part.start <= combined.back().end)
                                combined.back().end = std::max(combined.back().end, part.end);
                            else combined.push_back(part);
                        }
                        evidenceRanges += combined.size();
                        if (evidence->size() >= kMaxEvidenceGops || evidenceRanges > kMaxEvidenceRanges) {
                            evidence->clear();
                            evidenceOverflow = true;
                        } else evidence->push_back({span, std::move(combined)});
                    }
                }
                else if (initialPlayback && begin == 0 && span.startNs == 0 && audio &&
                         audioCovered(*audio, cached, span.startNs, span.endNs, audioPrerollSamples, true)) {
                    initialSpan = span;
                    hasInitialSpan = true;
                }
            }
        }
        begin = end;
    }
    auto merged = merge(std::move(result));
    if (initialPlayback || continuationPlayback) {
        auto videoRanges = merge(std::move(playableVideo));
        std::vector<TimeRange> playback;
        if (!audio) playback = std::move(videoRanges);
        else {
            // Scan audio once. A sample is usable only when it and its required
            // preceding packets are cached; gaps reset the consecutive count.
            // Bound fragmented output rather than advertising an approximation.
            constexpr size_t kMaxPlaybackRanges = 4096;
            std::vector<TimeRange> audioRanges;
            size_t consecutive = 0;
            for (size_t i = 0; i < audio->size(); ++i) {
                const auto& sample = (*audio)[i];
                if (i && (*audio)[i - 1].endNs != sample.startNs) consecutive = 0;
                if (!contains(cached, sample)) { consecutive = 0; continue; }
                if (consecutive >= audioPrerollSamples && sample.endNs > 0) {
                    const TimeRange span{std::max<int64_t>(0, sample.startNs), sample.endNs};
                    if (!audioRanges.empty() && audioRanges.back().endNs == span.startNs)
                        audioRanges.back().endNs = span.endNs;
                    else {
                        audioRanges.push_back(span);
                        if (audioRanges.size() > kMaxPlaybackRanges) { audioRanges.clear(); break; }
                    }
                }
                if (consecutive < audioPrerollSamples) ++consecutive;
            }
            size_t v = 0, a = 0;
            while (v < videoRanges.size() && a < audioRanges.size()) {
                const auto start = std::max(videoRanges[v].startNs, audioRanges[a].startNs);
                const auto end = std::min(videoRanges[v].endNs, audioRanges[a].endNs);
                if (start < end) {
                    if (!playback.empty() && start <= playback.back().endNs)
                        playback.back().endNs = std::max(playback.back().endNs, end);
                    else {
                        playback.push_back({start, end});
                        if (playback.size() > kMaxPlaybackRanges) { playback.clear(); break; }
                    }
                }
                if (videoRanges[v].endNs <= audioRanges[a].endNs) ++v;
                else ++a;
            }
        }
        if (continuationPlayback) *continuationPlayback = playback;
        if (initialPlayback) {
            if (hasInitialSpan) playback.push_back(initialSpan);
            *initialPlayback = merge(std::move(playback));
        }
    }
    return merged;
}

std::vector<SessionTimelineMap::TimeRange> SessionTimelineMap::validateEvidence(
    const std::vector<Evidence>& evidence, const std::vector<ByteRange>& cached) {
    for (size_t i = 0; i < cached.size(); ++i)
        if (cached[i].end <= cached[i].start || (i && cached[i - 1].end >= cached[i].start)) return {};
    std::vector<TimeRange> result;
    for (const auto& item : evidence) {
        if (item.time.startNs < 0 || item.time.endNs <= item.time.startNs || item.bytes.empty()) continue;
        bool covered = true;
        for (const auto& required : item.bytes) {
            if (required.end <= required.start) { covered = false; break; }
            auto it = std::upper_bound(cached.begin(), cached.end(), required.start,
                [](uint64_t offset, const ByteRange& range) { return offset < range.start; });
            if (it == cached.begin()) { covered = false; break; }
            --it;
            if (it->start > required.start || it->end < required.end) { covered = false; break; }
        }
        if (covered) result.push_back(item.time);
    }
    return merge(std::move(result));
}

bool SessionTimelineMap::candidateDependencies(const std::vector<Sample>& video,
        const std::vector<Sample>* selectedAudio, size_t audioPrerollSamples, int64_t positionNs,
        Candidate& result) {
    result = {};
    constexpr size_t kMaxCandidateSamples = 8192;
    if (positionNs < 0 || video.empty() || video.size() > kMaxSamples || audioPrerollSamples > 1024 ||
        (selectedAudio && (selectedAudio->empty() || selectedAudio->size() > kMaxSamples)) ||
        !std::all_of(video.begin(), video.end(), [](const Sample& sample) { return sampleValid(sample, false); }))
        return false;
    if (selectedAudio) {
        for (size_t i = 0; i < selectedAudio->size(); ++i)
            if (!sampleValid((*selectedAudio)[i], true) ||
                (i && (*selectedAudio)[i - 1].endNs > (*selectedAudio)[i].startNs)) return false;
    }
    const std::vector<ByteRange> hypothetical{{0, std::numeric_limits<uint64_t>::max()}};
    Candidate match;
    bool found = false;
    for (size_t begin = 0; begin < video.size();) {
        if (!video[begin].randomAccess) { ++begin; continue; }
        size_t end = begin + 1;
        while (end < video.size() && !video[end].randomAccess) ++end;
        int64_t spanEnd = video[begin].endNs;
        bool valid = true;
        for (size_t i = begin; i < end; ++i) {
            if (video[i].startNs < video[begin].startNs ||
                (end < video.size() && video[i].endNs > video[end].startNs)) { valid = false; break; }
            spanEnd = std::max(spanEnd, video[i].endNs);
        }
        if (valid && video[begin].startNs <= positionNs && positionNs < spanEnd) {
            if (found || end - begin > kMaxCandidateSamples) return false;
            std::vector<TimeRange> presentation;
            presentation.reserve(end - begin);
            for (size_t i = begin; i < end; ++i) presentation.push_back({video[i].startNs, video[i].endNs});
            std::sort(presentation.begin(), presentation.end(), [](const TimeRange& a, const TimeRange& b) {
                return a.startNs < b.startNs;
            });
            int64_t covered = presentation.front().endNs;
            for (const auto& part : presentation) {
                if (part.startNs > covered) return false;
                covered = std::max(covered, part.endNs);
            }
            std::vector<ByteRange> required;
            if (selectedAudio && !audioCovered(*selectedAudio, hypothetical, video[begin].startNs, spanEnd,
                    audioPrerollSamples, false, &required, kMaxCandidateSamples - (end - begin))) return false;
            for (size_t i = begin; i < end; ++i)
                required.push_back({video[i].offset, video[i].offset + video[i].size});
            std::sort(required.begin(), required.end(), [](const ByteRange& a, const ByteRange& b) {
                return a.start < b.start || (a.start == b.start && a.end < b.end);
            });
            std::vector<ByteRange> merged;
            for (const auto& part : required) {
                if (!merged.empty() && part.start <= merged.back().end)
                    merged.back().end = std::max(merged.back().end, part.end);
                else merged.push_back(part);
            }
            match = {{video[begin].startNs, spanEnd}, std::move(merged)};
            found = true;
        }
        begin = end;
    }
    if (!found) return false;
    result = std::move(match);
    return true;
}
