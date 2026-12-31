// The part of the NDK's bitmap API that native-lib.cpp uses, for running it on the host under Robolectric,
// whose bitmaps have no NDK side: lockPixels copies the pixels out, unlockPixels copies them back.
#pragma once
#include <jni.h>
#include <stdint.h>

enum { ANDROID_BITMAP_RESULT_SUCCESS = 0, ANDROID_BITMAP_RESULT_BAD_PARAMETER = -1 };
enum { ANDROID_BITMAP_FORMAT_NONE = 0, ANDROID_BITMAP_FORMAT_RGBA_8888 = 1 };

struct AndroidBitmapInfo {
    uint32_t width, height, stride;
    int32_t format;
    uint32_t flags;
};

int AndroidBitmap_getInfo(JNIEnv* env, jobject bitmap, AndroidBitmapInfo* info);
int AndroidBitmap_lockPixels(JNIEnv* env, jobject bitmap, void** px);
int AndroidBitmap_unlockPixels(JNIEnv* env, jobject bitmap);
