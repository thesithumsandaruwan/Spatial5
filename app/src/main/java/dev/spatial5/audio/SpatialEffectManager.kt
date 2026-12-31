package dev.spatial5.audio

import android.media.audiofx.DynamicsProcessing
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs

/**
 * Owns one [DynamicsProcessing] instance per player audio session. Each session is either
 *  - [Mode.MUTE]: silenced, because the immersive engine re-renders that app's audio, or
 *  - [Mode.SHAPE]: "light" head tracking done in place with per-ear EQ (zero added latency).
 * Session 0 (global output mix) can be shaped in light-only setups. Tracker thread only.
 *
 * Optimised for minimal audioserver Binder IPC: disabled slots receive zero parameter pushes,
 * EqBand instances are reused (zero allocations), and steady updates are throttled to <= 50 Hz.
 */
class SpatialEffectManager(private val model: HeadShadowModel = HeadShadowModel()) {
    enum class Mode { SHAPE, MUTE }

    private class Slot(val mode: Mode, val dp: DynamicsProcessing, var enabled: Boolean, var synced: Boolean)

    private val slots = HashMap<Int, Slot>()
    private val gain = FloatArray(CHANNELS)
    private val bands = Array(CHANNELS) { FloatArray(model.bandCount) }
    private val applied = Array(CHANNELS) { FloatArray(model.bandCount) { Float.NaN } }
    private val appliedGain = FloatArray(CHANNELS) { Float.NaN }
    private val gainDirty = BooleanArray(CHANNELS)
    private val bandDirty = Array(CHANNELS) { BooleanArray(model.bandCount) }
    private val eqBands = Array(CHANNELS) {
        Array(model.bandCount) { b -> DynamicsProcessing.EqBand(true, model.bandCutoffs[b], 0f) }
    }
    private var azimuth = 0.0
    private var strength = 0.6
    private var lastPushMs = 0L

    fun modeOf(session: Int): Mode? = slots[session]?.mode

    /** Enables/bypasses an attached effect without tearing it down (no audio-chain reconfiguration, no glitch). */
    fun setEnabled(session: Int, on: Boolean) {
        val slot = slots[session] ?: return
        if (slot.enabled == on) return
        try {
            if (on && slot.mode == Mode.SHAPE && !slot.synced) {
                // Push up-to-date parameters before un-bypassing so the effect activates cleanly.
                pushSlotFull(slot)
                slot.synced = true
            }
            slot.dp.enabled = on
            slot.enabled = on
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot toggle session $session: $t")
        }
    }

    fun isAttached(session: Int) = slots.containsKey(session)

    /**
     * Makes the attached effects match [wanted] (session -> mode). [initiallyDisabled] sessions
     * are created bypassed to avoid any attach pop. Returns sessions that failed.
     */
    fun apply(wanted: Map<Int, Mode>, initiallyDisabled: Set<Int> = emptySet()): Set<Int> {
        val toRemove = slots.keys.filter { wanted[it] != slots[it]?.mode }
        for (id in toRemove) slots.remove(id)?.let { release(it.dp) }
        val failed = HashSet<Int>()
        var addedShape = false
        for ((id, mode) in wanted) {
            if (slots.containsKey(id)) continue
            val enableNow = id !in initiallyDisabled
            val dp = create(id, mode, enableNow)
            if (dp == null) failed += id
            else {
                slots[id] = Slot(mode, dp, enabled = enableNow, synced = false)
                if (mode == Mode.SHAPE && enableNow) addedShape = true
            }
        }
        if (addedShape) {
            invalidate()
            push(force = true)
        }
        return failed
    }

