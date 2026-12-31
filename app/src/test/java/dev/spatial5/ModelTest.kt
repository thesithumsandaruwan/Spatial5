package dev.spatial5

import dev.spatial5.audio.HeadShadowModel
import dev.spatial5.tracking.HeadPoseEngine
import dev.spatial5.tracking.OneEuroFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ModelTest {
    private val model = HeadShadowModel()
    private fun run(az: Double): Pair<FloatArray, Array<FloatArray>> {
        val g = FloatArray(2); val b = Array(2) { FloatArray(model.bandCount) }
        model.compute(az, 0.72, g, b); return g to b
    }

    @Test fun neutralAtCentre() {
        val (g, b) = run(0.0)
        g.forEach { assertEquals(0f, it, 1e-4f) }
        b.forEach { ch -> ch.forEach { assertEquals(0f, it, 1e-4f) } }
    }

    @Test fun sourceOnLeftFavoursLeftEar() {
        val (g, b) = run(30.0)
        assertTrue(g[0] > g[1])
        val hi = model.bandCount - 3
        assertTrue("high band left ${b[0][hi]} > right ${b[1][hi]}", b[0][hi] > b[1][hi] + 3)
        // Low frequencies are barely shadowed by the head.
        assertTrue(abs(b[0][0] - b[1][0]) < 1f)
    }

    @Test fun mirrorSymmetric() {
        val (gl, bl) = run(40.0); val (gr, br) = run(-40.0)
        assertEquals(gl[0], gr[1], 1e-4f)
        for (i in 0 until model.bandCount) assertEquals(bl[0][i], br[1][i], 1e-4f)
    }

    @Test fun standardModeMovesTheStageClearly() {
        val (g30, _) = run(30.0)
        assertTrue("balance at 30 deg: ${g30[0] - g30[1]} dB", g30[0] - g30[1] > 5f)
        val (g80, _) = run(80.0)
        assertTrue("saturates, never extreme: ${g80[0] - g80[1]} dB", g80[0] - g80[1] < 9.5f)
        // Scene behind you: both ears lose high frequencies.
        val g = FloatArray(2); val b = Array(2) { FloatArray(model.bandCount) }
        model.compute(160.0, 0.72, g, b)
        val hi = model.bandCount - 1
        assertTrue("rear darkening: ${b[0][hi]} / ${b[1][hi]}", b[0][hi] < -2f && b[1][hi] < -2f)
    }

    @Test fun oneEuroSettles() {
        val f = OneEuroFilter(1.0, 0.02)
        var y = 0.0
        for (i in 0..200) y = f.filter(20.0, i / 15.0)
        assertEquals(20.0, y, 0.01)
    }

    @Test fun motionModeTurnsAndRecentres() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.MOTION }
        e.onPhoneYaw(0.0)
        var t = 0.0
        repeat(5) { e.tick(t); t += 0.02 }
        e.onPhoneYaw(40.0)
        var y = 0.0
        repeat(25) { y = e.tick(t); t += 0.02 }
        assertTrue("turned: $y", y > 30)
        repeat(1500) { y = e.tick(t); t += 0.02 }
        assertTrue("recentred: $y", abs(y) < 2)
    }

    @Test fun faceLostGlidesHome() {
        val e = HeadPoseEngine()
        var t = 0.0
        repeat(10) { e.onFace(0.0, t); e.tick(t); t += 1 / 15.0 }      // looking at the screen = front
        repeat(30) { e.onFace(10.0, t); e.tick(t); t += 1 / 15.0 }
        assertTrue(e.tick(t) > 8)
        e.onFaceMissing()
        var y = 0.0
        repeat(200) { y = e.tick(t); t += 0.02 }
        assertTrue("returned: $y", abs(y) < 1)
    }

    @Test fun full360ContinuousWrapWithoutSnap() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.MOTION; autoRecenter = false }
        var t = 0.0
        e.onPhoneYaw(0.0, t)
        repeat(5) { e.tick(t); t += 0.01 }
        // Turn smoothly past 180 deg to 195 deg (= -165 deg).
        var deg = 0.0
        var prev = 0.0
        while (deg < 195.0) {
            deg += 1.5
            e.onPhoneYaw(deg, t)
            val y = e.tick(t)
            val step = abs(HeadPoseEngine.wrapDeg(y - prev))
            assertTrue("no whip-around at $deg deg (prev=$prev, y=$y, step=$step)", step < 10.0)
            prev = y
            t += 0.01
        }
        repeat(30) { e.tick(t); t += 0.01 }
        val finalYaw = e.tick(t)
        assertEquals(-165.0, finalYaw, 2.0)
    }

    @Test fun headShadowSmoothAcross180() {
        val (gPos, bPos) = run(179.0)
        val (g180, b180) = run(180.0)
        val (gNeg, bNeg) = run(-179.0)
        // Directly behind: balanced between ears, no sudden L/R jump across +-180.
        assertEquals(0f, g180[0] - g180[1], 0.05f)
        assertTrue("no L/R snap across 180: +179=${gPos[0] - gPos[1]} vs -179=${gNeg[0] - gNeg[1]}",
            abs((gPos[0] - gPos[1]) - (gNeg[0] - gNeg[1])) < 1.0f)
        val hi = model.bandCount - 1
        assertTrue("rear darkening kept at 180", b180[0][hi] < -2f && b180[1][hi] < -2f)
        assertTrue("EQ smooth across 180", abs(bPos[0][hi] - bNeg[0][hi]) < 1.0f)
    }

    @Test fun motionModeRespectsInvert() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.MOTION; autoRecenter = false; invert = true }
        var t = 0.0
        e.onPhoneYaw(0.0, t)
        repeat(5) { e.tick(t); t += 0.01 }
        e.onPhoneYaw(40.0, t)
        var y = 0.0
        repeat(40) { y = e.tick(t); t += 0.01 }
        assertEquals(-40.0, y, 2.0)
    }

    @Test fun worldAnchorTimestampSyncEliminatesPhoneTurnJump() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.FACE; worldAnchor = true; autoRecenter = false }
        var t = 1.0
        // Settle looking straight ahead with phone at 0 deg.
        repeat(30) {
            e.onPhoneYaw(0.0, t)
            e.onFace(0.0, t)
            e.tick(t)
            t += 0.01
        }
        // Frame exposed at tExpose when phone was at 0 deg and face was at 0 deg,
        // then phone turns +25 deg over the next 50 ms before ML Kit delivers that frame.
        val tExpose = t
        for (i in 1..5) {
            t += 0.01
            e.onPhoneYaw(i * 5.0, t)
            e.tick(t)
        }
        // ML Kit delivers the frame with its exposure timestamp tExpose (still face=0 relative to phone=0).
        e.onFace(0.0, tExpose)
        val y = e.tick(t)
        assertTrue("phone turn during ML inference should not jump head world yaw: got $y", abs(y) < 3.0)
    }

    @Test fun worldAnchorWithInvertCancelsPhoneRotation() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.FACE; worldAnchor = true; autoRecenter = false; invert = true }
        var t = 0.0
        e.onPhoneYaw(0.0, t)
        repeat(20) { e.onFace(0.0, t); e.tick(t); t += 0.02 }
        // User stays still in the room while rotating phone +20 deg left -> face relative to phone reads -20 deg.
        e.onPhoneYaw(20.0, t)
        var y = 0.0
        repeat(30) { e.onFace(-20.0, t); y = e.tick(t); t += 0.02 }
        assertTrue("head stayed still in room even with invert=true: got $y", abs(y) < 2.5)
    }

    @Test fun idleResetPreventsStalePoseJump() {
        val e = HeadPoseEngine().apply { mode = HeadPoseEngine.Mode.MOTION; autoRecenter = false }
        var t = 0.0
        e.onPhoneYaw(0.0, t); e.tick(t)
        t += 0.02; e.onPhoneYaw(60.0, t)
        repeat(30) { e.tick(t); t += 0.02 }
        assertTrue(e.tick(t) > 50.0)
        e.onIdle()
        t += 10.0
        e.onPhoneYaw(60.0, t)
        assertEquals(0.0, e.tick(t), 0.1)
    }
}
