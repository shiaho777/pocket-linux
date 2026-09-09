/* simd_extra_ref.c — native reference for SIMD shift/multiply semantics.
 * Compiled and run on the arm64 host to print expected results as hex,
 * consumed by gen_simd_extra_guest.py when generating the guest binary.
 */
#include <arm_neon.h>
#include <stdio.h>
#include <stdint.h>

static uint64_t h = 0xcbf29ce484222325ULL; /* FNV-1a */

static void mix16(uint8x16_t v) {
    uint64_t lo, hi;
    __builtin_memcpy(&lo, &v, 8);
    __builtin_memcpy(&hi, ((uint8_t*)&v) + 8, 8);
    h = (h ^ lo) * 0x100000001b3ULL;
    h = (h ^ hi) * 0x100000001b3ULL;
}

int main(void) {
    /* --- USHL/SSHL per-lane variable shift, 16-bit lanes --- */
    int16x8_t sa = {0x0001, 0x8000, (int16_t)0xFFFE, 0x00FF, 0x7FFF, (int16_t)0x8001, 0x0100, 0x0010};
    int16x8_t sb = {1, 1, 1, -1, -1, 8, 15, -16};
    int16x8_t sr = vshlq_s16(sa, sb);           /* SSHL  */
    uint16x8_t ur = vshlq_u16(vreinterpretq_u16_s16(sa), sb); /* USHL */
    mix16(vreinterpretq_u16_s16(sr));
    mix16(ur);

    /* --- USHL/SSHL 32-bit lanes --- */
    int32x4_t wa = {0x00000001, (int32_t)0x80000000, 0x7FFFFFFF, 0x40000000};
    int32x4_t wb = {31, -31, 1, -32};
    int32x4_t wr = vshlq_s32(wa, wb);
    uint32x4_t wu = vshlq_u32(vreinterpretq_u32_s32(wa), wb);
    mix16(vreinterpretq_u16_s32(wr));
    mix16(vreinterpretq_u16_u32(wu));

    /* --- SQDMULH / SQRDMULH, 16-bit --- */
    int16x8_t ma = {0x0100, 0x7FFF, (int16_t)0x8000, 0x00FF, 0x0101, 0x0010, (int16_t)0xFFFF, 0x4000};
    int16x8_t mb = {0x0100, 0x7FFF, (int16_t)0x8000, 0x0100, 0x0101, 0x0100, (int16_t)0xFFFF, 0x0002};
    int16x8_t r1 = vqdmulhq_s16(ma, mb);
    int16x8_t r2 = vqrdmulhq_s16(ma, mb);
    mix16(vreinterpretq_u16_s16(r1));
    mix16(vreinterpretq_u16_s16(r2));

    /* --- SQRDMLAH / SQRDMLSH with nonzero accumulator --- */
    int16x8_t acc = {0x0001, 0x7FFF, (int16_t)0x8000, 0x0100, 0x0002, 0x0010, 0x7FFE, 0x0004};
    int16x8_t r3 = vqrdmlahq_s16(acc, ma, mb);
    int16x8_t r4 = vqrdmlshq_s16(acc, ma, mb);
    mix16(vreinterpretq_u16_s16(r3));
    mix16(vreinterpretq_u16_s16(r4));

    /* --- 32-bit variants of the multiply family --- */
    int32x4_t wa2 = {0x00010000, 0x7FFFFFFF, (int32_t)0x80000000, 0x40000000};
    int32x4_t wb2 = {0x00010000, 0x7FFFFFFF, (int32_t)0x80000000, 0x00000002};
    int32x4_t r5 = vqdmulhq_s32(wa2, wb2);
    int32x4_t r6 = vqrdmulhq_s32(wa2, wb2);
    int32x4_t wacc = {0x00000001, 0x7FFFFFFF, (int32_t)0x80000000, 0x00000004};
    int32x4_t r7 = vqrdmlahq_s32(wacc, wa2, wb2);
    int32x4_t r8 = vqrdmlshq_s32(wacc, wa2, wb2);
    mix16(vreinterpretq_u16_s32(r5));
    mix16(vreinterpretq_u16_s32(r6));
    mix16(vreinterpretq_u16_s32(r7));
    mix16(vreinterpretq_u16_s32(r8));

    printf("%016llx\n", (unsigned long long)h);
    return 0;
}
