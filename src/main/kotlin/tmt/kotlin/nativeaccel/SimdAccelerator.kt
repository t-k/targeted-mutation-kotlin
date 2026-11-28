package tmt.kotlin.nativeaccel

import java.io.File

/**
 * Optional native C + SIMD (ARM64 NEON / x86_64 AVX2) accelerator loaded via JNI when available,
 * with transparent pure-Kotlin fallback when running without the compiled shared library.
 */
object SimdAccelerator {
    val isNativeLoaded: Boolean = tryLoadNative()

    private fun tryLoadNative(): Boolean {
        val os = System.getProperty("os.name").lowercase()
        val libName = when {
            os.contains("mac") -> "libtmt_simd.dylib"
            os.contains("win") -> "tmt_simd.dll"
            else -> "libtmt_simd.so"
        }
        val candidates = listOfNotNull(
            System.getenv("TMT_SIMD_LIB")?.let { File(it) },
            File("build/native/$libName"),
            File("native/$libName"),
        )
        for (file in candidates) {
            if (file.isFile) {
                val loaded = runCatching { System.load(file.canonicalPath) }.isSuccess
                if (loaded) return true
            }
        }
        return runCatching { System.loadLibrary("tmt_simd") }.isSuccess
    }

    @JvmStatic
    private external fun nativeOrMasks(dst: LongArray, src: LongArray, length: Int)

    @JvmStatic
    private external fun nativeCountNewlines(bytes: ByteArray, length: Int): Int

    fun orMasks(dst: LongArray, src: LongArray) {
        val len = minOf(dst.size, src.size)
        if (len <= 0) return
        if (isNativeLoaded) {
            nativeOrMasks(dst, src, len)
        } else {
            for (i in 0 until len) {
                dst[i] = dst[i] or src[i]
            }
        }
    }

    fun countNewlines(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        return if (isNativeLoaded) {
            nativeCountNewlines(bytes, bytes.size)
        } else {
            var c = 0
            for (b in bytes) {
                if (b == '\n'.code.toByte()) c++
            }
            c
        }
    }
}
