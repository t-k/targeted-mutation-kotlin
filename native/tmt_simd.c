/*
 * Native C + SIMD (ARM64 NEON / x86_64 AVX2) accelerator for targeted-mutation-kotlin.
 * Provides vectorized bitmask aggregation and fast newline scanning via JNI.
 */
#include <jni.h>
#include <stdint.h>
#include <stddef.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define TMT_HAS_NEON 1
#elif defined(__AVX2__)
#include <immintrin.h>
#define TMT_HAS_AVX2 1
#endif

JNIEXPORT void JNICALL Java_tmt_kotlin_nativeaccel_SimdAccelerator_nativeOrMasks(
    JNIEnv *env, jclass clazz, jlongArray dstArr, jlongArray srcArr, jint length
) {
    (void)clazz;
    if (length <= 0 || !dstArr || !srcArr) return;
    jsize dstLen = (*env)->GetArrayLength(env, dstArr);
    jsize srcLen = (*env)->GetArrayLength(env, srcArr);
    jsize n = length;
    if (n > dstLen) n = dstLen;
    if (n > srcLen) n = srcLen;
    if (n <= 0) return;

    jlong *dst = (*env)->GetPrimitiveArrayCritical(env, dstArr, NULL);
    if (!dst) return;
    jlong *src = (*env)->GetPrimitiveArrayCritical(env, srcArr, NULL);
    if (!src) {
        (*env)->ReleasePrimitiveArrayCritical(env, dstArr, dst, 0);
        return;
    }

    size_t i = 0;
    size_t count = (size_t)n;
#if defined(TMT_HAS_NEON)
    for (; i + 2 <= count; i += 2) {
        uint64x2_t a = vld1q_u64((const uint64_t *)(dst + i));
        uint64x2_t b = vld1q_u64((const uint64_t *)(src + i));
        vst1q_u64((uint64_t *)(dst + i), vorrq_u64(a, b));
    }
#elif defined(TMT_HAS_AVX2)
    for (; i + 4 <= count; i += 4) {
        __m256i a = _mm256_loadu_si256((const __m256i *)(dst + i));
        __m256i b = _mm256_loadu_si256((const __m256i *)(src + i));
        _mm256_storeu_si256((__m256i *)(dst + i), _mm256_or_si256(a, b));
    }
#endif
    for (; i < count; ++i) {
        dst[i] |= src[i];
    }

    (*env)->ReleasePrimitiveArrayCritical(env, srcArr, src, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, dstArr, dst, 0);
}

JNIEXPORT jint JNICALL Java_tmt_kotlin_nativeaccel_SimdAccelerator_nativeCountNewlines(
    JNIEnv *env, jclass clazz, jbyteArray bytesArr, jint length
) {
    (void)clazz;
    if (length <= 0 || !bytesArr) return 0;
    jsize arrLen = (*env)->GetArrayLength(env, bytesArr);
    jsize n = length > arrLen ? arrLen : length;
    if (n <= 0) return 0;

    jbyte *buf = (*env)->GetPrimitiveArrayCritical(env, bytesArr, NULL);
    if (!buf) return 0;

    size_t i = 0;
    size_t len = (size_t)n;
    uint32_t count = 0;
#if defined(TMT_HAS_NEON)
    uint8x16_t nl = vdupq_n_u8('\n');
    uint8x16_t one = vdupq_n_u8(1);
    for (; i + 16 <= len; i += 16) {
        uint8x16_t v = vld1q_u8((const uint8_t *)(buf + i));
        uint8x16_t eq = vceqq_u8(v, nl);
        count += vaddvq_u8(vandq_u8(eq, one));
    }
#elif defined(TMT_HAS_AVX2)
    __m256i nl = _mm256_set1_epi8('\n');
    for (; i + 32 <= len; i += 32) {
        __m256i v = _mm256_loadu_si256((const __m256i *)(buf + i));
        int mask = _mm256_movemask_epi8(_mm256_cmpeq_epi8(v, nl));
        count += (uint32_t)__builtin_popcount((unsigned int)mask);
    }
#endif
    for (; i < len; ++i) {
        if (buf[i] == '\n') count++;
    }

    (*env)->ReleasePrimitiveArrayCritical(env, bytesArr, buf, JNI_ABORT);
    return (jint)count;
}
