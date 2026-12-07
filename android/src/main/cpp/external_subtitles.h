#pragma once
#include <cstdint>
#include <string>
#include <vector>

// Bounded immutable document, control-thread owned. Independent of GStreamer clocks/IO.
class ExternalSubtitles {
public:
    bool install(const std::string& payload, const std::string& title);
    std::string at(int64_t position, int64_t& start, int64_t& end) const;
    void clear();
    bool available() const { return !cues.empty(); }
    std::string title;
private:
    struct Cue { int64_t start, end, prefixEnd; std::string text; };
    std::vector<Cue> cues;
};
