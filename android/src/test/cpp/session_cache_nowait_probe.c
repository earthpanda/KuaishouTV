// Isolated feasibility probe: no production playback or cache is involved.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#ifndef RWF_NOWAIT
#define RWF_NOWAIT 0x00000008
#endif

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    int fd = open(argv[1], O_TMPFILE | O_RDWR | O_CLOEXEC, 0600);
    if (fd < 0) { printf("temporary_file_error=%d\n", errno); return 3; }
    const char input[] = "playback-cache-nowait-probe";
    if (pwrite(fd, input, sizeof(input), 0) != sizeof(input)) { close(fd); return 4; }
    char output[sizeof(input)] = {0};
    struct iovec iov = { output, sizeof(output) };
    struct timespec before, after;
    clock_gettime(CLOCK_MONOTONIC, &before);
    errno = 0;
    long result = syscall(__NR_preadv2, fd, &iov, 1, 0, 0, RWF_NOWAIT);
    const int error = errno;
    clock_gettime(CLOCK_MONOTONIC, &after);
    long long elapsed = (after.tv_sec - before.tv_sec) * 1000000000LL + after.tv_nsec - before.tv_nsec;
    printf("warm_result=%ld errno=%d contents_match=%d elapsed_ns=%lld\n", result, error,
           result == sizeof(input) && memcmp(input, output, sizeof(input)) == 0, elapsed);
    const int synced = fdatasync(fd);
    const int advice = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    memset(output, 0, sizeof(output));
    clock_gettime(CLOCK_MONOTONIC, &before);
    errno = 0;
    result = syscall(__NR_preadv2, fd, &iov, 1, 0, 0, RWF_NOWAIT);
    const int cold_error = errno;
    clock_gettime(CLOCK_MONOTONIC, &after);
    elapsed = (after.tv_sec - before.tv_sec) * 1000000000LL + after.tv_nsec - before.tv_nsec;
    printf("sync=%d discard_advice=%d cold_result=%ld errno=%d contents_match=%d elapsed_ns=%lld\n",
           synced, advice, result, cold_error,
           result == sizeof(input) && memcmp(input, output, sizeof(input)) == 0, elapsed);
    close(fd);
    return 0;
}
