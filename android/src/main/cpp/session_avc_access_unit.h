#pragma once

#include <cstddef>
#include <cstdint>

// Classifies NAL headers in one length-prefixed AVC access unit. An IDR result
// does not validate slice syntax or prove decodability: callers must validate the
// sample description, parameter sets, presentation ordering, audio preroll,
// source identity and byte coverage before advertising a playable range.
class SessionAvcAccessUnit {
public:
    enum class Result { Unknown, NonIdr, Idr };

    // Validate the framing of an AVCDecoderConfigurationRecord, including
    // SPS/PPS NAL headers, and return its NAL length width. Zero means invalid
    // or unsupported. Parameter-set bitstream syntax is not validated here.
    static unsigned nalLengthBytes(const uint8_t* data, size_t size) noexcept;

    // nalLengthBytes comes from the validated AVCDecoderConfigurationRecord.
    // Unknown means malformed framing, unsupported or no VCL data;
    // NonIdr does not imply that the stream cannot use a recovery point.
    static Result classify(const uint8_t* data, size_t size, unsigned nalLengthBytes) noexcept;
};
