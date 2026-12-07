#pragma once

#include <cstdint>
#include <cstddef>
#include <vector>

// Conservative mapping for a single, fully indexed MP4 presentation. Samples
// must have already been translated through the container's edit list to the
// public playback timeline. A null audio pointer means the media has no active
// audio track; pass the selected track when audio is enabled.
class SessionTimelineMap {
public:
    struct ByteRange { uint64_t start, end; }; // half-open source offsets
    struct TimeRange { int64_t startNs, endNs; }; // half-open playback time
    // One independently seekable GOP and the source bytes that proved it.
    // Evidence may be conservative: extra bytes can cause a range to disappear,
    // but a missing required byte must never leave that range advertised.
    struct Evidence { TimeRange time; std::vector<ByteRange> bytes; };
    // An indexed candidate is only a reservation request; it does not carry
    // the confirmed-access or residency guarantees required by Evidence.
    struct Candidate { TimeRange time; std::vector<ByteRange> bytes; };
    struct Sample {
        uint64_t offset;
        uint32_t size;
        int64_t startNs;
        int64_t endNs;
        bool randomAccess;
    };

    // Video samples are in decode order. Without confirmedAccess, randomAccess
    // must mean an independently decodable access point; with confirmedAccess,
    // it may instead be a container sync candidate. Audio is in presentation
    // order, may include negative-time codec preroll, and must not overlap.
    // If confirmedAccess is supplied, container sync flags remain GOP
    // boundaries but only entries marked in that vector may start a range.
    // The caller must supply a validated audio decoder preroll requirement;
    // malformed, unsupported or incomplete input must not be advertised.
    // continuationPlayback intersects complete confirmed video GOPs with
    // audio samples and their cached preroll. initialPlayback additionally
    // permits the first GOP to use the actual beginning of the audio stream.
    // Both are for confirmed decoder timelines, not published seek ranges.
    // Fragmented or unindexed containers must not call this API.
    static std::vector<TimeRange> calculate(const std::vector<Sample>& video,
                                            const std::vector<Sample>* audio,
                                            size_t audioPrerollSamples,
                                            const std::vector<ByteRange>& cached,
                                            const std::vector<uint8_t>* confirmedAccess = nullptr,
                                            std::vector<TimeRange>* initialPlayback = nullptr,
                                            std::vector<TimeRange>* continuationPlayback = nullptr,
                                            std::vector<Evidence>* evidence = nullptr);

    // Revalidate each GOP against one current byte snapshot, then merge only
    // the surviving intervals. Empty or malformed input is never advertised.
    static std::vector<TimeRange> validateEvidence(const std::vector<Evidence>& evidence,
                                                   const std::vector<ByteRange>& cached);
    // Potential dependencies for reservation only, independent of cached
    // bytes. Container sync candidates are not proof of an independently
    // decodable frame; this result must never be published as cache coverage.
    // This potentially scans the entire index and belongs on a worker thread.
    static bool candidateDependencies(const std::vector<Sample>& video,
                                      const std::vector<Sample>* selectedAudio,
                                      size_t audioPrerollSamples, int64_t positionNs,
                                      Candidate& result);
};
