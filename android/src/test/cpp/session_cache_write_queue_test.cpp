#include "../../main/cpp/session_cache_write_queue.h"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>

namespace {
using Q = SessionCacheWriteQueue;
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL cache write queue: %s\n", message); std::exit(1); }
}
}

int main() {
    Q bounded(8, 2, 6);
    const uint8_t data[]{1,2,3,4,5,6,7};
    check(bounded.push(10, data, 4) == Q::Result::Stored &&
          bounded.push(20, data, 4) == Q::Result::Stored, "bounded writes accepted");
    check(bounded.push(30, data, 1) == Q::Result::Full &&
          bounded.push(30, data, sizeof(data)) == Q::Result::Oversized, "entry and block limits enforced");
    const auto stats = bounded.stats();
    check(stats.count == 2 && stats.bytes == 8 && stats.full == 1 && stats.oversized == 1 && !stats.allocation,
          "drop reasons and byte totals recorded");
    std::deque<Q::Block> out;
    check(bounded.drain(out) && out.size() == 2 && out[0].offset == 10 && out[1].offset == 20 &&
          out[0].bytes == std::vector<uint8_t>({1,2,3,4}), "drain preserves data and order");
    check(!bounded.drain(out), "non-empty destination cannot replace queued data");
    out.clear();
    check(bounded.push(40, data, 4) == Q::Result::Stored, "drain releases capacity");
    bounded.close();
    check(bounded.push(50, data, 4) == Q::Result::Closed &&
          bounded.push(50, data, sizeof(data)) == Q::Result::Closed && bounded.drain(out) && out.empty(),
          "close discards pending bytes and rejects new writes");
    check(bounded.stats().count == 2, "writes after close do not become overflow failures");
    Q byteBound(6, 3, 6);
    check(byteBound.push(0, data, 4) == Q::Result::Stored && byteBound.push(4, data, 3) == Q::Result::Full,
          "byte limit applies before entry limit");

    Q concurrent(4096, 512, 8);
    std::atomic<bool> failed{false};
    auto producer = [&](unsigned id) {
        for (unsigned i = 0; i < 100; ++i) {
            const uint8_t block[]{static_cast<uint8_t>(id), static_cast<uint8_t>(i)};
            if (concurrent.push(id * 1000 + i, block, sizeof(block)) != Q::Result::Stored) failed = true;
        }
    };
    std::thread first(producer, 0), second(producer, 1);
    first.join(); second.join();
    check(!failed && concurrent.drain(out) && out.size() == 200, "concurrent producers retain all writes");
    bool seen[2][100]{};
    for (const auto& block : out) {
        check(block.bytes.size() == 2 && block.bytes[0] < 2 && block.bytes[1] < 100 &&
              block.offset == block.bytes[0] * 1000u + block.bytes[1], "concurrent block remains intact");
        check(!seen[block.bytes[0]][block.bytes[1]], "concurrent block appears once");
        seen[block.bytes[0]][block.bytes[1]] = true;
    }
    check(concurrent.stats().count == 0, "sufficient capacity does not drop writes");
    std::puts("PASS cache write queue: bounds, close and concurrent producers");
}
