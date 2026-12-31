#include "glass.h"

#include <pthread.h>

#include <cmath>
#include <cstdlib>
#include <cstring>

namespace glass {
namespace {

template <class T> inline T min(T a, T b) { return a < b ? a : b; }
template <class T> inline T max(T a, T b) { return a > b ? a : b; }
inline int clamp(int v, int lo, int hi) { return max(lo, min(v, hi)); }

// A caller's number as |v| <= limit, 0 for what is none. Looks at the bits: under -ffast-math no comparison
// sees a NaN, and every later clamp relies on there being none.
inline float sane(float v, float limit) {
    uint32_t bits;
    std::memcpy(&bits, &v, 4);
    if ((bits & 0x7f800000u) == 0x7f800000u) return 0.f;
    return min(max(v, -limit), limit);
}

// ---- Blur ----------------------------------------------------------------------------------------
//
// Samples are 8.7 fixed point (255 -> 32640) and the weights sum to 65536, so a pair of samples still fits
// 16 bits, a whole kernel fits 32, and a uniform picture comes out exactly as it went in. The image is
// averaged down by a power of two until the remaining sigma is in [1.5, 3), filtered with a short symmetric
// kernel, and interpolated back while it streams: only the rows under the kernel are in memory, and the
// source is always read ahead of where the result is written, so both may be one image.

constexpr int kMaxRadius = 10;
constexpr int kMaxShift = 4;  // 16x16 bytes still sum below 2^16

struct Kernel {
    int radius;
    uint16_t w[kMaxRadius + 1];  // w[0] + 2 * sum(w[1..radius]) == 65536
};

Kernel make_kernel(float variance) {
    Kernel k{};
    const float sigma = std::sqrt(variance);
    k.radius = clamp(static_cast<int>(std::ceil(sigma * 3.f)), 1, kMaxRadius);
    float g[kMaxRadius + 1], sum = 1.f;
    g[0] = 1.f;
    for (int i = 1; i <= k.radius; ++i) sum += 2.f * (g[i] = std::exp(-0.5f * i * i / variance));
    int side = 0;
    for (int i = 1; i <= k.radius; ++i) side += k.w[i] = static_cast<uint16_t>(g[i] / sum * 65536.f);
    k.w[0] = static_cast<uint16_t>(min(65536 - 2 * side, 65535));
    return k;
}

// out[i] = kernel over mid[i] and the pairs (lo[t][i], hi[t][i])
void convolve(const Kernel& k, const uint16_t* mid, const uint16_t* const* lo, const uint16_t* const* hi,
              uint16_t* __restrict out, int n) {
    // Short blocks keep every operand in L1
    constexpr int kBlock = 256;
    uint32_t acc[kBlock];
    for (int at = 0; at < n; at += kBlock) {
        const int m = min(kBlock, n - at);
        const uint16_t* c = mid + at;
        const uint16_t w0 = k.w[0];
        for (int i = 0; i < m; ++i) acc[i] = 32768u + static_cast<uint32_t>(c[i]) * w0;
        int t = 1;
        for (; t + 1 <= k.radius; t += 2) {
            const uint16_t *a = lo[t] + at, *b = hi[t] + at, *d = lo[t + 1] + at, *e = hi[t + 1] + at;
            const uint16_t w1 = k.w[t], w2 = k.w[t + 1];
            for (int i = 0; i < m; ++i) {
                acc[i] += static_cast<uint32_t>(static_cast<uint16_t>(a[i] + b[i])) * w1 +
                          static_cast<uint32_t>(static_cast<uint16_t>(d[i] + e[i])) * w2;
            }
        }
        if (t <= k.radius) {
            const uint16_t *a = lo[t] + at, *b = hi[t] + at;
            const uint16_t w1 = k.w[t];
            for (int i = 0; i < m; ++i) acc[i] += static_cast<uint32_t>(static_cast<uint16_t>(a[i] + b[i])) * w1;
        }
        uint16_t* __restrict o = out + at;
        for (int i = 0; i < m; ++i) o[i] = static_cast<uint16_t>(acc[i] >> 16);
    }
}

// a moved w / 65536 of the way to b, w < 32768
inline uint16_t lerp(uint16_t a, uint16_t b, int w) {
    return static_cast<uint16_t>(a + ((static_cast<int16_t>(b - a) * w) >> 16));
}

inline uint8_t to_byte(uint16_t v) { return static_cast<uint8_t>((v + 64) >> 7); }

struct LightTables {
    uint16_t decode[256];   // sRGB byte -> linear 8.7
    uint16_t encode[4081];  // linear 8.7 >> 3 -> sRGB 8.7
    void fill() {
        for (int i = 0; i < 256; ++i) {
            const float c = i / 255.f;
            const float l = c <= 0.04045f ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
            decode[i] = static_cast<uint16_t>(l * 32640.f + 0.5f);
        }
        for (int i = 0; i <= 4080; ++i) {
            const float l = min(1.f, i == 0 ? 0.f : (i * 8 + 3.5f) / 32640.f);
            const float c = l <= 0.0031308f ? l * 12.92f : 1.055f * std::pow(l, 1.f / 2.4f) - 0.055f;
            encode[i] = static_cast<uint16_t>(min(c, 1.f) * 32640.f + 0.5f);
        }
    }
};

// Made on first use. As a local static it would need the C++ runtime for its guard, which is ten times our own size.
const LightTables& light_tables() {
    static LightTables tables;
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, [] { tables.fill(); });
    return tables;
}

class RowBlur {
public:
    RowBlur(const Image& src, const Image& dst, int shift, const Kernel& kernel, const LightTables* light)
        : src_(src), dst_(dst), shift_(shift), kernel_(kernel), light_(light),
          w_((src.w + (1 << shift) - 1) >> shift), h_((src.h + (1 << shift) - 1) >> shift),
          rowLen_(w_ * 4), ringRows_(2 * kernel.radius + 1) {
        const size_t padded = rowLen_ + 8 * kernel.radius;
        const size_t fullRow = shift && !light ? (static_cast<size_t>(w_) << shift) * 4 : 0;
        mem_ = static_cast<uint16_t*>(std::malloc((ringRows_ * rowLen_ + padded + 2 * rowLen_ + fullRow + rowLen_ + 8) * 2));
        if (!mem_) return;
        ring_ = mem_;
        padded_ = ring_ + ringRows_ * rowLen_;
        rows_[0] = padded_ + padded;
        rows_[1] = rows_[0] + rowLen_;
        sums_ = rows_[1] + rowLen_;
        mixed_ = sums_ + fullRow;
    }
    ~RowBlur() { std::free(mem_); }
    RowBlur(const RowBlur&) = delete;
    RowBlur& operator=(const RowBlur&) = delete;
    bool ok() const { return mem_ != nullptr; }

