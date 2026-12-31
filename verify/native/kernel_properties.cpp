// Property tests of the native kernels (liquidglass/src/main/cpp/glass.cpp) on random images: sizes from 1x1,
// padded rows, any content. Runs on the host; verify/run.sh builds it with the sanitizers and for ARM as well.
#include "glass.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <random>
#include <string>
#include <vector>

#if defined(__SANITIZE_ADDRESS__)
#include <sanitizer/asan_interface.h>
#elif defined(__has_feature)
#if __has_feature(address_sanitizer)
#include <sanitizer/asan_interface.h>
#endif
#endif
#ifndef ASAN_POISON_MEMORY_REGION
#define ASAN_POISON_MEMORY_REGION(at, size) ((void)(at), (void)(size))
#define ASAN_UNPOISON_MEMORY_REGION(at, size) ((void)(at), (void)(size))
#endif

using glass::Image;

namespace {

std::mt19937 rng;
int failures = 0;

int pick(int lo, int hi) { return std::uniform_int_distribution<int>(lo, hi)(rng); }
float pickf(float lo, float hi) { return std::uniform_real_distribution<float>(lo, hi)(rng); }

// An image for as long as the call it is made for: until then the sanitizer reports whoever even reads around it
class Fenced {
public:
    Fenced(const Image& image, std::vector<uint8_t>& bytes) : image_(image), bytes_(bytes) {
        uint8_t* const end = bytes.data() + bytes.size();
        ASAN_POISON_MEMORY_REGION(bytes.data(), image.px - bytes.data());
        for (int y = 0; y < image.h; ++y) {
            uint8_t* const from = image.row(y) + image.w * 4;
            ASAN_POISON_MEMORY_REGION(from, (y + 1 < image.h ? image.row(y + 1) : end) - from);
        }
    }
    ~Fenced() { ASAN_UNPOISON_MEMORY_REGION(bytes_.data(), bytes_.size()); }
    Fenced(const Fenced&) = delete;
    operator const Image&() const { return image_; }
private:
    const Image image_;
    std::vector<uint8_t>& bytes_;
};

// An image inside a larger buffer of known bytes, which nothing may write to
struct Picture {
    static constexpr int kGuard = 64;
    static constexpr uint8_t kMark = 0xA5;
    int w, h, stride;
    std::vector<uint8_t> bytes;
    Picture(int w, int h) : w(w), h(h), stride(w * 4 + 4 * pick(0, 5)), bytes(2 * kGuard + stride * h, kMark) {}
    Fenced image() { return {{bytes.data() + kGuard, w, h, stride}, bytes}; }
    uint8_t* at(int x, int y) { return bytes.data() + kGuard + y * stride + 4 * x; }
    const uint8_t* at(int x, int y) const { return bytes.data() + kGuard + y * stride + 4 * x; }
    bool intact() const {
        for (size_t i = 0; i < bytes.size(); ++i) {
            const long p = static_cast<long>(i) - kGuard;
            const bool inside = p >= 0 && p < static_cast<long>(stride) * h && p % stride < w * 4;
            if (!inside && bytes[i] != kMark) return false;
        }
        return true;
    }
    bool same(const Picture& o) const {
        for (int y = 0; y < h; ++y) if (!std::equal(at(0, y), at(0, y) + 4 * w, o.at(0, y))) return false;
        return true;
    }
    void each(const std::function<void(int, int, uint8_t*)>& f) {
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) f(x, y, at(x, y));
    }
};

int size() { return pick(0, 3) ? pick(1, 90) : pick(1, 4); }

// Noise, blocks or a gradient, premultiplied
Picture random_picture(int w, int h, bool opaque = false) {
    Picture p(w, h);
    const int kind = pick(0, 2), cell = pick(1, 20);
    const unsigned seed = rng();
    p.each([&](int x, int y, uint8_t* px) {
        std::minstd_rand local(kind == 0 ? seed + y * 7919 + x : seed + (y / cell) * 7919 + x / cell);
        local.discard(3);
        const int a = opaque ? 255 : local() % 4 ? static_cast<int>(local() % 256) : 255;
        for (int c = 0; c < 3; ++c) {
            const int v = kind == 2 ? (x * (c + 1) + y * 2) % 256 : static_cast<int>(local() % 256);
            px[c] = static_cast<uint8_t>(v * a / 255);
        }
        px[3] = static_cast<uint8_t>(a);
    });
    return p;
}

