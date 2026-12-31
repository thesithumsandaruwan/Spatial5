package dev.spatial5.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow

/**
 * Small virtual room: head-tracked early reflections (each a real direction in the room, rendered
 * with interaural delay + head-shadow filtering) plus a short, diffuse stereo 4-line FDN tail.
 * This pushes the sound out of your head and makes positions feel physically "there".
 * Output is ADDED to the dry buffers; [alignDelay] lines it up behind the STFT path.
 */
class Room(private val sr: Int, private val alignDelay: Int) {
    @Volatile var amount = 0.2f

    private val size = Integer.highestOneBit(alignDelay + (0.08 * sr).toInt()) * 2
    private val mask = size - 1
    private val bufL = FloatArray(size)
    private val bufR = FloatArray(size)
    private var w = 0

    // World-fixed reflections: source (0=L,1=R), azimuth (+ = left), delay ms, gain.
    private val src = intArrayOf(0, 0, 0, 0, 1, 1, 1, 1)
    private val az = floatArrayOf(75f, 145f, -55f, 15f, -75f, -145f, 55f, -15f)
    private val delayMs = floatArrayOf(6.5f, 11.2f, 14.6f, 4.1f, 7.2f, 12.4f, 15.9f, 4.7f)
    private val gain = floatArrayOf(0.45f, 0.30f, 0.25f, 0.28f, 0.45f, 0.30f, 0.25f, 0.28f)
    // Room only gets mids/highs: low-frequency reflections are what make a mix muddy.
    private val hpCoef = exp(-2 * PI * 280.0 / sr).toFloat()
    private var hpL = 0f; private var hpR = 0f; private var hpXl = 0f; private var hpXr = 0f
    private val n = src.size
    private val curDelay0 = FloatArray(n); private val curDelay1 = FloatArray(n)
    private val tgtDelay0 = FloatArray(n); private val tgtDelay1 = FloatArray(n)
    private val lpCoef0 = FloatArray(n); private val lpCoef1 = FloatArray(n)
    private val lpState0 = FloatArray(n); private val lpState1 = FloatArray(n)
    private var initialized = false
    private var tailDirty = false

    // Late stereo FDN tail.
    private val fdnLen = floatArrayOf(17.3f, 21.1f, 24.7f, 29.3f).map { (it * sr / 1000).toInt() }.toIntArray()
    private val fdn = Array(4) { FloatArray(Integer.highestOneBit(fdnLen[it]) * 2) }
    private val fdnMask = IntArray(4) { fdn[it].size - 1 }
    private val fdnPos = IntArray(4)
    private val fdnGain = FloatArray(4) { 10f.pow(-3f * fdnLen[it] / (0.32f * sr)) }
    private val fdnLp = FloatArray(4)
    private val preDelay = alignDelay + (0.018 * sr).toInt()

    fun reset() {
        bufL.fill(0f); bufR.fill(0f)
        fdn.forEach { it.fill(0f) }; fdnLp.fill(0f); fdnPos.fill(0)
        lpState0.fill(0f); lpState1.fill(0f)
        hpL = 0f; hpR = 0f; hpXl = 0f; hpXr = 0f
        initialized = false
        tailDirty = false
    }

    private fun computeTargets(yaw: Float) {
        val maxItd = Hrtf.itd(90.0)
        for (i in 0 until n) {
            val rel = az[i] - yaw
            val half = Hrtf.itd(rel.toDouble()) / 2
            val base = alignDelay + delayMs[i] * sr / 1000f
            tgtDelay0[i] = base + ((maxItd / 2 - half) * sr).toFloat()
            tgtDelay1[i] = base + ((maxItd / 2 + half) * sr).toFloat()
            val rear = (-cos(Math.toRadians(rel.toDouble()))).coerceAtLeast(0.0)
            for (e in 0..1) {
                val earAz = if (e == 0) 90.0 else -90.0
                var theta = abs(rel - earAz) % 360.0; if (theta > 180) theta = 360 - theta
                // Shadowed ear gets darker: 18 kHz when facing the ear, ~1.8 kHz from the far side.
                var fc = 18000.0 * (0.1).pow(((theta - 60).coerceAtLeast(0.0)) / 120.0)
                fc *= 1 - 0.45 * rear
                val c = exp(-2 * PI * fc / sr).toFloat()
                if (e == 0) lpCoef0[i] = c else lpCoef1[i] = c
            }
        }
        if (!initialized) {
            System.arraycopy(tgtDelay0, 0, curDelay0, 0, n)
            System.arraycopy(tgtDelay1, 0, curDelay1, 0, n)
            initialized = true
        }
    }

