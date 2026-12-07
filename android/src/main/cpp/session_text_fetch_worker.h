#pragma once

#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

// One bounded worker per player session. Transport operations, including
// cancellation and pipeline teardown, never run on the playback control thread.
class SessionTextFetchWorker {
public:
    struct Request {
        std::string uri;
        std::string strongEtag;
        uint64_t entityBytes = 0, offset = 0;
        uint32_t size = 0;
    };
    enum class Status { Idle, Pending, Complete, Rejected, Failed, Inconsistent };
    struct Result { uint64_t revision = 0; Status status = Status::Idle; std::vector<uint8_t> data; };
    class Transport {
    public:
        virtual ~Transport() = default;
        virtual bool start(Request request) = 0;
        virtual Status poll() = 0;
        virtual std::vector<uint8_t> takeData() = 0;
        virtual void cancel() = 0;
    };

    explicit SessionTextFetchWorker(std::unique_ptr<Transport> transport);
    ~SessionTextFetchWorker();
    SessionTextFetchWorker(const SessionTextFetchWorker&) = delete;
    SessionTextFetchWorker& operator=(const SessionTextFetchWorker&) = delete;

    // Replaces any earlier request. A returned revision identifies its result.
    // The caller retains ownership of source, selection and timeline identities.
    uint64_t start(Request request);
    void cancel();
    Result snapshot();
    // Called off the UI thread before acknowledging session release.
    void shutdown();

private:
    void run() noexcept;
    std::unique_ptr<Transport> transport_;
    std::mutex mutex_;
    std::condition_variable wake_;
    std::thread thread_;
    std::optional<Request> pending_;
    uint64_t revision_ = 0;
    Result result_;
    bool stopping_ = false;
};

std::unique_ptr<SessionTextFetchWorker::Transport> makeSessionTextFetchTransport();