float random_sigma() { return pick(0, 5) ? std::exp(pickf(std::log(0.26f), std::log(20.f))) : pickf(0.f, 60.f); }

#define CHECK(cond, ...)                         \
    do {                                         \
        if (!(cond)) {                           \
            ++failures;                          \
            std::printf("  FAILED %s: ", #cond); \
            std::printf(__VA_ARGS__);            \
            std::printf("\n");                   \
            return;                              \
        }                                        \
    } while (0)

void property(const char* name, int cases, const std::function<void()>& body) {
    rng.seed(20261231);
    const int before = failures;
    for (int i = 0; i < cases && failures == before; ++i) body();
    std::printf("%s  %s\n", failures == before ? "ok    " : "FAILED", name);
    std::fflush(stdout);
}

Picture blurred(Picture& src, float sigma, bool linear) {
    Picture out(src.w, src.h);
    glass::blur(src.image(), out.image(), sigma, linear);
    return out;
}

// Reference: a float gaussian with clamped edges
std::vector<float> gaussian(const Picture& p, float sigma, bool linear) {
    const int r = static_cast<int>(std::ceil(sigma * 4)), w = p.w, h = p.h;
    std::vector<float> k(r + 1), t(w * h * 4), u(w * h * 4);
    float sum = 0;
    for (int i = 0; i <= r; ++i) sum += (i ? 2 : 1) * (k[i] = std::exp(-0.5f * i * i / (sigma * sigma)));
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) for (int c = 0; c < 4; ++c) {
        float v = 0;
        for (int i = -r; i <= r; ++i) {
            const float b = p.at(std::clamp(x + i, 0, w - 1), y)[c] / 255.f;
            v += k[std::abs(i)] * (!linear || c == 3 ? b : b <= 0.04045f ? b / 12.92f : std::pow((b + 0.055f) / 1.055f, 2.4f));
        }
        t[(y * w + x) * 4 + c] = v / sum;
    }
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) for (int c = 0; c < 4; ++c) {
        float v = 0;
        for (int i = -r; i <= r; ++i) v += k[std::abs(i)] * t[(std::clamp(y + i, 0, h - 1) * w + x) * 4 + c];
        v /= sum;
        u[(y * w + x) * 4 + c] = 255.f * (!linear || c == 3 ? v : v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1 / 2.4f) - 0.055f);
    }
    return u;
}

}  // namespace

