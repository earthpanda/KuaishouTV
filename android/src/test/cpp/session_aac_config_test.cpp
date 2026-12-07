#include "../../main/cpp/session_aac_config.h"
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <vector>

namespace {
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL AAC config: %s\n", message); std::exit(1); }
}
bool supported(std::vector<uint8_t> data, unsigned& channels) {
    return SessionAacConfig::supported(data.data(), data.size(), channels);
}
std::vector<uint8_t> read(const char* path) {
    std::ifstream input(path, std::ios::binary);
    check(input.good(), "open generated AAC configuration");
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}
}

int main(int argc, char** argv) {
    check(argc == 3, "mono and stereo AAC configs required");
    const std::vector<uint8_t> mono{0x11,0x88,0x56,0xe5,0x00};
    const std::vector<uint8_t> stereo{0x11,0x90,0x56,0xe5,0x00};
    unsigned channels = 99;
    check(supported(mono, channels) && channels == 1, "48 kHz LC mono with explicit no SBR");
    check(supported(stereo, channels) && channels == 2, "48 kHz LC stereo with explicit no SBR");
    auto invalid = stereo;
    invalid[0] = 0x29; // Explicit SBR object type.
    check(!supported(invalid, channels) && channels == 0, "HE-AAC is unknown");
    invalid = stereo; invalid[0] = 0x12; invalid[1] = 0x10;
    check(!supported(invalid, channels), "other sample rates are unknown");
    invalid = stereo; invalid[1] |= 0x04;
    check(!supported(invalid, channels), "short-frame mode is unknown");
    invalid = stereo; invalid[1] |= 0x02;
    check(!supported(invalid, channels), "core dependency is unknown");
    invalid = stereo; invalid[4] = 0x80;
    check(!supported(invalid, channels), "SBR present is unknown");
    invalid = stereo; invalid[4] = 0x01;
    check(!supported(invalid, channels), "unknown extension is rejected");
    check(!supported({0x11,0x90}, channels), "implicit extension is unknown");
    check(!SessionAacConfig::supported(nullptr, 5, channels), "null configuration rejected");
    check(supported(read(argv[1]), channels) && channels == 1, "real generated mono configuration");
    check(supported(read(argv[2]), channels) && channels == 2, "real generated stereo configuration");
    std::puts("PASS AAC config: LC, sample rate, channels and unsupported SBR");
}
