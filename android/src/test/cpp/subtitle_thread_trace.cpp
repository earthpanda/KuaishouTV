#include <jni.h>
#include <unwind.h>
#include <dirent.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

// Isolated test-process diagnostic. Signal handlers only write raw PCs; the
// caller saves /proc/self/maps separately for offline symbolization.
namespace {
volatile sig_atomic_t traceFd = -1;
struct Frames { uintptr_t values[64]; unsigned count; };

_Unwind_Reason_Code unwindFrame(_Unwind_Context* context, void* data) {
    auto* frames = static_cast<Frames*>(data);
    if (frames->count == 64) return _URC_END_OF_STACK;
    frames->values[frames->count++] = _Unwind_GetIP(context);
    return _URC_NO_REASON;
}

void hex(char*& out, uintptr_t number) {
    static constexpr char digits[] = "0123456789abcdef";
    *out++ = '0'; *out++ = 'x';
    for (int shift = static_cast<int>(sizeof(uintptr_t) * 8) - 4; shift >= 0; shift -= 4)
        *out++ = digits[(number >> shift) & 15];
}

void capture(int) {
    Frames frames{};
    _Unwind_Backtrace(unwindFrame, &frames);
    char output[1500];
    char* p = output;
    const char label[] = "thread ";
    std::memcpy(p, label, sizeof(label) - 1); p += sizeof(label) - 1;
    hex(p, static_cast<uintptr_t>(syscall(SYS_gettid))); *p++ = '\n';
    for (unsigned i = 0; i < frames.count; ++i) { hex(p, frames.values[i]); *p++ = '\n'; }
    if (traceFd >= 0) (void) write(traceFd, output, static_cast<size_t>(p - output));
}
}

static jboolean dumpThreads(JNIEnv* env, jstring directory) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return JNI_FALSE;
    char tracePath[1024], mapsPath[1024], namesPath[1024];
    const int n = snprintf(tracePath, sizeof(tracePath), "%s/release-thread-pcs.txt", path);
    const int m = snprintf(mapsPath, sizeof(mapsPath), "%s/release-process-maps.txt", path);
    const int q = snprintf(namesPath, sizeof(namesPath), "%s/release-thread-names.txt", path);
    env->ReleaseStringUTFChars(directory, path);
    if (n < 0 || m < 0 || q < 0 || n >= static_cast<int>(sizeof(tracePath)) ||
        m >= static_cast<int>(sizeof(mapsPath)) || q >= static_cast<int>(sizeof(namesPath))) return JNI_FALSE;
    traceFd = open(tracePath, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND | O_CLOEXEC, 0600);
    if (traceFd < 0) return JNI_FALSE;
    int maps = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    int output = open(mapsPath, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (maps >= 0 && output >= 0) {
        char buffer[4096]; ssize_t count;
        while ((count = read(maps, buffer, sizeof(buffer))) > 0) (void) write(output, buffer, static_cast<size_t>(count));
    }
    if (maps >= 0) close(maps);
    if (output >= 0) close(output);
    struct sigaction action{};
    action.sa_handler = capture;
    sigemptyset(&action.sa_mask);
    action.sa_flags = SA_RESTART;
    if (sigaction(SIGUSR2, &action, nullptr) != 0) { close(traceFd); traceFd = -1; return JNI_FALSE; }
    DIR* tasks = opendir("/proc/self/task");
    if (!tasks) { close(traceFd); traceFd = -1; return JNI_FALSE; }
    int names = open(namesPath, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    while (dirent* entry = readdir(tasks)) {
        char* end = nullptr;
        long tid = strtol(entry->d_name, &end, 10);
        if (tid <= 0 || !end || *end) continue;
        if (names >= 0) {
            char namePath[128], name[128], line[256];
            snprintf(namePath, sizeof(namePath), "/proc/self/task/%ld/comm", tid);
            int nameFd = open(namePath, O_RDONLY | O_CLOEXEC);
            ssize_t length = nameFd >= 0 ? read(nameFd, name, sizeof(name) - 1) : -1;
            if (nameFd >= 0) close(nameFd);
            if (length < 0) length = 0;
            name[length] = '\0';
            const int bytes = snprintf(line, sizeof(line), "%ld %s%s", tid, name,
                length > 0 && name[length - 1] == '\n' ? "" : "\n");
            if (bytes > 0 && bytes < static_cast<int>(sizeof(line))) (void) write(names, line, static_cast<size_t>(bytes));
        }
        syscall(SYS_tgkill, getpid(), tid, SIGUSR2);
        usleep(30000);
    }
    closedir(tasks);
    if (names >= 0) close(names);
    close(traceFd);
    traceFd = -1;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_probe_KotlinSubtitleIdentityProbe_dumpThreads(JNIEnv* env, jclass, jstring directory) {
    return dumpThreads(env, directory);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_internal_NativeCompatibilitySession_dumpThreads(JNIEnv* env, jclass, jstring directory) {
    return dumpThreads(env, directory);
}
