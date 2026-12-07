#include "../../main/cpp/session_cached_avc_scanner.h"
#include "../../main/cpp/session_access_index.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <sys/resource.h>
#include <vector>

namespace {
using M = SessionTimelineMap;
using S = SessionCachedAvcScanner;
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL cached AVC scanner: %s\n", message); std::exit(1); }
}
std::vector<uint8_t> read(const char* path) {
    std::ifstream input(path, std::ios::binary);
    check(input.good(), "open real AVC sample");
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}
}

int main(int argc, char** argv) {
    check(argc == 3, "real IDR and non-IDR samples required");
    // IDR at byte 10; a container sync candidate at byte 30 is non-IDR.
    const std::vector<M::Sample> video{{10,6,0,10,true},{30,6,10,20,true}};
    const std::vector<M::Sample> audio{{50,4,0,20,true}};
    const uint8_t idr[]{0,0,0,2,0x65,0x80};
    const uint8_t nonIdr[]{0,0,0,2,0x61,0x80};
    S scanner(video, audio, 4, 1024);
    check(scanner.valid(), "valid index");
    std::vector<size_t> found;
    scanner.consume(10, idr, 3, found);
    check(found.empty(), "partial sample stays unknown");
    scanner.consume(13, idr + 3, 3, found);
    check(found.size() == 1 && found[0] == 0, "contiguous cached pieces confirm IDR");
    scanner.consume(30, nonIdr, sizeof(nonIdr), found);
    check(found.size() == 1, "non-IDR container sync remains unknown");
    S gap(video, audio, 4, 1024);
    found.clear();
    gap.consume(10, idr, 2, found);
    gap.consume(13, idr + 3, 3, found);
    check(found.empty(), "gap cannot assemble an access point");
    gap.consume(10, idr, sizeof(idr), found);
    check(found.size() == 1 && found[0] == 0, "complete later rewrite can confirm");
    auto overlappingAudio = audio;
    overlappingAudio.push_back({12,1,0,1,true});
    S ambiguous(video, overlappingAudio, 4, 1024);
    found.clear();
    ambiguous.consume(10, idr, sizeof(idr), found);
    check(found.empty(), "overlapping audio makes video bytes ambiguous");
    auto duplicate = video;
    duplicate.push_back({10,6,100,110,false});
    S duplicateScanner(duplicate, audio, 4, 1024);
    duplicateScanner.consume(10, idr, sizeof(idr), found);
    check(found.empty(), "overlapping video sample stays unknown");
    S tooLarge(video, audio, 4, 5);
    tooLarge.consume(10, idr, sizeof(idr), found);
    check(found.empty(), "sample size limit is conservative");
    S wrongWidth(video, audio, 3, 1024);
    check(!wrongWidth.valid(), "reserved NAL width rejected");
    const auto realIdr = read(argv[1]);
    const auto realNonIdr = read(argv[2]);
    check(realIdr.size() > 20 && realIdr.size() < 1024 * 1024 &&
          realNonIdr.size() > 20 && realNonIdr.size() < 1024 * 1024, "real sample sizes");
    const uint64_t secondOffset = 100 + realIdr.size() + 16;
    const std::vector<M::Sample> realVideo{{100,static_cast<uint32_t>(realIdr.size()),0,10,true},
        {secondOffset,static_cast<uint32_t>(realNonIdr.size()),10,20,true}};
    S real(realVideo, {}, 4, 1024 * 1024);
    found.clear();
    real.consume(100, realIdr.data(), 17, found);
    real.consume(117, realIdr.data() + 17, realIdr.size() - 17, found);
    real.consume(secondOffset, realNonIdr.data(), realNonIdr.size(), found);
    check(found.size() == 1 && found[0] == 0, "real split IDR confirmed, open-GOP non-IDR excluded");
    // Exercise the configured 400k total-sample ceiling on-device. This is a
    // bounded worker benchmark, not a measurement of demux extraction or UI.
    rusage before{}, after{};
    check(getrusage(RUSAGE_SELF, &before) == 0, "read initial resource usage");
    const auto started = std::chrono::steady_clock::now();
    std::vector<M::Sample> largeVideo, largeAudio;
    largeVideo.reserve(200000); largeAudio.reserve(200000);
    for (size_t i = 0; i < 200000; ++i) {
        const auto start = static_cast<int64_t>(i * 100);
        largeVideo.push_back({i * 16, 6, start, start + 100, i % 20 == 0});
        largeAudio.push_back({i * 16 + 8, 4, start, start + 100, true});
    }
    SessionAccessIndex largeLookup(largeVideo);
    S large(largeVideo, largeAudio, 4, 1024);
    size_t largeIndex = 0;
    check(large.valid() && largeLookup.uniqueSync(19998000, 6, largeIndex) && largeIndex == 199980,
          "large index resolves the intended sync candidate");
    found.clear();
    large.consume(199980 * 16, idr, sizeof(idr), found);
    check(found.size() == 1 && found[0] == 199980, "large index confirms the correct cached sample");
    check(getrusage(RUSAGE_SELF, &after) == 0, "read peak resource usage");
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - started).count();
    std::printf("CACHED_AVC_LARGE samples=400000 elapsed_ms=%lld peak_rss_increase_kib=%ld\n",
                static_cast<long long>(elapsed), after.ru_maxrss - before.ru_maxrss);
    std::puts("PASS cached AVC scanner: partial writes, gaps, non-IDR and overlap");
}
