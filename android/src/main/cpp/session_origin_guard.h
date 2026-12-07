#pragma once

#include <cstdint>
#include <string>

// Per-session HTTP representation guard. The caller must inspect each response
// synchronously before accepting body bytes and invalidate cached data on any
// result other than Accept. A new source requires a new guard.
class SessionOriginGuard {
public:
    enum class Result { Accept, Uncacheable, Changed, InvalidResponse };
    struct Response {
        unsigned status;
        uint64_t requestedOffset;
        // For 206, parsed inclusive start/exclusive end and total size.
        // For 200 these fields must be zero; Content-Length may be unknown.
        uint64_t rangeStart;
        uint64_t rangeEnd;
        uint64_t totalSize;
        std::string etag;
        std::string contentEncoding;
    };

    Result inspect(const Response& response);

private:
    enum class State { Initial, Active, Rejected };
    State state_ = State::Initial;
    std::string validator_;
    uint64_t totalSize_ = 0; // zero means not known yet
};
