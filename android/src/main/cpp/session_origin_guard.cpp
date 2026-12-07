#include "session_origin_guard.h"

#include <algorithm>

namespace {
bool strongEtag(const std::string& value) {
    // An opaque-tag is a quoted sequence of etagc octets. Reject weak tags,
    // control bytes, double quotes within the tag and unreasonable headers.
    if (value.size() < 2 || value.size() > 1024 || value.front() != '"' || value.back() != '"')
        return false;
    return std::all_of(value.begin() + 1, value.end() - 1, [](unsigned char c) {
        return c == 0x21 || (c >= 0x23 && c <= 0x7e) || c >= 0x80;
    });
}

bool identityEncoding(const std::string& value) {
    if (value.empty()) return true;
    static constexpr char identity[] = "identity";
    if (value.size() != sizeof(identity) - 1) return false;
    for (size_t i = 0; i < value.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(value[i]);
        if (c >= 'A' && c <= 'Z') c = static_cast<unsigned char>(c + ('a' - 'A'));
        if (c != static_cast<unsigned char>(identity[i])) return false;
    }
    return true;
}
}

SessionOriginGuard::Result SessionOriginGuard::inspect(const Response& response) {
    if (state_ == State::Rejected) return Result::InvalidResponse;
    if ((response.status != 200 && response.status != 206) ||
        (response.status == 200 && (response.requestedOffset != 0 || response.rangeStart ||
                                    response.rangeEnd || response.totalSize)) ||
        (response.status == 206 && (response.rangeStart != response.requestedOffset ||
                                    response.rangeEnd <= response.rangeStart ||
                                    response.totalSize < response.rangeEnd))) {
        state_ = State::Rejected;
        return Result::InvalidResponse;
    }
    if (!strongEtag(response.etag) || !identityEncoding(response.contentEncoding)) {
        state_ = State::Rejected;
        return Result::Uncacheable;
    }
    if (state_ == State::Active &&
        (response.etag != validator_ ||
         (totalSize_ && response.totalSize && totalSize_ != response.totalSize))) {
        state_ = State::Rejected;
        return Result::Changed;
    }
    if (state_ == State::Initial) {
        validator_ = response.etag;
        state_ = State::Active;
    }
    if (response.totalSize) totalSize_ = response.totalSize;
    return Result::Accept;
}
