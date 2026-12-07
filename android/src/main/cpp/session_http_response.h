#pragma once

#include "session_origin_guard.h"

#include <string_view>

// Strictly decode the response facts used by SessionOriginGuard. Unsupported
// or malformed headers return false and must never be admitted to a cache.
class SessionHttpResponse {
public:
    static bool parse(unsigned status, std::string_view requestedRange,
                      std::string_view contentRange, std::string_view etag,
                      std::string_view contentEncoding, SessionOriginGuard::Response& out);
};
