#include "../../main/cpp/session_sparse_cache.h"
#include "../../main/cpp/session_cache_budget.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {
void check(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL sparse session cache: %s\n", message); std::exit(1); }
}
int temporaryFile() {
    char path[] = "/data/local/tmp/playback-sparse-test-XXXXXX";
    const int fd = mkstemp(path);
    if (fd >= 0) unlink(path);
    return fd;
}
size_t descriptorCount() {
    DIR* directory = opendir("/proc/self/fd");
    check(directory != nullptr, "inspect process descriptors");
    size_t count = 0;
    while (const dirent* entry = readdir(directory))
        if (entry->d_name[0] != '.') ++count;
    closedir(directory);
    return count;
}
}

int main() {
    constexpr size_t block = 256 * 1024;
    constexpr uint64_t mib = 1024 * 1024;
    check(SessionCacheBudget::select(256 * mib, 512 * mib) == 0 &&
          SessionCacheBudget::select(257 * mib, 512 * mib) == mib,
          "disable disk cache at low free space and reserve 256 MiB");
    check(SessionCacheBudget::select(2ull * 1024 * mib, 1024 * mib) == 512 * mib &&
          SessionCacheBudget::select(2ull * 1024 * mib, 5 * mib + 7) == 5 * mib,
          "honor capacity limit and align requested budget");
    check(SessionCacheBudget::forFile(-1, 4 * mib) == 0, "invalid file cannot claim a budget");
    const size_t beforeDescriptors = descriptorCount();
    {
        SessionSparseCache temporary(block * 4);
        size_t effective = 123;
        check(!temporary.tryCapacityBytes(effective) && effective == 123, "unattached cache has no capacity");
        const int temporaryFd = temporaryFile();
        check(temporaryFd >= 0 && temporary.attach(temporaryFd), "attach a temporary session");
        close(temporaryFd);
        check(temporary.tryCapacityBytes(effective) && effective == block * 3,
              "effective capacity excludes reserved metadata headroom");
        check(descriptorCount() == beforeDescriptors + 1, "session owns exactly one descriptor duplicate");
        temporary.close();
        effective = 123;
        check(!temporary.tryCapacityBytes(effective) && effective == 123, "closed cache cannot report an old budget");
        check(descriptorCount() == beforeDescriptors, "terminal close releases the descriptor immediately");
        const int replacementFd = temporaryFile();
        check(replacementFd >= 0 && !temporary.attach(replacementFd), "closed session cannot reattach");
        close(replacementFd);
    }
    check(descriptorCount() == beforeDescriptors, "destroying the session closes its descriptor");
    SessionSparseCache first(block * 4), second(block * 4);
    int firstFd = temporaryFile(), secondFd = temporaryFile();
    check(firstFd >= 0 && secondFd >= 0, "create separate session files");
    check(first.attach(firstFd) && second.attach(secondFd), "attach independent descriptors");
    check(!first.attach(firstFd), "cannot replace a live session's backing file");
    close(firstFd); close(secondFd);
    std::vector<unsigned char> a(block, 0x35), b(block, 0xa6), out(block);
    check(first.write(0, a.data(), a.size(), nullptr) == SessionSparseCache::Result::Ok &&
          second.write(0, b.data(), b.size(), nullptr) == SessionSparseCache::Result::Ok,
          "write the same source offset in two independent sessions");
    check(first.read(0, out.data(), out.size(), nullptr) == SessionSparseCache::Result::Ok && out == a,
          "first session returns its own bytes after caller closes fd");
    check(second.read(0, out.data(), out.size(), nullptr) == SessionSparseCache::Result::Ok && out == b,
          "second session returns its own bytes");
    SessionByteCache::Snapshot before{};
    check(first.snapshot(before) && before.ranges.size() == 1, "first session supplies a snapshot");
    second.clear();
    check(second.read(0, out.data(), 1, nullptr) == SessionSparseCache::Result::Missing,
          "clearing second session removes its data");
    check(first.read(0, out.data(), out.size(), nullptr) == SessionSparseCache::Result::Ok && out == a,
          "clearing second session leaves the first session intact");

    first.protectRead(0);
    std::atomic<bool> done{false}, badRead{false};
    std::thread reader([&] {
        std::vector<unsigned char> buffer(block);
        while (!done.load()) {
            if (first.read(0, buffer.data(), buffer.size(), nullptr) != SessionSparseCache::Result::Ok || buffer != a)
                badRead = true;
        }
    });
    for (size_t i = 1; i <= 24; ++i)
        check(first.write(i * block, b.data(), b.size(), nullptr) == SessionSparseCache::Result::Ok,
              "write new blocks while preserving current reader");
    done = true;
    reader.join();
    check(!badRead && first.hasEvicted(), "concurrent reader stays protected while old blocks are evicted");
    SessionByteCache::Snapshot after{};
    check(first.snapshot(after) && after.revision != before.revision,
          "writes and eviction invalidate the old snapshot version");
    first.clear();
    check(first.read(0, out.data(), 1, nullptr) == SessionSparseCache::Result::Missing,
          "clear invalidates the first session");
    std::puts("PASS sparse session cache: budget, isolated owners, descriptor ownership, concurrent read and eviction");
}
