#include "session_subtitle_recovery.h"
#include <utility>

void SessionSubtitleRecovery::discardRequest() {
    if (awaiting_ || attempted_) worker_.cancel();
    awaiting_ = attempted_ = resolved_ = false;
    revision_ = generation_ = 0;
    track_ = -1;
    stream_.clear();
    origin_ = {};
    sample_ = {};
}

void SessionSubtitleRecovery::activate() {
    discardRequest();
    active_ = true;
}

void SessionSubtitleRecovery::cancel() {
    discardRequest();
    active_ = false;
}

SessionSubtitleRecovery::Result SessionSubtitleRecovery::observe(const Observation& value) {
    if (!active_) return {};
    if (value.track < 0 || value.track >= 64 || value.frameNs < 0) { discardRequest(); return {}; }
    const auto state = [&](State next) { return Result{next, value.track, {}, {}}; };
    if (!value.trackConfirmed) { discardRequest(); return state(State::Unconfirmed); }
    if (value.cueVisible) { discardRequest(); return state(State::Confirmed); }
    if (!value.index || value.streamId.empty()) { discardRequest(); return state(State::Unconfirmed); }
    SessionTextIndex::Sample current{};
    const auto found = value.index->find(value.generation, value.streamId, value.frameNs, current);
    if (found == SessionTextIndex::Result::Unknown) { discardRequest(); return state(State::Unconfirmed); }
    const bool trusted = value.origin.trusted && !value.origin.uri.empty() &&
        !value.origin.etag.empty() && value.origin.size != 0;
    if (found == SessionTextIndex::Result::Gap) {
        discardRequest();
        return state(trusted ? State::Confirmed : State::Unconfirmed);
    }
    if (!trusted) {
        // A previously accepted request may already have a response in flight.
        // Keep it on the background worker until it finishes, but never consume
        // its bytes after the main source loses its verified identity. Explicit
        // seek/source/stop cancellation still immediately invalidates the task.
        if (awaiting_) {
            const auto result = worker_.snapshot();
            if (result.revision == revision_ && result.status != SessionTextFetchWorker::Status::Pending)
                discardRequest();
        } else discardRequest();
        return state(State::Unconfirmed);
    }
    const bool same = attempted_ && generation_ == value.generation && track_ == value.track &&
        stream_ == value.streamId && sample_.trackId == current.trackId && sample_.startNs == current.startNs &&
        sample_.endNs == current.endNs && sample_.offset == current.offset && sample_.size == current.size &&
        origin_.uri == value.origin.uri && origin_.etag == value.origin.etag && origin_.size == value.origin.size;
    if (!same) {
        discardRequest();
        attempted_ = true;
        generation_ = value.generation;
        track_ = value.track;
        stream_ = value.streamId;
        origin_ = value.origin;
        sample_ = current;
        revision_ = worker_.start({origin_.uri, origin_.etag, origin_.size, current.offset, current.size});
        awaiting_ = revision_ != 0;
    }
    if (resolved_) return state(State::Confirmed);
    if (!awaiting_) return state(State::Unconfirmed);
    auto result = worker_.snapshot();
    if (result.revision != revision_ || result.status == SessionTextFetchWorker::Status::Pending)
        return state(State::Pending);
    awaiting_ = false;
    if (result.status != SessionTextFetchWorker::Status::Complete || result.data.size() != current.size)
        return state(State::Unconfirmed);
    return {State::SampleReady, value.track, current, std::move(result.data)};
}

void SessionSubtitleRecovery::sampleApplied(bool success) { resolved_ = success; }
