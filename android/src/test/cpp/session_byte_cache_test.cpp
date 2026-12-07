#include "../../main/cpp/session_byte_cache.h"

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {
struct InvalidationCounter : SessionCacheInvalidation {
    std::atomic<unsigned> count{0};
    void notify() noexcept override { ++count; }
};
void check(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}
void checkQueries(SessionByteCache& cache, uint64_t limit) {
    const auto all = cache.ranges();
    for (uint64_t offset = 0; offset <= limit; ++offset) {
        auto before = all.end(), after = all.end();
        for (auto it = all.begin(); it != all.end(); ++it) {
            if (it->start <= offset) before = it;
            if (after == all.end() && it->end > offset) after = it;
        }
        SessionByteCache::Range actual{};
        const bool hasBefore = cache.rangeBefore(offset, actual);
        check(hasBefore == (before != all.end()), "rangeBefore presence matches full ranges");
        if (hasBefore) check(actual.start == before->start && actual.end == before->end,
                             "rangeBefore matches full contiguous range");
        const bool hasAfter = cache.rangeAfter(offset, actual);
        check(hasAfter == (after != all.end()), "rangeAfter presence matches full ranges");
        if (hasAfter) check(actual.start == after->start && actual.end == after->end,
                            "rangeAfter matches full contiguous range");
    }
}
void checkModel(SessionByteCache& cache, const std::vector<bool>& present,
                const std::vector<unsigned char>& bytes) {
    std::vector<SessionByteCache::Range> expected;
    for (size_t i = 0; i < present.size();) {
        if (!present[i]) { ++i; continue; }
        const size_t start = i;
        while (i < present.size() && present[i]) ++i;
        expected.push_back({start, i});
    }
    const auto actual = cache.ranges();
    check(actual.size() == expected.size(), "range index matches independent byte model count");
    for (size_t i = 0; i < actual.size(); ++i)
        check(actual[i].start == expected[i].start && actual[i].end == expected[i].end,
              "range index matches independent byte model endpoints");
    for (size_t i = 0; i < present.size(); ++i) {
        unsigned char actualByte = 0;
        const bool hit = cache.read(i, &actualByte, 1);
        check(hit == present[i], "byte lookup matches independent validity model");
        if (hit) check(actualByte == bytes[i], "cached byte matches source data");
    }
    checkQueries(cache, present.size());
}
}

