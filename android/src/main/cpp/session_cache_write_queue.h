#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

// Bounded handoff of validated source bytes to the index worker. It never
// performs I/O, and its lock protects only copying, swapping and accounting.
class SessionCacheWriteQueue {
public:
    struct Block { uint64_t offset; std::vector<uint8_t> bytes; };
    enum class Result { Stored, Invalid, Oversized, Full, Allocation, Closed };
    struct Stats { uint64_t count, bytes, oversized, full, allocation; };

    SessionCacheWriteQueue(size_t byteLimit, size_t entryLimit, size_t blockLimit)
        : byteLimit_(byteLimit), entryLimit_(entryLimit), blockLimit_(blockLimit) {}

    Result push(uint64_t offset, const void* data, size_t size) noexcept {
        if (!data || !size) return Result::Invalid;
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            if (closed_) return Result::Closed;
            if (size > blockLimit_) { record(size, oversized_); return Result::Oversized; }
            if (blocks_.size() >= entryLimit_ || size > byteLimit_ - bytes_) {
                record(size, full_); return Result::Full;
            }
            const auto* bytes = static_cast<const uint8_t*>(data);
            blocks_.push_back({offset, std::vector<uint8_t>(bytes, bytes + size)});
            bytes_ += size;
            return Result::Stored;
        } catch (...) { record(size, allocation_); return Result::Allocation; }
    }

    // The receiver must pass an empty deque. Swapping keeps work under the
    // producer lock independent of index size and scanner processing time.
    bool drain(std::deque<Block>& out) noexcept {
        if (!out.empty()) return false;
        std::lock_guard<std::mutex> lock(mutex_);
        blocks_.swap(out);
        bytes_ = 0;
        return true;
    }

    void close() noexcept {
        std::lock_guard<std::mutex> lock(mutex_);
        closed_ = true;
        blocks_.clear();
        bytes_ = 0;
    }

    Stats stats() const noexcept {
        return {dropped_.load(), droppedBytes_.load(), oversized_.load(), full_.load(), allocation_.load()};
    }

private:
    void record(size_t size, std::atomic<uint64_t>& reason) noexcept {
        dropped_.fetch_add(1); droppedBytes_.fetch_add(size); reason.fetch_add(1);
    }
    const size_t byteLimit_, entryLimit_, blockLimit_;
    std::mutex mutex_;
    std::deque<Block> blocks_;
    size_t bytes_ = 0;
    bool closed_ = false;
    std::atomic<uint64_t> dropped_{0}, droppedBytes_{0}, oversized_{0}, full_{0}, allocation_{0};
};
