#include "session_text_fetch_worker.h"
#include "session_text_range_fetch.h"
#include <utility>

namespace {
class RangeTransport final : public SessionTextFetchWorker::Transport {
public:
    bool start(SessionTextFetchWorker::Request request) override {
        return fetch_.start({std::move(request.uri), std::move(request.strongEtag),
            request.entityBytes, request.offset, request.size});
    }
    SessionTextFetchWorker::Status poll() override {
        switch (fetch_.poll()) {
            case SessionTextRangeFetch::Status::Idle: return SessionTextFetchWorker::Status::Idle;
            case SessionTextRangeFetch::Status::Pending: return SessionTextFetchWorker::Status::Pending;
            case SessionTextRangeFetch::Status::Complete: return SessionTextFetchWorker::Status::Complete;
            case SessionTextRangeFetch::Status::Rejected: return SessionTextFetchWorker::Status::Rejected;
            case SessionTextRangeFetch::Status::Failed: return SessionTextFetchWorker::Status::Failed;
            case SessionTextRangeFetch::Status::Inconsistent: return SessionTextFetchWorker::Status::Inconsistent;
        }
        return SessionTextFetchWorker::Status::Failed;
    }
    std::vector<uint8_t> takeData() override { return fetch_.data(); }
    void cancel() override { fetch_.cancel(); }
private:
    SessionTextRangeFetch fetch_;
};
}

std::unique_ptr<SessionTextFetchWorker::Transport> makeSessionTextFetchTransport() {
    return std::make_unique<RangeTransport>();
}
