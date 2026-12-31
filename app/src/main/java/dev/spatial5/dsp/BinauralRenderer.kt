package dev.spatial5.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Head-tracked binaural renderer. Every sound in the mix gets a fixed position in the room and is
 * re-rendered through the HRTF at (position - headYaw), so turning your head moves the scene the
 * opposite way, front/back included.
 *
 * Fidelity first:
 *  - Bass (< ~150 Hz) passes through untouched: it is not localised anyway and rendering it makes
 *    it boomy and phasey.
 *  - "Timbre lock": while you face forward, a smoothed 1/3-octave EQ is learned that makes the 3D
 *    output's tonal balance match the original song. It freezes while you look away or during
 *    silence, so real direction-dependent colour (e.g. darker from behind) is kept as a cue.
 *  - 512-point STFT (10.7 ms): drums stay sharp, ~8 ms of algorithmic delay.
 *  - Smoothed per-bin statistics (time and frequency) avoid "musical noise", and out-of-phase
 *    stereo/surround-encoded content routes cleanly to ambience without energy cancellation.
 *  - O(1) fast-path look-ahead limiter with headroom and smooth startup fade-in.
 *
 * Stereo is up-mixed per bin: the correlated part is a direct source placed by its L/R panning
 * (each instrument keeps its own spot), the uncorrelated and evenly spread part is ambience to the
 * sides/back. 5.1/7.1 input is rendered as virtual speakers. Also measures the mix (width,
 * reverberance) to suggest the best stage width and room amount ([autoWidth], [autoRoom]).
 *
 * Not thread-safe: one audio thread calls [process]; parameters are volatile.
 */
class BinauralRenderer(private val sampleRate: Int, private val hrtf: Hrtf, val fftSize: Int = FFT_SIZE) {
    val hop = fftSize / 4
    val latencyFrames = fftSize - hop + LOOKAHEAD
    private val bins = fftSize / 2 + 1

    @Volatile var stageHalfWidth = 40f
    @Volatile var ambienceAzimuth = 110f
    /** 0..1 how strongly ambience is pulled out of the front stage. */
    @Volatile var separation = 0.8f
    /** 0..1: near-centre content (dialogue) is pinned exactly to the screen / stage centre. */
    @Volatile var dialogueLock = 0f
    @Volatile var roomAmount = 0.2f
        set(v) { field = v; room.amount = v }

    /** Suggestions from the content analysis (auto-tune). */
    @Volatile var autoWidth = 40f; private set
    @Volatile var autoRoom = 0.2f; private set
    /** Per virtual speaker activity 0..1 for the UI: FL FR C LFE BL BR SL SR (stereo uses 0,1,2 + 4,5 for ambience). */
    val levels = FloatArray(8)

    private val fft = Fft(fftSize)
    private val window = FloatArray(fftSize) { sqrt(0.5 - 0.5 * cos(2 * PI * it / fftSize)).toFloat() }
    private val outScale = 1f / (fftSize * 2f)

    private val hist = Array(MAX_CH) { FloatArray(fftSize) }
    private val sRe = Array(MAX_CH) { FloatArray(bins) }
    private val sIm = Array(MAX_CH) { FloatArray(bins) }
    private val bRe = FloatArray(fftSize)
    private val bIm = FloatArray(fftSize)
    private val oRe = Array(2) { FloatArray(bins) }
    private val oIm = Array(2) { FloatArray(bins) }
    private val ola = Array(2) { FloatArray(fftSize) }

    // Up-mix statistics (raw recursive + frequency-smoothed).
    private val pLL = FloatArray(bins); private val pRR = FloatArray(bins); private val pLR = FloatArray(bins)
    private val qLL = FloatArray(bins); private val qRR = FloatArray(bins); private val qLR = FloatArray(bins)
    private val statAlpha = exp(-hop / (0.03 * sampleRate)).toFloat()

    // Bass bypass and base delay (keeps bypassed bins time-aligned with rendered ones).
    private val binHz = sampleRate.toFloat() / fftSize
    private val renderWeight = FloatArray(bins) { k -> smooth((k * binHz - 90f) / 110f) }
    private val baseRe = FloatArray(bins); private val baseIm = FloatArray(bins)