int main(int argc, char** argv) {
    const int n = argc > 1 ? std::atoi(argv[1]) : 400;

    // --- blur
    property("blur keeps a uniform picture exactly, gamma and linear (was: white became 183)", n, [] {
        Picture p(size(), size());
        const int a = pick(0, 255);
        const uint8_t px[4] = {uint8_t(pick(0, a)), uint8_t(pick(0, a)), uint8_t(pick(0, a)), uint8_t(a)};
        p.each([&](int, int, uint8_t* q) { std::copy(px, px + 4, q); });
        const float sigma = random_sigma();
        for (bool linear : {false, true}) {
            const Picture out = blurred(p, sigma, linear);
            CHECK(out.same(p), "%dx%d sigma %g linear %d: %d %d %d %d -> %d %d %d %d", p.w, p.h, sigma, linear,
                  px[0], px[1], px[2], px[3], out.at(0, 0)[0], out.at(0, 0)[1], out.at(0, 0)[2], out.at(0, 0)[3]);
        }
    });
    property("blur keeps colours premultiplied (channel <= alpha)", n, [] {
        Picture p = random_picture(size(), size());
        const float sigma = random_sigma();
        const bool linear = pick(0, 1);
        Picture out = blurred(p, sigma, linear);
        bool ok = true;
        out.each([&](int, int, uint8_t* q) { ok &= std::max({q[0], q[1], q[2]}) <= q[3]; });
        CHECK(ok, "%dx%d sigma %g linear %d", p.w, p.h, sigma, linear);
    });
    property("blur stays within the darkest and the brightest pixel", n, [] {
        Picture p = random_picture(size(), size(), true);
        const float sigma = random_sigma();
        const bool linear = pick(0, 1);
        int lo[4] = {255, 255, 255, 255}, hi[4] = {0, 0, 0, 0};
        p.each([&](int, int, uint8_t* q) { for (int c = 0; c < 4; ++c) lo[c] = std::min(lo[c], int(q[c])), hi[c] = std::max(hi[c], int(q[c])); });
        Picture out = blurred(p, sigma, linear);
        bool ok = true;
        out.each([&](int, int, uint8_t* q) { for (int c = 0; c < 4; ++c) ok &= q[c] >= lo[c] && q[c] <= hi[c]; });
        CHECK(ok, "%dx%d sigma %g linear %d", p.w, p.h, sigma, linear);
    });
    property("a brighter picture never blurs darker", n, [] {
        Picture a = random_picture(size(), size(), true), b = a;
        b.each([&](int, int, uint8_t* q) { for (int c = 0; c < 3; ++c) q[c] = uint8_t(std::min(255, q[c] + pick(0, 40))); });
        const float sigma = random_sigma();
        const bool linear = pick(0, 1);
        const Picture oa = blurred(a, sigma, linear);
        Picture ob = blurred(b, sigma, linear);
        bool ok = true;
        ob.each([&](int x, int y, uint8_t* q) { for (int c = 0; c < 3; ++c) ok &= q[c] >= oa.at(x, y)[c]; });
        CHECK(ok, "%dx%d sigma %g linear %d", a.w, a.h, sigma, linear);
    });
    property("in place gives the same picture (rows are read before they are overwritten)", n, [] {
        Picture p = random_picture(size(), size());
        const float sigma = random_sigma();
        const bool linear = pick(0, 1);
        const Picture out = blurred(p, sigma, linear);
        glass::blur(p.image(), p.image(), sigma, linear);
        CHECK(p.same(out), "%dx%d sigma %g linear %d", p.w, p.h, sigma, linear);
    });
    property("blur is close to a float gaussian, gamma and linear", std::max(n / 8, 8), [] {
        // Away from the border: a wide blur repeats the average of the outermost pixels there, not the last one
        const float sigma = std::exp(pickf(std::log(0.4f), std::log(12.f)));
        const int border = int(std::ceil(sigma * 3));
        const bool linear = pick(0, 1);
        Picture p = random_picture(2 * border + pick(8, 40), 2 * border + pick(8, 40), true);
        const std::vector<float> want = gaussian(p, sigma, linear);
        const Picture out = blurred(p, sigma, linear);
        double sum = 0, worst = 0;
        int count = 0;
        for (int y = border; y < p.h - border; ++y) for (int x = border; x < p.w - border; ++x) for (int c = 0; c < 4; ++c) {
            const double d = std::fabs(out.at(x, y)[c] - want[(y * p.w + x) * 4 + c]);
            sum += d * d;
            worst = std::max(worst, d);
            ++count;
        }
        const double rms = std::sqrt(sum / count);
        CHECK(worst <= (sigma < 3 ? 2 : 7) && rms <= (sigma < 3 ? 0.6 : 2.5), "%dx%d sigma %g linear %d: rms %g, worst %g levels", p.w, p.h, sigma, linear, rms, worst);
    });
    property("blurred to a smaller image and enlarged is the blur at full size", n, [] {
        const float sigma = pickf(3.f, 40.f);
        int shift = 0;
        while (shift < 4 && sigma >= 3.f * (1 << shift)) ++shift;
        const int f = 1 << shift;
        Picture src = random_picture(size(), size()), small((src.w + f - 1) / f, (src.h + f - 1) / f);
        CHECK(glass::blurs_into(src.image(), small.image()), "%dx%d / %d", src.w, src.h, f);
        const bool one = small.w == src.w && small.h == src.h;  // 1x1: not known to be smaller
        glass::blur(src.image(), small.image(), sigma, false);
        Picture full = blurred(src, sigma, false);
        for (int y = 0; y < src.h && !one; ++y) for (int x = 0; x < src.w; ++x) for (int c = 0; c < 4; ++c) {
            const float u = (x + 0.5f) / f - 0.5f, v = (y + 0.5f) / f - 0.5f;
            const int i = static_cast<int>(std::floor(u)), j = static_cast<int>(std::floor(v));
            auto s = [&](int a, int b) { return float(small.at(std::clamp(a, 0, small.w - 1), std::clamp(b, 0, small.h - 1))[c]); };
            const float p = u - i, q = v - j;
            const float want = (s(i, j) * (1 - p) + s(i + 1, j) * p) * (1 - q) + (s(i, j + 1) * (1 - p) + s(i + 1, j + 1) * p) * q;
            CHECK(std::fabs(want - full.at(x, y)[c]) <= 1.6f, "sigma %.2f %dx%d (%d, %d) %.1f %d", sigma, src.w, src.h, x, y, want, full.at(x, y)[c]);
        }
        CHECK(small.intact() && full.intact(), "wrote outside");
    });

    property("blur mirrors with the picture (sigma < 3, where no grid is laid over it)", n, [] {
        Picture p = random_picture(size(), size()), m(p.w, p.h);
        m.each([&](int x, int y, uint8_t* q) { std::copy_n(p.at(p.w - 1 - x, p.h - 1 - y), 4, q); });
        const float sigma = pickf(0.3f, 2.9f);
        const Picture a = blurred(p, sigma, false);
        Picture b = blurred(m, sigma, false);
        int worst = 0;
        b.each([&](int x, int y, uint8_t* q) { for (int c = 0; c < 4; ++c) worst = std::max(worst, std::abs(q[c] - a.at(p.w - 1 - x, p.h - 1 - y)[c])); });
        CHECK(worst == 0, "%dx%d sigma %g: %d levels", p.w, p.h, sigma, worst);
    });
    property("nothing outside the image is written", n, [] {
        Picture p = random_picture(size(), size()), m(p.w, p.h), out(p.w, p.h);
        const float off[3] = {pickf(-9, 9), pickf(-9, 9), pickf(-9, 9)};
        const bool linear = pick(0, 1);
        glass::blur(p.image(), out.image(), random_sigma(), linear);
        CHECK(out.intact() && p.intact(), "blur %dx%d", p.w, p.h);
        glass::displacement_map(m.image(), pick(0, 2));
        CHECK(m.intact(), "map %dx%d", p.w, p.h);
        glass::aberrate(p.image(), m.image(), out.image(), pickf(-400, 400), off);
        CHECK(out.intact() && p.intact() && m.intact(), "aberrate %dx%d", p.w, p.h);
        glass::disperse(p.image(), out.image(), pickf(-10, 1200), pickf(0, 4), pickf(-60, 60), pickf(-80, 80));
        CHECK(out.intact() && p.intact(), "disperse %dx%d", p.w, p.h);
    });
    property("a blur too small to see, or not a number, copies", n, [] {
        Picture p = random_picture(size(), size());
        const float nan = std::strtof("nan", nullptr), inf = std::strtof("inf", nullptr);
        for (float sigma : {0.f, -3.f, 0.25f, nan, inf, -inf}) CHECK(blurred(p, sigma, false).same(p), "%dx%d sigma %g", p.w, p.h, sigma);
    });

    // --- displacement map
    property("the displacement map mirrors about both axes and is still at the centre and the border", n, [] {
        Picture m(size(), size());
        const int mode = pick(0, 2);
        glass::displacement_map(m.image(), mode);
        bool ok = true;
        m.each([&](int x, int y, uint8_t* q) {
            const uint8_t* l = m.at(m.w - 1 - x, y);
            const uint8_t* t = m.at(x, m.h - 1 - y);
            ok &= q[0] + l[0] == 256 && q[1] == l[1] && q[0] == t[0] && q[1] + t[1] == 256 && q[2] == 128 && q[3] == 255;
            if (x == 0 || y == 0 || x == m.w - 1 || y == m.h - 1) ok &= q[0] == 128 && q[1] == 128;
        });
        CHECK(ok, "%dx%d mode %d", m.w, m.h, mode);
    });

    // --- aberration
    property("an undisplaced picture is copied whatever the offsets (was: a quarter pixel off)", n, [] {
        Picture p = random_picture(size(), size()), m(p.w, p.h), out(p.w, p.h);
        m.each([](int, int, uint8_t* q) { q[0] = q[1] = q[2] = 128; q[3] = 255; });
        const float off[3] = {pickf(-9, 9), pickf(-9, 9), pickf(-9, 9)};
        glass::aberrate(p.image(), m.image(), out.image(), pickf(-300, 300), off);
        CHECK(out.same(p), "%dx%d", p.w, p.h);
    });
    property("each offset moves its own channel, along the displacement (was: red moved blue)", n, [] {
        // A ramp along x tells how far a pixel came from
        const int w = 200, h = 5;
        Picture p(w, h), m(w, h), out(w, h);
        p.each([](int x, int, uint8_t* q) { q[0] = q[1] = q[2] = uint8_t(x); q[3] = 255; });
        const int d = pick(0, 1) ? pick(10, 60) : -pick(10, 60);
        m.each([&](int, int, uint8_t* q) { q[0] = uint8_t(128 + d); q[1] = 128; q[2] = 128; q[3] = 255; });
        const float scale = pickf(20, 120);
        const float off[3] = {pickf(-6, 6), pickf(-6, 6), pickf(-6, 6)};
        glass::aberrate(p.image(), m.image(), out.image(), scale, off);
        for (int c = 0; c < 3; ++c) {
            const float want = 100 + d * scale / 255 + (d > 0 ? off[c] : -off[c]);
            CHECK(std::fabs(out.at(100, 2)[c] - want) <= 1.1f, "channel %d at %d, wanted %g", c, out.at(100, 2)[c], want);
        }
    });
    property("aberration and dispersion only show pixels of the source, premultiplied", n, [] {
        Picture p = random_picture(size(), size()), m(p.w, p.h), out(p.w, p.h);
        glass::displacement_map(m.image(), pick(0, 2));
        int lo = 255, hi = 0;
        p.each([&](int, int, uint8_t* q) { lo = std::min(lo, int(q[3])), hi = std::max(hi, int(q[3])); });
        const float off[3] = {pickf(-9, 9), pickf(-9, 9), pickf(-9, 9)};
        if (pick(0, 1)) glass::aberrate(p.image(), m.image(), out.image(), pickf(-1e4f, 1e4f), off);
        else glass::disperse(p.image(), out.image(), pickf(0, 800), pickf(0.5f, 3), pickf(-60, 60), pickf(-1e4f, 1e4f));
        bool ok = true;
        out.each([&](int, int, uint8_t* q) {
            ok &= std::max({q[0], q[1], q[2]}) <= q[3] && q[3] >= lo && q[3] <= hi;
        });
        CHECK(ok, "%dx%d", p.w, p.h);
    });

    // --- dispersion
    property("dispersion leaves the inside alone and bends the same at every scale", n, [] {
        Picture p = random_picture(pick(40, 90), pick(40, 90), true), out(p.w, p.h);
        const float thickness = pickf(10, 120);
        glass::disperse(p.image(), out.image(), thickness, 1.5f, 7, 10);
        const int band = int(std::ceil(thickness / 1000 * std::hypot(p.w, p.h)));
        bool ok = true;
        out.each([&](int x, int y, uint8_t* q) {
            if (std::min({x, y, p.w - 1 - x, p.h - 1 - y}) >= band) ok &= std::equal(q, q + 4, p.at(x, y));
        });
        CHECK(ok, "%dx%d thickness %g", p.w, p.h, thickness);
    });
    property("parameters that are not numbers change nothing outside and crash nothing", n / 4, [] {
        Picture p = random_picture(size(), size()), m(p.w, p.h), out(p.w, p.h);
        const float nan = std::strtof("nan", nullptr), inf = std::strtof("inf", nullptr);
        const float bad[4] = {nan, inf, -inf, 1e30f};
        const float off[3] = {bad[pick(0, 3)], bad[pick(0, 3)], 0};
        glass::displacement_map(m.image(), pick(-3, 9));
        glass::blur(p.image(), out.image(), bad[pick(0, 3)], pick(0, 1));
        glass::aberrate(p.image(), m.image(), out.image(), bad[pick(0, 3)], off);
        glass::disperse(p.image(), out.image(), bad[pick(0, 3)], bad[pick(0, 3)], bad[pick(0, 3)], bad[pick(0, 3)]);
        CHECK(out.intact(), "%dx%d", p.w, p.h);
    });

    std::printf(failures ? "%d properties failed\n" : "all kernel properties hold\n", failures);
    return failures ? 1 : 0;
}
