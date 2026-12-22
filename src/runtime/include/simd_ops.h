/* simd_ops.h - the packed-integer / conversion helpers the lifted code needs.
 *
 * Kept out of cpu64.h on purpose: only the translation units that actually hit
 * one of these instructions include it, so a change here does not rebuild all
 * 141 generated units.
 *
 * PMULUDQ is how a compiler writes a 64-bit multiply on the SSE2 path: each
 * lane multiplies the low 32 bits of both operands and keeps all 64 result
 * bits. Missing it does not look like a broken multiply - it looks like an
 * asset lookup returning NULL, because every xxHash/xxh3 long-input block loop
 * is pshufd/paddq/pmuludq and a wrong hash silently misses the table.
 */
#pragma once
#include "cpu64.h"

static inline __attribute__((always_inline)) void op_pmuludq(XMM *d, const XMM *s) {
    uint64_t a = (uint64_t)d->u32[0] * (uint64_t)s->u32[0];
    uint64_t b = (uint64_t)d->u32[2] * (uint64_t)s->u32[2];
    d->u64[0] = a; d->u64[1] = b;
}
static inline __attribute__((always_inline)) void op_pmulld(XMM *d, const XMM *s) {
    for (int i = 0; i < 4; i++) d->u32[i] = d->u32[i] * s->u32[i];
}
/* CVTTPD2DQ truncates, CVTPD2DQ rounds per MXCSR (nearest-even in practice).
 * Two doubles in, two int32 in the low half, high half zeroed; out-of-range and
 * NaN become 0x80000000, as the manual says. */
static inline __attribute__((always_inline)) int32_t op_pd2dq_one(double v, int truncate) {
    if (v != v || v >= 2147483648.0 || v < -2147483649.0) return (int32_t)0x80000000;
    return (int32_t)(truncate ? (double)(int64_t)v : __builtin_lrint(v));
}
static inline __attribute__((always_inline)) void op_cvttpd2dq(XMM *d, const XMM *s) {
    int32_t a = op_pd2dq_one(s->f64[0], 1), b = op_pd2dq_one(s->f64[1], 1);
    d->u64[0] = 0; d->u64[1] = 0;
    d->i32[0] = a; d->i32[1] = b;
}
static inline __attribute__((always_inline)) void op_cvtpd2dq(XMM *d, const XMM *s) {
    int32_t a = op_pd2dq_one(s->f64[0], 0), b = op_pd2dq_one(s->f64[1], 0);
    d->u64[0] = 0; d->u64[1] = 0;
    d->i32[0] = a; d->i32[1] = b;
}
static inline __attribute__((always_inline)) void op_sqrtpd(XMM *d, const XMM *s) {
    d->f64[0] = __builtin_sqrt(s->f64[0]);
    d->f64[1] = __builtin_sqrt(s->f64[1]);
}