    // Timbre lock.
    private val eIn = FloatArray(bins); private val eOut = FloatArray(bins)
    private val lockGain = FloatArray(bins) { 1f }
    private val cumIn = DoubleArray(bins + 1); private val cumOut = DoubleArray(bins + 1)
    private val lockAlpha = exp(-hop / (0.6 * sampleRate)).toFloat()
    private var lockWarm = 0

    private var surroundEnergy = 0.0
    private var frontEnergy = 1e-9
    private var sideEnergy = 0.0
    private var mcMix = 0f
    private val mixStep = hop / (0.3f * sampleRate)

    // Content analysis for auto-tune.
    private var spread = 0.4
    private var ambience = 0.3
    private var bassShare = 0.3
    private var analysisFrames = 0

    private val room = Room(sampleRate, fftSize - hop)   // aligned with the STFT path (limiter delays both)
    private val roomInL = FloatArray(hop); private val roomInR = FloatArray(hop)
    private val dryL = FloatArray(hop); private val dryR = FloatArray(hop)
    private val meterAcc = FloatArray(8)

    // Look-ahead limiter + zero-pop startup fade-in.
    private val laL = FloatArray(LOOKAHEAD); private val laR = FloatArray(LOOKAHEAD)
    private val laGain = FloatArray(LOOKAHEAD) { 1f }
    private var laPos = 0
    private var laActiveCount = 0
    private var limGain = 1f
    private val limRelease = exp(-1.0 / (0.15 * sampleRate)).toFloat()
    private val limAttack = exp(-1.0 / (LOOKAHEAD / 3.0)).toFloat()
    private val fadeLen = (sampleRate * 0.010).toInt().coerceAtLeast(1)   // 10 ms fade-in after reset
    private var fadePos = 0

    val surround get() = mcMix > 0.5f

    init {
        val base = Hrtf.itd(90.0) / 2
        for (k in 0 until bins) {
            val ph = -2 * PI * k * binHz * base
            baseRe[k] = cos(ph).toFloat(); baseIm[k] = sin(ph).toFloat()
        }
    }

    /**
     * @param input interleaved, [hop] frames x [channels] (2, 6 or 8; Android order FL FR FC LFE BL BR [SL SR]).
     * @param yawDeg head yaw relative to the scene, + = turned left.
     * @param out interleaved stereo, [hop] frames.
     */
    fun process(input: FloatArray, channels: Int, yawDeg: Float, out: FloatArray) {
        val yaw = if (yawDeg.isFinite()) yawDeg else 0f
        val ch = channels.coerceAtMost(MAX_CH)
        for (c in 0 until ch) {
            val h = hist[c]
            System.arraycopy(h, hop, h, 0, fftSize - hop)
            var i = 0
            while (i < hop) { h[fftSize - hop + i] = input[i * channels + c]; i++ }
        }
        for (i in 0 until hop) {
            val base = i * channels
            var l = input[base]; var r = input[base + 1]
            if (ch >= 6) {
                val c = input[base + 2] * 0.7071f
                l += c + input[base + 4] * 0.7071f; r += c + input[base + 5] * 0.7071f
                if (ch >= 8) { l += input[base + 6] * 0.7071f; r += input[base + 7] * 0.7071f }
            }
            roomInL[i] = l; roomInR[i] = r
        }
        meter(input, channels, ch)

        var c = 0
        while (c < ch) { analyzePair(c, if (c + 1 < ch) c + 1 else -1); c += 2 }

        oRe[0].fill(0f); oIm[0].fill(0f); oRe[1].fill(0f); oIm[1].fill(0f)
        updateLayout(ch)
        if (mcMix < 1f) renderStereo(1f - mcMix, yaw)
        if (mcMix > 0f) renderSurround(mcMix, ch, yaw)
        timbreLock(ch, abs(wrapSigned(yaw)) < 20f)
        bassBypass(ch)
        synthesize()

        val oL = ola[0]; val oR = ola[1]
        for (i in 0 until hop) { dryL[i] = oL[i]; dryR[i] = oR[i] }
        System.arraycopy(oL, hop, oL, 0, fftSize - hop)
        java.util.Arrays.fill(oL, fftSize - hop, fftSize, 0f)
        System.arraycopy(oR, hop, oR, 0, fftSize - hop)
        java.util.Arrays.fill(oR, fftSize - hop, fftSize, 0f)

        room.process(roomInL, roomInR, hop, yaw, dryL, dryR)
        limit(out)
    }

