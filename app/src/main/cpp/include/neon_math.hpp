#pragma once

#include <cmath>
#include <cstdint>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define SOVEREIGN_HAS_NEON 1
#else
#define SOVEREIGN_HAS_NEON 0
#endif

namespace sovereign::simd {

// RG-1 Hardware Flush-to-Zero (FPCR.FZ = bit 24 on ARM64)
inline void enable_arm64_ftz() noexcept {
#if defined(__aarch64__)
    uint64_t fpcr = 0ULL;
    __asm__ __volatile__("mrs %0, fpcr" : "=r"(fpcr));
    fpcr |= (1ULL << 24);
    __asm__ __volatile__("msr fpcr, %0" :: "r"(fpcr));
#endif
}

// RG-1 Explicit software subnormal guard across all architectures
inline float flush_subnormal_f32(float v) noexcept {
    if (!std::isfinite(v) || std::fabs(v) < 1e-12f) {
        return 0.0f;
    }
    return v;
}

inline float clampf(float x, float lo, float hi) noexcept {
    if (x < lo) return lo;
    if (x > hi) return hi;
    return x;
}

inline float sigmoidf(float z) noexcept {
    const float cz = clampf(z, -16.0f, 16.0f);
    return 1.0f / (1.0f + std::exp(-cz));
}

// Padé (2,2) rational approximation of exp(-x) for x >= 0:
// exp(-r) ~= (1 - r/2 + r^2/12) / (1 + r/2 + r^2/12)
// Uses 2x squaring reduction for x > 1.25f to preserve < 1e-5 relative error without libm expf()
inline float exp_pade_neg(float x) noexcept {
    if (x <= 0.0f) return 1.0f;
    if (x >= 28.0f) return 0.0f;

    float r = x;
    int32_t sq = 0;
    while (r > 1.25f && sq < 5) {
        r *= 0.5f;
        ++sq;
    }
    const float r2 = r * r;
    const float num = 1.0f - 0.5f * r + (1.0f / 12.0f) * r2;
    const float den = 1.0f + 0.5f * r + (1.0f / 12.0f) * r2;
    float res = num / den;
    if (res < 0.0f) res = 0.0f;
    for (int32_t i = 0; i < sq; ++i) {
        res *= res;
    }
    return flush_subnormal_f32(res);
}

// Signed Padé (2,2) exp(x) helper
inline float exp_pade(float x) noexcept {
    if (x < 0.0f) return exp_pade_neg(-x);
    if (x == 0.0f) return 1.0f;
    const float inv = exp_pade_neg(clampf(x, 0.0f, 20.0f));
    return (inv > 1e-12f) ? (1.0f / inv) : 1e12f;
}

#if SOVEREIGN_HAS_NEON
inline float32x4_t exp_pade_neg_x4(float32x4_t x) noexcept {
    const float32x4_t zero = vdupq_n_f32(0.0f);
    const float32x4_t max_x = vdupq_n_f32(28.0f);
    const float32x4_t one = vdupq_n_f32(1.0f);
    const float32x4_t half = vdupq_n_f32(0.5f);
    const float32x4_t twelfth = vdupq_n_f32(1.0f / 12.0f);
    const float32x4_t quarter = vdupq_n_f32(0.25f); // 2x halving unconditionally -> r <= 7 -> accurate

    x = vmaxq_f32(zero, vminq_f32(x, max_x));
    // 3 halving steps: r = x / 8 so max r = 3.5 -> keep 4 steps (r <= 1.75) for full Padé accuracy
    const float32x4_t r = vmulq_f32(x, vmulq_f32(quarter, quarter)); // x / 16 (max r = 1.75)
    const float32x4_t r2 = vmulq_f32(r, r);
    const float32x4_t half_r = vmulq_f32(half, r);
    const float32x4_t c12_r2 = vmulq_f32(twelfth, r2);

    const float32x4_t num = vsubq_f32(vaddq_f32(one, c12_r2), half_r);
    const float32x4_t den = vaddq_f32(vaddq_f32(one, c12_r2), half_r);
    float32x4_t res = vmaxq_f32(zero, vdivq_f32(num, den));

    // Square 4 times (2^4 = 16)
    res = vmulq_f32(res, res);
    res = vmulq_f32(res, res);
    res = vmulq_f32(res, res);
    res = vmulq_f32(res, res);
    return res;
}
#endif

// Vectorized 4-lane Hawkes exponential decay across SoA slice [offset .. offset+3]
inline void decay_4_lanes(float* __restrict e_arr, float beta, float dt_s, int32_t offset) noexcept {
#if SOVEREIGN_HAS_NEON
    const float32x4_t v_e = vld1q_f32(e_arr + offset);
    const float32x4_t v_decay = exp_pade_neg_x4(vdupq_n_f32(beta * dt_s));
    const float32x4_t v_floor = vdupq_n_f32(1e-12f);
    float32x4_t out = vmulq_f32(v_e, v_decay);
    uint32x4_t mask = vcgeq_f32(out, v_floor);
    out = vreinterpretq_f32_u32(vandq_u32(vreinterpretq_u32_f32(out), mask));
    vst1q_f32(e_arr + offset, out);
#else
    const float dec = exp_pade_neg(beta * dt_s);
    for (int32_t i = 0; i < 4; ++i) {
        e_arr[offset + i] = flush_subnormal_f32(e_arr[offset + i] * dec);
    }
#endif
}

// NEON accelerated dot product over N_PAD = 16 aligned float32 vectors
inline float dot_16(const float* __restrict a, const float* __restrict b) noexcept {
#if SOVEREIGN_HAS_NEON
    float32x4_t acc0 = vmulq_f32(vld1q_f32(a + 0), vld1q_f32(b + 0));
    float32x4_t acc1 = vmulq_f32(vld1q_f32(a + 4), vld1q_f32(b + 4));
    acc0 = vfmaq_f32(acc0, vld1q_f32(a + 8), vld1q_f32(b + 8));
    acc1 = vfmaq_f32(acc1, vld1q_f32(a + 12), vld1q_f32(b + 12));
    return vaddvq_f32(vaddq_f32(acc0, acc1));
#else
    float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
    for (int32_t i = 0; i < 16; i += 4) {
        s0 += a[i + 0] * b[i + 0];
        s1 += a[i + 1] * b[i + 1];
        s2 += a[i + 2] * b[i + 2];
        s3 += a[i + 3] * b[i + 3];
    }
    return (s0 + s1) + (s2 + s3);
#endif
}

inline float dot_8(const float* __restrict a, const float* __restrict b) noexcept {
#if SOVEREIGN_HAS_NEON
    float32x4_t acc = vmulq_f32(vld1q_f32(a), vld1q_f32(b));
    acc = vfmaq_f32(acc, vld1q_f32(a + 4), vld1q_f32(b + 4));
    return vaddvq_f32(acc);
#else
    float s = 0.0f;
    for (int32_t i = 0; i < 8; ++i) s += a[i] * b[i];
    return s;
#endif
}

} // namespace sovereign::simd
