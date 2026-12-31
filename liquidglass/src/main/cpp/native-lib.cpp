// JNI side of NativeGauss: checks and locks the bitmaps, the work is in glass.cpp
#include <android/bitmap.h>
#include <jni.h>

#include "glass.h"

namespace {

void fail(JNIEnv* env, const char* type, const char* message) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass(type), message);
}

bool isMutable(JNIEnv* env, jobject bitmap) {
    return env->CallBooleanMethod(bitmap, env->GetMethodID(env->GetObjectClass(bitmap), "isMutable", "()Z"));
}

enum Use { kRead, kWrite };

// Pixels of an ARGB_8888 bitmap, locked for the lifetime of the object
class Locked {
public:
    Locked(JNIEnv* env, jobject bitmap, Use use) : env_(env), bitmap_(bitmap) {
        if (env->ExceptionCheck()) return;  // an earlier bitmap failed
        AndroidBitmapInfo info;
        void* px = nullptr;
        if (!bitmap || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
            fail(env, "java/lang/IllegalArgumentException", "Not a readable bitmap");
        } else if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            fail(env, "java/lang/IllegalArgumentException", "Bitmap must be ARGB_8888");
        } else if (use == kWrite && !isMutable(env, bitmap)) {
            fail(env, "java/lang/IllegalStateException", "The result must be a mutable bitmap");
        } else if (AndroidBitmap_lockPixels(env, bitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS || !px) {
            fail(env, "java/lang/IllegalStateException", "Bitmap pixels cannot be locked");
        } else {
            image = {static_cast<uint8_t*>(px), static_cast<int>(info.width), static_cast<int>(info.height),
                     static_cast<int>(info.stride)};
        }
    }
    ~Locked() {
        if (!image.px) return;
        // Unlocking looks into the bitmap, which JNI doesn't allow while an exception is on its way
        jthrowable pending = env_->ExceptionOccurred();
        if (pending) env_->ExceptionClear();
        AndroidBitmap_unlockPixels(env_, bitmap_);
        if (pending) env_->Throw(pending);
    }
    Locked(const Locked&) = delete;
    Locked& operator=(const Locked&) = delete;

    bool ok() const { return image.px != nullptr; }
    bool sameSize(const Locked& o) const {
        if (image.w == o.image.w && image.h == o.image.h) return true;
        fail(env_, "java/lang/IllegalArgumentException", "Bitmaps must have one size");
        return false;
    }
    bool apart(const Locked& o) const {
        if (image.px != o.image.px) return true;
        fail(env_, "java/lang/IllegalArgumentException", "The result must be another bitmap");
        return false;
    }

    glass::Image image{};

private:
    JNIEnv* env_;
    jobject bitmap_;
};

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_danielzn_liquidglass_blur_NativeGauss_blur(JNIEnv* env, jobject, jobject source, jobject result, jfloat sigma, jboolean linear) {
    Locked s(env, source, kRead), r(env, result, kWrite);
    if (!s.ok() || !r.ok()) return;
    if (!glass::blurs_into(s.image, r.image)) {
        fail(env, "java/lang/IllegalArgumentException", "The result must have the source's size, or that halved up to 4 times");
    } else if (!glass::blur(s.image, r.image, sigma, linear)) {
        fail(env, "java/lang/OutOfMemoryError", "Blur rows");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_danielzn_liquidglass_blur_NativeGauss_displacementMap(JNIEnv* env, jobject, jobject map, jint mode) {
    Locked m(env, map, kWrite);
    if (m.ok()) glass::displacement_map(m.image, mode);
}

extern "C" JNIEXPORT void JNICALL
Java_com_danielzn_liquidglass_blur_NativeGauss_aberrate(JNIEnv* env, jobject, jobject source, jobject map, jobject result,
                                                       jfloat scale, jfloat red, jfloat green, jfloat blue) {
    Locked s(env, source, kRead), m(env, map, kRead), r(env, result, kWrite);
    if (!s.ok() || !m.ok() || !r.ok() || !s.sameSize(m) || !s.sameSize(r) || !r.apart(s) || !r.apart(m)) return;
    const float offset[3] = {red, green, blue};
    glass::aberrate(s.image, m.image, r.image, scale, offset);
}

extern "C" JNIEXPORT void JNICALL
Java_com_danielzn_liquidglass_blur_NativeGauss_disperse(JNIEnv* env, jobject, jobject source, jobject result,
                                                       jfloat thickness, jfloat factor, jfloat gain, jfloat reach) {
    Locked s(env, source, kRead), r(env, result, kWrite);
    if (s.ok() && r.ok() && s.sameSize(r) && r.apart(s)) {
        glass::disperse(s.image, r.image, thickness, factor, gain, reach);
    }
}
