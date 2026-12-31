package dev.spatial5.tracking

import kotlin.math.abs
import kotlin.math.exp

/**
 * Fuses the tracking inputs into one value: the listener's head yaw relative to the soundstage
 * (degrees, positive = head turned LEFT, wrapped continuously across (-180, +180] in 360° modes).
 * All methods must be called from the same thread.
 *
 * FACE mode: head-vs-phone yaw comes from the front camera; between frames it is extrapolated with
 *   the face's velocity. With [worldAnchor] the phone's gyro heading AT THE EXACT FRAME TIMESTAMP
 *   is added, giving the head's direction in the room: the scene stays fixed in the world even
 *   when the phone moves, with full 360° wrap and zero phantom jump when rotating the phone.
 *   Without [worldAnchor] the scene follows the screen (clamped to front hemisphere).
 * MOTION mode: the phone is assumed to move with your body (pocket / hand). Supports full 360°
 *   continuous rotation around the soundstage, with optional slow auto-recentering.
 */
class HeadPoseEngine {
    enum class Mode { FACE, MOTION }

    var mode = Mode.FACE
        set(value) { if (field != value) { field = value; resetState() } }
    var invert = false
    var autoRecenter = true
    var worldAnchor = true
        set(value) { if (field != value) { field = value; worldRefValid = false; centerValid = false } }
    /** 0 = most responsive, 1 = smoothest. */
    var smoothness = 0.5
        set(value) {
            field = value.coerceIn(0.0, 1.0)
            faceFilter.minCutoff = 2.5 - 2.0 * field      // 2.5 Hz .. 0.5 Hz
            faceFilter.beta = 0.08 - 0.06 * field
        }

    private val faceFilter = OneEuroFilter(1.5, 0.05)

    private var faceYaw = 0.0
    private var faceTime = NONE
    private var phoneYawAtFace = 0.0
    private var centerOffset = 0.0
    /** Screen-anchored mode: "front" is taken from the first face seen (camera may be off-axis, e.g. landscape). */
    private var centerValid = false

    private var phoneYaw = 0.0
    private var havePhone = false
    private var motionRef = 0.0
    private var worldRef = 0.0
    private var worldRefValid = false
    private var lastHeadWorld = 0.0

    // Timestamped phone-gyro history ring buffer so camera frames fuse with the exact phone heading
    // at frame exposure time instead of 30-80 ms later after ML Kit finishes.
    private val histTime = DoubleArray(GYRO_HIST)
    private val histYaw = DoubleArray(GYRO_HIST)
    private var histHead = 0
    private var histCount = 0

    private var output = 0.0
    private var lastTick = NONE

    var faceVisible = false
        private set

    init { smoothness = 0.5 }

    fun onFace(yawDeg: Double, timeSec: Double) {
        if (!yawDeg.isFinite()) return
        if (!faceVisible && faceTime != NONE && timeSec - faceTime > 0.5) faceFilter.reset()
        faceYaw = faceFilter.filter(yawDeg, timeSec)
        faceTime = timeSec
        phoneYawAtFace = phoneYawAt(timeSec)
        faceVisible = true
    }

    fun onFaceMissing() { faceVisible = false }

    /** Unwrapped, continuous phone yaw about the world vertical axis (degrees, + = CCW / left). */
    fun onPhoneYaw(yawDeg: Double, timeSec: Double = Double.NaN) {
        if (!yawDeg.isFinite()) return
        if (!havePhone) { havePhone = true; motionRef = yawDeg; phoneYawAtFace = yawDeg }
        phoneYaw = yawDeg
        if (timeSec.isFinite()) {
            // Keep monotonic timestamps in the ring buffer.
            if (histCount == 0 || timeSec >= histTime[(histHead - 1 + GYRO_HIST) % GYRO_HIST]) {
                histTime[histHead] = timeSec
                histYaw[histHead] = yawDeg
                histHead = (histHead + 1) % GYRO_HIST
                if (histCount < GYRO_HIST) histCount++
            }
        }
    }

    /** Linearly interpolates phone yaw at [timeSec] from the gyro history buffer. */
    private fun phoneYawAt(timeSec: Double): Double {
        if (histCount == 0 || !timeSec.isFinite()) return phoneYaw
        val oldestIdx = (histHead - histCount + GYRO_HIST) % GYRO_HIST
        val newestIdx = (histHead - 1 + GYRO_HIST) % GYRO_HIST
        if (timeSec <= histTime[oldestIdx]) return histYaw[oldestIdx]
        if (timeSec >= histTime[newestIdx]) return histYaw[newestIdx]
        // Walk backward from newest (camera delay is typically only 2-8 gyro samples back).
        var cur = newestIdx
        for (i in 1 until histCount) {
            val prev = (cur - 1 + GYRO_HIST) % GYRO_HIST
            val t0 = histTime[prev]; val t1 = histTime[cur]
            if (timeSec in t0..t1) {
                val span = t1 - t0
                val f = if (span > 1e-6) (timeSec - t0) / span else 1.0
                return histYaw[prev] + (histYaw[cur] - histYaw[prev]) * f
            }
            cur = prev
        }
        return phoneYaw
    }

