#pragma once

#include <gst/gst.h>
#include <cstdint>
#include <string>
#include <utility>
#include <vector>
#include "session_origin_guard.h"

// Source identity observed on the main pipeline's HTTP bus. The caller owns
// source/message generation checks before forwarding a response.
class SessionTextOrigin {
public:
    explicit SessionTextOrigin(std::string uri) : uri_(std::move(uri)) {}
    bool observe(const GstStructure* message);
    bool ready() const { return valid_ && !awaitingResponse_ && !etag_.empty() && size_ != 0; }
    // Keep the prior guard for comparison, but do not trust it as evidence
    // that a newly rebuilt source has returned the same representation.
    void requireNewResponse() { awaitingResponse_ = true; }
    bool changed() const { return changed_; }
    const std::string& uri() const { return uri_; }
    const std::string& etag() const { return etag_; }
    uint64_t size() const { return size_; }
#ifdef PLAYBACK_DIAGNOSTICS
    void testInvalidate() { valid_ = false; }
#endif
private:
    std::string uri_, etag_;
    uint64_t size_ = 0;
    bool valid_ = true;
    bool changed_ = false;
    bool awaitingResponse_ = false;
    SessionOriginGuard guard_;
};

// Control-thread-only bounded text sample retrieval used by the session worker.
// Its owner cancels on seek replacement, track/source change and teardown, and
// checks its operation identity before consuming the result.
class SessionTextRangeFetch {
public:
    // Inconsistent means this response disagrees with the main source's
    // identity. It does not alone prove why the server returned another entity.
    enum class Status { Idle, Pending, Complete, Rejected, Failed, Inconsistent };
    struct Request {
        std::string uri;
        std::string strongEtag;
        uint64_t entityBytes = 0;
        uint64_t offset = 0;
        uint32_t size = 0;
    };
    SessionTextRangeFetch() = default;
    ~SessionTextRangeFetch();
    SessionTextRangeFetch(const SessionTextRangeFetch&) = delete;
    SessionTextRangeFetch& operator=(const SessionTextRangeFetch&) = delete;
    bool start(Request request);
    Status poll();
    void cancel();
    const std::vector<uint8_t>& data() const { return data_; }
    bool headersAccepted() const { return headersAccepted_; }
private:
    void cleanup();
    enum class HeaderMode { Reject, Range, Linear, Inconsistent };
    HeaderMode acceptHeaders(const GstStructure* structure) const;
    GstElement* pipeline_ = nullptr;
    GstElement* sink_ = nullptr;
    GstBus* bus_ = nullptr;
    Request request_;
    std::vector<uint8_t> data_;
    Status status_ = Status::Idle;
    bool headersAccepted_ = false;
    bool linear_ = false;
    uint64_t skipped_ = 0;
};
