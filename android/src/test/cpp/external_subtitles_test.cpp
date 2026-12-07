#include "external_subtitles.h"
#include <cassert>
#include <iostream>

namespace {
void number(std::string& out, uint64_t value, int width) {
    for (int shift = (width - 1) * 8; shift >= 0; shift -= 8) out += static_cast<char>(value >> shift);
}
void cue(std::string& out, int64_t start, int64_t end, const std::string& text) {
    number(out, start, 8); number(out, end, 8); number(out, text.size(), 4); out += text;
}
}
int main() {
    ExternalSubtitles document;
    std::string payload; number(payload, 3, 4);
    cue(payload, 10, 1000, "long"); cue(payload, 100, 200, "short"); cue(payload, 300, 400, "later");
    assert(document.install(payload, "fixture.srt"));
    int64_t start, end;
    assert(document.at(9, start, end).empty() && start == -1 && end == -1);
    assert(document.at(10, start, end) == "long" && start == 10 && end == 1000);
    assert(document.at(100, start, end) == "long\nshort");
    assert(document.at(200, start, end) == "long");
    // An earlier long overlap must still be found after later short cues ended.
    assert(document.at(350, start, end) == "long\nlater");
    assert(document.at(800, start, end) == "long");
    assert(document.at(1000, start, end).empty());
    assert(document.at(100, start, end) == "long\nshort"); // backward seek/loop
    for (size_t cut = 0; cut < payload.size(); ++cut) {
        assert(!document.install(payload.substr(0, cut), "broken.srt"));
        assert(document.title == "fixture.srt" && document.at(350, start, end) == "long\nlater");
    }
    assert(!document.install(payload + "trailing", "broken.srt"));
    std::string unsorted; number(unsorted, 2, 4);
    cue(unsorted, 20, 30, "later"); cue(unsorted, 10, 40, "earlier");
    assert(!document.install(unsorted, "broken.srt"));
    std::string replace; number(replace, 1, 4); cue(replace, 100, 200, "replacement");
    assert(document.install(replace, "new.srt"));
    assert(document.at(150, start, end) == "replacement" && document.at(350, start, end).empty());
    document.clear(); assert(!document.available() && document.title.empty() && document.at(150, start, end).empty());
    std::cout << "PASS: external cue timeline; overlap, exact boundaries, backward seek/loop, every truncated payload, replacement and clear\n";
}
