#include "session_text_range_fetch.h"
#include "session_http_response.h"
#include "session_origin_guard.h"
#include <gst/app/gstappsink.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <utility>

namespace {
const char* header(const GstStructure* headers, const char* name) {
    if (!headers) return nullptr;
    for (gint i = 0; i < gst_structure_n_fields(headers); ++i) {
        const char* field = gst_structure_nth_field_name(headers, i);
        if (g_ascii_strcasecmp(field, name) == 0) return gst_structure_get_string(headers, field);
    }
    return nullptr;
}
const char* valueOrEmpty(const char* value) { return value ? value : ""; }
bool positiveLength(const char* value, uint64_t& result) {
    if (!value || !*value) return false;
    uint64_t number = 0;
    for (const char* p = value; *p; ++p) {
        if (*p < '0' || *p > '9') return false;
        const unsigned digit = static_cast<unsigned>(*p - '0');
        if (number > (std::numeric_limits<uint64_t>::max() - digit) / 10) return false;
        number = number * 10 + digit;
    }
    result = number;
    return number != 0;
}
}

bool SessionTextOrigin::observe(const GstStructure* structure) {
    if (!valid_ || !structure || !gst_structure_has_name(structure, "http-headers")) return false;
    const char* uri = gst_structure_get_string(structure, "uri");
    if (!uri || uri_ != uri) return false;
    guint status = 0;
    const GValue* requestValue = gst_structure_get_value(structure, "request-headers");
    const GValue* responseValue = gst_structure_get_value(structure, "response-headers");
    const auto* requestHeaders = requestValue ? gst_value_get_structure(requestValue) : nullptr;
    const auto* responseHeaders = responseValue ? gst_value_get_structure(responseValue) : nullptr;
    SessionOriginGuard::Response facts{};
    const bool hasStatus = gst_structure_get_uint(structure, "http-status-code", &status);
    const bool parsed = hasStatus && SessionHttpResponse::parse(status, valueOrEmpty(header(requestHeaders, "Range")),
            valueOrEmpty(header(responseHeaders, "Content-Range")), valueOrEmpty(header(responseHeaders, "ETag")),
            valueOrEmpty(header(responseHeaders, "Content-Encoding")), facts);
    const auto inspected = parsed ? guard_.inspect(facts) : SessionOriginGuard::Result::InvalidResponse;
    if (inspected == SessionOriginGuard::Result::Changed) changed_ = true;
#ifdef PLAYBACK_DIAGNOSTICS
    if (std::getenv("PLAYBACK_TEST_TEXT_CACHE_TRACE"))
        std::fprintf(stderr, "TEXT_ORIGIN status=%u range_present=%d content_range_present=%d etag_present=%d parsed=%d guard=%d\n",
            status, header(requestHeaders, "Range") != nullptr, header(responseHeaders, "Content-Range") != nullptr,
            header(responseHeaders, "ETag") != nullptr, parsed, static_cast<int>(inspected));
#endif
    if (!parsed || inspected != SessionOriginGuard::Result::Accept) {
        valid_ = false; return false;
    }
    uint64_t length = 0;
    if ((status == 200 && !positiveLength(header(responseHeaders, "Content-Length"), length)) ||
        (status == 206 && (length = facts.totalSize) == 0) ||
        (size_ && size_ != length)) {
        if (size_ && length && size_ != length) changed_ = true;
        valid_ = false; return false;
    }
    etag_ = facts.etag;
    size_ = length;
    awaitingResponse_ = false;
    return true;
}

SessionTextRangeFetch::~SessionTextRangeFetch() { cleanup(); }

