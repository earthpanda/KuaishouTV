#include "session_http_response.h"

#include <cctype>
#include <limits>

namespace {
bool prefix(std::string_view& value, std::string_view expected) {
    if (value.size() < expected.size()) return false;
    for (size_t i = 0; i < expected.size(); ++i)
        if (std::tolower(static_cast<unsigned char>(value[i])) != expected[i]) return false;
    value.remove_prefix(expected.size());
    return true;
}
bool number(std::string_view& value, uint64_t& out) {
    if (value.empty() || value.front() < '0' || value.front() > '9') return false;
    uint64_t result = 0;
    do {
        const unsigned digit = static_cast<unsigned>(value.front() - '0');
        if (result > (std::numeric_limits<uint64_t>::max() - digit) / 10) return false;
        result = result * 10 + digit;
        value.remove_prefix(1);
    } while (!value.empty() && value.front() >= '0' && value.front() <= '9');
    out = result;
    return true;
}
bool character(std::string_view& value, char expected) {
    if (value.empty() || value.front() != expected) return false;
    value.remove_prefix(1);
    return true;
}
}

bool SessionHttpResponse::parse(unsigned status, std::string_view requestedRange,
                                std::string_view contentRange, std::string_view etag,
                                std::string_view contentEncoding, SessionOriginGuard::Response& out) {
    if (requestedRange.size() > 128 || contentRange.size() > 128 || etag.size() > 1024 ||
        contentEncoding.size() > 64) return false;
    uint64_t requestedStart = 0, requestedLast = 0, start = 0, last = 0, total = 0;
    const bool ranged = !requestedRange.empty();
    bool bounded = false;
    if (ranged) {
        if (!prefix(requestedRange, "bytes=") || !number(requestedRange, requestedStart) ||
            !character(requestedRange, '-')) return false;
        if (!requestedRange.empty()) {
            bounded = true;
            if (!number(requestedRange, requestedLast) || requestedLast < requestedStart) return false;
        }
        if (!requestedRange.empty()) return false;
    }
    if (status == 200) {
        if (ranged || !contentRange.empty()) return false;
    } else if (status == 206) {
        if (!ranged || !prefix(contentRange, "bytes ") || !number(contentRange, start) ||
            !character(contentRange, '-') || !number(contentRange, last) ||
            !character(contentRange, '/') || !number(contentRange, total) || !contentRange.empty() ||
            start != requestedStart || last < start || last == std::numeric_limits<uint64_t>::max() ||
            total <= last || (bounded && last > requestedLast)) return false;
        ++last; // Convert the inclusive HTTP end to an exclusive offset.
    } else return false;
    out = {status, requestedStart, start, last, total, std::string(etag), std::string(contentEncoding)};
    return true;
}
