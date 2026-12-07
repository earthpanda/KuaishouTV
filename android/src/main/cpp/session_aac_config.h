#pragma once

#include <cstddef>
#include <cstdint>

// Narrow diagnostic AAC-LC configuration gate. A successful parse says only
// that the configuration matches the formats under investigation; it does
// not prove decoder preroll, sample accuracy or audible output.
class SessionAacConfig {
public:
    static bool supported(const uint8_t* data, size_t size, unsigned& channels) noexcept;
};