    private fun create(session: Int, mode: Mode, enableNow: Boolean): DynamicsProcessing? = try {
        val builder = if (mode == Mode.MUTE) {
            DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, CHANNELS,
                false, 0, false, 0, false, 0, false)
        } else {
            val eq = DynamicsProcessing.Eq(true, true, model.bandCount)
            for (b in 0 until model.bandCount) {
                eq.getBand(b).apply { isEnabled = true; cutoffFrequency = model.bandCutoffs[b]; gain = 0f }
            }
            DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, CHANNELS,
                true, model.bandCount, false, 0, false, 0, true)
                .setPreEqAllChannelsTo(eq)
                .setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1f, 0f))
        }
        val dp = DynamicsProcessing(PRIORITY, session, builder.setPreferredFrameDuration(10f).build())
        if (mode == Mode.MUTE) dp.setInputGainAllChannelsTo(MUTE_DB)
        dp.enabled = enableNow
        dp
    } catch (t: Throwable) {
        Log.w(TAG, "Cannot attach to session $session: $t")
        null
    }

    /** Updates the head-relative azimuth of the soundstage front (deg, + = left) for active SHAPE sessions. */
    fun update(azimuthDeg: Double, strength: Double) {
        val az = if (azimuthDeg.isFinite()) azimuthDeg else 0.0
        val str = if (strength.isFinite()) strength else 0.6
        val strengthChanged = abs(str - this.strength) > 1e-4
        val azDelta = abs(az - azimuth)
        if (!strengthChanged && azDelta < 0.25) return
        azimuth = az
        if (strengthChanged) { this.strength = str; invalidate() }
        // Fast path: if no SHAPE slot is currently enabled, record the pose without any Binder IPC.
        var anyActive = false
        for (slot in slots.values) {
            if (slot.mode == Mode.SHAPE) {
                if (slot.enabled) anyActive = true else slot.synced = false
            }
        }
        if (!anyActive) return
        val now = SystemClock.uptimeMillis()
        if (!strengthChanged && azDelta < 3.0 && now - lastPushMs < MIN_PUSH_MS) return
        lastPushMs = now
        push(force = strengthChanged)
    }

    private fun invalidate() {
        appliedGain.fill(Float.NaN)
        applied.forEach { it.fill(Float.NaN) }
    }

    private fun pushSlotFull(slot: Slot) {
        model.compute(azimuth, strength, gain, bands)
        for (ch in 0 until CHANNELS) {
            slot.dp.setInputGainbyChannel(ch, gain[ch])
            for (b in 0 until model.bandCount) {
                val band = eqBands[ch][b]
                band.gain = bands[ch][b]
                slot.dp.setPreEqBandByChannelIndex(ch, b, band)
            }
        }
    }

    private fun push(force: Boolean) {
        var hasActive = false
        for (slot in slots.values) {
            if (slot.mode == Mode.SHAPE && slot.enabled) { hasActive = true; break }
        }
        if (!hasActive) return
        model.compute(azimuth, strength, gain, bands)
        var any = false
        for (ch in 0 until CHANNELS) {
            gainDirty[ch] = force || changed(appliedGain[ch], gain[ch])
            if (gainDirty[ch]) { appliedGain[ch] = gain[ch]; any = true }
            for (b in 0 until model.bandCount) {
                val d = force || changed(applied[ch][b], bands[ch][b])
                bandDirty[ch][b] = d
                if (d) { applied[ch][b] = bands[ch][b]; any = true }
            }
        }
        if (!any) return
        var dead: ArrayList<Int>? = null
        for ((id, slot) in slots) {
            if (slot.mode != Mode.SHAPE || !slot.enabled) continue
            try {
                val full = !slot.synced
                for (ch in 0 until CHANNELS) {
                    if (full || gainDirty[ch]) slot.dp.setInputGainbyChannel(ch, gain[ch])
                    for (b in 0 until model.bandCount) {
                        if (full || bandDirty[ch][b]) {
                            val band = eqBands[ch][b]
                            band.gain = bands[ch][b]
                            slot.dp.setPreEqBandByChannelIndex(ch, b, band)
                        }
                    }
                }
                slot.synced = true
            } catch (t: Throwable) {
                Log.w(TAG, "Session $id went away: $t")
                if (dead == null) dead = ArrayList(2)
                dead.add(id)
            }
        }
        dead?.forEach { id -> slots.remove(id)?.let { release(it.dp) } }
    }

    private fun changed(old: Float, new: Float) = old.isNaN() || abs(old - new) >= 0.08f

    fun releaseAll() {
        slots.values.forEach { release(it.dp) }
        slots.clear()
    }

    private fun release(dp: DynamicsProcessing) = try { dp.release() } catch (_: Throwable) {}

    private companion object {
        const val TAG = "SpatialEffect"
        const val CHANNELS = 2
        const val PRIORITY = 1000
        const val MUTE_DB = -120f
        const val MIN_PUSH_MS = 20L          // <= 50 Hz audioserver Binder IPC rate
    }
}