    void run() {
        if (shift_ == 0 || dst_.w < src_.w || dst_.h < src_.h) {
            for (int y = 0; y < h_; ++y) {
                const uint16_t* __restrict r = filtered(y, rows_[0]);
                uint8_t* __restrict out = dst_.row(y);
                for (int i = 0; i < rowLen_; ++i) out[i] = to_byte(r[i]);
                if (light_) clamp_to_alpha(out);
            }
            return;
        }
        const int f = 1 << shift_;
        int y = 0;
        filtered(0, rows_[0]);
        for (; y < min(f / 2, src_.h); ++y) emit(y, rows_[0]);
        for (int k = 0; y < src_.h; ++k) {
            const uint16_t* a = rows_[k & 1];
            const uint16_t* b = k + 1 < h_ ? filtered(k + 1, rows_[(k + 1) & 1]) : a;
            for (int j = 0; j < f && y < src_.h; ++j, ++y) {
                const int w = ((2 * j + 1) << 15) >> shift_;
                if (w < 32768) mix(a, b, w); else mix(b, a, 65536 - w);
                emit(y, mixed_);
            }
        }
    }

private:
    // The source row (averaged down), filtered horizontally into the ring
    void load(int k) {
        uint16_t* __restrict row = padded_ + 4 * kernel_.radius;
        if (shift_ == 0) {
            const uint8_t* __restrict s = src_.row(k);
            if (light_) {
                for (int i = 0; i < rowLen_; i += 4) {
                    for (int c = 0; c < 3; ++c) row[i + c] = light_->decode[s[i + c]];
                    row[i + 3] = static_cast<uint16_t>(s[i + 3] << 7);
                }
            } else {
                for (int i = 0; i < rowLen_; ++i) row[i] = static_cast<uint16_t>(s[i] << 7);
            }
        } else if (light_) {
            average_light(k, row);
        } else {
            average(k, row);
        }
        for (int i = 0; i < kernel_.radius; ++i) {
            std::memcpy(padded_ + 4 * i, row, 8);
            std::memcpy(row + rowLen_ + 4 * i, row + rowLen_ - 4, 8);
        }
        const uint16_t *lo[kMaxRadius + 1], *hi[kMaxRadius + 1];
        for (int t = 1; t <= kernel_.radius; ++t) {
            lo[t] = row - 4 * t;
            hi[t] = row + 4 * t;
        }
        convolve(kernel_, row, lo, hi, ring_ + (k % ringRows_) * rowLen_, rowLen_);
    }