    fun reset() {
        hist.forEach { it.fill(0f) }; ola.forEach { it.fill(0f) }
        pLL.fill(0f); pRR.fill(0f); pLR.fill(0f)
        eIn.fill(0f); eOut.fill(0f); lockGain.fill(1f); lockWarm = 0
        surroundEnergy = 0.0; frontEnergy = 1e-9; sideEnergy = 0.0; mcMix = 0f
        spread = 0.4; ambience = 0.3; bassShare = 0.3; analysisFrames = 0
        room.reset()
        laL.fill(0f); laR.fill(0f); laGain.fill(1f); laPos = 0; laActiveCount = 0; limGain = 1f
        fadePos = 0
        levels.fill(0f)
    }

    private fun analyzePair(a: Int, b: Int) {
        val ha = hist[a]
        val w = window
        val re = bRe; val im = bIm
        if (b >= 0) {
            val hb = hist[b]
            for (i in 0 until fftSize) { val wi = w[i]; re[i] = ha[i] * wi; im[i] = hb[i] * wi }
        } else {
            for (i in 0 until fftSize) { re[i] = ha[i] * w[i]; im[i] = 0f }
        }
        fft.transform(re, im)
        val mask = fftSize - 1
        val ar = sRe[a]; val ai = sIm[a]
        if (b >= 0) {
            val br = sRe[b]; val bi = sIm[b]
            for (k in 0 until bins) {
                val nk = (fftSize - k) and mask
                val xr = re[k]; val xi = im[k]; val yr = re[nk]; val yi = im[nk]
                ar[k] = 0.5f * (xr + yr); ai[k] = 0.5f * (xi - yi)
                br[k] = 0.5f * (xi + yi); bi[k] = 0.5f * (yr - xr)
            }
        } else {
            for (k in 0 until bins) {
                val nk = (fftSize - k) and mask
                ar[k] = 0.5f * (re[k] + re[nk]); ai[k] = 0.5f * (im[k] - im[nk])
            }
        }
    }

    private fun updateLayout(ch: Int) {
        if (ch < 6) { mcMix = 0f; return }
        var front = 0.0; var sur = 0.0; var side = 0.0
        for (k in 1 until bins) {
            front += (sRe[0][k] * sRe[0][k] + sIm[0][k] * sIm[0][k] + sRe[1][k] * sRe[1][k] + sIm[1][k] * sIm[1][k]).toDouble()
            sur += (sRe[2][k] * sRe[2][k] + sIm[2][k] * sIm[2][k] + sRe[4][k] * sRe[4][k] + sIm[4][k] * sIm[4][k] +
                sRe[5][k] * sRe[5][k] + sIm[5][k] * sIm[5][k]).toDouble()
            if (ch >= 8) side += (sRe[6][k] * sRe[6][k] + sIm[6][k] * sIm[6][k] + sRe[7][k] * sRe[7][k] + sIm[7][k] * sIm[7][k]).toDouble()
        }
        val a = 0.98
        frontEnergy = a * frontEnergy + (1 - a) * front
        surroundEnergy = a * surroundEnergy + (1 - a) * (sur + side)
        sideEnergy = a * sideEnergy + (1 - a) * side
        val discrete = surroundEnergy > 1e-4 * (frontEnergy + 1e-12) && surroundEnergy > 1e-10
        mcMix = if (discrete) (mcMix + mixStep).coerceAtMost(1f) else (mcMix - mixStep).coerceAtLeast(0f)
    }

