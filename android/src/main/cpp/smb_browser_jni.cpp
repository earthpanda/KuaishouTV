#include "smb_client.h"

#include <atomic>
#include <cerrno>
#include <jni.h>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {
std::mutex clientsMutex;
std::map<jlong, std::shared_ptr<SmbClient>> clients;
std::atomic<jlong> nextClient{1};

std::shared_ptr<SmbClient> findClient(jlong handle) {
    std::lock_guard<std::mutex> lock(clientsMutex);
    const auto found = clients.find(handle);
    return found == clients.end() ? nullptr : found->second;
}

std::string bytes(JNIEnv* env, jbyteArray value) {
    if (!value) return {};
    const jsize size = env->GetArrayLength(value);
    std::string result(static_cast<size_t>(size), '\0');
    if (size) env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte*>(&result[0]));
    return result;
}

jbyteArray array(JNIEnv* env, const std::string& value) {
    auto result = env->NewByteArray(static_cast<jsize>(value.size()));
    if (result && !value.empty()) env->SetByteArrayRegion(result, 0, static_cast<jsize>(value.size()),
                                                         reinterpret_cast<const jbyte*>(value.data()));
    return result;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_ai_playback_internal_SmbNative_create(JNIEnv* env, jobject, jbyteArray host, jbyteArray share,
                                                jbyteArray user, jbyteArray password, jbyteArray domain) {
    SmbTarget target;
    target.host = bytes(env, host);
    target.share = bytes(env, share);
    target.user = bytes(env, user);
    target.password = bytes(env, password);
    target.domain = bytes(env, domain);
    if (env->ExceptionCheck() || target.host.empty() || target.share.empty()) return 0;
    try {
        auto client = std::make_shared<SmbClient>(std::move(target));
        const jlong handle = nextClient.fetch_add(1);
        std::lock_guard<std::mutex> lock(clientsMutex);
        clients.emplace(handle, std::move(client));
        return handle;
    } catch (...) { return 0; }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SmbNative_connect(JNIEnv*, jobject, jlong handle) {
    auto client = findClient(handle);
    if (!client) return -EBADF;
    try { return client->connect(); } catch (...) { return -ENOMEM; }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SmbNative_dialect(JNIEnv*, jobject, jlong handle) {
    auto client = findClient(handle);
    return client ? client->dialect() : 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_ai_playback_internal_SmbNative_lastNtStatus(JNIEnv*, jobject, jlong handle) {
    auto client = findClient(handle);
    return client ? static_cast<jlong>(client->lastNtStatus()) : 0;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_ai_playback_internal_SmbNative_list(JNIEnv* env, jobject, jlong handle, jbyteArray path,
                                              jboolean shares) {
    auto client = findClient(handle);
    std::vector<SmbEntry> entries;
    int status = -EBADF;
    if (client) {
        try { status = shares ? client->shares(entries) : client->list(bytes(env, path), entries); }
        catch (...) { status = -ENOMEM; }
    }
    jclass byteArrayClass = env->FindClass("[B");
    if (!byteArrayClass) return nullptr;
    auto output = env->NewObjectArray(static_cast<jsize>(1 + entries.size() * 4), byteArrayClass, nullptr);
    env->DeleteLocalRef(byteArrayClass);
    if (!output) return nullptr;
    const auto put = [&](jsize index, const std::string& value) {
        auto item = array(env, value);
        if (item) { env->SetObjectArrayElement(output, index, item); env->DeleteLocalRef(item); }
    };
    put(0, std::to_string(status));
    jsize i = 1;
    for (const auto& entry : entries) {
        put(i++, entry.name);
        put(i++, entry.directory ? "1" : "0");
        put(i++, std::to_string(entry.size));
        put(i++, std::to_string(entry.modifiedSeconds));
    }
    return output;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_internal_SmbNative_cancel(JNIEnv*, jobject, jlong handle) {
    auto client = findClient(handle);
    if (client) client->cancel();
}

extern "C" JNIEXPORT void JNICALL
Java_com_ai_playback_internal_SmbNative_close(JNIEnv*, jobject, jlong handle) {
    std::shared_ptr<SmbClient> client;
    {
        std::lock_guard<std::mutex> lock(clientsMutex);
        auto found = clients.find(handle);
        if (found == clients.end()) return;
        client = std::move(found->second);
        clients.erase(found);
    }
    client->cancel();
}