    void average(int k, uint16_t* __restrict row) {
        const int f = 1 << shift_, n = src_.w * 4, full = (w_ << shift_) * 4;
        uint16_t* __restrict sum = sums_;
        std::memset(sum, 0, full * 2);
        for (int j = 0; j < f; ++j) {
            const uint8_t* __restrict s =
                src_.row(min((k << shift_) + j, src_.h - 1));
            for (int i = 0; i < n; ++i) sum[i] = static_cast<uint16_t>(sum[i] + s[i]);
        }
        for (int i = n; i < full; i += 4) std::memcpy(sum + i, sum + n - 4, 8);
        // Halve the columns in place until one is left per output pixel
        for (int len = full, s = shift_; s > 0; --s, len /= 2) {
            // 16 rows of 16 columns reach exactly 65280
            for (int i = 0; i < len / 8; ++i) {
                for (int c = 0; c < 4; ++c) sum[4 * i + c] = static_cast<uint16_t>(sum[8 * i + c] + sum[8 * i + 4 + c]);
            }
        }
        if (shift_ == 4) {
            for (int i = 0; i < rowLen_; ++i) row[i] = static_cast<uint16_t>(sum[i] >> 1);
        } else {
            const int up = 7 - 2 * shift_;
            for (int i = 0; i < rowLen_; ++i) row[i] = static_cast<uint16_t>(sum[i] << up);
        }
    }

    void average_light(int k, uint16_t* __restrict row) {
        const int f = 1 << shift_;
        for (int x = 0; x < w_; ++x) {
            uint32_t sum[4] = {0, 0, 0, 0};
            for (int j = 0; j < f; ++j) {
                const uint8_t* s = src_.row(min((k << shift_) + j, src_.h - 1));
                for (int i = 0; i < f; ++i) {
                    const uint8_t* p = s + 4 * min((x << shift_) + i, src_.w - 1);
                    for (int c = 0; c < 3; ++c) sum[c] += light_->decode[p[c]];
                    sum[3] += static_cast<uint32_t>(p[3]) << 7;
                }
            }
            for (int c = 0; c < 4; ++c) row[4 * x + c] = static_cast<uint16_t>(sum[c] >> (2 * shift_));
        }
    }

    const uint16_t* filtered(int y, uint16_t* out) {
        while (loaded_ < h_ && loaded_ <= y + kernel_.radius) load(loaded_++);
        const uint16_t *lo[kMaxRadius + 1], *hi[kMaxRadius + 1];
        for (int t = 1; t <= kernel_.radius; ++t) {
            lo[t] = ring_ + (max(y - t, 0) % ringRows_) * rowLen_;
            hi[t] = ring_ + (min(y + t, h_ - 1) % ringRows_) * rowLen_;
        }
        convolve(kernel_, ring_ + (y % ringRows_) * rowLen_, lo, hi, out, rowLen_);
        if (light_) {
            for (int i = 0; i < rowLen_; i += 4) {
                for (int c = 0; c < 3; ++c) out[i + c] = light_->encode[out[i + c] >> 3];
            }
        }
        return out;
    }

    void mix(const uint16_t* a, const uint16_t* b, int w) {
        uint16_t* __restrict m = mixed_;
        for (int i = 0; i < rowLen_; ++i) m[i] = lerp(a[i], b[i], w);
    }

