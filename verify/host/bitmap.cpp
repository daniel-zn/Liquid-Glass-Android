#include "android/bitmap.h"

#include <cstdlib>
#include <map>
#include <utility>

namespace {

struct Pixels {
    void* px;
    jobject buffer;  // global
    jobject bitmap;  // global
};
thread_local std::map<int, Pixels> locked;  // by identityHashCode

int id(JNIEnv* env, jobject o) {
    jclass c = env->FindClass("java/lang/System");
    return env->CallStaticIntMethod(c, env->GetStaticMethodID(c, "identityHashCode", "(Ljava/lang/Object;)I"), o);
}

jmethodID method(JNIEnv* env, jobject o, const char* name, const char* sig) {
    return env->GetMethodID(env->GetObjectClass(o), name, sig);
}

// Skia's native order is RGBA on Android and BGRA on some hosts: ask it where red goes.
bool bgra(JNIEnv* env, jobject bitmap, jobject config) {
    static const bool swapped = [&] {
        jclass c = env->GetObjectClass(bitmap);
        jobject dot = env->CallStaticObjectMethod(
            c, env->GetStaticMethodID(c, "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"), 1, 1, config);
        env->CallVoidMethod(dot, env->GetMethodID(c, "setPixel", "(III)V"), 0, 0, static_cast<jint>(0xFFFF0000));
        uint8_t px[4] = {};
        env->CallVoidMethod(dot, env->GetMethodID(c, "copyPixelsToBuffer", "(Ljava/nio/Buffer;)V"), env->NewDirectByteBuffer(px, 4));
        return px[0] == 0;
    }();
    return swapped;
}

jobject configOf(JNIEnv* env, jobject bitmap) {
    return env->CallObjectMethod(bitmap, method(env, bitmap, "getConfig", "()Landroid/graphics/Bitmap$Config;"));
}

void swapRedAndBlue(void* px, size_t size) {
    auto* p = static_cast<uint8_t*>(px);
    for (size_t i = 0; i + 3 < size; i += 4) std::swap(p[i], p[i + 2]);
}

}  // namespace

int AndroidBitmap_getInfo(JNIEnv* env, jobject bitmap, AndroidBitmapInfo* info) {
    if (!bitmap) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
    info->width = env->CallIntMethod(bitmap, method(env, bitmap, "getWidth", "()I"));
    info->height = env->CallIntMethod(bitmap, method(env, bitmap, "getHeight", "()I"));
    info->stride = env->CallIntMethod(bitmap, method(env, bitmap, "getRowBytes", "()I"));
    jobject config = configOf(env, bitmap);
    int ordinal = env->CallIntMethod(config, method(env, config, "ordinal", "()I"));
    info->format = ordinal == 3 ? ANDROID_BITMAP_FORMAT_RGBA_8888 : ANDROID_BITMAP_FORMAT_NONE;  // ARGB_8888
    info->flags = 0;
    return ANDROID_BITMAP_RESULT_SUCCESS;
}

int AndroidBitmap_lockPixels(JNIEnv* env, jobject bitmap, void** px) {
    AndroidBitmapInfo info;
    AndroidBitmap_getInfo(env, bitmap, &info);
    int key = id(env, bitmap);
    auto it = locked.find(key);
    if (it != locked.end()) {  // the same bitmap twice: the same pixels, unlocked by whoever comes first
        *px = it->second.px;
        return ANDROID_BITMAP_RESULT_SUCCESS;
    }
    size_t size = static_cast<size_t>(info.stride) * info.height;
    Pixels p{std::malloc(size), nullptr, env->NewGlobalRef(bitmap)};
    p.buffer = env->NewGlobalRef(env->NewDirectByteBuffer(p.px, static_cast<jlong>(size)));
    env->CallVoidMethod(bitmap, method(env, bitmap, "copyPixelsToBuffer", "(Ljava/nio/Buffer;)V"), p.buffer);
    if (bgra(env, bitmap, configOf(env, bitmap))) swapRedAndBlue(p.px, size);
    locked[key] = p;
    *px = p.px;
    return ANDROID_BITMAP_RESULT_SUCCESS;
}

int AndroidBitmap_unlockPixels(JNIEnv* env, jobject bitmap) {
    auto it = locked.find(id(env, bitmap));
    if (it == locked.end()) return ANDROID_BITMAP_RESULT_SUCCESS;
    Pixels p = it->second;
    locked.erase(it);
    env->CallObjectMethod(p.buffer, method(env, p.buffer, "rewind", "()Ljava/nio/Buffer;"));
    if (env->CallBooleanMethod(bitmap, method(env, bitmap, "isMutable", "()Z"))) {
        if (bgra(env, bitmap, configOf(env, bitmap))) {
            swapRedAndBlue(p.px, static_cast<size_t>(env->GetDirectBufferCapacity(p.buffer)));
        }
        env->CallVoidMethod(bitmap, method(env, bitmap, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V"), p.buffer);
    }
    env->DeleteGlobalRef(p.buffer);
    env->DeleteGlobalRef(p.bitmap);
    std::free(p.px);
    return ANDROID_BITMAP_RESULT_SUCCESS;
}