    private fun renderStereo(gain: Float, yaw: Float) {
        val a = statAlpha; val b = 1f - a
        val lr = sRe[0]; val li = sIm[0]; val rr = sRe[1]; val ri = sIm[1]
        val nBins = bins
        for (k in 0 until nBins) {
            val lrk = lr[k]; val lik = li[k]; val rrk = rr[k]; val rik = ri[k]
            pLL[k] = a * pLL[k] + b * (lrk * lrk + lik * lik)
            pRR[k] = a * pRR[k] + b * (rrk * rrk + rik * rik)
            pLR[k] = a * pLR[k] + b * (lrk * rrk + lik * rik)
        }
        // Smooth statistics across neighbouring bins: stabler panning/ambience decisions.
        for (k in 0 until nBins) {
            val k0 = if (k > 0) k - 1 else 0
            val k1 = if (k + 1 < nBins) k + 1 else nBins - 1
            qLL[k] = 0.25f * pLL[k0] + 0.5f * pLL[k] + 0.25f * pLL[k1]
            qRR[k] = 0.25f * pRR[k0] + 0.5f * pRR[k] + 0.25f * pRR[k1]
            qLR[k] = 0.25f * pLR[k0] + 0.5f * pLR[k] + 0.25f * pLR[k1]
        }

        val width = stageHalfWidth
        val sep = separation
        val dz = 0.2f * dialogueLock
        val invOneMinusDz = if (dz > 0f && dz < 0.99f) 1f / (1f - dz) else 1f
        val dGain = gain * 0.7071f
        val aGain = gain * 0.7071f

        // Precompute constant HRTF table offsets for the two ambience directions outside the bin loop.
        val ambLWrap = Hrtf.wrap360(ambienceAzimuth - yaw)
        val ambLi0 = ambLWrap.toInt().let { if (it >= 360) 0 else it }
        val ambLi1 = if (ambLi0 == 359) 0 else ambLi0 + 1
        val ambLf = ambLWrap - ambLi0
        val ambLp0L = ambLi0 * nBins; val ambLp1L = ambLi1 * nBins
        val ambLp0R = (360 + ambLi0) * nBins; val ambLp1R = (360 + ambLi1) * nBins

        val ambRWrap = Hrtf.wrap360(-ambienceAzimuth - yaw)
        val ambRi0 = ambRWrap.toInt().let { if (it >= 360) 0 else it }
        val ambRi1 = if (ambRi0 == 359) 0 else ambRi0 + 1
        val ambRf = ambRWrap - ambRi0
        val ambRp0L = ambRi0 * nBins; val ambRp1L = ambRi1 * nBins
        val ambRp0R = (360 + ambRi0) * nBins; val ambRp1R = (360 + ambRi1) * nBins

        val hRe = hrtf.reData; val hIm = hrtf.imData
        val oReL = oRe[0]; val oImL = oIm[0]; val oReR = oRe[1]; val oImR = oIm[1]
        val earStride = 360 * nBins
        val invPiOver4 = (4.0 / PI).toFloat()

        var wSpread = 0.0; var wAmb = 0.0; var wTot = 0.0
        for (k in 0 until nBins) {
            val ll = qLL[k]; val rrP = qRR[k]
            val tot = ll + rrP + 1e-20f
            val rawPhi = qLR[k] / sqrt(ll * rrP + 1e-20f)
            val phi = rawPhi.coerceIn(0f, 1f)
            val balance = 1f - abs(ll - rrP) / tot
            // Route out-of-phase (surround-encoded / wide) bins more strongly to ambience to prevent cancellation.
            val effSep = if (rawPhi < 0f) sep + (1f - sep) * (-rawPhi).coerceAtMost(1f) * 0.85f else sep
            val amb = ((1f - phi) * balance * effSep).coerceIn(0f, 1f)
            val gl = sqrt(ll / tot); val gr = sqrt(rrP / tot)
            val dk = sqrt(1f - amb) * dGain
            val lrk = lr[k]; val lik = li[k]; val rrk = rr[k]; val rik = ri[k]
            val dr = dk * (gl * lrk + gr * rrk); val di = dk * (gl * lik + gr * rik)
            val pan = atan2(gr, gl) * invPiOver4                      // 0..2, 1 = centre
            var p = 1f - pan                                          // -1..1, + = left
            if (dz > 0f) { val ap = abs(p); p = if (ap <= dz) 0f else (if (p > 0f) 1f else -1f) * (ap - dz) * invOneMinusDz }

            val azWrap = Hrtf.wrap360(p * width - yaw)
            val i0 = azWrap.toInt().let { if (it >= 360) 0 else it }
            val i1 = if (i0 == 359) 0 else i0 + 1
            val f = azWrap - i0
            val p0L = i0 * nBins + k; val p1L = i1 * nBins + k
            val p0R = p0L + earStride; val p1R = p1L + earStride

            // Direct source -> Left ear & Right ear.
            val hLr = hRe[p0L] + (hRe[p1L] - hRe[p0L]) * f
            val hLi = hIm[p0L] + (hIm[p1L] - hIm[p0L]) * f
            var outLr = dr * hLr - di * hLi
            var outLi = dr * hLi + di * hLr

            val hRr = hRe[p0R] + (hRe[p1R] - hRe[p0R]) * f
            val hRi = hIm[p0R] + (hIm[p1R] - hIm[p0R]) * f
            var outRr = dr * hRr - di * hRi
            var outRi = dr * hRi + di * hRr

            val am = sqrt(amb) * aGain
            if (am > 1e-4f) {
                val alr = am * lrk; val ali = am * lik; val arr = am * rrk; val ari = am * rik

                val alLr = hRe[ambLp0L + k] + (hRe[ambLp1L + k] - hRe[ambLp0L + k]) * ambLf
                val alLi = hIm[ambLp0L + k] + (hIm[ambLp1L + k] - hIm[ambLp0L + k]) * ambLf
                val arLr = hRe[ambRp0L + k] + (hRe[ambRp1L + k] - hRe[ambRp0L + k]) * ambRf
                val arLi = hIm[ambRp0L + k] + (hIm[ambRp1L + k] - hIm[ambRp0L + k]) * ambRf
                outLr += (alr * alLr - ali * alLi) + (arr * arLr - ari * arLi)
                outLi += (alr * alLi + ali * alLr) + (arr * arLi + ari * arLr)

                val alRr = hRe[ambLp0R + k] + (hRe[ambLp1R + k] - hRe[ambLp0R + k]) * ambLf
                val alRi = hIm[ambLp0R + k] + (hIm[ambLp1R + k] - hIm[ambLp0R + k]) * ambLf
                val arRr = hRe[ambRp0R + k] + (hRe[ambRp1R + k] - hRe[ambRp0R + k]) * ambRf
                val arRi = hIm[ambRp0R + k] + (hIm[ambRp1R + k] - hIm[ambRp0R + k]) * ambRf
                outRr += (alr * alRr - ali * alRi) + (arr * arRr - ari * arRi)
                outRi += (alr * alRi + ali * alRr) + (arr * arRi + ari * arRr)
            }
            oReL[k] += outLr; oImL[k] += outLi
            oReR[k] += outRr; oImR[k] += outRi

            val freq = k * binHz
            if (freq in 300f..8000f) {
                wTot += tot; wSpread += tot * abs(1f - pan); wAmb += tot * (1f - phi) * balance
            }
        }
        analyse(wTot, wSpread, wAmb)
    }