    // One full-size output row, interpolated between the pixel centres of a small one
    void emit(int y, const uint16_t* __restrict small) {
        uint8_t* row = dst_.row(y);
        const int f = 1 << shift_;
        int x = 0;
        uint8_t first[4];
        for (int c = 0; c < 4; ++c) first[c] = to_byte(small[c]);
        for (; x < min(f / 2, src_.w); ++x) std::memcpy(row + 4 * x, first, 4);
        // Whole cells: f output pixels between small pixels i and i + 1
        int cells = min((src_.w - x) >> shift_, w_ - 1);
        if (cells > 0) {
            if (shift_ == 1) spread<2>(small, row + 4 * x, cells);
            else if (shift_ == 2) spread<4>(small, row + 4 * x, cells);
            else if (shift_ == 3) spread<8>(small, row + 4 * x, cells);
            else spread<16>(small, row + 4 * x, cells);
        }
        cells = max(cells, 0);
        x += cells << shift_;
        for (int j = 0; x < src_.w; ++x, ++j) {
            const uint16_t* a = small + 4 * cells;
            const uint16_t* b = small + 4 * min(cells + 1, w_ - 1);
            const int w = ((2 * j + 1) << 15) >> shift_;
            for (int c = 0; c < 4; ++c) {
                row[4 * x + c] = to_byte(w < 32768 ? lerp(a[c], b[c], w) : lerp(b[c], a[c], 65536 - w));
            }
        }
        if (light_) clamp_to_alpha(row);
    }

    template <int F>
    static void spread(const uint16_t* __restrict small, uint8_t* __restrict out, int cells) {
        for (int i = 0; i < cells; ++i, small += 4, out += 4 * F) {
            for (int j = 0; j < F / 2; ++j) {
                const int w = (2 * j + 1) * (32768 / F);
                for (int c = 0; c < 4; ++c) {
                    out[4 * j + c] = to_byte(lerp(small[c], small[4 + c], w));
                    out[4 * (F - 1 - j) + c] = to_byte(lerp(small[4 + c], small[c], w));
                }
            }
        }
    }

    // Averaging colour in linear light but alpha as is can lift a colour above its alpha
    void clamp_to_alpha(uint8_t* row) const {
        for (int x = 0; x < dst_.w; ++x, row += 4) {
            for (int c = 0; c < 3; ++c) row[c] = min(row[c], row[3]);
        }
    }

    const Image src_, dst_;
    const int shift_;
    const Kernel kernel_;
    const LightTables* const light_;
    const int w_, h_, rowLen_, ringRows_;
    int loaded_ = 0;
    uint16_t* mem_ = nullptr;
    uint16_t *ring_ = nullptr, *padded_ = nullptr, *rows_[2] = {}, *sums_ = nullptr, *mixed_ = nullptr;
};

// ---- Displaced sampling --------------------------------------------------------------------------

constexpr int kSpan = 64;

struct Displacement {
    float x[kSpan], y[kSpan];     // pixels
    float channel[3][kSpan];      // factor of (x, y) for R, G, B
};

typedef uint8_t u8x4 __attribute__((vector_size(4)));
typedef int16_t i16x4 __attribute__((vector_size(8)));
typedef int32_t i32x4 __attribute__((vector_size(16)));

struct Sampler {
    const uint8_t* px;
    int stride, lastX, lastY;

    explicit Sampler(const Image& s) : px(s.px), stride(s.stride), lastX(s.w - 1), lastY(s.h - 1) {}

    static inline i16x4 load(const uint8_t* p) {
        u8x4 v;
        std::memcpy(&v, p, 4);
        return __builtin_convertvector(v, i16x4);
    }

