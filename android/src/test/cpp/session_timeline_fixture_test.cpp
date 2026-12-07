#include "../../main/cpp/session_timeline_map.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <vector>

namespace {
using M = SessionTimelineMap;
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL fixture timeline: %s\n", message); std::exit(1); }
}
std::vector<M::ByteRange> merge(std::vector<M::ByteRange> input) {
    std::sort(input.begin(), input.end(), [](const auto& a, const auto& b) { return a.start < b.start; });
    std::vector<M::ByteRange> out;
    for (const auto& part : input) {
        if (!out.empty() && part.start <= out.back().end) out.back().end = std::max(out.back().end, part.end);
        else out.push_back(part);
    }
    return out;
}
std::vector<M::ByteRange> subtract(const std::vector<M::ByteRange>& input, const M::Sample& sample) {
    const uint64_t start = sample.offset, end = start + sample.size;
    std::vector<M::ByteRange> out;
    for (const auto& part : input) {
        if (part.end <= start || part.start >= end) { out.push_back(part); continue; }
        if (part.start < start) out.push_back({part.start, start});
        if (part.end > end) out.push_back({end, part.end});
    }
    return out;
}
}

int main(int argc, char** argv) {
    check(argc == 3, "fixture path and byte length required");
    const uint64_t total = std::strtoull(argv[2], nullptr, 10);
    std::ifstream input(argv[1]);
    check(input.good() && total, "open sample index");
    std::vector<M::Sample> video, audio;
    char type;
    M::Sample sample{};
    int random = 0;
    while (input >> type >> sample.offset >> sample.size >> sample.startNs >> sample.endNs >> random) {
        sample.randomAccess = random != 0;
        if (type == 'V') video.push_back(sample);
        else if (type == 'A') audio.push_back(sample);
        else check(false, "invalid track type");
    }
    check(input.eof() && !video.empty() && !audio.empty(), "complete audio and video index");
    const auto complete = M::calculate(video, &audio, 1, {{0,total}});
    check(complete.size() == 1 && complete[0].startNs == 0 && complete[0].endNs > 500'000'000'000LL,
          "full cached file maps to a continuous long presentation");

    std::vector<size_t> keys;
    for (size_t i = 0; i < video.size(); ++i) if (video[i].randomAccess) keys.push_back(i);
    check(keys.size() >= 4, "fixture has at least four GOPs");
    std::vector<M::ByteRange> bytes;
    for (const auto& packet : audio) bytes.push_back({packet.offset, packet.offset + packet.size});
    for (size_t group : {size_t{0}, size_t{2}}) {
        for (size_t i = keys[group]; i < keys[group + 1]; ++i)
            bytes.push_back({video[i].offset, video[i].offset + video[i].size});
    }
    const auto selectedBytes = merge(std::move(bytes));
    const auto ranges = M::calculate(video, &audio, 1, selectedBytes);
    check(ranges.size() == 2 && ranges[0].startNs == 0 && ranges[0].endNs < ranges[1].startNs,
          "two separated cached GOPs map to two separated time spans");
    check(keys[1] > keys[0] + 1, "first GOP contains a non-key video sample");
    const auto withoutVideo = M::calculate(video, &audio, 1, subtract(selectedBytes, video[keys[0] + 1]));
    check(withoutVideo.size() == 1 && withoutVideo[0].startNs == ranges[1].startNs &&
          withoutVideo[0].endNs == ranges[1].endNs, "evicted reference sample removes the first span");
    auto preroll = std::lower_bound(audio.begin(), audio.end(), ranges[1].startNs,
        [](const M::Sample& packet, int64_t start) { return packet.endNs <= start; });
    check(preroll != audio.begin(), "second GOP has preceding audio sample");
    --preroll;
    const auto withoutPreroll = M::calculate(video, &audio, 1, subtract(selectedBytes, *preroll));
    check(withoutPreroll.size() == 1 && withoutPreroll[0].startNs == ranges[0].startNs &&
          withoutPreroll[0].endNs == ranges[0].endNs, "evicted audio preroll removes the second span");
    std::printf("PASS real MP4 timeline: video_samples=%zu audio_samples=%zu complete_end_ns=%lld "
                "first=[%lld,%lld) second=[%lld,%lld)\n", video.size(), audio.size(),
                static_cast<long long>(complete[0].endNs),
                static_cast<long long>(ranges[0].startNs), static_cast<long long>(ranges[0].endNs),
                static_cast<long long>(ranges[1].startNs), static_cast<long long>(ranges[1].endNs));
}
