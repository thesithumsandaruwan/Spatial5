package dev.spatial5.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** In-place iterative radix-2 complex FFT with precomputed twiddles. Allocation-free after construction. */
class Fft(val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init { require(n >= 2 && n and (n - 1) == 0) { "n must be a power of two" } }

    /** Forward transform (e^{-j}); [inverse] uses e^{+j} and does NOT scale by 1/n. */
    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean = false) {
        val len = n
        val perm = rev
        for (i in 0 until len) {
            val j = perm[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        val ct = cosT
        val st = sinT
        val sign = if (inverse) 1f else -1f
        var size = 2
        while (size <= len) {
            val half = size shr 1
            val step = len / size
            var i = 0
            while (i < len) {
                var k = 0
                var j = i
                val end = i + half
                while (j < end) {
                    val wr = ct[k]
                    val wi = sign * st[k]
                    val l = j + half
                    val rl = re[l]; val il = im[l]
                    val tr = rl * wr - il * wi
                    val ti = rl * wi + il * wr
                    val rj = re[j]; val ij = im[j]
                    re[l] = rj - tr; im[l] = ij - ti
                    re[j] = rj + tr; im[j] = ij + ti
                    k += step
                    j++
                }
                i += size
            }
            size = size shl 1
        }
    }
}
