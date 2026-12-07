#pragma once

#include "session_resume_position.h"
#include <array>
#include <cstddef>

// One loop can be queued while an earlier segment is still on screen. Keep
// their frame probes in order; a seek, track change or teardown clears all.
class SessionSubtitlePositions {
public:
    static constexpr std::size_t MAX_PENDING = 32;

    bool arm(GstElement* video, gint64 targetMs, guint32 sequence) {
        clear();
        if (!pending_[0].arm(video, targetMs, sequence)) return false;
        count_ = 1;
        return true;
    }

    void swap(SessionResumePosition& position) {
        clear();
        append(position);
    }

    void append(SessionResumePosition& position) {
        if (count_ == MAX_PENDING) {
            overflow_ = true;
            return;
        }
        pending_[count_++].swap(position);
    }

    bool consume(gint64 frameNs) {
        for (std::size_t i = 0; i < count_; ++i) {
            if (!pending_[i].observedFrame(frameNs)) continue;
            const auto consumed = i + 1;
            for (std::size_t j = 0; j < consumed; ++j) pending_[j].clear();
            for (std::size_t j = consumed; j < count_; ++j)
                pending_[j - consumed].swap(pending_[j]);
            count_ -= consumed;
            return true;
        }
        return false;
    }

    bool empty() const { return count_ == 0; }
    bool overflowed() const { return overflow_; }

    void clear() {
        for (std::size_t i = 0; i < count_; ++i) pending_[i].clear();
        count_ = 0;
        overflow_ = false;
    }

private:
    std::array<SessionResumePosition, MAX_PENDING> pending_;
    std::size_t count_ = 0;
    bool overflow_ = false;
};
