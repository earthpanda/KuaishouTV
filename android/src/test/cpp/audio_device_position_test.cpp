#include "../../main/cpp/audio_device_position.h"
#include "../../main/cpp/audio_recording_timeline.h"
#include <jni.h>
#include <stdexcept>

namespace {
void check(bool value, const char* reason) { if (!value) throw std::runtime_error(reason); }

void verify_audio_position_policy(JNIEnv* env) {
    try {
        PlaybackAudioDevicePosition clock;
        constexpr int rate = 48000;
        constexpr int64_t second = 1000000000LL;
        auto p = clock.sample(96000, 93600, 2*second, rate, true, true, 93120, 2*second-10000000);
        check(p.played == 93120 && p.timeNs == 2*second-10000000, "normal hardware timestamp retained");
        check(clock.consumed(p, 3*second) == 96000, "interpolation capped at written PCM");
        clock.flushed(96000, 2*second);
        p = clock.sample(98400, 96480, 2*second+50000000, rate, true, true, 93120, 2*second-10000000);
        check(p.played == 96480 && clock.timestampCompatible(), "old epoch timestamp ignored without disabling new timestamps");
        p = clock.sample(100800, 98400, 2*second+100000000, rate, true, true, 96000, 2*second+50000000);
        check(p.played == 96000 && clock.timestampCompatible(), "consistent post-flush timestamp retained");
        // Exact backlog snapshot captured on V2244A, Android 14. FramesRead progresses,
        // while a fresh legacy timestamp stays in the pre-flush coordinate system.
        clock.flushed(1704000, 35*second);
        p = clock.sample(1752480, 1750080, 36*second, rate, true, true, 1700784, 36*second-3000000);
        check(!clock.timestampCompatible() && p.played == 1750080 && p.timeNs == 36*second,
              "inconsistent counter must not hold one second of consumed PCM");
        p = clock.sample(1800480, 1798080, 37*second, rate, true, true, 1748784, 37*second-3000000);
        check(p.played == 1798080, "raw timestamp catching floor does not repair its lost offset");
        p = clock.sample(1800480, 1798080, 37*second, rate, false, false, 0, 0);
        check(clock.consumed(p, 38*second) == 1798080, "pause does not consume unheard queued PCM");
        clock.flushed(1800480, 38*second);
        check(!clock.timestampCompatible(), "a second flush cannot make an invalid stream timestamp usable");
        clock.reset();
        p = clock.sample(4800, 2400, second, rate, true, true, 1920, second-10000000);
        check(clock.timestampCompatible() && p.played == 1920, "new stream resets compatibility history");
        check(clock.confirmed(p) == 1920, "recording only commits the reported device position");
        clock.reset();
        p = clock.sample(1920, 0, 10*second, rate, true, true, 0, 10*second);
        check(clock.confirmed(p) == 0 && clock.consumed(p, 10*second+5000000) == 240,
              "clock interpolation must not invent recorded PCM before a new stream advances");
        p = clock.sample(15360, 0, 10*second+100000000, rate, true, true, 0, 10*second+100000000);
        check(clock.confirmed(p) == 0, "a repeated zero-frame timestamp still confirms no PCM");
        p = clock.sample(21600, 1296, 10*second+340000000, rate, true, true, 1296, 10*second+336000000);
        check(clock.confirmed(p) == 1296, "recording resumes when the new device position advances");

        PlaybackAudioRecordingTimeline timeline;
        const auto start = 10*second;
        check(timeline.place(1000, 480, rate, start) == start, "first confirmed PCM anchors to observed output");
        check(timeline.place(1480, 480, rate, start+37000000) == start+10000000,
              "burst observation must not insert 27ms into contiguous PCM");
        check(timeline.place(1960, 480, rate, start+1000000) == start+20000000,
              "a later observation must not overlap already placed PCM");
        timeline.discontinue();
        check(timeline.place(2440, 480, rate, start+2*second) == start+2*second,
              "resume or underrun retains the actual silent interval");
        timeline.discontinue();
        check(timeline.place(8000, 480, rate, start+1900000000) == start+2010000000,
              "a discontinuity never overwrites previously consumed samples");
        timeline.clear();
        const auto origin = timeline.place(0, 1, 44100, start);
        for (int i=1;i<44100;++i)
            check(timeline.place(i,1,44100,start) == origin+int64_t(i)*second/44100,
                  "fractional sample periods must not accumulate rounding error");
    } catch (const std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/AssertionError"), error.what());
    }
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_recordtest_RecordingEnduranceShell_verifyAudioPositionPolicy(JNIEnv* env, jclass) {
    verify_audio_position_policy(env);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_internal_AudioRouteSession_verifyAudioPositionPolicy(JNIEnv* env, jclass) {
    verify_audio_position_policy(env);
}