    // The four pixels around (x, y), whole pixels, weighted per channel by 0..127 of 128. 8.7 fixed point.
    inline i16x4 mix(int x, int y, i16x4 fx, i16x4 fy) const {
        const uint8_t* p = px + static_cast<intptr_t>(y) * stride + x * 4;
        const intptr_t right = x < lastX ? 4 : 0, down = y < lastY ? stride : 0;
        const i16x4 a = load(p), b = load(p + right), c = load(p + down), d = load(p + down + right);
        const i16x4 top = a * 128 + (b - a) * fx, bottom = c * 128 + (d - c) * fx;
        const i32x4 fall = __builtin_convertvector(bottom - top, i32x4) * __builtin_convertvector(fy, i32x4);
        return top + __builtin_convertvector(fall >> 7, i16x4);
    }
};

// n <= kSpan displaced pixels of row y starting at x
void sample_span(const Image& src, const Sampler& s, uint8_t* __restrict out, int x, int y, int n,
                 const Displacement& d) {
    int cx[3][kSpan], cy[3][kSpan];  // 25.7
    const float maxX = static_cast<float>(src.w - 1), maxY = static_cast<float>(src.h - 1);
    for (int c = 0; c < 3; ++c) {
        for (int i = 0; i < n; ++i) {
            const float px = min(max(static_cast<float>(x + i) + d.x[i] * d.channel[c][i], 0.f), maxX);
            const float py = min(max(static_cast<float>(y) + d.y[i] * d.channel[c][i], 0.f), maxY);
            cx[c][i] = static_cast<int>(px * 128.f + 0.5f);
            cy[c][i] = static_cast<int>(py * 128.f + 0.5f);
        }
    }
    for (int i = 0; i < n; ++i) {
        // Alpha travels with green
        const int rx = cx[0][i], gx = cx[1][i], bx = cx[2][i], ry = cy[0][i], gy = cy[1][i], by = cy[2][i];
        i16x4 v;
        if ((((rx ^ gx) | (bx ^ gx) | (ry ^ gy) | (by ^ gy)) >> 7) == 0) {
            const i16x4 fx = {static_cast<int16_t>(rx & 127), static_cast<int16_t>(gx & 127),
                              static_cast<int16_t>(bx & 127), static_cast<int16_t>(gx & 127)};
            const i16x4 fy = {static_cast<int16_t>(ry & 127), static_cast<int16_t>(gy & 127),
                              static_cast<int16_t>(by & 127), static_cast<int16_t>(gy & 127)};
            v = s.mix(gx >> 7, gy >> 7, fx, fy);
        } else {
            const auto all = [](int f) {
                const int16_t w = static_cast<int16_t>(f & 127);
                return i16x4{w, w, w, w};
            };
            v = s.mix(gx >> 7, gy >> 7, all(gx), all(gy));
            v[0] = s.mix(rx >> 7, ry >> 7, all(rx), all(ry))[0];
            v[2] = s.mix(bx >> 7, by >> 7, all(bx), all(by))[2];
        }
        // A colour never exceeds its alpha (premultiplied)
        const i16x4 alpha = {v[3], v[3], v[3], v[3]};
        const i16x4 over = v > alpha;
        v = (alpha & over) | (v & ~over);
        const u8x4 bytes = __builtin_convertvector((v + 64) >> 7, u8x4);
        std::memcpy(out + 4 * i, &bytes, 4);
    }
}

inline float smoothstep(float a, float b, float v) {
    const float t = min(max((v - a) / (b - a), 0.f), 1.f);
    return t * t * (3.f - 2.f * t);
}

struct MapShape { float w, h, r, edge, inset; };
constexpr MapShape kShapes[3] = {
    {0.30f, 0.20f, 0.6f, 0.8f, 0.15f},  // STANDARD
    {0.35f, 0.25f, 0.5f, 0.7f, 0.10f},  // POLAR
    {0.25f, 0.15f, 0.7f, 0.9f, 0.20f},  // PROMINENT
};

// The field is a scaling about the centre: d = (x, y) * gain(x, y), with x and y in [0, 0.5)
void map_gain(int mode, const float* __restrict x, float y, float* __restrict gain, int n) {
    const MapShape s = kShapes[mode];
    const float qy = y - s.h + s.r;
    for (int i = 0; i < n; ++i) {
        const float qx = x[i] - s.w + s.r;
        const float ax = max(qx, 0.f), ay = max(qy, 0.f);
        const float sdf = min(max(qx, qy), 0.f) + std::sqrt(ax * ax + ay * ay) - s.r;
        const float in = smoothstep(s.edge, 0.f, sdf - s.inset);
        gain[i] = mode == 0 ? smoothstep(0.f, 1.f, in) - 1.f
                : mode == 1 ? in * -0.3f
                            : in * std::sqrt(in) * 0.2f;
    }
}

}  // namespace

static bool halved(const Image& src, const Image& dst, int n) {
    const int up = (1 << n) - 1;
    return dst.w == (src.w + up) >> n && dst.h == (src.h + up) >> n;
}

