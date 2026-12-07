#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <string>
#include <vector>

struct smb2_context;
struct smb2fh;
struct smb2dir;

struct SmbTarget {
    std::string host;
    std::string share;
    std::string path;
    std::string user;
    std::string password;
    std::string domain;
};

struct SmbEntry {
    std::string name;
    bool directory = false;
    uint64_t size = 0;
    uint64_t modifiedSeconds = 0;
};

// Timings belong to one read worker and never include authentication data.
struct SmbReadTiming {
    uint64_t submitUs = 0;
    uint64_t pollUs = 0;
    uint64_t serviceUs = 0;
    uint32_t requests = 0;
    uint32_t pollCalls = 0;
};

// One owner thread per client; cancel() is the only cross-thread operation.
class SmbClient {
public:
    explicit SmbClient(SmbTarget target);
    ~SmbClient();
    SmbClient(const SmbClient&) = delete;
    SmbClient& operator=(const SmbClient&) = delete;

    int connect();
    int list(std::string path, std::vector<SmbEntry>& entries);
    int shares(std::vector<SmbEntry>& entries);
    int open(std::string path, uint64_t& size);
    int read(uint64_t offset, uint8_t* data, uint32_t length, SmbReadTiming* timing = nullptr);
    int readPipelined(uint64_t offset, uint8_t* data, uint32_t length, SmbReadTiming* timing = nullptr);
    uint16_t dialect() const;
    uint32_t lastNtStatus() const { return lastNtStatus_.load(std::memory_order_acquire); }
    void cancel() { cancelled_.store(true, std::memory_order_release); }

private:
    struct Result;
    static void complete(smb2_context*, int status, void* data, void* opaque);
    int wait(Result& result, SmbReadTiming* timing = nullptr);
    int wait(Result& result, std::chrono::steady_clock::time_point deadline, SmbReadTiming* timing = nullptr);
    int failure(int result);
    void reset();
    SmbTarget target_;
    smb2_context* context_ = nullptr;
    smb2fh* file_ = nullptr;
    uint64_t openedSize_ = 0;
    std::atomic<bool> cancelled_{false};
    std::atomic<uint32_t> lastNtStatus_{0};
};
