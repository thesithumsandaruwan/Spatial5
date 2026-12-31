package dev.spatial5.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.spatial5.dsp.BinauralRenderer
import dev.spatial5.dsp.Hrtf
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Captures the audio of the configured apps (whose own output is muted by [SpatialEffectManager]),
 * renders it binaurally with head tracking and plays it on our own track.
 *
 * A second, silent "probe" capture listens to [probeUids] (known apps that are NOT muted). When
 * one of them turns out to be capturable while it plays, the service promotes it to 3D.
 *
 * Runs its own real-time thread; all public state is volatile and configuration updates are atomic.
 */
class ImmersiveEngine(
    private val context: Context,
    private val projection: MediaProjection,
    /** Head yaw (deg, + = left) predicted [leadSec] into the future. */
    private val yaw: (leadSec: Double) -> Float,
) {
    /** Atomic snapshot of capture routing so the audio thread never observes a half-updated config. */
    private data class CaptureConfig(
        val uids: Set<Int> = emptySet(),
        val captureAll: Boolean = false,
        val excludeUids: Set<Int> = emptySet(),
        val forceStereo: Boolean = false,
    )

    private class CaptureHandle(val record: AudioRecord, val channels: Int, val isFloat: Boolean)

    @Volatile private var config = CaptureConfig()

    val uids: Set<Int> get() = config.uids
    val captureAll: Boolean get() = config.captureAll
    val excludeUids: Set<Int> get() = config.excludeUids
    val forceStereo: Boolean get() = config.forceStereo

    /** Atomically updates capture routing; triggers an AudioRecord rebuild only when effective config changes. */
    fun updateCapture(
        uids: Set<Int>,
        captureAll: Boolean,
        excludeUids: Set<Int>,
        forceStereo: Boolean = config.forceStereo,
    ) {
        val next = CaptureConfig(
            uids = uids.toSet(),
            captureAll = captureAll,
            excludeUids = if (captureAll) excludeUids.toSet() else emptySet(),
            forceStereo = forceStereo,
        )
        if (next != config) {
            config = next
            uidsSetMs = SystemClock.uptimeMillis()
            rebuild = true
        }
    }

    fun setForceStereo(force: Boolean) {
        val cur = config
        if (cur.forceStereo != force) updateCapture(cur.uids, cur.captureAll, cur.excludeUids, force)
    }

    /** Our own output's audio session (never muted or scanned). */
    @Volatile var trackSession = 0; private set
    @Volatile var probeUids: Set<Int> = emptySet()
        set(v) {
            val copy = v.toSet()
            if (field != copy) { field = copy; rebuildProbe = true }
        }
    @Volatile var uidsSetMs = 0L; private set

    @Volatile var autoTune = true
    /**
     * Cinema profile (movies): screen-wide front stage, dialogue pinned to the screen, effects wider
     * and further back, dry room (films carry their own acoustics), smallest safe output buffer.
     */
    @Volatile var cinema = false
    @Volatile var stageHalfWidth = 40f
    @Volatile var roomAmount = 0.2f
    /** What is actually in use (auto or manual), for the UI. */
    @Volatile var effectiveWidth = 40f; private set
    @Volatile var effectiveRoom = 0.2f; private set

    /** Timestamp of the last REAL non-silent captured audio frame (0 if none since capture started). */
    @Volatile var lastSignalMs = 0L; private set
    @Volatile var probeSignalMs = 0L; private set
    @Volatile var captureStartedMs = 0L; private set
    @Volatile var captureChannels = 0; private set
    @Volatile var trackPlaying = false; private set
    @Volatile var latencySec = 0.16; private set
    @Volatile var surround = false; private set
    @Volatile var levels = FloatArray(8); private set

    /** True only when real audio has arrived since the current capture started. */
    val hasRealSignal get() = captureStartedMs > 0L && lastSignalMs >= captureStartedMs
    val alive get() = thread?.isAlive == true

    @Volatile private var running = false
    @Volatile private var rebuild = true
    @Volatile private var rebuildProbe = true
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var activeTrack: AudioTrack? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "immersive-audio").apply { start() }
    }

    /** Unblocks any active I/O and stops the audio thread quickly (never hangs the caller). */
    fun stop() {
        running = false
        val t = thread
        t?.interrupt()
        try { activeRecord?.stop() } catch (_: Throwable) {}
        try { activeTrack?.pause(); activeTrack?.flush() } catch (_: Throwable) {}
        try { t?.join(300) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        thread = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val sr = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC).takeIf { it in 32000..96000 } ?: 48000
        val fft = BinauralRenderer.FFT_SIZE
        val hrtf = try { Hrtf.build(context.assets.open("hrtf_kemar.bin"), fft, sr) } catch (t: Throwable) {
            Log.w(TAG, "HRTF asset missing, using model", t); Hrtf.build(null, fft, sr)
        }
        val renderer = BinauralRenderer(sr, hrtf)
        levels = renderer.levels
        val hop = renderer.hop
        val track = buildTrack(sr)
        activeTrack = track
        trackSession = track.audioSessionId
        // Start with ~40 ms of output buffer; grow automatically if the system ever underruns.
        var bufFrames = min(track.bufferCapacityInFrames, (0.04 * sr).toInt()).coerceAtLeast(hop * 3)
        track.bufferSizeInFrames = bufFrames
        var underruns = 0
        var lastCinema = false
        var grewOnUnderrun = false
        val out = FloatArray(hop * 2)
        var input = FloatArray(hop * 2)
        var input16 = ShortArray(0)
        val probeBuf = FloatArray(4096)
        val probeBuf16 = ShortArray(4096)
        var handle: CaptureHandle? = null
        var probe: CaptureHandle? = null
        var written = 0L
        var tsBadStreak = 0
        var idleSinceMs = 0L
        var filled = 0
        val ts = AudioTimestamp()
        var lastCheck = 0L

        fun sleepTrack(now: Long) {
            if (!trackPlaying) return
            try { track.pause(); track.flush(); track.stop() } catch (_: Throwable) {}
            trackPlaying = false
            written = 0L
            tsBadStreak = 0
            lastCheck = now
        }

        try {
            while (running) {
                if (rebuildProbe) {
                    rebuildProbe = false
                    probe?.let { safeStop(it.record) }; probe = null
                    val set = probeUids
                    if (set.isNotEmpty()) probe = buildRecord(set, emptySet(), sr, stereoOnly = true)
                }
                probe?.let { p ->
                    val audible = if (p.isFloat) {
                        val n = p.record.read(probeBuf, 0, probeBuf.size, AudioRecord.READ_NON_BLOCKING)
                        var hit = false
                        for (i in 0 until max(0, n)) if (abs(probeBuf[i]) > 1e-5f) { hit = true; break }
                        hit
                    } else {
                        val n = p.record.read(probeBuf16, 0, probeBuf16.size, AudioRecord.READ_NON_BLOCKING)
                        var hit = false
                        for (i in 0 until max(0, n)) if (abs(probeBuf16[i].toInt()) > 1) { hit = true; break }
                        hit
                    }
                    if (audible) probeSignalMs = SystemClock.uptimeMillis()
                }
                if (rebuild) {
                    rebuild = false
                    handle?.let { safeStop(it.record) }; handle = null; activeRecord = null
                    captureChannels = 0
                    filled = 0
                    val cfg = config
                    if (cfg.uids.isNotEmpty() || cfg.captureAll) {
                        val built = buildRecord(
                            if (cfg.captureAll) emptySet() else cfg.uids,
                            cfg.excludeUids,
                            sr,
                            stereoOnly = cfg.forceStereo,
                        )
                        handle = built
                        if (built != null) {
                            activeRecord = built.record
                            input = FloatArray(hop * built.channels)
                            if (!built.isFloat) input16 = ShortArray(hop * built.channels)
                            captureChannels = built.channels
                            val now = SystemClock.uptimeMillis()
                            captureStartedMs = now
                            idleSinceMs = now
                            // Never fake-set lastSignalMs to now: wait for real non-zero audio samples!
                            lastSignalMs = 0L
                            renderer.reset()
                        }
                    }
                }
                val h = handle
                if (h == null) {
                    sleepTrack(SystemClock.uptimeMillis())
                    if (!sleepQuietly(if (probe != null) 20 else 50)) break
                    continue
                }
                val nowPre = SystemClock.uptimeMillis()
                // When silent > 1 s, poll non-blocking so rebuild/probe/stop react within 6 ms instead of stalling.
                val silentLong = nowPre - idleSinceMs > 1000
                val readMode = if (silentLong) AudioRecord.READ_NON_BLOCKING else AudioRecord.READ_BLOCKING
                val want = input.size - filled
                val n = if (h.isFloat) {
                    h.record.read(input, filled, want, readMode)
                } else {
                    val m = h.record.read(input16, filled, want, readMode)
                    if (m > 0) for (i in filled until filled + m) input[i] = input16[i] * PCM16_SCALE
                    m
                }
                if (n < 0) {
                    filled = 0
                    if (!running) break
                    rebuild = true
                    if (!sleepQuietly(5)) break
                    continue
                }
                filled += n
                if (filled < input.size) {
                    if (silentLong && nowPre - idleSinceMs > 8000) {
                        sleepTrack(nowPre)
                        renderer.reset()
                    }
                    if (!sleepQuietly(if (silentLong) 6 else 5)) break
                    continue
                }
                filled = 0

                var peak = 0f
                for (i in input.indices) { val a = abs(input[i]); if (a > peak) peak = a }
                val now = SystemClock.uptimeMillis()
                if (peak > 1e-6f) {
                    lastSignalMs = now
                    idleSinceMs = now
                }
                // Only stop our output after a long silence: short gaps between songs keep everything
                // running (no restart glitch, no re-measuring latency, tuning state kept).
                if (now - idleSinceMs > 8000) {
                    if (trackPlaying) {
                        sleepTrack(now)
                        renderer.reset()
                    }
                    continue
                }
                if (!trackPlaying) {
                    track.play()
                    trackPlaying = true
                    written = 0L
                    tsBadStreak = 0
                }

                val cine = cinema
                if (cine != lastCinema) {
                    lastCinema = cine
                    if (cine && !grewOnUnderrun) {   // lower delay for lip-sync, unless this phone already needed more
                        bufFrames = min(bufFrames, (0.03 * sr).toInt()).coerceAtLeast(hop * 3)
                        track.bufferSizeInFrames = bufFrames
                    }
                }
                val g = 0.004f                                   // ~0.7 s glide: profile changes never jump
                renderer.ambienceAzimuth += ((if (cine) 120f else 110f) - renderer.ambienceAzimuth) * g
                renderer.separation += ((if (cine) 0.95f else 0.8f) - renderer.separation) * g
                renderer.dialogueLock += ((if (cine) 1f else 0f) - renderer.dialogueLock) * g
                if (cine) {
                    renderer.stageHalfWidth += (45f - renderer.stageHalfWidth) * g
                    renderer.roomAmount += (0.08f - renderer.roomAmount) * g
                } else if (autoTune) {
                    renderer.stageHalfWidth += (renderer.autoWidth - renderer.stageHalfWidth) * 0.002f
                    renderer.roomAmount += (renderer.autoRoom - renderer.roomAmount) * 0.002f
                } else {
                    renderer.stageHalfWidth = stageHalfWidth
                    renderer.roomAmount = roomAmount
                }
                effectiveWidth = renderer.stageHalfWidth; effectiveRoom = renderer.roomAmount
                val lead = latencySec + (renderer.latencyFrames + hop) / sr.toDouble()
                renderer.process(input, h.channels, yaw(lead), out)
                surround = renderer.surround
                val wrote = track.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
                if (wrote > 0) written += wrote / 2 else if (wrote < 0 && !running) break

                if (now - lastCheck > 500) {
                    lastCheck = now
                    val u = track.underrunCount
                    if (u > underruns && bufFrames < track.bufferCapacityInFrames) {
                        bufFrames = min(track.bufferCapacityInFrames, bufFrames + (0.02 * sr).toInt())
                        track.bufferSizeInFrames = bufFrames
                        grewOnUnderrun = true
                        Log.i(TAG, "underrun: output buffer now ${bufFrames * 1000 / sr} ms")
                    }
                    underruns = u
                    if (track.getTimestamp(ts)) {
                        val played = ts.framePosition + (System.nanoTime() - ts.nanoTime) * sr / 1_000_000_000L
                        val l = (written - played).toDouble() / sr
                        if (l in 0.0..1.0) {
                            latencySec = latencySec * 0.7 + l * 0.3
                            tsBadStreak = 0
                        } else if (++tsBadStreak >= 3) {
                            // Some HALs don't reset AudioTimestamp.framePosition after stop/flush: resync.
                            written = played + bufFrames
                            tsBadStreak = 0
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running) Log.e(TAG, "audio loop failed", t)
        } finally {
            activeRecord = null
            activeTrack = null
            handle?.let { safeStop(it.record) }
            probe?.let { safeStop(it.record) }
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
            trackPlaying = false; captureChannels = 0
        }
    }

    private fun sleepQuietly(ms: Long): Boolean = try {
        Thread.sleep(ms); running
    } catch (_: InterruptedException) {
        false
    }

    private fun buildTrack(sr: Int): AudioTrack {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sr)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)   // never re-capture ourselves
                    .build()
            )
            .setAudioFormat(fmt)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(min * 2, (0.25 * sr).toInt() * 2 * 4))      // capacity 250 ms
            .build()
    }

    /** Tries 8-channel (7.1), then 6-channel, then stereo PCM_FLOAT, with a stereo PCM_16BIT fallback. */
    @SuppressLint("MissingPermission")
    private fun buildRecord(set: Set<Int>, exclude: Set<Int>, sr: Int, stereoOnly: Boolean): CaptureHandle? {
        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(projection).apply {
                if (set.isEmpty()) {
                    // Everything that plays media (our own track is excluded by its capture policy).
                    addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    addMatchingUsage(AudioAttributes.USAGE_GAME)
                    addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    exclude.forEach { if (it > 0) excludeUid(it) }
                } else set.forEach { addMatchingUid(it) }
            }.build()
        } catch (t: Throwable) {
            Log.w(TAG, "capture config failed: $t")
            return null
        }

        val minStereoFloat = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val layouts = if (stereoOnly) intArrayOf(2) else intArrayOf(8, 6, 2)
        for (ch in layouts) {
            try {
                val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sr).apply {
                    if (ch == 2) setChannelMask(AudioFormat.CHANNEL_IN_STEREO) else setChannelIndexMask((1 shl ch) - 1)
                }.build()
                val rec = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setAudioPlaybackCaptureConfig(config)
                    .setBufferSizeInBytes(max(minStereoFloat * ch, (0.2 * sr).toInt() * ch * 4))   // 200 ms: no overruns
                    .build()
                if (rec.state != AudioRecord.STATE_INITIALIZED || rec.channelCount != ch) { rec.release(); continue }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { rec.release(); continue }
                log(if (set.isEmpty()) "capture $ch ch: all media" else "capture $ch ch: uids $set")
                return CaptureHandle(rec, ch, isFloat = true)
            } catch (t: Throwable) {
                Log.i(TAG, "$ch-channel float capture unavailable: $t")
            }
        }
        // Fallback for devices whose playback-capture HAL only supports 16-bit PCM stereo.
        try {
            val min16 = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sr)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(max(min16 * 2, (0.2 * sr).toInt() * 2 * 2))
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED && rec.channelCount == 2) {
                rec.startRecording()
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    log(if (set.isEmpty()) "capture 2 ch (16-bit): all media" else "capture 2 ch (16-bit): uids $set")
                    return CaptureHandle(rec, 2, isFloat = false)
                }
            }
            rec.release()
        } catch (t: Throwable) {
            log("capture failed: ${t.javaClass.simpleName} ${t.message?.take(50) ?: ""}")
        }
        return null
    }

    /**
     * Which app (uid) is producing the audio we hear? Short test captures (~0.2 s): each group in
     * order (e.g. last identified app, known players, everything else) as a whole, then a binary
     * search inside the first audible group. Usually 1-4 tests. Null if no candidate is audible
     * (app not listed, or it forbids capture). Blocking; call from a background thread.
     */
    fun identifyUid(groups: List<List<Int>>): Int? {
        if (!running || Thread.currentThread().isInterrupted) return null
        val sr = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC).takeIf { it in 32000..96000 } ?: 48000
        var tests = 0
        fun audible(set: List<Int>): Boolean {
            if (!running || Thread.currentThread().isInterrupted) return false
            tests++
            val h = buildRecord(set.toSet(), emptySet(), sr, stereoOnly = true) ?: return false
            try {
                val buf = if (h.isFloat) FloatArray(2048) else null
                val buf16 = if (!h.isFloat) ShortArray(2048) else null
                val end = SystemClock.uptimeMillis() + 220
                while (running && !Thread.currentThread().isInterrupted && SystemClock.uptimeMillis() < end) {
                    if (buf != null) {
                        val n = h.record.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                        for (i in 0 until max(0, n)) if (abs(buf[i]) > 1e-5f) return true
                    } else if (buf16 != null) {
                        val n = h.record.read(buf16, 0, buf16.size, AudioRecord.READ_NON_BLOCKING)
                        for (i in 0 until max(0, n)) if (abs(buf16[i].toInt()) > 1) return true
                    }
                    try { Thread.sleep(15) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
                }
                return false
            } finally { safeStop(h.record) }
        }
        for (g in groups) {
            if (!running || Thread.currentThread().isInterrupted) return null
            if (g.isEmpty() || !audible(g)) continue
            var set = g
            while (set.size > 1) {
                if (!running || Thread.currentThread().isInterrupted) return null
                val half = set.subList(0, set.size / 2)
                set = if (audible(half)) half else set.subList(set.size / 2, set.size)
            }
            log("identify: uid ${set[0]} in $tests tests")
            return set[0]
        }
        log("identify: none of ${groups.sumOf { it.size }} apps audible ($tests tests)")
        return null
    }

    /** Recent capture events, for diagnostics. */
    private val events = ArrayDeque<String>()
    val eventLog: String get() = synchronized(events) { events.joinToString(" | ") }
    fun log(msg: String) = synchronized(events) {
        events.addLast(msg); while (events.size > 6) events.removeFirst()
        Log.i(TAG, msg)
    }

    private fun safeStop(r: AudioRecord) {
        try { r.stop() } catch (_: Throwable) {}
        try { r.release() } catch (_: Throwable) {}
    }

    private companion object {
        const val TAG = "Immersive"
        const val PCM16_SCALE = 1f / 32768f
    }
}
