#include <jni.h>
#include <dlfcn.h>

// Test-only bridge to the diagnostic fault injection already exported by the
// debug SDK. It is compiled only by the device probe and never added to an AAR.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_probe_KotlinSubtitleIdentityProbe_injectCacheFailure(JNIEnv* env, jclass, jlong handle) {
    using Inject = jboolean (*)(JNIEnv*, jobject, jlong);
    void* library = dlopen("libplayback_native.so", RTLD_NOW | RTLD_NOLOAD);
    if (!library) return JNI_FALSE;
    auto inject = reinterpret_cast<Inject>(dlsym(library,
        "Java_com_ai_playback_internal_NativeSession_nativeTestCacheFail"));
    const auto result = inject ? inject(env, nullptr, handle) : JNI_FALSE;
    dlclose(library);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_probe_KotlinSubtitleIdentityProbe_continueCacheRecovery(JNIEnv* env, jclass, jlong handle) {
    using Continue = jboolean (*)(JNIEnv*, jobject, jlong);
    void* library = dlopen("libplayback_native.so", RTLD_NOW | RTLD_NOLOAD);
    if (!library) return JNI_FALSE;
    auto resume = reinterpret_cast<Continue>(dlsym(library,
        "Java_com_ai_playback_internal_NativeSession_nativeTestCacheContinue"));
    const auto result = resume ? resume(env, nullptr, handle) : JNI_FALSE;
    dlclose(library);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_probe_KotlinSubtitleIdentityProbe_omitCacheBytes(JNIEnv* env, jclass, jlong handle,
                                                                     jlong offset, jint length) {
    using Omit = jboolean (*)(JNIEnv*, jobject, jlong, jlong, jint);
    void* library = dlopen("libplayback_native.so", RTLD_NOW | RTLD_NOLOAD);
    if (!library) return JNI_FALSE;
    auto omit = reinterpret_cast<Omit>(dlsym(library,
        "Java_com_ai_playback_internal_NativeSession_nativeTestCacheOmit"));
    const auto result = omit ? omit(env, nullptr, handle, offset, length) : JNI_FALSE;
    dlclose(library);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ai_playback_probe_KotlinSubtitleIdentityProbe_checkCacheGap(JNIEnv* env, jclass, jlong handle,
                                                                    jlong offset, jint length, jint priorLength) {
    using Check = jboolean (*)(JNIEnv*, jobject, jlong, jlong, jint, jint);
    void* library = dlopen("libplayback_native.so", RTLD_NOW | RTLD_NOLOAD);
    if (!library) return JNI_FALSE;
    auto check = reinterpret_cast<Check>(dlsym(library,
        "Java_com_ai_playback_internal_NativeSession_nativeTestCacheGapCheck"));
    const auto result = check ? check(env, nullptr, handle, offset, length, priorLength) : JNI_FALSE;
    dlclose(library);
    return result;
}