    /** Slowly tracks how wide and how reverberant the mix is, and suggests stage/room settings. */
    private fun analyse(tot: Double, spreadSum: Double, ambSum: Double) {
        if (tot < 1e-9) return
        analysisFrames++
        val tau = if (analysisFrames < sampleRate * 2 / hop) 0.8 else 6.0   // settle fast on a new song
        val k = 1 - exp(-hop / (tau * sampleRate))
        spread += (spreadSum / tot - spread) * k
        ambience += (ambSum / tot - ambience) * k
        // Narrow mixes get opened up a little; wide mixes keep a natural speaker-like stage.
        autoWidth = (30 + 26 * (1 - spread.coerceIn(0.0, 1.0))).toFloat().coerceIn(30f, 55f)
        // Dry recordings need more room to leave your head; reverberant or bass-heavy ones need less.
        var r = 0.32 - 0.5 * ambience
        if (bassShare > 0.45) r *= 0.7
        autoRoom = r.toFloat().coerceIn(0.06f, 0.30f)
    }

    private fun renderSurround(gain: Float, ch: Int, yaw: Float) {
        val has71 = ch >= 8 && sideEnergy > 1e-4 * (frontEnergy + 1e-12)
        val back = if (has71) 145f else 115f
        val g = gain * 0.7071f
        speaker(0, 30f - yaw, g); speaker(1, -30f - yaw, g); speaker(2, -yaw, g)
        speaker(4, back - yaw, g); speaker(5, -back - yaw, g)
        if (ch >= 8) { speaker(6, 90f - yaw, g); speaker(7, -90f - yaw, g) }
        val lfeR = sRe[3]; val lfeI = sIm[3]
        for (e in 0..1) {
            val or = oRe[e]; val oi = oIm[e]
            for (k in 0 until bins) {
                or[k] += (lfeR[k] * baseRe[k] - lfeI[k] * baseIm[k]) * g
                oi[k] += (lfeR[k] * baseIm[k] + lfeI[k] * baseRe[k]) * g
            }
        }
        autoRoom = 0.12f
    }