bool SessionTextRangeFetch::start(Request request) {
    cancel();
    SessionOriginGuard baseline;
    const SessionOriginGuard::Response identity{200, 0, 0, 0, 0, request.strongEtag, ""};
    if ((request.uri.compare(0, 7, "http://") != 0 && request.uri.compare(0, 8, "https://") != 0) ||
        baseline.inspect(identity) != SessionOriginGuard::Result::Accept || request.size == 0 || request.size > 32768 ||
        request.entityBytes == 0 || request.offset >= request.entityBytes ||
        request.size > request.entityBytes - request.offset) return false;
    request_ = std::move(request);
    pipeline_ = gst_pipeline_new(nullptr);
    auto* source = gst_element_factory_make("souphttpsrc", nullptr);
    sink_ = gst_element_factory_make("appsink", nullptr);
    if (!pipeline_ || !source || !sink_) {
        if (source) gst_object_unref(source);
        if (sink_) gst_object_unref(sink_);
        sink_ = nullptr;
        cleanup();
        return false;
    }
    gchar* range = g_strdup_printf("bytes=%" G_GUINT64_FORMAT "-%" G_GUINT64_FORMAT,
        request_.offset, request_.offset + request_.size - 1);
    GstStructure* headers = gst_structure_new("headers", "Range", G_TYPE_STRING, range, nullptr);
    g_free(range);
    g_object_set(source, "location", request_.uri.c_str(), "extra-headers", headers,
        "automatic-redirect", FALSE, "blocksize", 32768u, "timeout", 15u, "retries", 0, nullptr);
    gst_structure_free(headers);
    g_object_set(sink_, "sync", FALSE, "max-buffers", 1u, "wait-on-eos", FALSE, nullptr);
    gst_bin_add_many(GST_BIN(pipeline_), source, sink_, nullptr);
    if (!gst_element_link(source, sink_)) { cleanup(); return false; }
    bus_ = gst_element_get_bus(pipeline_);
    if (!bus_ || gst_element_set_state(pipeline_, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
        cleanup(); return false;
    }
    status_ = Status::Pending;
    return true;
}

SessionTextRangeFetch::HeaderMode SessionTextRangeFetch::acceptHeaders(const GstStructure* structure) const {
    if (!structure || !gst_structure_has_name(structure, "http-headers")) return HeaderMode::Reject;
    const char* uri = gst_structure_get_string(structure, "uri");
    if (!uri || request_.uri != uri) return HeaderMode::Reject;
    guint status = 0;
    const GValue* requestValue = gst_structure_get_value(structure, "request-headers");
    const GValue* responseValue = gst_structure_get_value(structure, "response-headers");
    const auto* requestHeaders = requestValue ? gst_value_get_structure(requestValue) : nullptr;
    const auto* responseHeaders = responseValue ? gst_value_get_structure(responseValue) : nullptr;
    if (!gst_structure_get_uint(structure, "http-status-code", &status)) return HeaderMode::Reject;
    const char* requested = header(requestHeaders, "Range");
    const char* contentRange = header(responseHeaders, "Content-Range");
    const char* tag = header(responseHeaders, "ETag");
    const char* encoding = header(responseHeaders, "Content-Encoding");
    uint64_t length = 0;
    if (!positiveLength(header(responseHeaders, "Content-Length"), length)) return HeaderMode::Reject;
    if (status == 200 && requested && (!contentRange || !*contentRange)) {
        gchar* expected = g_strdup_printf("bytes=%" G_GUINT64_FORMAT "-%" G_GUINT64_FORMAT,
            request_.offset, request_.offset + request_.size - 1);
        const bool matches = g_ascii_strcasecmp(requested, expected) == 0;
        g_free(expected);
        SessionOriginGuard::Response whole{};
        SessionOriginGuard guard;
        if (matches && SessionHttpResponse::parse(200, "", "", valueOrEmpty(tag), valueOrEmpty(encoding), whole) &&
            guard.inspect(whole) == SessionOriginGuard::Result::Accept &&
            (whole.etag != request_.strongEtag || length != request_.entityBytes)) return HeaderMode::Inconsistent;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (status == 200 && g_strcmp0(g_getenv("PLAYBACK_TEST_TEXT_LINEAR"), "1") == 0 &&
        request_.offset <= 8 * 1024 * 1024 && length == request_.entityBytes &&
        requested && (!contentRange || !*contentRange)) {
        gchar* expected = g_strdup_printf("bytes=%" G_GUINT64_FORMAT "-%" G_GUINT64_FORMAT,
            request_.offset, request_.offset + request_.size - 1);
        const bool matches = g_ascii_strcasecmp(requested, expected) == 0;
        g_free(expected);
        SessionOriginGuard::Response facts{};
        SessionOriginGuard guard;
        if (matches && SessionHttpResponse::parse(200, "", "", valueOrEmpty(tag), valueOrEmpty(encoding), facts) &&
            guard.inspect(facts) == SessionOriginGuard::Result::Accept && facts.etag == request_.strongEtag)
            return HeaderMode::Linear;
        return HeaderMode::Reject;
    }
#endif
    SessionOriginGuard::Response facts{};
    if (!SessionHttpResponse::parse(status, valueOrEmpty(requested), valueOrEmpty(contentRange),
        valueOrEmpty(tag), valueOrEmpty(encoding), facts)) return HeaderMode::Reject;
    SessionOriginGuard guard;
    if (guard.inspect(facts) != SessionOriginGuard::Result::Accept || facts.status != 206 ||
        facts.rangeStart != request_.offset || facts.rangeEnd != request_.offset + request_.size ||
        length != request_.size) return HeaderMode::Reject;
    if (facts.etag != request_.strongEtag || facts.totalSize != request_.entityBytes) return HeaderMode::Inconsistent;
    return HeaderMode::Range;
}

SessionTextRangeFetch::Status SessionTextRangeFetch::poll() {
    if (status_ != Status::Pending) return status_;
    bool eos = false;
    for (unsigned i = 0; i < 64; ++i) {
        GstMessage* message = gst_bus_pop(bus_);
        if (!message) break;
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ELEMENT) {
            const auto* facts = gst_message_get_structure(message);
            if (facts && gst_structure_has_name(facts, "http-headers")) {
                const auto mode = acceptHeaders(facts);
                headersAccepted_ = mode == HeaderMode::Range || mode == HeaderMode::Linear;
                linear_ = mode == HeaderMode::Linear;
                if (mode == HeaderMode::Inconsistent) status_ = Status::Inconsistent;
                else if (!headersAccepted_) status_ = Status::Rejected;
            }
        } else if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR) status_ = Status::Failed;
        else if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_EOS) eos = true;
        gst_message_unref(message);
        if (status_ != Status::Pending) break;
    }
    if (status_ == Status::Pending && headersAccepted_) {
        for (unsigned i = 0; i < 16; ++i) {
            GstSample* sample = gst_app_sink_try_pull_sample(GST_APP_SINK(sink_), 0);
            if (!sample) break;
            GstBuffer* buffer = gst_sample_get_buffer(sample);
            GstMapInfo map{};
            if (!buffer || !gst_buffer_map(buffer, &map, GST_MAP_READ)) status_ = Status::Failed;
            else {
                size_t skip = 0;
                if (linear_ && skipped_ < request_.offset) {
                    skip = static_cast<size_t>(std::min<uint64_t>(map.size, request_.offset - skipped_));
                    skipped_ += skip;
                }
                const size_t available = map.size - skip;
                const size_t needed = request_.size - data_.size();
                if (!linear_ && available > needed) status_ = Status::Rejected;
                else try { data_.insert(data_.end(), map.data + skip, map.data + skip + std::min(available, needed)); }
                    catch (...) { status_ = Status::Failed; }
                gst_buffer_unmap(buffer, &map);
            }
            gst_sample_unref(sample);
            if (status_ != Status::Pending) break;
        }
        if (status_ == Status::Pending && data_.size() == request_.size) status_ = Status::Complete;
        else if (status_ == Status::Pending && eos) status_ = Status::Failed;
    } else if (status_ == Status::Pending && eos) status_ = Status::Failed;
    if (status_ != Status::Pending) {
        if (status_ != Status::Complete) data_.clear();
        cleanup();
    }
    return status_;
}

void SessionTextRangeFetch::cleanup() {
    if (pipeline_) { gst_element_set_state(pipeline_, GST_STATE_NULL); gst_object_unref(pipeline_); }
    if (bus_) gst_object_unref(bus_);
    pipeline_ = nullptr; sink_ = nullptr; bus_ = nullptr;
}

void SessionTextRangeFetch::cancel() {
    cleanup();
    request_ = {};
    data_.clear();
    headersAccepted_ = false;
    linear_ = false;
    skipped_ = 0;
    status_ = Status::Idle;
}