    fun process(inL: FloatArray, inR: FloatArray, frames: Int, yaw: Float, outL: FloatArray, outR: FloatArray) {
        val amt = amount
        if (amt <= 0.001f) {
            if (tailDirty) {
                fdn.forEach { it.fill(0f) }; fdnLp.fill(0f)
                lpState0.fill(0f); lpState1.fill(0f)
                hpL = 0f; hpR = 0f; hpXl = 0f; hpXr = 0f
                tailDirty = false
            }
            val m = mask
            for (i in 0 until frames) { bufL[w and m] = 0f; bufR[w and m] = 0f; w++ }
            return
        }
        tailDirty = true
        computeTargets(yaw)
        val step = 1f / frames
        val tail = 0.15f * amt
        val m = mask
        val bL = bufL; val bR = bufR
        val cd0 = curDelay0; val cd1 = curDelay1
        val td0 = tgtDelay0; val td1 = tgtDelay1
        val lc0 = lpCoef0; val lc1 = lpCoef1
        val ls0 = lpState0; val ls1 = lpState1
        val f0 = fdn[0]; val f1 = fdn[1]; val f2 = fdn[2]; val f3 = fdn[3]
        val fm0 = fdnMask[0]; val fm1 = fdnMask[1]; val fm2 = fdnMask[2]; val fm3 = fdnMask[3]
        val fl0 = fdnLen[0]; val fl1 = fdnLen[1]; val fl2 = fdnLen[2]; val fl3 = fdnLen[3]
        val fg0 = fdnGain[0]; val fg1 = fdnGain[1]; val fg2 = fdnGain[2]; val fg3 = fdnGain[3]

        for (i in 0 until frames) {
            val xl = inL[i]; val xr = inR[i]
            hpL = hpCoef * (hpL + xl - hpXl); hpXl = xl
            hpR = hpCoef * (hpR + xr - hpXr); hpXr = xr
            val wi = w
            bL[wi and m] = hpL; bR[wi and m] = hpR
            var l = 0f; var r = 0f
            for (j in 0 until n) {
                val buf = if (src[j] == 0) bL else bR
                val g = gain[j] * amt

                val d0 = cd0[j] + (td0[j] - cd0[j]) * step
                cd0[j] = d0
                val di0 = d0.toInt(); val fr0 = d0 - di0
                val a0 = buf[(wi - di0) and m]
                val x0 = (a0 + (buf[(wi - di0 - 1) and m] - a0) * fr0) * g
                val c0 = lc0[j]
                val y0 = x0 * (1f - c0) + ls0[j] * c0
                ls0[j] = y0
                l += y0

                val d1 = cd1[j] + (td1[j] - cd1[j]) * step
                cd1[j] = d1
                val di1 = d1.toInt(); val fr1 = d1 - di1
                val a1 = buf[(wi - di1) and m]
                val x1 = (a1 + (buf[(wi - di1 - 1) and m] - a1) * fr1) * g
                val c1 = lc1[j]
                val y1 = x1 * (1f - c1) + ls1[j] * c1
                ls1[j] = y1
                r += y1
            }
            // Stereo-decorrelated FDN tail (diffuse: not head-tracked).
            val preIdx = (wi - preDelay) and m
            val inLeft = bL[preIdx] * 0.7071f
            val inRight = bR[preIdx] * 0.7071f

            val v0 = f0[(fdnPos[0] - fl0) and fm0] * fg0
            fdnLp[0] += 0.55f * (v0 - fdnLp[0])
            val y0 = fdnLp[0]

            val v1 = f1[(fdnPos[1] - fl1) and fm1] * fg1
            fdnLp[1] += 0.55f * (v1 - fdnLp[1])
            val y1 = fdnLp[1]

            val v2 = f2[(fdnPos[2] - fl2) and fm2] * fg2
            fdnLp[2] += 0.55f * (v2 - fdnLp[2])
            val y2 = fdnLp[2]

            val v3 = f3[(fdnPos[3] - fl3) and fm3] * fg3
            fdnLp[3] += 0.55f * (v3 - fdnLp[3])
            val y3 = fdnLp[3]

            f0[fdnPos[0] and fm0] = inLeft + 0.5f * (y0 + y1 + y2 + y3); fdnPos[0]++
            f1[fdnPos[1] and fm1] = inRight + 0.5f * (y0 - y1 + y2 - y3); fdnPos[1]++
            f2[fdnPos[2] and fm2] = 0.5f * (y0 + y1 - y2 - y3); fdnPos[2]++
            f3[fdnPos[3] and fm3] = 0.5f * (y0 - y1 - y2 + y3); fdnPos[3]++

            l += (y0 + y2) * tail; r += (y1 + y3) * tail
            outL[i] += l; outR[i] += r
            w = wi + 1
        }
    }
}
