#include "../../main/cpp/session_avc_access_unit.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <vector>

namespace {
using A = SessionAvcAccessUnit;
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL AVC access unit: %s\n", message); std::exit(1); }
}
A::Result classify(const std::vector<uint8_t>& data, unsigned length) {
    return A::classify(data.data(), data.size(), length);
}
std::vector<uint8_t> read(const char* path) {
    std::ifstream stream(path, std::ios::binary);
    check(stream.good(), "open real encoded sample");
    return {std::istreambuf_iterator<char>(stream), std::istreambuf_iterator<char>()};
}
}

int main(int argc, char** argv) {
    check(argc == 4, "need real IDR, open-GOP non-IDR and AVC configuration");
    const std::vector<uint8_t> config{1, 0x4d, 0, 0x0d, 0xff, 0xe1, 0, 2, 0x67, 0x80,
                                      1, 0, 2, 0x68, 0x80};
    check(A::nalLengthBytes(config.data(), config.size()) == 4, "valid AVC configuration");
    auto invalid = config;
    invalid[4] = 0xfe;
    check(A::nalLengthBytes(invalid.data(), invalid.size()) == 0, "reserved length width");
    invalid = config; invalid[5] = 0xe0;
    check(A::nalLengthBytes(invalid.data(), invalid.size()) == 0, "configuration without SPS");
    invalid = config; invalid[8] = 0x68;
    check(A::nalLengthBytes(invalid.data(), invalid.size()) == 0, "incorrect SPS NAL type");
    invalid = config; invalid[12] = 0xff;
    check(A::nalLengthBytes(invalid.data(), invalid.size()) == 0, "truncated PPS");
    invalid = config; invalid.push_back(0);
    check(A::nalLengthBytes(invalid.data(), invalid.size()) == 0, "unrecognized extension");
    const auto realConfig = read(argv[3]);
    check(A::nalLengthBytes(realConfig.data(), realConfig.size()) == 4, "real AVC configuration");
    check(classify({2, 0x65, 0x80}, 1) == A::Result::Idr, "one-byte IDR length");
    check(classify({0, 2, 0x65, 0x80}, 2) == A::Result::Idr, "two-byte IDR length");
    check(classify({0, 0, 0, 2, 0x65, 0x80}, 4) == A::Result::Idr, "four-byte IDR length");
    check(classify({2, 0x61, 0x80}, 1) == A::Result::NonIdr, "non-IDR VCL");
    check(classify({1, 0x06, 2, 0x65, 0x80, 2, 0x65, 0x80}, 1) == A::Result::Idr,
          "metadata followed by multiple IDR slices");
    check(classify({2, 0x65, 0x80, 2, 0x61, 0x80}, 1) == A::Result::Unknown, "mixed VCL types");
    check(classify({0}, 1) == A::Result::Unknown, "empty NAL");
    check(classify({0, 0, 1}, 4) == A::Result::Unknown, "truncated length");
    check(classify({0, 0, 0, 2, 0x65}, 4) == A::Result::Unknown, "truncated NAL");
    check(classify({0xff, 0xff, 0xff, 0xff, 0x65}, 4) == A::Result::Unknown, "oversized NAL");
    check(classify({1, 0xe5}, 1) == A::Result::Unknown, "forbidden header bit");
    check(classify({1, 0x65}, 1) == A::Result::Unknown, "VCL header without payload");
    check(classify({2, 0x05, 0x80}, 1) == A::Result::Unknown, "IDR without reference priority");
    check(classify({1, 0x74}, 1) == A::Result::Unknown, "unsupported extension");
    check(classify({1, 0x06}, 1) == A::Result::Unknown, "metadata without VCL");
    check(classify({0, 0, 1, 0x65}, 3) == A::Result::Unknown, "reserved prefix width");
    check(A::classify(nullptr, 1, 1) == A::Result::Unknown, "null data");
    check(classify(read(argv[1]), 4) == A::Result::Idr, "real encoded IDR");
    check(classify(read(argv[2]), 4) == A::Result::NonIdr, "real open-GOP sync sample is not IDR");
    std::puts("PASS AVC access unit: real IDR, open-GOP non-IDR, malformed and unsupported input");
}