bool blurs_into(const Image& src, const Image& dst) {
    for (int n = 0; n <= kMaxShift; ++n) if (halved(src, dst, n)) return true;
    return false;
}

bool blur(const Image& src, const Image& dst, float sigma, bool linear) {
    sigma = sane(sigma, kMaxSigma);
    const bool full = halved(src, dst, 0);
    if (full && sigma <= kMinSigma) {
        for (int y = 0; y < src.h && src.px != dst.px; ++y) std::memcpy(dst.row(y), src.row(y), src.w * 4);
        return true;
    }
    int shift = 0;
    while (shift < kMaxShift && sigma >= 3.f * (1 << shift)) ++shift;
    // A smaller result decides, unless the size leaves it open: 3 pixels halve to 1 twice as well as three times
    if (!full && !halved(src, dst, shift)) {
        for (shift = 1; shift <= kMaxShift && !halved(src, dst, shift);) ++shift;
        if (shift > kMaxShift) return true;
    }
    const float f = static_cast<float>(1 << shift);
    // Averaging f pixels and interpolating back already blur by (f^2 - 1) / 12 and about f^2 / 6
    float variance = sigma * sigma;
    if (shift) variance -= (f * f - 1.f) / 12.f + (f * f) / 6.f;
    variance = max(variance / (f * f), kMinSigma * kMinSigma);
    RowBlur rows(src, dst, shift, make_kernel(variance), linear ? &light_tables() : nullptr);
    if (!rows.ok()) return false;
    rows.run();
    return true;
}

void displacement_map(const Image& map, int mode) {
    mode = clamp(mode, 0, 2);
    // One quadrant is computed, the other three are its mirror images
    const int hw = (map.w + 1) / 2, hh = (map.h + 1) / 2;
    const float fw = static_cast<float>(map.w), fh = static_cast<float>(map.h);
    float x[kSpan], gain[kSpan];
    float peak = 1.f;
    for (int pass = 0; pass < 2; ++pass) {
        const float norm = 255.f / peak;
        for (int y = 0; y < hh; ++y) {
            const float v = 0.5f - (y + 0.5f) / fh;
            for (int at = 0; at < hw; at += kSpan) {
                const int n = min(kSpan, hw - at);
                for (int i = 0; i < n; ++i) x[i] = 0.5f - (at + i + 0.5f) / fw;
                map_gain(mode, x, v, gain, n);
                if (pass == 0) {
                    for (int i = 0; i < n; ++i) {
                        peak = max(peak, max(x[i] * fw, v * fh) * std::fabs(gain[i]));
                    }
                    continue;
                }
                uint8_t* top = map.row(y);
                uint8_t* bottom = map.row(map.h - 1 - y);
                for (int i = 0; i < n; ++i) {
                    const int px = at + i;
                    const float fade = min(1.f, min(px, y) * 0.5f);  // still at the very edge
                    // x and v point from the top left quadrant to the centre, hence the sign
                    const int dx = clamp(static_cast<int>(std::lround(-x[i] * fw * gain[i] * fade * norm)), -127, 127);
                    const int dy = clamp(static_cast<int>(std::lround(-v * fh * gain[i] * fade * norm)), -127, 127);
                    const int mx = map.w - 1 - px;
                    const bool midX = mx == px, midY = map.h - 1 - y == y;
                    const uint8_t l = static_cast<uint8_t>(128 + (midX ? 0 : dx)), r = static_cast<uint8_t>(128 - (midX ? 0 : dx));
                    const uint8_t t = static_cast<uint8_t>(128 + (midY ? 0 : dy)), b = static_cast<uint8_t>(128 - (midY ? 0 : dy));
                    const uint8_t tl[4] = {l, t, 128, 255}, tr[4] = {r, t, 128, 255};
                    const uint8_t bl[4] = {l, b, 128, 255}, br[4] = {r, b, 128, 255};
                    std::memcpy(top + 4 * px, tl, 4);
                    std::memcpy(top + 4 * mx, tr, 4);
                    std::memcpy(bottom + 4 * px, bl, 4);
                    std::memcpy(bottom + 4 * mx, br, 4);
                }
            }
        }
    }
}

