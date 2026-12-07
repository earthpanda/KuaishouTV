#include "../../main/cpp/session_timeline_map.h"
#include "../../main/cpp/session_access_index.h"
#include "../../main/cpp/session_cache_playback_gate.h"

#include <cstdio>
#include <cstdlib>
#include <limits>
#include <type_traits>
#include <vector>

namespace {
using M = SessionTimelineMap;
void check(bool ok, const char* reason) {
    if (!ok) { std::fprintf(stderr, "FAIL timeline: %s\n", reason); std::exit(1); }
}
void expect(const std::vector<M::TimeRange>& actual, std::initializer_list<M::TimeRange> wanted) {
    check(actual.size() == wanted.size(), "range count");
    size_t i = 0;
    for (const auto& span : wanted) {
        check(actual[i].startNs == span.startNs && actual[i].endNs == span.endNs, "range endpoints");
        ++i;
    }
}
}

int main() {
    // Decode order differs from presentation order for the first GOP.
    const std::vector<M::Sample> video{
        {0,8,0,10,true}, {8,8,20,30,false}, {16,8,10,20,false},
        {100,8,30,40,true}, {108,8,40,50,false},
        {200,8,50,60,true}, {208,8,60,70,false}};
    std::vector<M::Sample> audio;
    audio.push_back({992,8,-10,0,true}); // Explicit decoder preroll before the first playable sample.
    for (int i=0; i<7; ++i) audio.push_back({uint64_t(1000 + 8*i),8,i*10,(i+1)*10,true});
    const std::vector<M::ByteRange> all{{0,24},{100,116},{200,216},{992,1056}};
    size_t accessIndex = 0;
    SessionAccessIndex lookup(video);
    check(lookup.uniqueSync(0, 8, accessIndex) && accessIndex == 0, "unique candidate matches its sample");
    check(!lookup.uniqueSync(20, 8, accessIndex), "non-sync sample cannot be an access point");
    auto duplicate = video;
    duplicate.push_back({500,8,0,10,false});
    SessionAccessIndex ambiguous(duplicate);
    check(!ambiguous.uniqueSync(0, 8, accessIndex), "non-sync duplicate makes a sync candidate ambiguous");
    expect(M::calculate(video, &audio, 1, all), {{0,70}});
    // Eviction revalidates each GOP's actual video and audio dependencies,
    // including the preceding packet, rather than invalidating all ranges.
    std::vector<M::Evidence> proof;
    expect(M::calculate(video, &audio, 1, all, nullptr, nullptr, nullptr, &proof), {{0,70}});
    expect(M::validateEvidence(proof, all), {{0,70}});
    expect(M::validateEvidence(proof, {{0,24},{200,216},{992,1056}}), {{0,30},{50,70}});
    expect(M::validateEvidence(proof, {{0,24},{100,116},{200,216},{992,1016},{1024,1056}}), {{50,70}});
    expect(M::validateEvidence(proof, {}), {});
    expect(M::validateEvidence(proof, {{0,24},{24,116}}), {});
    std::vector<M::Evidence> proofTwoPackets;
    M::calculate(video, &audio, 2, all, nullptr, nullptr, nullptr, &proofTwoPackets);
    expect(M::validateEvidence(proofTwoPackets, {{0,24},{100,116},{200,216},{992,1008},{1016,1056}}), {{50,70}});
    std::vector<M::Evidence> noProof;
    const std::vector<uint8_t> unconfirmed(video.size(), 0);
    M::calculate(video, &audio, 1, all, &unconfirmed, nullptr, nullptr, &noProof);
    expect(M::validateEvidence(noProof, all), {});
    M::Candidate candidate;
    static_assert(!std::is_convertible<M::Candidate, M::Evidence>::value,
                  "an unverified candidate cannot be passed as cache evidence");
    check(M::candidateDependencies(video, &audio, 2, 35, candidate) &&
          candidate.time.startNs == 30 && candidate.time.endNs == 50 && candidate.bytes.size() == 2 &&
          candidate.bytes[0].start == 100 && candidate.bytes[0].end == 116 &&
          candidate.bytes[1].start == 1008 && candidate.bytes[1].end == 1040,
          "candidate includes the complete GOP and selected audio's two preceding packets");
    const M::Evidence hypothetical{candidate.time, candidate.bytes};
    check(M::validateEvidence({hypothetical}, {}).empty(),
          "hypothetical dependencies are not evidence of cached or playable data");
    auto otherAudio = audio;
    for (auto& sample : otherAudio) sample.offset += 10000;
    check(M::candidateDependencies(video, &otherAudio, 2, 35, candidate) &&
          candidate.bytes.size() == 2 && candidate.bytes[1].start == 11008 && candidate.bytes[1].end == 11040,
          "a different selected audio track supplies its own byte dependencies");
    check(!M::candidateDependencies(video, &audio, 2, 0, candidate) && candidate.bytes.empty(),
          "unsupported initial preroll does not invent a candidate");
    check(!M::candidateDependencies(video, &audio, 2, 70, candidate) && candidate.bytes.empty(),
          "positions beyond indexed media have no candidate");
    auto discontinuousAudio = audio;
    discontinuousAudio[4].startNs = 31;
    check(!M::candidateDependencies(video, &discontinuousAudio, 2, 35, candidate) && candidate.bytes.empty(),
          "a selected audio gap is never bridged by a candidate reservation");
    for (int64_t position = 0; position < 70; ++position) {
        const M::Evidence* expected = nullptr;
        for (const auto& item : proofTwoPackets)
            if (item.time.startNs <= position && position < item.time.endNs) expected = &item;
        const bool found = M::candidateDependencies(video, &audio, 2, position, candidate);
        check(found == (expected != nullptr), "candidate presence matches indexed GOP and audio requirements");
        if (!found) continue;
        check(candidate.time.startNs == expected->time.startNs && candidate.time.endNs == expected->time.endNs &&
              candidate.bytes.size() == expected->bytes.size(), "candidate has the same time and dependency count");
        for (size_t i = 0; i < candidate.bytes.size(); ++i)
            check(candidate.bytes[i].start == expected->bytes[i].start && candidate.bytes[i].end == expected->bytes[i].end,
                  "candidate contains each exact indexed dependency");
    }
    // Exhaustively remove source samples and compare every surviving claim
    // with a fresh mapping. Conservative omissions are permitted, false hits
    // (including a missing preroll or an interleaved gap) are not.
    std::vector<M::Sample> samples = video;
    samples.insert(samples.end(), audio.begin(), audio.end());
    for (uint32_t mask = 0; mask < (1u << samples.size()); ++mask) {
        std::vector<M::ByteRange> present;
        for (size_t i = 0; i < samples.size(); ++i) {
            if (!(mask & (1u << i))) continue;
            M::ByteRange part{samples[i].offset, samples[i].offset + samples[i].size};
            if (!present.empty() && present.back().end == part.start) present.back().end = part.end;
            else present.push_back(part);
        }
        const auto direct = M::calculate(video, &audio, 2, present);
        const auto retained = M::validateEvidence(proofTwoPackets, present);
        for (const auto& span : retained) {
            bool found = false;
            for (const auto& actual : direct)
                if (actual.startNs <= span.startNs && actual.endNs >= span.endNs) found = true;
            check(found, "evidence cannot advertise bytes absent from fresh mapping");
        }
    }
    std::vector<M::Sample> tooManyGops;
    for (int i = 0; i < 4097; ++i) tooManyGops.push_back({uint64_t(i * 8),8,i,i + 1,true});
    std::vector<M::Evidence> bounded;
    expect(M::calculate(tooManyGops, nullptr, 0, {{0,4097 * 8}}, nullptr, nullptr, nullptr, &bounded), {{0,4097}});
    check(bounded.empty(), "overlarge evidence is withheld rather than truncated unsafely");
    check(M::candidateDependencies(tooManyGops, nullptr, 0, 10, candidate) &&
          candidate.time.startNs == 10 && candidate.time.endNs == 11 &&
          candidate.bytes.size() == 1 && candidate.bytes[0].start == 80 && candidate.bytes[0].end == 88,
          "targeted lookup handles a long index without building all GOP evidence");
    std::vector<M::Sample> oversizedGop;
    for (int i = 0; i < 8193; ++i) oversizedGop.push_back({uint64_t(i * 16), 8, i, i + 1, i == 0});
    check(!M::candidateDependencies(oversizedGop, nullptr, 0, 10, candidate) && candidate.bytes.empty(),
          "a single overlarge GOP cannot produce an incomplete reservation");
    const std::vector<M::Sample> videoWithGap{{0,8,0,10,true},{16,8,10,20,false}};
    const std::vector<M::Sample> gapAudio{{100,8,-10,0,true},{108,8,0,10,true},{116,8,10,20,true}};
    std::vector<M::Evidence> gapProof;
    M::calculate(videoWithGap, &gapAudio, 1, {{0,24},{100,124}}, nullptr, nullptr, nullptr, &gapProof);
    expect(M::validateEvidence(gapProof, {{0,8},{16,24},{100,124}}), {{0,20}});
    expect(M::calculate(video, nullptr, 0, all), {{0,70}});
    const std::vector<uint8_t> confirmed{1,0,0,0,0,1,0};
    expect(M::calculate(video, &audio, 1, all, &confirmed), {{0,30},{50,70}});
    const std::vector<uint8_t> noneConfirmed(video.size(), 0);
    expect(M::calculate(video, &audio, 1, all, &noneConfirmed), {});
    const std::vector<uint8_t> wrongSize{1};
    expect(M::calculate(video, &audio, 1, all, &wrongSize), {});
    expect(M::calculate(video, &audio, 1, {{0,24},{200,216},{992,1056}}), {{0,30},{50,70}});
    // Missing a reference frame invalidates its entire GOP, not just one frame.
    expect(M::calculate(video, &audio, 1, {{0,8},{16,24},{100,116},{200,216},{992,1056}}), {{30,70}});
    // A cached picture without the selected audio bytes is not advertised.
    expect(M::calculate(video, &audio, 1, {{0,24},{100,116},{200,216},{992,1024},{1032,1056}}),
           {{0,30},{50,70}});
    // A preceding AAC packet may be needed to prime the decoder at the next GOP.
    expect(M::calculate(video, &audio, 1, {{0,24},{100,116},{200,216},{992,1016},{1024,1056}}),
           {{50,70}});
    // qtdemux's pull-based AAC seek backs up two packets. The second GOP
    // must not remain advertised when only its immediately previous packet is cached.
    const std::vector<M::ByteRange> missingSecondLeadIn{{0,24},{100,116},{200,216},{992,1008},{1016,1056}};
    expect(M::calculate(video, &audio, 1, missingSecondLeadIn), {{30,70}});
    expect(M::calculate(video, &audio, 2, missingSecondLeadIn), {{50,70}});
    // A confirmed decoder already at 40 can continue once the following
    // audio and its two real preceding packets are cached, even if the GOP's
    // earlier audio could not support a seek at 30.
    std::vector<M::TimeRange> continuing;
    expect(M::calculate(video, &audio, 2, missingSecondLeadIn, nullptr, nullptr, &continuing), {{50,70}});
    expect(continuing, {{40,70}});
    auto secondsVideo = video;
    auto secondsAudio = audio;
    for (auto& sample : secondsVideo) { sample.startNs *= 1'000'000'000LL; sample.endNs *= 1'000'000'000LL; }
    for (auto& sample : secondsAudio) { sample.startNs *= 1'000'000'000LL; sample.endNs *= 1'000'000'000LL; }
    auto strictSeconds = M::calculate(secondsVideo, &secondsAudio, 2, missingSecondLeadIn, nullptr, nullptr, &continuing);
    check(!SessionCachePlaybackGate::hasRunway(strictSeconds, 40'000'000'000LL, 1.0, false, -1),
          "strict public range cannot prove an earlier frame");
    check(SessionCachePlaybackGate::hasRunway(continuing, 40'000'000'000LL, 1.0, false, -1),
          "confirmed decoder can use exact cached continuation coverage");
    check(!SessionCachePlaybackGate::hasRunway(continuing, 39'999'999'999LL, 1.0, false, -1),
          "continuation never fills an unconfirmed gap with a tolerance");
    expect(M::calculate(video, &audio, 2, {{0,24},{100,108},{200,216},{992,1008},{1016,1056}},
                        nullptr, nullptr, &continuing), {{50,70}});
    expect(continuing, {{50,70}}); // Partial video GOP cannot provide a bridge.
    const std::vector<uint8_t> noMiddleAccess{1,0,0,0,0,1,0};
    expect(M::calculate(video, &audio, 2, missingSecondLeadIn, &noMiddleAccess, nullptr, &continuing), {{50,70}});
    expect(continuing, {{50,70}}); // Cached bytes without a verified access point are insufficient.
    const std::vector<M::Sample> withoutPreroll(audio.begin() + 1, audio.end());
    expect(M::calculate(video, &withoutPreroll, 1, all), {{30,70}});
    // Initial playback may use the actual start of the audio stream even when
    // there are fewer than two earlier packets; published seek ranges stay strict.
    std::vector<M::TimeRange> initial;
    expect(M::calculate(video, &audio, 2, all, nullptr, &initial), {{30,70}});
    expect(initial, {{0,70}});
    expect(M::calculate(video, &audio, 2, {{0,24},{100,116},{200,216},{1000,1056}}, nullptr, &initial), {{30,70}});
    expect(initial, {{20,70}}); // Later packets cannot prove playback from zero.
    check(!SessionCachePlaybackGate::hasRunway(initial, 0, 1.0, false, -1),
          "the real first audio packet is still required at startup");
    expect(M::calculate(video, &audio, 2, {{0,8},{16,24},{100,116},{200,216},{992,1056}}, nullptr, &initial), {{30,70}});
    expect(initial, {{30,70}}); // A missing video sample cannot bootstrap playback.
    const std::vector<uint8_t> initialUnconfirmed{0,0,0,1,0,1,0};
    expect(M::calculate(video, &audio, 2, all, &initialUnconfirmed, &initial), {{30,70}});
    expect(initial, {{30,70}}); // A container sync flag alone is insufficient.
    auto noAccess = video;
    noAccess[0].randomAccess = false;
    expect(M::calculate(noAccess, &audio, 1, all), {{30,70}});
    auto gap = audio;
    gap[3].startNs = 21;
    expect(M::calculate(video, &gap, 1, all), {{30,70}});
    auto badOrder = audio;
    badOrder[3].startNs = 9;
    expect(M::calculate(video, &badOrder, 1, all), {});
    auto overflow = video;
    overflow[0].offset = std::numeric_limits<uint64_t>::max() - 1;
    expect(M::calculate(overflow, &audio, 1, all), {});
    expect(M::calculate(video, &audio, 1, {{0,24},{24,116}}), {});
    expect(M::calculate(video, &audio, 1, {{100,116},{0,24}}), {});
    const std::vector<M::Sample> none;
    expect(M::calculate(video, &none, 1, all), {});
    auto leading = video;
    leading[4].startNs = 25;
    expect(M::calculate(leading, &audio, 1, all), {{0,30},{50,70}});
    const std::vector<M::TimeRange> cached{{2'000'000'000, 7'000'000'000}, {10'000'000'000, 11'000'000'000}};
    check(SessionCachePlaybackGate::hasRunway(cached, 4'000'000'000, 1.0, false, -1), "cached playback has two seconds");
    check(!SessionCachePlaybackGate::hasRunway(cached, 5'500'000'000, 1.0, false, -1), "short cache cannot start playback");
    check(SessionCachePlaybackGate::hasRunway(cached, 5'500'000'000, 1.0, true, -1), "playing can use the lower continuation threshold");
    check(!SessionCachePlaybackGate::hasRunway(cached, 5'600'000'000, 1.0, true, -1), "playback stops before verified data is exhausted");
    check(!SessionCachePlaybackGate::hasRunway(cached, 4'000'000'000, 2.0, false, -1), "double speed needs twice the media runway");
    check(!SessionCachePlaybackGate::hasRunway(cached, 9'000'000'000, 1.0, true, -1), "a gap is never playable");
    check(SessionCachePlaybackGate::hasRunway(cached, 10'500'000'000, 1.0, false, 11'000'000'000), "fully cached end can finish");
    check(!SessionCachePlaybackGate::hasRunway(cached, 10'500'000'000, 0.0, false, -1), "invalid speed cannot permit playback");
    std::puts("PASS session timeline mapping");
}