    /** Re-learn "front" from the next face/pose (e.g. the phone was turned to landscape). */
    fun resetFront() { worldRefValid = false; centerValid = false }

    /** Called when tracking pauses / goes idle so resuming never jumps to a stale pose. */
    fun onIdle() {
        faceFilter.reset()
        faceTime = NONE
        faceVisible = false
        worldRefValid = false
        centerValid = false
        motionRef = phoneYaw
        output = 0.0
        lastTick = NONE
    }

    fun recenter() {
        when (mode) {
            Mode.FACE -> if (worldAnchor && havePhone) { worldRef = lastHeadWorld; worldRefValid = true }
            else { centerOffset = faceYaw; centerValid = true }
            Mode.MOTION -> motionRef = phoneYaw
        }
    }

    /** Advances the engine and returns head yaw relative to the soundstage. */
    fun tick(now: Double): Double {
        val dt = if (lastTick == NONE) 0.0 else (now - lastTick).coerceIn(0.0, 0.25)
        lastTick = now
        val rawTarget = when (mode) {
            Mode.FACE -> faceTarget(now, dt)
            Mode.MOTION -> motionTarget(dt)
        }
        val full360 = mode == Mode.MOTION || (mode == Mode.FACE && worldAnchor && havePhone)
        val target = rawTarget?.let {
            val signed = if (invert) -it else it
            if (full360) wrapDeg(signed) else signed.coerceIn(-MAX_SCREEN_YAW, MAX_SCREEN_YAW)
        }
        if (target == null) {
            // Tracking lost: glide back to the centre along the shortest arc.
            val err = wrapDeg(0.0 - output)
            output = wrapDeg(output + err * (1 - exp(-dt / 0.7)))
        } else {
            // Light final smoothing + slew limit along shortest arc so audio parameters never jump.
            val k = 1 - exp(-dt / 0.03)
            val err = wrapDeg(target - output)
            val step = (err * k).coerceIn(-MAX_SLEW * dt, MAX_SLEW * dt)
            output = wrapDeg(output + step)
        }
        if (!full360) output = output.coerceIn(-MAX_SCREEN_YAW, MAX_SCREEN_YAW)
        return output
    }

    private fun faceTarget(now: Double, dt: Double): Double? {
        if (faceTime == NONE) return null
        val since = (now - faceTime).coerceAtLeast(0.0)
        val lead = (since + CAMERA_LEAD_SEC).coerceAtMost(0.2)
        val predicted = if (faceVisible) (faceFilter.velocity * lead).coerceIn(-20.0, 20.0) else 0.0
        if (worldAnchor && havePhone) {
            // Head direction in the room = phone heading (at the frame) + head-vs-phone angle.
            val headWorld = phoneYawAtFace + faceYaw + predicted
            lastHeadWorld = headWorld
            if (!worldRefValid) { worldRef = headWorld; worldRefValid = true }
            val rel = headWorld - worldRef
            val hold = if (abs(wrapDeg(rel)) > 25) 2.5 else 0.6
            if (since > hold) return null
            if (autoRecenter && faceVisible) {
                val tau = if (abs(wrapDeg(rel)) > 50) 6.0 else 20.0
                worldRef += (headWorld - worldRef) * (1 - exp(-dt / tau))
            }
            return rel
        }
        if (!centerValid && faceVisible) { centerOffset = faceYaw; centerValid = true }
        val rel = faceYaw - centerOffset
        // Glanced away beyond the detector's range? Hold the last pose longer before giving up.
        val hold = if (abs(rel) > 25) 2.5 else 0.4
        if (since > hold) return null
        if (autoRecenter && faceVisible) centerOffset += (faceYaw - centerOffset) * (1 - exp(-dt / 40.0))
        val phoneTurn = if (havePhone) phoneYaw - phoneYawAtFace else 0.0
        return rel + predicted - phoneTurn
    }

    private fun motionTarget(dt: Double): Double? {
        if (!havePhone) return null
        if (autoRecenter) {
            val d = phoneYaw - motionRef
            // Re-centre faster after a big, sustained turn (walking around a corner).
            val tau = if (abs(d) > 60) 2.5 else 7.0
            motionRef += d * (1 - exp(-dt / tau))
        }
        return phoneYaw - motionRef
    }

    private fun resetState() {
        faceFilter.reset(); faceTime = NONE; faceVisible = false
        motionRef = phoneYaw; centerOffset = 0.0; worldRefValid = false; centerValid = false
    }

    companion object {
        private const val NONE = -1.0
        private const val GYRO_HIST = 64
        const val MAX_YAW = 180.0
        const val MAX_SCREEN_YAW = 85.0
        private const val MAX_SLEW = 400.0        // deg/s
        private const val CAMERA_LEAD_SEC = 0.04  // remaining camera ISP delay on top of measured ML Kit delay

        /** Wraps [deg] continuously into (-180, +180]. */
        fun wrapDeg(deg: Double): Double {
            var x = (deg + 180.0) % 360.0
            if (x <= 0.0) x += 360.0
            return x - 180.0
        }
    }
}
