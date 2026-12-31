// Statements about the real kernels (glass.cpp is included below), decided by trying every input there is.
#include "../../liquidglass/src/main/cpp/glass.cpp"

#include <atomic>
#include <cstdio>
#include <functional>
#include <thread>
#include <vector>

using namespace glass;

static bool failed = false;

// check(i) for every i below n, on all cores
static void all(const char* what, uint64_t n, const std::function<bool(uint64_t, uint64_t)>& block) {
    const unsigned cores = max(1u, std::thread::hardware_concurrency());
    const uint64_t step = n / (cores * 8) + 1;
    std::atomic<uint64_t> next{0}, bad{~0ull};
    std::vector<std::thread> threads;
    for (unsigned c = 0; c < cores; ++c) {
        threads.emplace_back([&] {
            for (uint64_t at; (at = next.fetch_add(step)) < n && bad == ~0ull;) {
                if (!block(at, std::min(at + step, n))) bad = at;
            }
        });
    }
    for (auto& t : threads) t.join();
    printf("%s  %s (%llu cases)\n", bad == ~0ull ? "proved " : "REFUTED", what, static_cast<unsigned long long>(n));
    failed |= bad != ~0ull;
}

static float as_float(uint32_t bits) { float f; std::memcpy(&f, &bits, 4); return f; }
static uint32_t as_bits(float f) { uint32_t b; std::memcpy(&b, &f, 4); return b; }

int main() {
    // blur() hands make_kernel nothing outside this: kMinSigma^2 .. kMaxSigma^2
    const uint32_t lo = as_bits(kMinSigma * kMinSigma), hi = as_bits(kMaxSigma * kMaxSigma);
    all("weights of every kernel sum to exactly 65536, fall outwards and fit 16 bits", hi - lo + 1, [&](uint64_t a, uint64_t b) {
        for (uint64_t i = a; i < b; ++i) {
            const Kernel k = make_kernel(as_float(lo + static_cast<uint32_t>(i)));
            if (k.radius < 1 || k.radius > kMaxRadius) return false;
            int sum = k.w[0];
            for (int t = 1; t <= k.radius; ++t) {
                if (k.w[t] > k.w[t - 1]) return false;
                sum += 2 * k.w[t];
            }
            if (sum != 65536) return false;
        }
        return true;
    });

    // Every weight the enlargement uses: (2j + 1) * 32768 / F for F = 2, 4, 8, 16
    std::vector<int> weights;
    for (int f = 2; f <= 16; f *= 2) for (int j = 0; j < f / 2; ++j) weights.push_back((2 * j + 1) * (32768 / f));
    constexpr uint64_t kTop = 32640 + 1;
    all("interpolation lies between its two samples, for every pair and weight", weights.size() * kTop, [&](uint64_t from, uint64_t to) {
        for (uint64_t i = from; i < to; ++i) {
            const int w = weights[i / kTop];
            const uint16_t a = static_cast<uint16_t>(i % kTop);
            unsigned bad = 0;
            for (int b = 0; b < static_cast<int>(kTop); ++b) {
                const uint16_t r = lerp(a, static_cast<uint16_t>(b), w), l = min<uint16_t>(a, b), h = max<uint16_t>(a, b);
                bad |= (r < l) | (r > h);
            }
            if (bad) return false;
        }
        return true;
    });

    const LightTables& light = light_tables();
    all("a byte survives the way to linear light and back", 256, [&](uint64_t a, uint64_t b) {
        for (uint64_t i = a; i < b; ++i) if (to_byte(light.encode[light.decode[i] >> 3]) != i) return false;
        return true;
    });
    all("linear light: both tables only rise and stay within 0..32640", 4080, [&](uint64_t a, uint64_t b) {
        for (uint64_t i = a; i < b; ++i) {
            if (light.encode[i] > light.encode[i + 1] || light.encode[i + 1] > 32640) return false;
            if (i < 255 && (light.decode[i] > light.decode[i + 1] || light.decode[i + 1] > 32640)) return false;
        }
        return true;
    });

    // sample_span clamps to [0, size - 1] before this conversion, which only rises: the largest is the last pixel
    all("no displaced sample lies past the last pixel, for every size to 2^20", 1 << 20, [&](uint64_t a, uint64_t b) {
        for (uint64_t last = a; last < b; ++last) {
            const float most = static_cast<float>(last);
            if (static_cast<int>(most * 128.f + 0.5f) >> 7 != static_cast<int>(last)) return false;
        }
        return true;
    });

    all("bilinear sampling stays within 16 bits and between its four pixels, for every corner case", 256ull * 256 * 128, [&](uint64_t from, uint64_t to) {
        for (uint64_t i = from; i < to; ++i) {
            const int a = static_cast<int>(i & 255), b = static_cast<int>(i >> 8 & 255), f = static_cast<int>(i >> 16);
            const int product = (b - a) * f, r = a * 128 + product;  // what mix() keeps in 16 bits
            if (product < -32768 || product > 32767 || r < 0 || r > 32640 || r < min(a, b) * 128 || r > max(a, b) * 128) return false;
        }
        return true;
    });

    all("every result size blur() accepts gets a shift of that size, to 512 x 512", 512ull * 512 * 5, [&](uint64_t from, uint64_t to) {
        for (uint64_t i = from; i < to; ++i) {
            const int n = static_cast<int>(i % 5), w = static_cast<int>(i / 5 % 512) + 1, h = static_cast<int>(i / 2560) + 1;
            const int up = (1 << n) - 1;
            const Image src{nullptr, w, h, w * 4}, dst{nullptr, (w + up) >> n, (h + up) >> n, 0};
            if (!blurs_into(src, dst) || !halved(src, dst, n) || dst.w < 1 || dst.h < 1) return false;
        }
        return true;
    });
    return failed;
}
