#include "session_text_fetch_worker.h"
#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

using Worker = SessionTextFetchWorker;
using namespace std::chrono_literals;

static void require(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

struct Shared {
    std::mutex mutex;
    std::condition_variable wake;
    std::vector<uint64_t> started;
    bool cancelEntered = false;
    bool allowCancel = false;
    bool pollEntered = false;
    bool allowPoll = false;
    int cancels = 0;
};

class FakeTransport final : public Worker::Transport {
public:
    explicit FakeTransport(std::shared_ptr<Shared> shared) : shared_(std::move(shared)) {}
    bool start(Worker::Request request) override {
        std::lock_guard<std::mutex> lock(shared_->mutex);
        current_ = request.offset;
        shared_->started.push_back(current_);
        shared_->wake.notify_all();
        return true;
    }
    Worker::Status poll() override {
        if (current_ == 6) {
            std::unique_lock<std::mutex> lock(shared_->mutex);
            shared_->pollEntered = true;
            shared_->wake.notify_all();
            shared_->wake.wait(lock, [&] { return shared_->allowPoll; });
            return Worker::Status::Complete;
        }
        return current_ == 4 ? Worker::Status::Complete : Worker::Status::Pending;
    }
    std::vector<uint8_t> takeData() override { return {static_cast<uint8_t>(current_)}; }
    void cancel() override {
        std::unique_lock<std::mutex> lock(shared_->mutex);
        ++shared_->cancels;
        if (current_ == 1) {
            shared_->cancelEntered = true;
            shared_->wake.notify_all();
            shared_->wake.wait(lock, [&] { return shared_->allowCancel; });
        }
        current_ = 0;
        shared_->wake.notify_all();
    }
private:
    std::shared_ptr<Shared> shared_;
    uint64_t current_ = 0;
};

static Worker::Request request(uint64_t offset) { return {"http://fixture", "\"v1\"", 100, offset, 1}; }

int main() {
    auto shared = std::make_shared<Shared>();
    Worker worker(std::make_unique<FakeTransport>(shared));
    require(worker.start(request(1)) != 0, "first request accepted");
    {
        std::unique_lock<std::mutex> lock(shared->mutex);
        require(shared->wake.wait_for(lock, 3s, [&] { return !shared->started.empty(); }), "first transport started");
    }
    require(worker.start(request(2)) != 0, "replacement accepted");
    {
        std::unique_lock<std::mutex> lock(shared->mutex);
        require(shared->wake.wait_for(lock, 3s, [&] { return shared->cancelEntered; }), "old cancel reached gate");
    }
    const auto started = std::chrono::steady_clock::now();
    require(worker.start(request(3)) != 0, "intermediate replacement accepted");
    const auto latest = worker.start(request(4));
    require(latest != 0, "latest replacement accepted");
    require(std::chrono::steady_clock::now() - started < 500ms, "replacement waited for blocked transport");
    require(worker.snapshot().status == Worker::Status::Pending, "blocked old request must not publish a result");
    {
        std::lock_guard<std::mutex> lock(shared->mutex);
        shared->allowCancel = true;
        shared->wake.notify_all();
    }
    const auto deadline = std::chrono::steady_clock::now() + 3s;
    Worker::Result result;
    do {
        result = worker.snapshot();
        if (result.status == Worker::Status::Complete) break;
        std::this_thread::sleep_for(5ms);
    } while (std::chrono::steady_clock::now() < deadline);
    require(result.revision == latest && result.status == Worker::Status::Complete && result.data == std::vector<uint8_t>{4},
        "only latest result must be published");
    {
        std::lock_guard<std::mutex> lock(shared->mutex);
        require(shared->started == std::vector<uint64_t>({1, 4}), "intermediate requests opened transports");
    }
    require(worker.start(request(5)) != 0, "last request accepted");
    {
        std::unique_lock<std::mutex> lock(shared->mutex);
        require(shared->wake.wait_for(lock, 3s, [&] { return shared->started.size() == 3; }), "last request started");
    }
    worker.cancel();
    const auto cancelDeadline = std::chrono::steady_clock::now() + 1s;
    do {
        result = worker.snapshot();
        require(result.status != Worker::Status::Complete, "cancel published an old result");
        if (result.status == Worker::Status::Idle) break;
        std::this_thread::sleep_for(5ms);
    } while (std::chrono::steady_clock::now() < cancelDeadline);
    require(result.status == Worker::Status::Idle, "cancel invalidates current result");
    worker.shutdown();
    require(worker.start(request(6)) == 0, "closed worker rejects new requests");

    // A transport may complete just as a newer request is accepted. Its bytes
    // must never replace the newer revision, even if poll itself was delayed.
    auto delayed = std::make_shared<Shared>();
    Worker second(std::make_unique<FakeTransport>(delayed));
    require(second.start(request(6)) != 0, "delayed result request accepted");
    {
        std::unique_lock<std::mutex> lock(delayed->mutex);
        require(delayed->wake.wait_for(lock, 3s, [&] { return delayed->pollEntered; }), "old poll reached gate");
    }
    const auto newer = second.start(request(4));
    require(newer != 0, "new request accepted while old poll blocked");
    require(second.snapshot().status == Worker::Status::Pending, "old result published before poll gate released");
    {
        std::lock_guard<std::mutex> lock(delayed->mutex);
        delayed->allowPoll = true;
        delayed->wake.notify_all();
    }
    const auto newerDeadline = std::chrono::steady_clock::now() + 3s;
    do {
        result = second.snapshot();
        require(result.status != Worker::Status::Complete || result.revision == newer,
            "old result published after replacement");
        if (result.status == Worker::Status::Complete) break;
        std::this_thread::sleep_for(5ms);
    } while (std::chrono::steady_clock::now() < newerDeadline);
    require(result.revision == newer && result.status == Worker::Status::Complete && result.data == std::vector<uint8_t>{4},
        "replacement result missing after stale completion");
    second.shutdown();
    std::puts("SESSION_TEXT_FETCH_WORKER result=PASS");
}
