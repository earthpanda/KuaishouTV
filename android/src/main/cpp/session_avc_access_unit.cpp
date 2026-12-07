#include "session_avc_access_unit.h"

unsigned SessionAvcAccessUnit::nalLengthBytes(const uint8_t* data, size_t size) noexcept {
    if (!data || size < 7 || data[0] != 1 || (data[4] & 0xfc) != 0xfc ||
        (data[5] & 0xe0) != 0xe0) return 0;
    const unsigned width = (data[4] & 3) + 1;
    if (width == 3) return 0;
    size_t offset = 6;
    const auto skipSets = [&](unsigned count, unsigned expectedType) {
        if (!count) return false;
        for (unsigned i = 0; i < count; ++i) {
            if (size - offset < 2) return false;
            const size_t length = (static_cast<size_t>(data[offset]) << 8) | data[offset + 1];
            offset += 2;
            if (!length || length > size - offset || (data[offset] & 0x80) ||
                (data[offset] & 0x1f) != expectedType) return false;
            offset += length;
        }
        return true;
    };
    if (!skipSets(data[5] & 0x1f, 7) || offset >= size) return 0;
    const unsigned ppsCount = data[offset++];
    if (!skipSets(ppsCount, 8) || offset != size) return 0;
    // High-profile extensions and configuration changes need dedicated handling.
    return width;
}

SessionAvcAccessUnit::Result SessionAvcAccessUnit::classify(
    const uint8_t* data, size_t size, unsigned nalLengthBytes) noexcept {
    // ISO/IEC 14496-15 reserves lengthSizeMinusOne == 2.
    if (!data || !size || (nalLengthBytes != 1 && nalLengthBytes != 2 && nalLengthBytes != 4))
        return Result::Unknown;
    bool idr = false, nonIdr = false;
    size_t offset = 0;
    while (offset < size) {
        if (size - offset < nalLengthBytes) return Result::Unknown;
        uint32_t length = 0;
        for (unsigned i = 0; i < nalLengthBytes; ++i)
            length = (length << 8) | data[offset++];
        if (!length || length > size - offset) return Result::Unknown;
        const uint8_t header = data[offset];
        if (header & 0x80) return Result::Unknown; // forbidden_zero_bit
        const unsigned type = header & 0x1f;
        switch (type) {
            case 1:
                if (length < 2) return Result::Unknown;
                nonIdr = true; break;
            case 5:
                if (length < 2 || (header & 0x60) == 0) return Result::Unknown;
                idr = true; break;
            case 6: case 7: case 8: case 9: case 10: case 11: case 12:
                break;
            default:
                // Partitioned slices and AVC extensions require more parsing.
                return Result::Unknown;
        }
        if (idr && nonIdr) return Result::Unknown;
        offset += length;
    }
    return idr ? Result::Idr : nonIdr ? Result::NonIdr : Result::Unknown;
}
