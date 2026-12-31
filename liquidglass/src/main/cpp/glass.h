// CPU kernels for the classic (pre-RenderEffect) glass pipeline. Premultiplied RGBA, 8 bits a channel.
#pragma once
#include <cstdint>

namespace glass {

struct Image {
    uint8_t* px;
    int w, h, stride;  // stride in bytes, >= w * 4

    uint8_t* row(int y) const { return px + static_cast<intptr_t>(y) * stride; }
};

// All images are at least 1x1. Below kMinSigma a blur is a copy, above kMaxSigma it runs with kMaxSigma.
constexpr float kMinSigma = 0.25f;
constexpr float kMaxSigma = 50.f;

// Whether `dst` has the size of `src`, or that halved n = 1..4 times: ceil(src / 2^n) on both sides.
bool blurs_into(const Image& src, const Image& dst);

// Gaussian blur, edges clamped; `linear` averages in linear light. dst has src's size and may be src, or is
// smaller (blurs_into): the blur without the enlargement at its end, for a sigma of 1.5 to 3 pixels of dst.
// Returns false (dst untouched) only when the scratch rows cannot be allocated.
bool blur(const Image& src, const Image& dst, float sigma, bool linear);

// Fills `map` with the displacement field of a DisplacementMode: R/G = 128 + 255 * d, |d| <= 0.498,
// so an undisplaced pixel is exactly (128, 128). Symmetric about both axes.
void displacement_map(const Image& map, int mode);

// dst(p) = src(p + d(p) * scale), each colour channel moved a further offset[c] pixels along d(p).
// src, map and dst have one size; dst is another image.
void aberrate(const Image& src, const Image& map, const Image& dst, float scale, const float offset[3]);

// Edge refraction with dispersion. `thickness` is the width of the bent edge in 1/1000ths of the diagonal,
// `reach` the pixels a bend of 1 moves. src and dst have one size; dst is another image.
void disperse(const Image& src, const Image& dst, float thickness, float factor, float gain, float reach);

}  // namespace glass
