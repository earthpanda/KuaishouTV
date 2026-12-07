#include "external_subtitles.h"
#include <algorithm>
#include <limits>

bool ExternalSubtitles::install(const std::string& payload, const std::string& name) {
    if (payload.size() > 2 * 1024 * 1024 || name.empty() || name.size() > 1024) return false;
    size_t offset = 0;
    bool valid = true;
    auto number = [&](size_t width) {
        uint64_t value = 0;
        if (width > payload.size() - offset) { valid = false; return value; }
        for (size_t i = 0; i < width; ++i) value = (value << 8) | static_cast<unsigned char>(payload[offset++]);
        return value;
    };
    const auto count = number(4);
    if (!valid || !count || count > 4096) return false;
    std::vector<Cue> next;
    size_t total = 0;
    int64_t prefix = -1, previous = -1;
    for (size_t i = 0; i < count; ++i) {
        const auto start = number(8), end = number(8), size = number(4);
        if (!valid || start > INT64_MAX || end > INT64_MAX || end <= start ||
            static_cast<int64_t>(start) < previous || size == 0 || size > 16384 || size > payload.size() - offset) return false;
        total += size;
        if (total > 1024 * 1024) return false;
        previous = static_cast<int64_t>(start);
        prefix = std::max(prefix, static_cast<int64_t>(end));
        next.push_back({previous, static_cast<int64_t>(end), prefix, payload.substr(offset, size)});
        offset += size;
    }
    if (offset != payload.size()) return false;
    // Commit only after complete validation: malformed replacement preserves the old document.
    cues = std::move(next); title = name;
    return true;
}

std::string ExternalSubtitles::at(int64_t position, int64_t& start, int64_t& end) const {
    start = end = -1;
    auto upper = std::upper_bound(cues.begin(), cues.end(), position,
        [](int64_t value, const Cue& cue) { return value < cue.start; });
    auto lower = upper;
    while (lower != cues.begin() && (lower - 1)->prefixEnd > position) --lower;
    std::string result;
    for (auto it = lower; it != upper; ++it) if (position < it->end) {
        const size_t separator = result.empty() ? 0 : 1;
        if (result.size() + separator + it->text.size() > 16384) break;
        if (separator) result += '\n';
        result += it->text;
        start = start < 0 ? it->start : std::min(start, it->start);
        end = std::max(end, it->end);
    }
    return result;
}

void ExternalSubtitles::clear() { cues.clear(); title.clear(); }
