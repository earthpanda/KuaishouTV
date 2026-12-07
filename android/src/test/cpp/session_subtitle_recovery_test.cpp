#include "session_subtitle_recovery.h"
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <thread>

using Worker = SessionTextFetchWorker;
using Recovery = SessionSubtitleRecovery;
using namespace std::chrono_literals;

static void require(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

struct Shared { std::atomic<unsigned> starts{0}; std::atomic<bool> hold{false}, entered{false}; };
class Transport final : public Worker::Transport {
public:
    explicit Transport(std::shared_ptr<Shared> shared) : shared_(std::move(shared)) {}
    bool start(Worker::Request) override { ++shared_->starts; return true; }
    Worker::Status poll() override {
        shared_->entered = true;
        while (shared_->hold) std::this_thread::sleep_for(5ms);
        return Worker::Status::Complete;
    }
    std::vector<uint8_t> takeData() override { return {0, 0}; }
    void cancel() override {}
private:
    std::shared_ptr<Shared> shared_;
};

int main() {
    auto shared = std::make_shared<Shared>();
    Worker worker(std::make_unique<Transport>(shared));
    Recovery recovery(worker);
    auto index = std::make_shared<SessionTextIndex>(1);
    require(index->append(7, "selected", {10, 2, 100, 200, 7}) && index->seal(true), "fixture index");
    Recovery::Observation value;
    value.generation = 1;
    value.track = 1;
    value.trackConfirmed = true;
    value.frameNs = 150;
    value.streamId = "selected";
    value.origin = {true, "http://fixture", "\"v1\"", 1000};

    require(recovery.observe(value).state == Recovery::State::Inactive, "inactive recovery has no notice");
    recovery.activate();
    require(recovery.observe(value).state == Recovery::State::Unconfirmed, "unfinished index stays unknown");
    value.index = index;
    value.origin.trusted = false;
    require(recovery.observe(value).state == Recovery::State::Unconfirmed && shared->starts == 0,
        "weak source does not fetch indexed text");
    value.cueVisible = true;
    require(recovery.observe(value).state == Recovery::State::Confirmed, "later actual cue resolves unknown");
    value.cueVisible = false;
    value.frameNs = 250;
    require(recovery.observe(value).state == Recovery::State::Unconfirmed, "weak identity cannot prove indexed blank");
    value.origin.trusted = true;
    require(recovery.observe(value).state == Recovery::State::Confirmed, "trusted indexed gap is confirmed");
    value.frameNs = 150;
    value.generation = 2;
    require(recovery.observe(value).state == Recovery::State::Unconfirmed && shared->starts == 0,
        "index from old source cannot start a request");
    value.generation = 1;
    const auto deadline = std::chrono::steady_clock::now() + 3s;
    Recovery::Result result;
    do {
        result = recovery.observe(value);
        if (result.state == Recovery::State::SampleReady) break;
        std::this_thread::sleep_for(5ms);
    } while (std::chrono::steady_clock::now() < deadline);
    require(result.state == Recovery::State::SampleReady && result.track == 1 && result.data == std::vector<uint8_t>({0, 0}),
        "trusted sample fetched for selected track");
    recovery.sampleApplied(true);
    require(recovery.observe(value).state == Recovery::State::Confirmed, "decoded empty sample is confirmed");
    recovery.activate();
    shared->hold = true;
    shared->entered = false;
    require(recovery.observe(value).state == Recovery::State::Pending, "new request is pending until its result is known");
    const auto gateDeadline = std::chrono::steady_clock::now() + 3s;
    while (!shared->entered && std::chrono::steady_clock::now() < gateDeadline) std::this_thread::sleep_for(5ms);
    require(shared->entered, "old response reached test gate");
    value.origin.trusted = false;
    require(recovery.observe(value).state == Recovery::State::Unconfirmed, "lost origin rejects pending response");
    shared->hold = false;
    std::this_thread::sleep_for(100ms);
    require(recovery.observe(value).state == Recovery::State::Unconfirmed, "late old result remains unknown");
    recovery.cancel();
    require(recovery.observe(value).state == Recovery::State::Inactive, "cancel clears recovery");
    worker.shutdown();
    std::puts("SESSION_SUBTITLE_RECOVERY result=PASS");
}
