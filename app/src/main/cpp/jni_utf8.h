#pragma once
#include <jni.h>
#include <string>
#include <vector>
#include <algorithm>

inline std::string java_to_utf8(JNIEnv * env, jstring value) {
    if (!value) return {};
    jclass cls = env->FindClass("java/lang/String");
    jmethodID method = env->GetMethodID(cls, "getBytes", "(Ljava/lang/String;)[B");
    jstring charset = env->NewStringUTF("UTF-8");
    auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(value, method, charset));
    std::string result;
    if (bytes) {
        result.resize(env->GetArrayLength(bytes));
        env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(result.size()), reinterpret_cast<jbyte *>(result.data()));
        env->DeleteLocalRef(bytes);
    }
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(cls);
    return result;
}

inline jstring utf8_to_java(JNIEnv * env, const std::string & value) {
    jclass cls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(cls, "<init>", "([BLjava/lang/String;)V");
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(value.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte *>(value.data()));
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(cls, ctor, bytes, charset));
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(cls);
    return result;
}

// Keep incomplete UTF-8 and possible stop-sequence prefixes for the next token.
inline size_t complete_utf8_prefix(const std::string & text, size_t limit) {
    size_t i = 0;
    while (i < limit) {
        const auto c = static_cast<unsigned char>(text[i]);
        const size_t count = c < 0x80 ? 1 : (c & 0xe0) == 0xc0 ? 2 : (c & 0xf0) == 0xe0 ? 3 : (c & 0xf8) == 0xf0 ? 4 : 1;
        if (i + count > limit) break;
        i += count;
    }
    return i;
}

inline size_t safe_stream_prefix(const std::string & text, const std::vector<std::string> & stops) {
    size_t limit = text.size();
    for (const auto & stop : stops) {
        for (size_t n = 1; n < stop.size() && n <= text.size(); ++n) {
            if (text.compare(text.size() - n, n, stop, 0, n) == 0) limit = std::min(limit, text.size() - n);
        }
    }
    return complete_utf8_prefix(text, limit);
}
