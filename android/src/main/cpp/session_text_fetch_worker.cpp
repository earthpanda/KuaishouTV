#include "session_text_fetch_worker.h"
#include <chrono>
#include <limits>
#include <utility>

SessionTextFetchWorker::SessionTextFetchWorker(std::unique_ptr<Transport> transport)
    : transport_(std::move(transport)) {}

SessionTextFetchWorker::~SessionTextFetchWorker() { shutdown(); }

uint64_t SessionTextFetchWorker::start(Request request) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (stopping_ || !transport_ || revision_ == std::numeric_limits<uint64_t>::max()) return 0;
    try {
        if (!thread_.joinable()) thread_ = std::thread(&SessionTextFetchWorker::run, this);
        pending_ = std::move(request);
        ++revision_;
        result_ = {revision_, Status::Pending, {}};
        wake_.notify_one();
        return revision_;
    } catch (...) { return 0; }
}

void SessionTextFetchWorker::cancel() {
    std::lock_guard<std::mutex> lock(mutex_);
    pending_.reset();
    if (revision_ != std::numeric_limits<uint64_t>::max()) ++revision_;
    else stopping_ = true; // Exhaustion disables reuse and still wakes/cancels the worker.
    result_ = {revision_, Status::Idle, {}};
    wake_.notify_one();
}

SessionTextFetchWorker::Result SessionTextFetchWorker::snapshot() {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    // A busy publication is not a terminal failure; retry on the next tick.
    if (!lock.owns_lock()) return {0, Status::Pending, {}};
    return result_;
}

void SessionTextFetchWorker::shutdown() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stopping_ = true;
        pending_.reset();
        wake_.notify_one();
    }
    if (thread_.joinable()) thread_.join();
}

void SessionTextFetchWorker::run() noexcept {
    uint64_t active = 0;
    bool running = false;
    for (;;) {
        std::optional<Request> request;
        uint64_t next = 0;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            if (!running && !pending_ && !stopping_)
                wake_.wait(lock, [&] { return stopping_ || pending_.has_value(); });
            else if (running && revision_ == active && !stopping_)
                wake_.wait_for(lock, std::chrono::milliseconds(20), [&] { return stopping_ || revision_ != active; });
            if (stopping_) break;
            if (revision_ != active) {
                next = revision_;
                request = std::move(pending_);
                pending_.reset();
            }
        }
        try {
            if (next) {
                if (running) transport_->cancel();
                running = false;
                // Teardown may take time. Re-read the mailbox before opening
                // another connection so intermediate seeks are never started.
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    if (stopping_) break;
                    if (revision_ != next) {
                        next = revision_;
                        request = std::move(pending_);
                        pending_.reset();
                    }
                }
                active = next;
                if (request) {
                    running = transport_->start(std::move(*request));
                    if (!running) {
                        std::lock_guard<std::mutex> lock(mutex_);
                        if (revision_ == active && !stopping_) result_ = {active, Status::Failed, {}};
                    }
                }
            }
            if (!running) continue;
            auto status = transport_->poll();
            if (status == Status::Pending) continue;
            if (status == Status::Idle) status = Status::Failed;
            auto bytes = status == Status::Complete ? transport_->takeData() : std::vector<uint8_t>{};
            running = false;
            std::lock_guard<std::mutex> lock(mutex_);
            if (revision_ == active && !stopping_) result_ = {active, status, std::move(bytes)};
        } catch (...) {
            try { transport_->cancel(); } catch (...) {}
            running = false;
            std::lock_guard<std::mutex> lock(mutex_);
            if (revision_ == active && !stopping_) result_ = {active, Status::Failed, {}};
        }
    }
    if (running) try { transport_->cancel(); } catch (...) {}
}
