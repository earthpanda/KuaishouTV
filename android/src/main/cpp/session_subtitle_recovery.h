#pragma once

#include "session_text_fetch_worker.h"
#include "session_text_index.h"
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

// Control-thread coordinator for one confirmed output timeline. It never owns
// a GStreamer pipeline or performs network I/O on the caller's thread.
class SessionSubtitleRecovery {
public:
    struct Origin {
        bool trusted = false;
        std::string uri, etag;
        uint64_t size = 0;
    };
    struct Observation {
        uint64_t generation = 0;
        int track = -1;
        bool trackConfirmed = false;
        int64_t frameNs = -1;
        bool cueVisible = false;
        std::string streamId;
        std::shared_ptr<const SessionTextIndex> index;
        Origin origin;
    };
    enum class State { Inactive, Pending, Unconfirmed, Confirmed, SampleReady };
    struct Result {
        State state = State::Inactive;
        int track = -1;
        SessionTextIndex::Sample sample{};
        std::vector<uint8_t> data;
    };

    explicit SessionSubtitleRecovery(SessionTextFetchWorker& worker) : worker_(worker) {}
    void activate();
    void cancel();
    Result observe(const Observation& observation);
    // Call only after a SampleReady result is validated and injected.
    void sampleApplied(bool success);

private:
    void discardRequest();
    SessionTextFetchWorker& worker_;
    bool active_ = false, attempted_ = false, resolved_ = false, awaiting_ = false;
    uint64_t revision_ = 0, generation_ = 0;
    int track_ = -1;
    std::string stream_;
    Origin origin_;
    SessionTextIndex::Sample sample_{};
};
