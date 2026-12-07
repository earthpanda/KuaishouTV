#include <jni.h>
#include <sys/resource.h>
#include <signal.h>
#include <cerrno>
#include <cstring>
#include <linux/ashmem.h>
#include <sys/ioctl.h>
#include <media/NdkMediaCodec.h>
#include <android/native_window.h>
#include <algorithm>
#include <stdexcept>
#include <string>

// Test APK only. A per-process file-size limit injects EFBIG without filling user storage.
// Restore both the previous soft limit and signal disposition even if the assertion fails.
namespace {
rlimit original{};
struct sigaction originalSignal{};
bool active = false;
void fail(JNIEnv* env) { env->ThrowNew(env->FindClass("java/io/IOException"), std::strerror(errno)); }
}
extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_recordtest_RecordingEnduranceShell_limitTestWrites(JNIEnv* env, jclass, jlong bytes) {
    if (active || getrlimit(RLIMIT_FSIZE, &original) != 0) { fail(env); return; }
    struct sigaction ignored{}; ignored.sa_handler = SIG_IGN; sigemptyset(&ignored.sa_mask);
    if (sigaction(SIGXFSZ, &ignored, &originalSignal) != 0) { fail(env); return; }
    rlimit limited = original; limited.rlim_cur = static_cast<rlim_t>(bytes);
    if (setrlimit(RLIMIT_FSIZE, &limited) != 0) {
        const int cause = errno; sigaction(SIGXFSZ, &originalSignal, nullptr); errno = cause; fail(env); return;
    }
    active = true;
}
extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_recordtest_RecordingEnduranceShell_restoreTestWrites(JNIEnv* env, jclass) {
    if (!active) return;
    const int result = setrlimit(RLIMIT_FSIZE, &original);
    const int cause = errno;
    sigaction(SIGXFSZ, &originalSignal, nullptr); active = false;
    if (result != 0) { errno = cause; fail(env); }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ai_playback_recordtest_RecordingResourceProbe_sharedMemoryName(JNIEnv* env, jclass, jint fd) {
    char name[ASHMEM_NAME_LEN]{};
    if (ioctl(fd, ASHMEM_GET_NAME, name) < 0) return env->NewStringUTF("unavailable");
    name[sizeof(name)-1] = 0;
    return env->NewStringUTF(name);
}

// A minimal platform-only counterpart: no SDK recording, GL context, muxer or output file.
// Match the recorder's configure/start/stop/delete ownership before attributing cached FMQ
// descriptors to the recorder. It runs only when explicitly selected by the test runner.
extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_recordtest_RecordingResourceProbe_probePlatformCodecs(JNIEnv* env, jclass, jstring name) {
    const char* chars = env->GetStringUTFChars(name, nullptr);
    if (!chars) return;
    const std::string encoder(chars); env->ReleaseStringUTFChars(name, chars);
    try {
        for (bool video : {true, false}) {
            struct Codec {
                AMediaCodec* codec;
                ANativeWindow* window = nullptr;
                ~Codec() {
                    if (codec) { AMediaCodec_stop(codec); AMediaCodec_delete(codec); }
                    if (window) ANativeWindow_release(window);
                }
            } holder{video ? AMediaCodec_createCodecByName(encoder.c_str()) :
                             AMediaCodec_createEncoderByType("audio/mp4a-latm")};
            if (!holder.codec) throw std::runtime_error("platform probe codec creation failed");
            AMediaFormat* format = AMediaFormat_new();
            AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, video ? "video/avc" : "audio/mp4a-latm");
            if (video) {
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, 1280);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, 720);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7f000789);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, 30);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
            } else {
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_SAMPLE_RATE, 48000);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 2);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_AAC_PROFILE, 2);
            }
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, video ? 4608000 : 128000);
            const auto configured = AMediaCodec_configure(holder.codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
            AMediaFormat_delete(format);
            if (configured != AMEDIA_OK) throw std::runtime_error("platform probe codec configuration failed");
            if (video && AMediaCodec_createInputSurface(holder.codec, &holder.window) != AMEDIA_OK)
                throw std::runtime_error("platform probe input Surface failed");
            if (AMediaCodec_start(holder.codec) != AMEDIA_OK) throw std::runtime_error("platform probe codec start failed");
            if (!video) {
                const auto input = AMediaCodec_dequeueInputBuffer(holder.codec, 250000);
                if (input < 0) throw std::runtime_error("platform probe AAC input failed");
                size_t capacity = 0;
                auto* data = AMediaCodec_getInputBuffer(holder.codec, input, &capacity);
                if (!data || capacity < 4096) throw std::runtime_error("platform probe AAC input capacity failed");
                std::memset(data, 0, 4096);
                if (AMediaCodec_queueInputBuffer(holder.codec, input, 0, 4096, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != AMEDIA_OK)
                    throw std::runtime_error("platform probe AAC submission failed");
                for (int i = 0; i < 5; ++i) {
                    AMediaCodecBufferInfo info{};
                    const auto output = AMediaCodec_dequeueOutputBuffer(holder.codec, &info, 20000);
                    if (output >= 0) AMediaCodec_releaseOutputBuffer(holder.codec, output, false);
                }
            }
        }
    } catch (const std::exception& failure) {
        env->ThrowNew(env->FindClass("java/lang/AssertionError"), failure.what());
    }
}