    private fun speaker(c: Int, az: Float, g: Float) {
        val a = Hrtf.wrap360(az)
        val i0 = a.toInt().let { if (it >= 360) 0 else it }
        val i1 = if (i0 == 359) 0 else i0 + 1
        val f = a - i0
        val xr = sRe[c]; val xi = sIm[c]
        val hRe = hrtf.reData; val hIm = hrtf.imData
        val nBins = bins
        for (e in 0..1) {
            val p0 = (e * 360 + i0) * nBins; val p1 = (e * 360 + i1) * nBins
            val r = oRe[e]; val im = oIm[e]
            for (k in 0 until nBins) {
                val hr = hRe[p0 + k] + (hRe[p1 + k] - hRe[p0 + k]) * f
                val hi = hIm[p0 + k] + (hIm[p1 + k] - hIm[p0 + k]) * f
                val xrk = xr[k]; val xik = xi[k]
                r[k] += g * (xrk * hr - xik * hi)
                im[k] += g * (xrk * hi + xik * hr)
            }
        }
    }

    /** Learns (while facing forward and audio is active) an EQ making output tone match the original. */
    private fun timbreLock(ch: Int, adapt: Boolean) {
        if (!adapt) return
        var all = 0.0; var bass = 0.0
        for (k in 0 until bins) {
            var ein = sRe[0][k] * sRe[0][k] + sIm[0][k] * sIm[0][k] + sRe[1][k] * sRe[1][k] + sIm[1][k] * sIm[1][k]
            if (ch >= 6) for (c in 2 until ch) ein += 0.5f * (sRe[c][k] * sRe[c][k] + sIm[c][k] * sIm[c][k])
            all += ein
            if (k * binHz < 200f) bass += ein
        }
        // Freeze timbre lock during digital silence so quiet gaps don't decay the learned EQ.
        if (all < 1e-12) return
        bassShare += (bass / all - bassShare) * 0.002

        val a = lockAlpha; val b = 1f - a
        for (k in 0 until bins) {
            var ein = sRe[0][k] * sRe[0][k] + sIm[0][k] * sIm[0][k] + sRe[1][k] * sRe[1][k] + sIm[1][k] * sIm[1][k]
            if (ch >= 6) for (c in 2 until ch) ein += 0.5f * (sRe[c][k] * sRe[c][k] + sIm[c][k] * sIm[c][k])
            val eout = oRe[0][k] * oRe[0][k] + oIm[0][k] * oIm[0][k] + oRe[1][k] * oRe[1][k] + oIm[1][k] * oIm[1][k]
            eIn[k] = a * eIn[k] + b * ein
            eOut[k] = a * eOut[k] + b * eout
        }
        lockWarm++
        if (lockWarm < 20) return
        for (k in 0 until bins) { cumIn[k + 1] = cumIn[k] + eIn[k]; cumOut[k + 1] = cumOut[k] + eOut[k] }
        for (k in 0 until bins) {
            val w = max(1, (k * 0.12f).toInt())          // ~1/3 octave
            val lo = max(0, k - w); val hi = min(bins, k + w + 1)
            val ei = cumIn[hi] - cumIn[lo]; val eo = cumOut[hi] - cumOut[lo]
            if (eo < 1e-14 || ei < 1e-14) continue
            val target = sqrt(ei / eo).toFloat().coerceIn(0.5f, 2f)
            lockGain[k] += (target - lockGain[k]) * 0.15f
        }
    }

    /** Applies the timbre lock and swaps the rendered bass for the original (time-aligned) bass. */
    private fun bassBypass(ch: Int) {
        val oReL = oRe[0]; val oImL = oIm[0]; val oReR = oRe[1]; val oImR = oIm[1]
        for (k in 0 until bins) {
            val g = lockGain[k]
            val w = renderWeight[k]
            if (w >= 1f) {
                oReL[k] *= g; oImL[k] *= g
                oReR[k] *= g; oImR[k] *= g
                continue
            }
            var xl = sRe[0][k]; var yl = sIm[0][k]; var xr = sRe[1][k]; var yr = sIm[1][k]
            if (ch >= 6) {
                val cr = (sRe[2][k] + sRe[3][k]) * 0.7071f; val ci = (sIm[2][k] + sIm[3][k]) * 0.7071f
                xl += cr + 0.7071f * sRe[4][k]; yl += ci + 0.7071f * sIm[4][k]
                xr += cr + 0.7071f * sRe[5][k]; yr += ci + 0.7071f * sIm[5][k]
                if (ch >= 8) {
                    xl += 0.7071f * sRe[6][k]; yl += 0.7071f * sIm[6][k]
                    xr += 0.7071f * sRe[7][k]; yr += 0.7071f * sIm[7][k]
                }
            }
            val br = baseRe[k]; val bi = baseIm[k]
            val lr = xl * br - yl * bi; val li = xl * bi + yl * br
            val rr = xr * br - yr * bi; val ri = xr * bi + yr * br
            val gw = g * w; val bw = 1f - w
            oReL[k] = oReL[k] * gw + lr * bw; oImL[k] = oImL[k] * gw + li * bw
            oReR[k] = oReR[k] * gw + rr * bw; oImR[k] = oImR[k] * gw + ri * bw
        }
    }

