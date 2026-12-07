#include "../../main/cpp/session_byte_cache.h"

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

namespace {
enum class Response { Full, Error, ShortSecond, Kernel };
Response response = Response::Full;
int simulatedError = 0;
int calls = 0;

void check(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}
}

// Only this isolated test binary intercepts the syscall; the SDK is unchanged.
extern "C" long __real_syscall(long number, ...);
extern "C" long __wrap_syscall(long number, ...) {
    check(number == __NR_preadv2, "unexpected system call");
    va_list args;
    va_start(args, number);
    const int fd = va_arg(args, int);
    const auto* iov = va_arg(args, const struct iovec*);
    const int count = va_arg(args, int);
    const auto low = va_arg(args, unsigned long);
    const auto high = va_arg(args, unsigned long);
    const int flags = va_arg(args, int);
    va_end(args);
    check(count == 1 && flags == 8, "expected one nonblocking read");
    ++calls;
    if (response == Response::Kernel) return __real_syscall(number, fd, iov, count, low, high, flags);
    if (response == Response::Error) { errno = simulatedError; return -1; }
    if (response == Response::ShortSecond && calls == 2) return static_cast<long>(iov->iov_len - 1);
    const auto offset = static_cast<off_t>((static_cast<uint64_t>(high) << 32) | low);
    return pread(fd, iov->iov_base, iov->iov_len, offset);
}

int main() {
    char path[] = "/data/local/tmp/playback-resident-read-XXXXXX";
    const int fd = mkstemp(path);
    check(fd >= 0, "create temporary cache");
    unlink(path);
    SessionByteCache cache(fd, 192, 64);
    unsigned char original[128], output[128]{};
    for (size_t i = 0; i < sizeof(original); ++i) original[i] = static_cast<unsigned char>(i * 7 + 11);
    check(cache.write(8, original + 8, 84, {0, 0}).stored == 84, "prepare cross-block cached data");
    const auto before = cache.snapshot();

    response = Response::Kernel;
    calls = 0;
    const bool warm = cache.tryReadResident(20, output, 72);
    const int warmError = warm ? 0 : errno;
    if (warm) check(std::memcmp(output, original + 20, 72) == 0, "real warm read matches source");
    check(fdatasync(fd) == 0 && posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED) == 0,
          "request cold cached pages");
    errno = 0;
    const bool cold = cache.tryReadResident(20, output, 72);
    const int coldError = cold ? 0 : errno;
    if (cold) check(std::memcmp(output, original + 20, 72) == 0, "real cold read matches source");
    check(cache.coversSnapshot(before) && cache.revision() == before.revision, "real optional reads preserve cache");
    std::printf("KERNEL_READ warm=%d warm_errno=%d cold=%d cold_errno=%d\n", warm, warmError, cold, coldError);
    if (warm && !cold && coldError == EAGAIN) {
        unsigned char scratch;
        check(pread(fd, &scratch, 1, 0) == 1 && pread(fd, &scratch, 1, 64) == 1, "warm real cache pages");
        check(cache.tryReadResident(20, output, 72) && std::memcmp(output, original + 20, 72) == 0,
              "real cold read can succeed when pages become resident");
        std::puts("KERNEL_READ_AFTER_WARM result=PASS");
    }

    for (int error : {EAGAIN, ENOSYS, EOPNOTSUPP, EINVAL}) {
        response = Response::Error;
        simulatedError = error;
        calls = 0;
        check(!cache.tryReadResident(20, output, 72) && calls == 1, "error must remain unknown");
        check(cache.coversSnapshot(before) && cache.revision() == before.revision,
              "failed optional read must not change cached bytes");
        std::printf("READ_ERROR errno=%d result=unknown\n", error);
    }
    response = Response::ShortSecond;
    calls = 0;
    check(!cache.tryReadResident(20, output, 72) && calls == 2, "short second block must remain unknown");
    check(cache.coversSnapshot(before) && cache.revision() == before.revision, "short read preserves cache");
    std::puts("READ_SHORT_SECOND result=unknown");

    response = Response::Full;
    calls = 0;
    check(cache.tryReadResident(20, output, 72) && calls == 2 &&
          std::memcmp(output, original + 20, 72) == 0, "complete retry reads original cross-block data");
    std::puts("READ_COMPLETE_RETRY result=PASS");
    close(fd);
    return 0;
}
