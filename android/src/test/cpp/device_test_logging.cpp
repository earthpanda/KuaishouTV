// Independent shell ART test library only; never an Android.mk/AAR input.
// Keep exact SDK diagnostic messages even when vendor logd/readers omit a process.
#include <android/log.h>
#include <jni.h>
#include <dlfcn.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>

namespace {
FILE* output = nullptr; // Process-owned, intentionally kept alive until ART exits.
__android_logger_function platformLogger = nullptr;
void capture(const __android_log_message* message) {
    const char* tag = message->tag ? message->tag : "";
    if (!std::strcmp(tag,"PlaybackRecord") || !std::strcmp(tag,"PlaybackAudio") ||
        !std::strcmp(tag,"PlaybackError") || !std::strcmp(tag,"PlaybackSync")) {
        const char level = message->priority >= ANDROID_LOG_ERROR ? 'E' :
                           message->priority == ANDROID_LOG_WARN ? 'W' : 'I';
        // Match logcat brief format so the existing identity/time assertions are unchanged.
        flockfile(output);
        std::fprintf(output,"%c/%s(%d): %s\n",level,tag,int(getpid()),message->message ? message->message : "");
        std::fflush(output);
        funlockfile(output);
    }
    platformLogger(message);
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    const char* path = std::getenv("PLAYBACK_TEST_LOG_FILE");
    if (!path) return JNI_VERSION_1_6;
    // Resolve API 30 functions at runtime. Unsupported devices fail this explicit
    // diagnostic setup; no SDK minimum-API or device logging properties change.
    void* library = dlopen("liblog.so",RTLD_NOW);
    if (!library) return JNI_ERR;
    auto setLogger = reinterpret_cast<void(*)(__android_logger_function)>(dlsym(library,"__android_log_set_logger"));
    auto setPriority = reinterpret_cast<int(*)(int)>(dlsym(library,"__android_log_set_minimum_priority"));
    platformLogger = reinterpret_cast<__android_logger_function>(dlsym(library,"__android_log_logd_logger"));
    if (!setLogger || !setPriority || !platformLogger) return JNI_ERR;
    output = std::fopen(path,"w");
    if (!output) return JNI_ERR;
    setPriority(ANDROID_LOG_INFO);
    setLogger(capture);
    std::fprintf(output,"TEST_LOG_READY pid=%d\n",int(getpid())); std::fflush(output);
    return JNI_VERSION_1_6;
}