void aberrate(const Image& src, const Image& map, const Image& dst, float scale, const float offset[3]) {
    const Sampler sampler(src);
    const float k = sane(scale, 1e6f) / 255.f;
    const float move[3] = {sane(offset[0], 1e6f), sane(offset[1], 1e6f), sane(offset[2], 1e6f)};
    Displacement d;
    for (int y = 0; y < src.h; ++y) {
        const uint8_t* m = map.row(y);
        const uint8_t* s = src.row(y);
        uint8_t* out = dst.row(y);
        for (int x = 0; x < src.w; x += kSpan) {
            const int n = min(kSpan, src.w - x);
            unsigned moved = 0;
            for (int i = 0; i < n; ++i) {
                const int mx = m[4 * (x + i)] - 128, my = m[4 * (x + i) + 1] - 128;
                moved |= static_cast<unsigned>(mx | my);
                d.x[i] = mx * k;
                d.y[i] = my * k;
            }
            if (!moved) {
                std::memcpy(out + 4 * x, s + 4 * x, 4 * n);
                continue;
            }
            for (int i = 0; i < n; ++i) {
                // A pixel that does not move has no direction to shift a channel in
                const float len = std::sqrt(d.x[i] * d.x[i] + d.y[i] * d.y[i]);
                const float inv = len > 1e-3f ? 1.f / max(len, 1e-3f) : 0.f;
                for (int c = 0; c < 3; ++c) d.channel[c][i] = 1.f + move[c] * inv;
            }
            sample_span(src, sampler, out + 4 * x, x, y, n, d);
        }
    }
}

void disperse(const Image& src, const Image& dst, float thickness, float factor, float gain, float reach) {
    const Sampler sampler(src);
    const int w = src.w, h = src.h;
    thickness = sane(thickness, 1e4f);
    factor = sane(factor, 1e4f);
    gain = sane(gain, 1e4f);
    reach = sane(reach, 1e6f);
    const float diagonal = std::sqrt(static_cast<float>(w) * w + static_cast<float>(h) * h);
    const float band = thickness / 1000.f * diagonal;
    const float eta = 1.f / max(factor, 1.f);
    const float aspect = static_cast<float>(h) / w;
    // Bending depends on the whole number of pixels to the nearest edge only
    const auto bend = [&](int distance) {
        const float r = 1.f - distance / band;
        const float in = std::asin(min(r * r, 1.f));
        return max(std::tan(in - std::asin(eta * std::sin(in))), 0.f) * reach;
    };
    const int bent = band > 0.f ? min(static_cast<int>(std::ceil(band)), (min(w, h) + 1) / 2) : 0;
    Displacement d;
    const float spread[3] = {1.f + 0.02f * gain, 1.f, 1.f - 0.02f * gain};
    for (int c = 0; c < 3; ++c) for (int i = 0; i < kSpan; ++i) d.channel[c][i] = spread[c];
    float* const table = static_cast<float*>(std::malloc((bent + 1) * sizeof(float)));
    for (int i = 0; table && i < bent; ++i) table[i] = bend(i);
    const float cx = (w - 1) * 0.5f, cy = (h - 1) * 0.5f;
    for (int y = 0; y < h; ++y) {
        const uint8_t* s = src.row(y);
        uint8_t* out = dst.row(y);
        const int dy = min(y, h - 1 - y);
        for (int x = 0; x < w;) {
            if (dy >= bent && x >= bent && x < w - bent) {
                std::memcpy(out + 4 * x, s + 4 * x, 4 * static_cast<size_t>(w - bent - x));
                x = w - bent;
                continue;
            }
            const int end = dy >= bent && x < bent ? min(bent, w) : w;
            const int n = min(kSpan, end - x);
            const float ny = y - cy;
            for (int i = 0; i < n; ++i) {
                const int edge = min(min(x + i, w - 1 - x - i), dy);
                const float b = edge >= bent ? 0.f : table ? table[edge] : bend(edge);
                const float nx = x + i - cx;
                const float inv = b / std::sqrt(max(nx * nx + ny * ny, 0.25f));
                d.x[i] = -nx * inv * aspect;
                d.y[i] = -ny * inv;
            }
            sample_span(src, sampler, out + 4 * x, x, y, n, d);
            x += n;
        }
    }
    std::free(table);
}

}  // namespace glass