int main() {
#ifdef PLAYBACK_DIAGNOSTICS
    {
        char path[] = "/data/local/tmp/playback-future-reservation-XXXXXX";
        const int fd = mkstemp(path);
        check(fd >= 0, "create future reservation test file");
        unlink(path);
        constexpr size_t block = 64;
        SessionByteCache cache(fd, block * 4, block);
        close(fd);
        using Result = SessionByteCache::ProtectResult;
        bool changed = false;
        check(cache.protectRanges({{0, block}}, 1) == Result::Missing,
              "existing evidence protection still requires actual data");
        check(cache.reserveFutureRangesForTest({{0, block}}, 1, &changed) == Result::Protected && changed,
              "reserve an indexed dependency before it is downloaded");
        unsigned char out = 0;
        check(cache.ranges().empty() && !cache.read(0, &out, 1),
              "a future reservation never claims bytes exist");
        check(cache.reserveFutureRangesForTest({{0, block * 3}}, 2, &changed) == Result::TooLarge && !changed,
              "oversized replacement leaves the previous reservation intact");
        std::vector<unsigned char> source(block * 6, 0x29);
        check(cache.write(0, source.data(), block, {0, 0}).stored == block,
              "download a reserved future block");
        for (size_t i = 1; i < 6; ++i)
            check(cache.write(i * block, source.data() + i * block, block, {0, 0}).stored == block,
                  "unreserved blocks remain available for repeated writes");
        check(cache.read(0, &out, 1) && out == 0x29,
              "reservation protects bytes after they arrive even if replacement was rejected");
        check(cache.clearProtection(), "cancel the reservation");
        for (size_t i = 6; i < 10; ++i)
            check(cache.write(i * block, source.data(), block, {0, 0}).stored == block,
                  "released capacity can be reused");
        check(!cache.read(0, &out, 1), "cancelled future reservation no longer protects old bytes");
    }
    {
        // Negative control: replacing the only protection as soon as a new
        // seek is indexed can evict bytes still needed by the old playback.
        // This models slot ownership, not the timing of a real decoder.
        auto handoff = [](bool overlap) {
            char path[] = "/data/local/tmp/playback-handoff-XXXXXX";
            const int fd = mkstemp(path);
            check(fd >= 0, "create handoff test file");
            unlink(path);
            constexpr size_t block = 64;
            SessionByteCache cache(fd, 3 * block, block);
            close(fd);
            std::vector<unsigned char> bytes(4 * block, 0x51);
            using Result = SessionByteCache::ProtectResult;
            check(cache.write(0, bytes.data(), 3 * block, {0, 0}).stored == 3 * block &&
                  cache.protectRanges({{0, block}}, 1) == Result::Protected,
                  "keep the old playback dependency before a new seek");
            const auto reserved = overlap
                ? cache.reserveFutureUnion({{2 * block, 3 * block}, {2 * block + 1, 2 * block + 2}}, 1)
                : cache.reserveFutureRangesForTest({{2 * block, 3 * block}}, 1);
            check(reserved == Result::Protected &&
                  cache.write(3 * block, bytes.data(), block, {0, 0}).stored == block,
                  "admit the new demand and write under capacity pressure");
            unsigned char out = 0;
            check(cache.read(0, &out, 1) == overlap && cache.read(2 * block, &out, 1),
                  "only overlapping old and new protection preserves both dependencies");
            if (overlap) {
                check(cache.reserveFutureUnion({{block, 2 * block}}, 1) == Result::TooLarge &&
                      cache.read(0, &out, 1) && cache.read(2 * block, &out, 1),
                      "an oversized handoff preserves the previous protection");
            }
        };
        handoff(false);
        handoff(true);
    }
#endif
    {
        char path[] = "/data/local/tmp/playback-protected-fragments-XXXXXX";
        const int fd = mkstemp(path);
        check(fd >= 0, "create protected fragments test file");
        unlink(path);
        SessionByteCache cache(fd, 1024, 512);
        close(fd);
        const unsigned char value = 0x42;
        unsigned char out = 0;
        check(cache.write(0, &value, 1, {0, 0}).stored == 1 &&
              cache.protectRanges({{0, 1}}, 1) == SessionByteCache::ProtectResult::Protected,
              "protect a byte before fragmented writes");
        for (size_t i = 1; i < 128; ++i)
            check(cache.write(i * 2, &value, 1, {0, 0}).stored == 1,
                  "store fragments below the metadata limit");
        const auto rejected = cache.write(256, &value, 1, {0, 0});
        check(!rejected.ioError && rejected.stored == 0 && cache.read(0, &out, 1) && out == value &&
              !cache.read(256, &out, 1),
              "fragment limit rejects the new byte without discarding protected evidence");
        check(cache.write(1, &value, 1, {0, 0}).stored == 1 && cache.read(0, &out, 1),
              "a write that merges existing fragments remains possible");
    }
    {
        char path[] = "/data/local/tmp/playback-cache-lease-XXXXXX";
        const int fd = mkstemp(path);
        check(fd >= 0, "create protection test file");
        unlink(path);
        constexpr size_t block = 64;
        SessionByteCache cache(fd, 4 * block, block);
        close(fd);
        std::vector<unsigned char> bytes(8 * block, 0x75);
        check(cache.write(0, bytes.data(), 4 * block, {0, 0}).stored == 4 * block,
              "seed protection test blocks");
        using Protected = SessionByteCache::ProtectResult;
        bool changed = false;
        check(cache.protectRanges({{2 * block, 3 * block}, {8, block}, {2 * block + 1, 2 * block + 3}}, 1, &changed)
                  == Protected::Protected && changed,
              "protect disjoint and overlapping evidence in one atomic operation");
        check(cache.protectRanges({{8, block}, {2 * block, 3 * block}}, 1, &changed)
                  == Protected::Protected && !changed,
              "repeating the same protected blocks does not report progress");
        check(cache.protectRanges({{4 * block, 4 * block + 1}}, 1) == Protected::Missing,
              "stale evidence cannot become a protection");
        check(cache.protectRanges({{0, 3 * block}}, 2) == Protected::TooLarge,
              "protection preserves the requested free-slot budget");
        check(cache.protectRanges({{10, 10}}, 0) == Protected::Invalid,
              "empty protection range is rejected");
        std::thread writer([&] {
            for (size_t i = 4; i < 8; ++i)
                check(cache.write(i * block, bytes.data() + i * block, block, {0, 0}).stored == block,
                      "writer can reuse unprotected slots");
        });
        writer.join();
        unsigned char output = 0;
        check(cache.read(8, &output, 1) && output == 0x75 && cache.read(2 * block, &output, 1),
              "failed replacement preserves protection against a concurrent writer");
        check(cache.allocatedBytes() == 4 * block, "protection does not expand the cache budget");
        const auto full = cache.write(8 * block, bytes.data(), 3 * block, {0, 0});
        check(!full.ioError && full.stored == 2 * block && cache.read(8, &output, 1) &&
              cache.read(2 * block, &output, 1) && !cache.read(10 * block, &output, 1),
              "large input reports partial progress without evicting protected evidence");
        check(cache.clearProtection() && !cache.clearProtection(),
              "releasing a protection reports progress exactly once");
        for (size_t i = 0; i < 4; ++i)
            check(cache.write((11 + i) * block, bytes.data(), block, {0, 0}).stored == block,
                  "released slots can be reused");
        check(!cache.read(8, &output, 1) && !cache.read(2 * block, &output, 1),
              "release permits prior protected blocks to be evicted");
        cache.clear();
        check(cache.protectRanges({{8, 9}}, 0) == Protected::Missing,
              "clear removes both data and previous protection");
    }
    {
        char path[] = "/data/local/tmp/playback-cache-lease-race-XXXXXX";
        const int fd = mkstemp(path);
        check(fd >= 0, "create protection race test file");
        unlink(path);
        constexpr size_t block = 64;
        SessionByteCache cache(fd, 2 * block, block);
        close(fd);
        std::vector<unsigned char> bytes(4 * block, 0x36);
        unsigned protectedCount = 0, missingCount = 0, busyCount = 0;
        for (int round = 0; round < 64; ++round) {
            cache.clear();
            check(cache.write(0, bytes.data(), 2 * block, {0, 0}).stored == 2 * block,
                  "seed atomic protection race");
            std::atomic<bool> start{false};
            auto protection = SessionByteCache::ProtectResult::Invalid;
            std::thread protector([&] {
                while (!start.load(std::memory_order_acquire)) std::this_thread::yield();
                protection = cache.protectRanges({{0, block}}, 1);
            });
            std::thread writer([&] {
                while (!start.load(std::memory_order_acquire)) std::this_thread::yield();
                check(cache.write(2 * block, bytes.data() + 2 * block, block, {0, 0}).stored == block &&
                      cache.write(3 * block, bytes.data() + 3 * block, block, {0, 0}).stored == block,
                      "race writer reuses available slots");
            });
            start.store(true, std::memory_order_release);
            protector.join();
            writer.join();
            protectedCount += protection == SessionByteCache::ProtectResult::Protected;
            missingCount += protection == SessionByteCache::ProtectResult::Missing;
            busyCount += protection == SessionByteCache::ProtectResult::Busy;
            unsigned char output = 0;
            check(protection == SessionByteCache::ProtectResult::Missing ||
                  protection == SessionByteCache::ProtectResult::Busy ||
                  (protection == SessionByteCache::ProtectResult::Protected && cache.read(0, &output, 1) && output == 0x36),
                  "a successful concurrent protection cannot follow or allow eviction");
        }
        std::printf("protection race protected=%u missing=%u busy=%u\n", protectedCount, missingCount, busyCount);
    }
    {
        // A source can deliver one buffer as large as the whole cache after
        // backpressure. The currently consumed block must survive, so the
        // entire incoming buffer cannot be accepted in one write.
        char path[] = "/data/local/tmp/playback-large-write-test-XXXXXX";
        const int fd = mkstemp(path);
        check(fd >= 0, "create large-write test file");
        unlink(path);
        constexpr size_t block = 64, capacity = block * 3;
        SessionByteCache sample(fd, capacity, block);
        close(fd);
        std::vector<unsigned char> bytes(capacity, 0x5a);
        check(sample.write(0, bytes.data(), block, {0, 0}).stored == block, "seed reader block");
        const auto large = sample.write(block, bytes.data(), capacity, {0, block});
        unsigned char read = 0;
        check(!large.ioError && large.stored == block * 2, "protected reader prevents accepting a capacity-sized source buffer");
        check(sample.read(0, &read, 1) && read == 0x5a, "large source buffer must not evict the active reader");
        check(!sample.read(block * 3, &read, 1), "unstored tail must remain a cache miss");
        check(sample.allocatedBytes() == capacity, "partial write stays within the actual cache budget");
    }
    {
        // A GOP may span more than one previous cache block. Protecting a
        // fixed lookbehind can preserve the cursor while losing its keyframe.
        constexpr size_t span = 64;
        auto scenario = [=](bool protectKeyframe) {
            char testPath[] = "/data/local/tmp/playback-long-gop-XXXXXX";
            const int testFd = mkstemp(testPath);
            check(testFd >= 0, "create long-GOP fixture");
            unlink(testPath);
            SessionByteCache sample(testFd, span * 4, span);
            close(testFd);
            std::vector<unsigned char> source(span * 5, 0x42);
            check(sample.write(0, source.data(), span * 4, {0, 0}).stored == span * 4,
                  "cache a GOP spanning several blocks");
            if (protectKeyframe)
                check(sample.protectRanges({{0, span}}, 1) == SessionByteCache::ProtectResult::Protected,
                      "protect the actual GOP start");
            const auto written = sample.write(span * 4, source.data() + span * 4, span,
                                               {span * 2, span * 2 + 1}, {span, span * 4});
            unsigned char first = 0;
            if (!protectKeyframe) {
                check(written.stored == span && !sample.read(0, &first, 1),
                      "fixed one-block lookbehind permits evicting an older GOP keyframe");
            } else {
                check(written.blocked && !written.ioError && sample.read(0, &first, 1) && first == 0x42,
                      "actual GOP protection applies backpressure without losing the keyframe");
                check(sample.clearProtection() &&
                      sample.write(span * 4, source.data() + span * 4, span,
                                   {span * 2, span * 2 + 1}, {span * 2, span * 4}).stored == span,
                      "released playback demand allows the writer to continue");
            }
        };
        scenario(false);
        scenario(true);
    }
#ifdef PLAYBACK_DIAGNOSTICS
    {
        char testPath[] = "/data/local/tmp/playback-omit-test-XXXXXX";
        const int testFd = mkstemp(testPath);
        check(testFd >= 0, "create omit test file");
        unlink(testPath);
        auto signal = std::make_shared<InvalidationCounter>();
        SessionByteCache sample(testFd, 128, 64, signal);
        close(testFd);
        const unsigned char data[] = "0123456789abcdef";
        unsigned char actual[sizeof(data)]{};
        check(sample.write(8, data, sizeof(data), {0, 0}).stored == sizeof(data), "seed omit test data");
        const auto before = sample.snapshot();
        check(sample.omitForTest(12, 4), "remove test interval");
        check(!sample.read(12, actual, 1) && sample.read(8, actual, 4) &&
              std::memcmp(actual, data, 4) == 0 && sample.read(16, actual, sizeof(data) - 8) &&
              std::memcmp(actual, data + 8, sizeof(data) - 8) == 0, "gap is missing and neighbors remain intact");
        check(!sample.coversSnapshot(before) && sample.revision() != before.revision && signal->count == 1,
              "omission invalidates prior coverage");
        check(!sample.omitForTest(12, 4) && !sample.omitForTest(63, 2), "missing and cross-block ranges rejected");
        check(sample.write(12, data + 4, 4, {0, 0}).stored == 4 && sample.read(8, actual, sizeof(data)) &&
              std::memcmp(actual, data, sizeof(data)) == 0, "refill restores the exact data");
    }
#endif
    char path[] = "/data/local/tmp/playback-session-cache-test-XXXXXX";
    int fd = mkstemp(path);
    check(fd >= 0, "create private test file");
    unlink(path); // The file is test-owned and lives only as long as its descriptors.
    constexpr size_t block = 64;
    auto invalidation = std::make_shared<InvalidationCounter>();
    SessionByteCache cache(fd, block * 3, block, invalidation);
    close(fd);
    check(cache.valid(), "duplicate caller-owned descriptor");
    std::vector<unsigned char> bytes(block * 5);
    for (size_t i = 0; i < bytes.size(); ++i) bytes[i] = static_cast<unsigned char>(i * 7 + 11);
    std::vector<unsigned char> out(block * 2);

    auto result = cache.write(8, bytes.data() + 8, 20, {0, 0});
    check(!result.ioError && result.stored == 20, "partial block is stored");
    check(cache.read(8, out.data(), 20) && std::memcmp(out.data(), bytes.data() + 8, 20) == 0,
          "partial block reads original bytes");
    check(!cache.read(7, out.data(), 21), "missing leading byte is a miss");
    result = cache.write(28, bytes.data() + 28, block, {0, 0});
    check(!result.ioError && result.stored == block, "write crossing block boundary");
    auto ranges = cache.ranges();
    check(ranges.size() == 1 && ranges[0].start == 8 && ranges[0].end == 92,
          "adjacent ranges merge across slot boundaries");
    const auto snapshot = cache.snapshot();
    check(snapshot.revision == cache.revision() && snapshot.ranges.size() == 1 &&
          snapshot.ranges[0].start == 8 && snapshot.ranges[0].end == 92,
          "snapshot captures range and revision together");
    check(cache.read(20, out.data(), 72) && std::memcmp(out.data(), bytes.data() + 20, 72) == 0,
          "cross-block read preserves source bytes");
#ifdef PLAYBACK_DIAGNOSTICS
    const auto beforeOptionalRead = cache.snapshot();
    const bool optionalHit = cache.tryReadResident(20, out.data(), 72);
    if (optionalHit)
        check(std::memcmp(out.data(), bytes.data() + 20, 72) == 0, "resident cross-block bytes match source");
    check(!cache.tryReadResident(7, out.data(), 21), "resident read never accepts a missing byte");
    check(!cache.tryReadResident(20, out.data(), 65537), "resident read rejects oversized requests");
    const auto afterOptionalRead = cache.snapshot();
    check(beforeOptionalRead.revision == afterOptionalRead.revision &&
          beforeOptionalRead.ranges.size() == afterOptionalRead.ranges.size(),
          "optional read does not alter cache revision or ranges");
    std::printf("resident optional read %s\n", optionalHit ? "supported" : "unavailable");
#endif
    checkQueries(cache, block * 5);

    result = cache.write(block * 2, bytes.data() + block * 2, block, {0, 0});
    check(result.stored == block && cache.allocatedBytes() == block * 3, "capacity is bounded");
    check(cache.revision() != snapshot.revision && snapshot.ranges.size() == 1 &&
          snapshot.ranges[0].end == 92, "later writes invalidate the revision without changing the snapshot");
    check(cache.coversSnapshot(snapshot), "additional disjoint bytes preserve the earlier snapshot");
    check(invalidation->count == 0, "appending bytes does not invalidate earlier coverage");
    check(cache.read(8, out.data(), 20), "mark first block recently used");
    result = cache.write(block * 3, bytes.data() + block * 3, block, {0, 0});
    check(result.stored == block && !cache.read(block, out.data(), 1), "least recently used block is evicted");
    check(!cache.coversSnapshot(snapshot), "eviction of any snapshot byte invalidates coverage");
    check(invalidation->count > 0, "eviction notifies range invalidation");
    check(cache.hasEvicted(), "eviction is observable to prefetch and range tracking");
    check(cache.read(8, out.data(), 20), "recent block remains readable");
    check(cache.allocatedBytes() == block * 3, "eviction reuses a fixed slot");

    result = cache.write(block * 4, bytes.data() + block * 4, block, {0, block});
    check(result.stored == block && cache.read(8, out.data(), 20), "protected active block is never evicted");
    ranges = cache.ranges();
    check(ranges.size() == 2 && ranges[0].start == 8 && ranges[0].end == block &&
          ranges[1].start == block * 3 && ranges[1].end == block * 5,
          "reported disjoint ranges reflect eviction");
    checkQueries(cache, block * 5);
    check(!cache.read(std::numeric_limits<uint64_t>::max() - 1, out.data(), 2), "overflow is rejected");
    result = cache.write(0, bytes.data(), block * 5, {0, 0});
    check(!result.ioError && result.stored < block * 5, "a write larger than capacity cannot evict itself");
    check(cache.allocatedBytes() <= block * 3, "large write never exceeds capacity");
    const auto revision = cache.revision();
    cache.clear();
    check(cache.ranges().empty() && cache.allocatedBytes() == 0 && !cache.hasEvicted() &&
          cache.revision() > revision, "clear invalidates ranges and exposes a new revision");
    check(!cache.coversSnapshot(snapshot), "clear invalidates the earlier nonempty snapshot");
    checkQueries(cache, block * 5);
    check(!cache.read(8, out.data(), 1), "old slot contents do not become visible after clear");
    check(cache.write(1, bytes.data(), 3, {0, 0}).stored == 3 &&
          cache.write(6, bytes.data(), 3, {0, 0}).stored == 3,
          "disjoint intervals can share a block");
    checkQueries(cache, block * 5);
    const uint64_t last = std::numeric_limits<uint64_t>::max();
    check(cache.write(last - 8, bytes.data(), 8, {0, 0}).stored == 8,
          "last representable byte range can be stored");
    SessionByteCache::Range edge{};
    check(cache.rangeBefore(last, edge) && edge.start == last - 8 && edge.end == last,
          "rangeBefore handles upper boundary without overflow");
    check(!cache.rangeAfter(last, edge), "rangeAfter excludes the half-open upper boundary");
    cache.clear();
    result = cache.write(block * 3, bytes.data() + block * 3, block, {0, 0});
    check(result.stored == block && cache.read(block * 3, out.data(), block) &&
          std::memcmp(out.data(), bytes.data() + block * 3, block) == 0, "cleared slots can be reused");
    auto before = cache.revision();
    result = cache.write(block, bytes.data() + block, block * 2, {block * 3, block * 4});
    check(result.stored == block * 2 && cache.read(block * 3, out.data(), block),
          "protected reader survives a multi-block write");
    check(cache.revision() > before, "range changes advance the observable revision");
    result = cache.write(0, bytes.data(), block, {block, block * 4});
    check(!result.ioError && result.stored == 0, "all protected slots produce a non-fatal capacity miss");
    check(cache.read(block, out.data(), block * 2), "capacity miss preserves protected bytes");
    checkQueries(cache, block * 5);
    cache.clear();
    std::vector<bool> present(block * 3, false);
    for (unsigned i = 0; i < 80; ++i) {
        const size_t start = (i * 73u + 17u) % present.size();
        const size_t length = std::min<size_t>((i * 11u % 19u) + 1, present.size() - start);
        check(cache.write(start, bytes.data() + start, length, {0, 0}).stored == length,
              "fragmented test write succeeds");
        for (size_t j = start; j < start + length; ++j) present[j] = true;
        checkModel(cache, present, bytes);
    }
    cache.clear();
    check(cache.write(0, bytes.data(), block * 3, {0, 0}).stored == block * 3,
          "populate contiguous three-block range");
    check(cache.read(0, out.data(), 1) && cache.read(block * 2, out.data(), 1),
          "make the middle block least recently used");
    check(cache.write(block * 3, bytes.data() + block * 3, block, {0, 0}).stored == block,
          "evict middle block and reuse its slot");
    present.assign(block * 4, true);
    std::fill(present.begin() + block, present.begin() + block * 2, false);
#ifdef PLAYBACK_DIAGNOSTICS
    check(!cache.tryReadResident(block, out.data(), block), "resident read rejects an evicted slot");
#endif
    checkModel(cache, present, bytes);
    std::puts("PASS session byte cache");
}