    private fun synthesize() {
        val lr = oRe[0]; val li = oIm[0]; val rr = oRe[1]; val ri = oIm[1]
        val re = bRe; val im = bIm
        for (k in 0 until bins) { re[k] = lr[k] - ri[k]; im[k] = li[k] + rr[k] }
        val half = fftSize / 2
        for (k in 1 until half) {
            val n = fftSize - k
            re[n] = lr[k] + ri[k]; im[n] = -li[k] + rr[k]
        }
        fft.transform(re, im, inverse = true)
        val oL = ola[0]; val oR = ola[1]
        val win = window; val sc = outScale
        for (i in 0 until fftSize) {
            val w = win[i] * sc
            oL[i] += re[i] * w; oR[i] += im[i] * w
        }
    }

    /** Look-ahead peak limiter with O(1) fast path when below ceiling + smooth 10 ms start fade-in. */
    private fun limit(out: FloatArray) {
        val lg = laGain; val ll = laL; val lr = laR
        for (i in 0 until hop) {
            val l = dryL[i] * HEADROOM; val r = dryR[i] * HEADROOM
            val peak = max(abs(l), abs(r))
            val prevG = lg[laPos]
            val newG = if (peak > CEILING) CEILING / peak else 1f
            if (prevG < 1f) laActiveCount--
            if (newG < 1f) laActiveCount++
            lg[laPos] = newG

            val target = if (laActiveCount == 0) {
                1f
            } else {
                var m = 1f
                for (j in 0 until LOOKAHEAD) { val gj = lg[j]; if (gj < m) m = gj }
                m
            }
            limGain = if (target < limGain) {
                target + (limGain - target) * limAttack
            } else if (limGain < 0.99999f) {
                target + (limGain - target) * limRelease
            } else {
                1f
            }

            val ol = ll[laPos]; val orr = lr[laPos]
            ll[laPos] = l; lr[laPos] = r
            if (++laPos == LOOKAHEAD) laPos = 0

            val gain = if (fadePos < fadeLen) {
                val t = fadePos.toFloat() / fadeLen
                fadePos++
                limGain * t * t * (3f - 2f * t)
            } else limGain

            out[2 * i] = (ol * gain).coerceIn(-1f, 1f)
            out[2 * i + 1] = (orr * gain).coerceIn(-1f, 1f)
        }
    }

    private fun meter(input: FloatArray, channels: Int, ch: Int) {
        val acc = meterAcc; acc.fill(0f)
        for (i in 0 until hop) {
            val base = i * channels
            if (ch >= 6) for (c in 0 until ch) { val v = input[base + c]; acc[c] += v * v }
            else {
                val l = input[base]; val r = input[base + 1]
                acc[0] += l * l; acc[1] += r * r
                val m = (l + r) * 0.5f; val s = (l - r) * 0.5f
                acc[2] += m * m; acc[4] += s * s; acc[5] += s * s
            }
        }
        val invHop = 1f / hop
        for (c in 0 until 8) {
            val v = (sqrt(acc[c] * invHop) * 4f).coerceAtMost(1f)
            levels[c] = if (v > levels[c]) v else levels[c] * 0.93f + v * 0.07f
        }
    }

    companion object {
        const val FFT_SIZE = 512
        const val MAX_CH = 8
        private const val LOOKAHEAD = 48
        private const val HEADROOM = 0.89f      // -1 dB
        private const val CEILING = 0.97f

        private fun smooth(x: Float): Float { val t = x.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

        /** Wraps angle into (-180, +180] for forward-facing check. */
        private fun wrapSigned(deg: Float): Float {
            var x = (deg + 180f) % 360f
            if (x <= 0f) x += 360f
            return x - 180f
        }
    }
}
