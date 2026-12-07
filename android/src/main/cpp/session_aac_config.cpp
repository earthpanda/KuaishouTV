#include "session_aac_config.h"

namespace {
class Bits {
public:
    Bits(const uint8_t* data, size_t size) : data_(data), bits_(size * 8) {}
    bool take(unsigned count, unsigned& result) noexcept {
        if (count > 32 || count > bits_ - position_) return false;
        result = 0;
        for (unsigned i = 0; i < count; ++i) {
            result = (result << 1) | ((data_[position_ / 8] >> (7 - position_ % 8)) & 1);
            ++position_;
        }
        return true;
    }
    bool zeroPadding() noexcept {
        unsigned bit = 0;
        while (position_ < bits_) if (!take(1, bit) || bit) return false;
        return true;
    }
private:
    const uint8_t* data_;
    size_t bits_, position_ = 0;
};
}

bool SessionAacConfig::supported(const uint8_t* data, size_t size, unsigned& channels) noexcept {
    channels = 0;
    if (!data || size < 5 || size > 64) return false;
    Bits bits(data, size);
    unsigned object = 0, frequency = 0, channelConfig = 0, frameLength = 0;
    unsigned dependsOnCore = 0, extension = 0, sync = 0, extensionObject = 0, sbr = 0;
    if (!bits.take(5, object) || object != 2 || !bits.take(4, frequency) || frequency != 3 ||
        !bits.take(4, channelConfig) || (channelConfig != 1 && channelConfig != 2) ||
        !bits.take(1, frameLength) || frameLength || !bits.take(1, dependsOnCore) || dependsOnCore ||
        !bits.take(1, extension) || extension || !bits.take(11, sync) || sync != 0x2b7 ||
        !bits.take(5, extensionObject) || extensionObject != 5 || !bits.take(1, sbr) || sbr ||
        !bits.zeroPadding()) return false;
    channels = channelConfig;
    return true;
}
