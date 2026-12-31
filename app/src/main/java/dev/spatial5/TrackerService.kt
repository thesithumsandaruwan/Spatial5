package dev.spatial5

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.os.HandlerCompat
import androidx.lifecycle.LifecycleService
import dev.spatial5.audio.ImmersiveEngine
import dev.spatial5.audio.SessionProber
import dev.spatial5.audio.SpatialEffectManager
import dev.spatial5.audio.SpatialEffectManager.Mode
import dev.spatial5.tracking.FaceYawSource
import dev.spatial5.tracking.HeadPoseEngine
import dev.spatial5.tracking.PhoneMotionSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.exp

/**
 * Foreground service: head tracking + audio. Two audio paths:
 *  - Immersive: players' audio is captured (MediaProjection playback capture), their own output is
 *    muted, and [ImmersiveEngine] re-renders it binaurally with head tracking.
 *  - Standard: per-ear EQ shaping applied in place (fallback for DRM apps or when immersive is off).
 * Everything sleeps cleanly when nothing plays on headphones or during a phone/VoIP call.
 *
 * Threads: main = camera binding + system callbacks; "tracker" = engine, sensors, ML results,
 * effects and session bookkeeping; "immersive-audio" = real-time audio; "scan" = session prober.
 */
class TrackerService : LifecycleService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var thread: HandlerThread
    private lateinit var tracker: Handler
    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager

    private val engine = HeadPoseEngine()
    private val effects = SpatialEffectManager()
    private lateinit var face: FaceYawSource
    private lateinit var motion: PhoneMotionSource
    private val scanExec = Executors.newSingleThreadExecutor { Thread(it, "scan") }

    // Tracker-thread state.
    private class Session(val pkg: String, val uid: Int, val fromDump: Boolean, var seen: Long, val discovered: Boolean = false)
    private val sessions = HashMap<Int, Session>()
    /** Apps (by uid) whose audio is currently muted + re-rendered in 3D. Everything else is "open". */
    private val mutedUids = HashSet<Int>()
    /** Sessions found by scanning (players that don't announce themselves; uid unknown). */
    private val mutedDiscovered = LinkedHashSet<Int>()
    private val verifiedUids = HashSet<Int>()
    private val verifiedSessions = HashSet<Int>()
    private val rejectedSessions = HashSet<Int>()
    private val pendingDiscovery = HashMap<Int, Long>()
    @Volatile private var scanBusy = false
    private var lastFullScanMs = 0L
    private var lastQuickScanMs = 0L
    private var lastIdentifiedUid: Int? = null
    /** Sessions muted by fast adopt (session -> when), verified by 3D audio continuing. */
    private val adopted = HashMap<Int, Long>()
    private lateinit var prober: SessionProber
    private val failedSessions = HashSet<Int>()
    private var captureUids: Set<Int> = emptySet()
    /** Global in-place head tracking (session 0) for audio we can't re-render: unknown apps, DRM apps. */
    private var globalEngaged = false
    private var globalSupported = true
    private var strength = 0.6
    private var prevYaw = 0.0
    private var yawVel = 0.0
    private var lastTickTime = 0.0
    private var receiversRegistered = false

    // Shared state.
    @Volatile private var headphones = false
    @Volatile private var mediaPlaying = false
    @Volatile private var immersive: ImmersiveEngine? = null
    private var projection: MediaProjection? = null
    private var active = false
    /** Paused: nothing tracked, captured or muted, but the capture permission is kept (no new prompt on resume). */
    @Volatile private var paused = false
    private var cameraOn = false
    private var screenOn = true
    private var lastStatus = ""

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        audio = getSystemService(AudioManager::class.java)
        thread = HandlerThread("tracker", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        tracker = HandlerCompat.createAsync(thread.looper)
        face = FaceYawSource(this, this, { tracker.post(it) }) { yaw, frameTimeSec ->
            if (yaw != null) engine.onFace(yaw, frameTimeSec) else engine.onFaceMissing()
        }
        motion = PhoneMotionSource(this, tracker) { yaw, timeSec -> engine.onPhoneYaw(yaw, timeSec) }
        prober = SessionProber(audio)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        headphones = headphonesConnected()
        mediaPlaying = somethingPlaying()

        createChannel()
        goForeground(withProjection = false)
        applyPrefs()

        prefs.sp.registerOnSharedPreferenceChangeListener(prefListener)
        ContextCompat.registerReceiver(this, sessionReceiver, IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiversRegistered = true
        audio.registerAudioPlaybackCallback(playbackCallback, main)
        audio.registerAudioDeviceCallback(deviceCallback, main)
        displays.registerDisplayListener(displayListener, main)

        LiveState.running = true
        LiveState.paused = false
        LiveState.immersiveLost = false
        evaluate()
        main.post(heartbeat)
        tracker.post(watchdog)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_RECENTER -> tracker.post { engine.recenter() }
            ACTION_REFRESH_AUDIO -> tracker.post { refreshAudio() }
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_RELOAD -> {
                // Reload permissions / FGS type / prefs without altering paused state.
                goForeground(withProjection = projection != null)
                applyPrefs()
                evaluate()
            }
            ACTION_REFRESH -> {
                goForeground(withProjection = projection != null)
                setPaused(false)
            }
            ACTION_PROJECTION -> {
                paused = false; LiveState.paused = false
                val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
                if (code == Activity.RESULT_OK && data != null) startImmersive(code, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun setPaused(p: Boolean) {
        paused = p; LiveState.paused = p
        tracker.post { reconcile() }
        lastStatus = ""                       // force a notification refresh (actions change)
        evaluate()
    }

    private val displays by lazy { getSystemService(android.hardware.display.DisplayManager::class.java) }

    /** Landscape = the screen is wider than tall right now (also when a video app forces it with auto-rotate off). */
    private fun landscape(): Boolean {
        val d = displays.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return false
        @Suppress("DEPRECATION") val m = android.util.DisplayMetrics().also { d.getRealMetrics(it) }
        return m.widthPixels > m.heightPixels
    }

    private fun cinemaActive() = when (prefs.movieMode) {
        Prefs.MOVIE_ON -> true
        Prefs.MOVIE_OFF -> false
        else -> landscape()
    }

    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            if (id == android.view.Display.DEFAULT_DISPLAY && cinemaActive() != LiveState.cinema) applyPrefs()
        }
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
    }

    override fun onDestroy() {
        try { displays.unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        main.removeCallbacksAndMessages(null)
        try { prefs.sp.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (_: Throwable) {}
        if (receiversRegistered) {
            receiversRegistered = false
            try { unregisterReceiver(sessionReceiver) } catch (_: Throwable) {}
            try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        }
        try { audio.unregisterAudioPlaybackCallback(playbackCallback) } catch (_: Throwable) {}
        try { audio.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Throwable) {}
        prober.cancel()
        face.close()
        stopImmersive()
        scanExec.shutdownNow()
        tracker.removeCallbacksAndMessages(null)
        val latch = CountDownLatch(1)
        val posted = tracker.post {
            motion.stop()
            effects.releaseAll()          // un-mutes every player synchronously before restart can happen
            latch.countDown()
        }
        if (posted) {
            try { latch.await(250, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
        thread.quitSafely()
        LiveState.clear()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- immersive audio

    private fun startImmersive(code: Int, data: Intent) {
        stopImmersive()
        val fgsType = goForeground(withProjection = true)
        if (fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION == 0) {
            Log.e(TAG, "MEDIA_PROJECTION foreground service type was refused (got $fgsType)")
            goForeground(withProjection = false)
            evaluate()
            return
        }
        val p = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        } catch (t: Throwable) { Log.e(TAG, "projection refused", t); null }
        if (p == null) {
            goForeground(withProjection = false)
            evaluate()
            return
        }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    if (projection === p) {
                        LiveState.immersiveLost = true
                        stopImmersive()
                        goForeground(withProjection = false)
                        lastStatus = ""
                        evaluate()
                    }
                }
            }
        }, main)
        projection = p
        LiveState.immersiveLost = false
        prober.resetCancel()
        val e = ImmersiveEngine(this, p) { lead -> LiveState.predictedYaw(lead) }
        e.stageHalfWidth = prefs.stageHalfWidthDeg
        e.roomAmount = prefs.room / 100f
        e.autoTune = prefs.autoTune
        e.cinema = cinemaActive()
        immersive = e
        e.start()
        LiveState.immersiveRunning = true
        tracker.post {
            // Re-queue known active sessions for immediate 3D handoff.
            sessions.values.forEach { if (it.uid > 0 && it.pkg !in prefs.blocked) mutedUids += it.uid }
            reconcile()
        }
        evaluate()
    }

    private fun stopImmersive() {
        val e = immersive
        val pr = projection
        if (e == null && pr == null) return
        immersive = null
        projection = null
        LiveState.immersiveRunning = false
        prober.cancel()
        e?.stop()
        if (pr != null) { try { pr.stop() } catch (_: Throwable) {} }
        tracker.post {
            adopted.clear()
            pendingDiscovery.clear()
            reconcile()
        }
    }

    /**
     * Decides what every app gets. Tracker thread.
     *  - Immersive on: muted apps are re-rendered in 3D. Known apps (announced session) are captured
     *    by uid; players found by session scan force "capture all media", excluding every known
     *    un-muted app so nothing is ever heard twice.
     *  - Everything not re-rendered gets the global in-place effect while headphones + media are active
     *    (bypassed, not destroyed, when idle: no glitches, and never runs on phone speakers).
     *  - Immersive off: global in-place effect while playing on headphones.
     */
    private fun reconcile() {
        val e = immersive
        if (paused) {
            effects.apply(emptyMap())                 // un-mute every app, no global effect
            e?.updateCapture(emptySet(), captureAll = false, excludeUids = emptySet())
            e?.probeUids = emptySet()
            captureUids = emptySet()
            LiveState.sessions = ""
            return
        }
        val immersiveOn = e != null && prefs.immersive && headphones
        if (!immersiveOn) { mutedUids.clear(); mutedDiscovered.clear(); adopted.clear() }
        val wanted = HashMap<Int, Mode>()
        val capture = HashSet<Int>()
        val open = HashSet<Int>()
        if (globalSupported) wanted[0] = Mode.SHAPE
        for ((id, s) in sessions) {
            if (id in failedSessions) continue
            val muted = immersiveOn && ((s.uid > 0 && s.uid in mutedUids) || (s.discovered && id in mutedDiscovered))
            if (muted) { wanted[id] = Mode.MUTE; if (s.uid > 0) capture += s.uid }
            else {
                if (immersiveOn && s.uid > 0) open += s.uid
                if (!globalSupported && !s.discovered && headphones) wanted[id] = Mode.SHAPE
            }
        }
        val wantGlobalNow = headphones && mediaPlaying && (!immersiveOn || globalEngaged)
        val initDisabled = if (globalSupported && !wantGlobalNow) setOf(0) else emptySet()
        val failed = effects.apply(wanted, initiallyDisabled = initDisabled).toMutableSet()
        if (0 in failed) { globalSupported = false; failed.remove(0); reconcile(); return }
        failedSessions += failed
        effects.setEnabled(0, wantGlobalNow)
        // Only capture apps whose mute actually took effect, so nothing is ever heard twice.
        val muted = capture.filterTo(HashSet()) { uid -> sessions.any { (id, s) -> s.uid == uid && effects.modeOf(id) == Mode.MUTE } }
        val anyDiscovered = mutedDiscovered.any { effects.modeOf(it) == Mode.MUTE }
        captureUids = if (anyDiscovered) muted + setOf(-1) else muted
        val openOnly = if (immersiveOn) open - muted else emptySet()
        e?.updateCapture(
            uids = if (immersiveOn) muted else emptySet(),
            captureAll = immersiveOn && anyDiscovered,
            excludeUids = openOnly,
        )
        e?.probeUids = openOnly
        LiveState.sessions = describe()
    }

    private fun describe(): String {
        val lines = sessions.entries.map { (id, s) ->
            val name = if (s.discovered && s.uid <= 0) "Other player" else appLabel(s.pkg)
            when {
                id in failedSessions -> "$name\tUnavailable"
                effects.modeOf(id) == Mode.MUTE -> "$name\t3D"
                s.discovered && s.uid <= 0 -> ""
                else -> "$name\tStandard"
            }
        }.filter { it.isNotEmpty() }.distinct().toMutableList()
        if (globalEngaged || immersive == null || !prefs.immersive) lines += "Other apps\tStandard"
        return lines.joinToString("\n")
    }

    private val labels = HashMap<String, String>()
    private fun appLabel(pkg: String): String = labels.getOrPut(pkg) {
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
        catch (_: Throwable) { pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() } }
    }

    /**
     * Apps that could be playing media: players that announced sessions before, known popular
     * streaming apps, and installed apps with media/audio/video/browser intent filters (all
     * declared via Play-Store-compliant `<queries>`).
     */
    private fun candidateUids(): List<Int> {
        val pm = packageManager
        val pkgs = LinkedHashSet<String>()
        pkgs += prefs.knownPlayers
        pkgs += prefs.verified
        pkgs += POPULAR_MEDIA_PKGS
        fun add(list: List<android.content.pm.ResolveInfo>) = list.forEach { r ->
            (r.activityInfo?.packageName ?: r.serviceInfo?.packageName)?.let { pkgs += it }
        }
        try {
            add(pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON), 0))
            add(pm.queryIntentServices(Intent("android.media.browse.MediaBrowserService"), 0))
            add(pm.queryIntentServices(Intent("androidx.media3.session.MediaSessionService"), 0))
            add(pm.queryIntentServices(Intent("androidx.media3.session.MediaLibraryService"), 0))
            for (type in listOf("audio/*", "video/*")) add(pm.queryIntentActivities(
                Intent(Intent.ACTION_VIEW).setDataAndType("content://x/y".toUri(), type), 0))
            add(pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, "https://example.com".toUri()), 0))
        } catch (_: Throwable) {}
        val me = Process.myUid()
        return pkgs.mapNotNull { uidOf(it).takeIf { u -> u >= 10000 && u != me } }.distinct()
    }

    private fun mediaPlayers(ownPlaying: Boolean): Int =
        (audio.activePlaybackConfigurations.count { it.audioAttributes.usage in MEDIA_USAGES } - (if (ownPlaying) 1 else 0))
            .coerceAtLeast(0)

    /**
     * Self-healing 3D/standard switching, every 250 ms:
     *  - Muted apps that produce REAL captured audio are "verified" (remembered): they're never
     *    switched out on a quiet gap between songs, and never added to the blocked list on silence.
     *  - Fast-adopted sessions that fail to sustain 3D audio are un-adopted promptly so switching
     *    between two different apps never leaves the new app muted.
     *  - Something plays while 3D capture has no signal: unverified muted apps are un-muted (they
     *    block capture) and the global effect covers the audio, while a session scan locates the player.
     *  - The probe hears a known, un-muted app -> it's capturable: mute it and render it in 3D.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val e = immersive
            val now = SystemClock.uptimeMillis()
            if (e != null && e.alive && e.captureAll && e.captureChannels == 0 && now - e.uidsSetMs > 1500) {
                // "Capture all media" not possible on this phone: drop scanned players, keep 3D for known apps.
                Log.w(TAG, "capture-all unavailable; scanned players stay in standard mode")
                rejectedSessions += mutedDiscovered; mutedDiscovered.clear(); reconcile()
            } else if (e != null && captureUids.isNotEmpty() &&
                (!e.alive || (e.captureChannels == 0 && now - e.uidsSetMs > 1500))) {
                Log.w(TAG, "capture unavailable, falling back to standard mode")
                main.post { stopImmersive(); goForeground(withProjection = false); evaluate() }
            } else if (e != null && prefs.immersive && headphones && !paused) {
                val media = mediaPlayers(e.trackPlaying)
                val anyMuted = captureUids.isNotEmpty()
                val realSignal = e.hasRealSignal
                val signalRefMs = if (realSignal) e.lastSignalMs else e.captureStartedMs
                val mainSilentFor = if (!anyMuted || signalRefMs <= 0L) Long.MAX_VALUE else now - signalRefMs
                val settled = !anyMuted || (e.captureStartedMs > 0L && now - e.captureStartedMs > 1500)
                var changed = false

                if (anyMuted && e.captureChannels > 2 && !e.forceStereo && media > 0 && settled && mainSilentFor > 1500) {
                    e.setForceStereo(true)                     // multichannel capture silent on this phone
                } else {
                    // Verify: REAL non-zero audio is coming out of the capture.
                    if (anyMuted && realSignal && now - e.lastSignalMs < 400) {
                        val unverifiedUids = mutedUids - verifiedUids
                        val unverifiedSessions = mutedDiscovered - verifiedSessions
                        if (unverifiedUids.size + unverifiedSessions.size <= 1) {
                            verifiedUids += unverifiedUids; verifiedSessions += unverifiedSessions
                            prefs.addVerified(sessions.values.filter { it.uid in unverifiedUids }.map { it.pkg }.toSet())
                        }
                        // Confirm fast-adopted sessions once 3D audio continues smoothly past 1.2 s.
                        val iter = adopted.entries.iterator()
                        while (iter.hasNext()) {
                            if (now - iter.next().value > 1200) iter.remove()
                        }
                    }

                    // Un-adopt if a fast-adopted session went silent (likely belonged to a different newly started app).
                    if (adopted.isNotEmpty() && media > 0) {
                        val staleAdopted = adopted.filter { (_, ts) -> now - ts > 1200 && (!realSignal || now - e.lastSignalMs > 1000) }.keys.toList()
                        if (staleAdopted.isNotEmpty()) {
                            for (sid in staleAdopted) {
                                adopted.remove(sid)
                                sessions.remove(sid)
                                rejectedSessions += sid
                                e.log("un-adopted #$sid (no 3D signal)")
                            }
                            changed = true
                        }
                    }

                    // Silent while media plays: demote what can't be captured (verified apps get a long grace period
                    // and are NEVER added to prefs.blocked when another app plays while they are paused).
                    if (anyMuted && media > 0 && settled && mainSilentFor > 1500) {
                        val longSilence = mainSilentFor > 8_000
                        val unverifiedDropUids = mutedUids.filter {
                            it !in verifiedUids && sessions.values.none { s -> s.uid == it && s.pkg in prefs.verified }
                        }
                        val verifiedDropUids = if (longSilence) mutedUids.filter { it !in unverifiedDropUids } else emptyList()
                        val dropUids = unverifiedDropUids + verifiedDropUids
                        val dropSessions = mutedDiscovered.filter { longSilence || it !in verifiedSessions }
                        if (dropUids.isNotEmpty() || dropSessions.isNotEmpty()) {
                            // Only block apps that were NEVER verified (genuinely DRM / capture-blocked).
                            if (unverifiedDropUids.size == 1 && verifiedDropUids.isEmpty() && dropSessions.isEmpty()) {
                                prefs.addBlocked(sessions.values.filter { it.uid in unverifiedDropUids }.map { it.pkg }.toSet())
                            }
                            mutedUids -= dropUids.toSet()
                            mutedDiscovered -= dropSessions.toSet()
                            rejectedSessions += dropSessions
                            changed = true
                        }
                    }

                    // Probe hears an un-muted known app: promote it to 3D.
                    if (now - e.probeSignalMs < 400 && e.probeUids.isNotEmpty()) {
                        val promote = e.probeUids
                        mutedUids += promote
                        prefs.removeBlocked(sessions.values.filter { it.uid in promote }.map { it.pkg }.toSet())
                        changed = true
                    }

                    // Global effect only while audio we don't re-render is playing (bypass toggle: glitch-free).
                    // With a 3D app muted, short gaps between songs never switch it on (no tilt at song start).
                    val wantGlobal = media > 0 && (!anyMuted || mainSilentFor > 2500)
                    if (wantGlobal != globalEngaged) {
                        globalEngaged = wantGlobal
                        effects.setEnabled(0, headphones && mediaPlaying && wantGlobal)
                        LiveState.sessions = describe()
                    }
                    // Unexplained media playing: look for the player's session.
                    if (media > 0 && (!anyMuted || mainSilentFor > 1500)) discover(now, e)
                    else if (anyMuted && media == 1 && realSignal && now - e.lastSignalMs < 500) discover(now, e, adopt = true)
                }
                if (changed) reconcile()
            }
            LiveState.render = renderDescription()
            LiveState.diag = buildString {
                append("media players active: ").append(mediaPlayers(e?.trackPlaying == true))
                append("\nsessions: ").append(sessions.entries.joinToString { (id, s) ->
                    "#$id " + (if (s.discovered) "scan" else s.pkg.substringAfterLast('.')) + " uid ${s.uid}" +
                        when { effects.modeOf(id) == Mode.MUTE -> " [3D]"; id in failedSessions -> " [fail]"; else -> "" } }.ifEmpty { "none" })
                append("\ncapture: ").append(when { e == null -> "off (no permission)"; e.captureAll -> "all media"; captureUids.isEmpty() -> "idle"; else -> "uids $captureUids" })
                    .append(" · ch ").append(e?.captureChannels ?: 0)
                    .append(" · signal ").append(if (e != null && e.hasRealSignal && SystemClock.uptimeMillis() - e.lastSignalMs < 500) "yes" else "no")
                append("\nglobal effect: ").append(if (!globalSupported) "unsupported" else if (headphones && mediaPlaying && (globalEngaged || immersive == null || !prefs.immersive)) "on" else "standby")
                append("\nblocked apps: ").append(prefs.blocked.joinToString { it.substringAfterLast('.') }.ifEmpty { "none" })
                append(" · rejected sessions: ").append(rejectedSessions.size)
                append("\ncamera: brightness ").append(LiveState.cameraLuma).append("/255")
                    .append(if (LiveState.lowLight) " · low-light boost on" else "")
                    .append(if (LiveState.cameraPreempted) " · in use" else "")
                    .append(" · ").append("%.0f".format(LiveState.fps)).append(" fps")
                append("\nlast scan: ").append(prober.lastReport)
                append("\nevents: ").append(e?.eventLog?.ifEmpty { "none" } ?: "none")
            }
            LiveState.width = e?.effectiveWidth ?: prefs.stageHalfWidthDeg
            LiveState.room = e?.effectiveRoom ?: (prefs.room / 100f)
            LiveState.levels = e?.levels
            LiveState.layout = when {
                e == null || !prefs.immersive || captureUids.isEmpty() -> LiveState.LAYOUT_STANDARD
                e.surround -> LiveState.LAYOUT_SURROUND
                else -> LiveState.LAYOUT_UPMIX
            }
            tracker.postDelayed(this, 250)
        }
    }

    /**
     * Scans recent audio sessions for players that didn't announce themselves.
     *  - normal: a session must be playing in two scans ~0.8 s apart (filters notification blips),
     *    then its app is identified with test captures and handled by the per-app 3D path;
     *  - [adopt]: 3D audio is flowing and exactly one media player is active, so a new unmuted
     *    playing session is likely that app's next track/video (e.g. YouTube starts a new session
     *    per video). Muted immediately and verified by the watchdog over the next 1.2 s;
     *  - [force] (Refresh button): one immediate full scan, single pass.
     */
    private fun discover(now: Long, e: ImmersiveEngine, adopt: Boolean = false, force: Boolean = false) {
        if (scanBusy || !hasPermission(android.Manifest.permission.RECORD_AUDIO)) return
        val full = force || (!adopt && now - lastFullScanMs > 20_000 && pendingDiscovery.isEmpty())
        if (!full && now - lastQuickScanMs < if (adopt) 2500 else if (pendingDiscovery.isEmpty()) 2000 else 900) return
        if (full) lastFullScanMs = now
        lastQuickScanMs = now
        val skip = HashSet<Int>(sessions.keys).apply { addAll(rejectedSessions); add(e.trackSession) }
        val depth = if (full) SessionProber.FULL_DEPTH else SessionProber.QUICK_DEPTH
        val pending = pendingDiscovery.keys.filter { it !in skip }
        scanBusy = true; LiveState.scanning = true
        prober.resetCancel()
        try {
            scanExec.execute {
                val confirmedNow = try {
                    val found = prober.findPlaying(depth, skip)
                    if (adopt && found.size == 1) {
                        try { Thread.sleep(450) } catch (_: InterruptedException) { return@execute }
                        prober.measure(found)
                    } else found + prober.measure(pending.filter { it !in found })
                } catch (_: Throwable) { emptyList() }
                tracker.post {
                    scanBusy = false; LiveState.scanning = false
                    val t = SystemClock.uptimeMillis()
                    val engine = immersive ?: return@post
                    val media = mediaPlayers(engine.trackPlaying)
                    if (adopt) {
                        val uid = captureUids.singleOrNull()?.takeIf { it > 0 }
                        if (confirmedNow.size != 1 || uid == null || media != 1) return@post
                        val sid = confirmedNow.first()
                        val owner = sessions.values.firstOrNull { it.uid == uid }?.pkg ?: "uid $uid"
                        sessions[sid] = Session(owner, uid, false, t, discovered = true)
                        adopted[sid] = t
                        engine.log("new session #$sid -> ${owner.substringAfterLast('.')} (adopted)")
                        trimScanned(); reconcile()
                        return@post
                    }
                    pendingDiscovery.keys.retainAll(confirmedNow.toSet())
                    val confirmed = if (force) confirmedNow else confirmedNow.filter { (pendingDiscovery[it] ?: t) <= t - 800 }
                    confirmedNow.forEach { pendingDiscovery.putIfAbsent(it, t) }
                    if (confirmed.isEmpty() || media <= 0) return@post
                    val sid = confirmed.first()
                    pendingDiscovery.remove(sid)
                    identify(sid, engine)
                }
            }
        } catch (_: Throwable) { scanBusy = false; LiveState.scanning = false }
    }

    /** Which app owns [sid]? Test captures: last identified app, then known players, then all media apps. */
    private fun identify(sid: Int, engine: ImmersiveEngine) {
        val all = candidateUids()
        val known = prefs.knownPlayers.mapNotNull { uidOf(it).takeIf { u -> u >= 10000 } }.toSet()
        val groups = listOf(
            listOfNotNull(lastIdentifiedUid?.takeIf { it in all }),
            all.filter { it in known && it != lastIdentifiedUid },
            all.filter { it !in known && it != lastIdentifiedUid },
        ).filter { it.isNotEmpty() }
        scanBusy = true; LiveState.scanning = true
        try {
            scanExec.execute {
                val uid = try { engine.identifyUid(groups) } catch (_: Throwable) { null }
                tracker.post {
                    scanBusy = false; LiveState.scanning = false
                    if (immersive !== engine) return@post
                    if (uid == null) {
                        rejectedSessions += sid      // app blocks capture or isn't a media app: stays Standard
                        engine.log("session #$sid: owner not capturable")
                        return@post
                    }
                    lastIdentifiedUid = uid
                    val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid $uid"
                    engine.log("session #$sid -> ${pkg.substringAfterLast('.')}")
                    sessions[sid] = Session(pkg, uid, false, SystemClock.uptimeMillis(), discovered = true)
                    prefs.addKnownPlayer(pkg)
                    if (pkg !in prefs.blocked) mutedUids += uid
                    trimScanned(); reconcile()
                }
            }
        } catch (_: Throwable) { scanBusy = false; LiveState.scanning = false }
    }

    /** Keep the list small: the oldest scanned sessions are long gone. */
    private fun trimScanned() {
        sessions.filter { it.value.discovered }.keys.sorted().dropLast(6).forEach { sessions.remove(it); adopted.remove(it) }
    }

    /** Refresh button: forget rejections, retry every known app in 3D and rescan right away. */
    private fun refreshAudio() {
        rejectedSessions.clear(); pendingDiscovery.clear(); adopted.clear()
        prefs.clearBlocked()
        if (prefs.immersive) sessions.values.forEach { if (it.uid > 0) mutedUids += it.uid }
        reconcile()
        val e = immersive ?: return
        lastQuickScanMs = 0; lastFullScanMs = 0
        discover(SystemClock.uptimeMillis(), e, force = true)
    }

    private fun renderDescription(): String {
        val e = immersive
        return when {
            e == null || !prefs.immersive -> "Standard · zero added delay"
            e.captureChannels == 0 || !e.trackPlaying -> "Immersive 3D · ready"
            else -> {
                val layout = (if (LiveState.cinema) "Cinema · " else "") + if (e.surround) "Surround · virtual speakers" else "Stereo · 3D up-mix"
                "Immersive 3D · $layout · ${(e.latencySec * 1000).toInt()} ms"
            }
        }
    }

    // ---------------------------------------------------------------- session discovery

    private fun addSession(id: Int, pkg: String, uid: Int, fromDump: Boolean) {
        if (id <= 0) return
        val existing = sessions[id]
        val now = SystemClock.uptimeMillis()
        if (existing != null && existing.uid == uid) { existing.seen = now; return }
        sessions[id] = Session(pkg, uid, fromDump, now)
        if (uid > 0 && pkg !in prefs.blocked) mutedUids += uid
        reconcile()
    }

    private fun uidOf(pkg: String): Int = try {
        packageManager.getPackageUid(pkg, 0)
    } catch (_: Throwable) { -1 }

    // ---------------------------------------------------------------- activity gating

    private fun hasPermission(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun hasCamera() = hasPermission(android.Manifest.permission.CAMERA)

    private fun headphonesConnected() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADPHONE_TYPES }

    private fun inCall(): Boolean = audio.mode != AudioManager.MODE_NORMAL

    /** Active media playback only (ignores calls, notifications, alarms, UI clicks). */
    private fun somethingPlaying(): Boolean =
        !inCall() && audio.activePlaybackConfigurations.any { it.audioAttributes.usage in MEDIA_USAGES }

    /** Decide whether tracking should be running right now. Main thread. */
    private fun evaluate() {
        val phones = headphonesConnected()
        val playing = somethingPlaying()
        if (phones != headphones || playing != mediaPlaying) {
            headphones = phones
            mediaPlaying = playing
            tracker.post { reconcile() }
        }
        val shouldRun = playing && phones && !paused
        val faceMode = prefs.faceMode && hasCamera()
        val wantCamera = shouldRun && faceMode && (screenOn || !prefs.pauseScreenOff)

        if (wantCamera != cameraOn) {
            cameraOn = wantCamera
            if (wantCamera) face.start() else face.stop()
        }
        if (shouldRun != active) {
            active = shouldRun
            tracker.post {
                if (shouldRun) {
                    motion.start()
                    prevYaw = 0.0; yawVel = 0.0; lastTickTime = now()
                    tracker.removeCallbacks(tick)
                    tracker.post(tick)
                } else {
                    motion.stop()
                    tracker.removeCallbacks(tick)
                    engine.onIdle()
                    prevYaw = 0.0; yawVel = 0.0; lastTickTime = 0.0
                    effects.update(0.0, strength)           // neutral while idle
                    LiveState.yaw = 0f; LiveState.yawVelocity = 0f
                }
            }
        }
        LiveState.active = active
        LiveState.cameraPreempted = face.cameraPreempted
        val status = when {
            paused -> "Paused"
            inCall() -> "Paused: phone call in progress"
            !phones -> "Paused: connect your earbuds"
            !playing -> "Idle: waiting for media to play"
            prefs.faceMode && !hasCamera() -> "Camera permission missing: using phone motion"
            faceMode && face.cameraPreempted -> "Camera in use: using phone motion"
            faceMode && !wantCamera -> "Screen off: camera paused"
            faceMode -> "Tracking your head with the front camera"
            else -> "Tracking with phone motion"
        }
        LiveState.status = status
        if (status != lastStatus) { lastStatus = status; notifyStatus(status) }
    }

    /** Catches state changes that have no callback (e.g. our own output pausing or call ending). */
    private val heartbeat = object : Runnable {
        override fun run() { evaluate(); main.postDelayed(this, 1000) }
    }

    private val tick = object : Runnable {
        override fun run() {
            val t = now()
            // Seamless motion fallback while another app temporarily holds the front camera.
            val wantFace = prefs.faceMode && hasCamera() && !face.cameraPreempted && (screenOn || !prefs.pauseScreenOff)
            val desiredMode = if (wantFace) HeadPoseEngine.Mode.FACE else HeadPoseEngine.Mode.MOTION
            if (engine.mode != desiredMode) engine.mode = desiredMode

            val yaw = engine.tick(t)
            val dt = (t - lastTickTime).coerceIn(1e-3, 0.1)
            lastTickTime = t
            val dy = HeadPoseEngine.wrapDeg(yaw - prevYaw)
            val v = dy / dt
            prevYaw = yaw
            yawVel += (v - yawVel) * (1 - exp(-dt / 0.05))
            LiveState.yaw = yaw.toFloat()
            LiveState.yawVelocity = yawVel.toFloat()
            // Light path: world-fixed front is at -yaw relative to the head (predicted for BT latency).
            effects.update(-LiveState.predictedYaw(LIGHT_LEAD).toDouble(), strength)
            LiveState.faceVisible = engine.faceVisible
            LiveState.cameraPreempted = face.cameraPreempted
            LiveState.fps = face.fps
            LiveState.cameraLuma = face.brightness
            LiveState.lowLight = face.lowLightActive
            tracker.postDelayed(this, TICK_MS)
        }
    }

    private fun applyPrefs() {
        val faceMode = prefs.faceMode && hasCamera() && !face.cameraPreempted && (screenOn || !prefs.pauseScreenOff)
        val s = prefs.strength / 100.0 * 1.2
        val smooth = prefs.smoothness / 100.0
        val cine = cinemaActive()
        // Cinema: sound anchored to the screen (like Apple's spatial audio for video), no drifting recenter.
        val inv = prefs.invert; val recenter = prefs.autoRecenter && !cine; val world = prefs.worldAnchor && !cine
        if (cine != LiveState.cinema) tracker.post { engine.resetFront() }      // phone turned: re-learn "front"
        LiveState.cinema = cine
        immersive?.let { it.stageHalfWidth = prefs.stageHalfWidthDeg; it.roomAmount = prefs.room / 100f; it.autoTune = prefs.autoTune; it.cinema = cine }
        tracker.post {
            engine.mode = if (faceMode) HeadPoseEngine.Mode.FACE else HeadPoseEngine.Mode.MOTION
            engine.smoothness = smooth; engine.invert = inv; engine.autoRecenter = recenter; engine.worldAnchor = world
            strength = s
            reconcile()
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.K_IMMERSIVE && !prefs.immersive) {
            // Privacy: Standard needs no audio sharing, so give the permission back right away.
            LiveState.immersiveLost = false
            if (immersive != null || projection != null) {
                stopImmersive()
                goForeground(withProjection = false)
            }
        }
        if (key == Prefs.K_IMMERSIVE && prefs.immersive) {
            tracker.post {
                sessions.values.forEach { if (it.uid > 0 && it.pkg !in prefs.blocked) mutedUids += it.uid }
            }
        }
        applyPrefs()
        if (key == Prefs.K_FACE_MODE) goForeground(withProjection = projection != null)
        evaluate()
    }

    // ---------------------------------------------------------------- system callbacks

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioManager.ERROR)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: "player"
            if (id == AudioManager.ERROR) return
            val open = intent.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION
            val uid = uidOf(pkg)
            tracker.post {
                if (open) { addSession(id, pkg, uid, false); if (uid > 0) prefs.addKnownPlayer(pkg) }
                else if (sessions.remove(id) != null) {
                    failedSessions.remove(id)
                    adopted.remove(id)
                    reconcile()
                }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action == Intent.ACTION_SCREEN_ON
            evaluate()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            evaluate()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = evaluate()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = evaluate()
    }

    // ---------------------------------------------------------------- notification

    /** Updates foreground service type cleanly; returns the accepted bitmask. */
    private fun goForeground(withProjection: Boolean): Int {
        val text = LiveState.status.ifEmpty { "Starting…" }
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val camera = if (Build.VERSION.SDK_INT >= 30 && prefs.faceMode && hasCamera()) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        val mic = if (Build.VERSION.SDK_INT >= 30 && withProjection && hasPermission(android.Manifest.permission.RECORD_AUDIO))
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val proj = if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        // Most capable first; importantly keep mic+proj even if camera is refused.
        val candidates = listOf(
            base or camera or mic or proj,
            base or mic or proj,
            base or camera or proj,
            base or proj,
            base or camera,
            base,
        )
        for (type in candidates.distinct()) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), type)
                return type
            } catch (t: Throwable) { Log.w(TAG, "foreground type $type refused: $t") }
        }
        return 0
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val lost = LiveState.immersiveLost && prefs.immersive && !paused
        val openIntent = Intent(this, MainActivity::class.java).apply { if (lost) putExtra(MainActivity.EXTRA_RESTORE, true) }
        val open = PendingIntent.getActivity(this, if (lost) 3 else 0, openIntent, flags)
        fun service(code: Int, action: String) =
            PendingIntent.getService(this, code, Intent(this, TrackerService::class.java).setAction(action), flags)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (lost) "Immersive 3D was stopped by Android · tap to restore" else text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
        if (paused) {
            b.addAction(0, "Resume", service(4, ACTION_RESUME)).addAction(0, "Turn off", service(2, ACTION_STOP))
        } else {
            b.addAction(0, getString(R.string.recenter), service(1, ACTION_RECENTER)).addAction(0, "Pause", service(5, ACTION_PAUSE))
        }
        return b
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notifyStatus(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "TrackerService"
        const val ACTION_STOP = "dev.spatial5.STOP"
        const val ACTION_RECENTER = "dev.spatial5.RECENTER"
        const val ACTION_PAUSE = "dev.spatial5.PAUSE"
        const val ACTION_REFRESH_AUDIO = "dev.spatial5.REFRESH_AUDIO"
        const val ACTION_RESUME = "dev.spatial5.RESUME"
        const val ACTION_REFRESH = "dev.spatial5.REFRESH"
        const val ACTION_RELOAD = "dev.spatial5.RELOAD"
        const val ACTION_PROJECTION = "dev.spatial5.PROJECTION"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val CHANNEL = "tracking"
        private const val NOTIF_ID = 1
        private const val TICK_MS = 10L          // 100 Hz control rate
        private const val LIGHT_LEAD = 0.12      // typical Bluetooth delay for the in-place path
        private val MEDIA_USAGES = setOf(
            AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
        private val HEADPHONE_TYPES = buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_HEARING_AID)
            if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            if (Build.VERSION.SDK_INT >= 33) add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
        }
        private val POPULAR_MEDIA_PKGS = listOf(
            "com.spotify.music", "com.spotify.lite", "com.google.android.youtube",
            "com.google.android.apps.youtube.music", "com.apple.android.music", "com.amazon.mp3",
            "com.aspiro.tidal", "com.soundcloud.android", "deezer.android.app",
            "com.netflix.mediaclient", "com.amazon.avod.thirdpartyclient", "com.disney.disneyplus",
            "tv.twitch.android.app", "com.plexapp.android", "tv.plex.labs.plexamp",
            "org.videolan.vlc", "com.maxmpz.audioplayer", "au.com.shiftyjelly.pocketcasts",
            "com.audible.application", "com.bandcamp.android", "com.qobuz.music",
            "com.jio.media.jiobeats", "com.bsbportal.music", "com.gaana",
            "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro", "org.jellyfin.mobile",
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.instagram.android",
        )

        private fun now() = SystemClock.elapsedRealtimeNanos() / 1e9

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TrackerService::class.java).setAction(ACTION_REFRESH))
        }

        fun reload(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TrackerService::class.java).setAction(ACTION_RELOAD))
        }

        fun startWithProjection(context: Context, code: Int, data: Intent) {
            ContextCompat.startForegroundService(context, Intent(context, TrackerService::class.java)
                .setAction(ACTION_PROJECTION).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun send(context: Context, action: String) {
            try {
                context.startService(Intent(context, TrackerService::class.java).setAction(action))
            } catch (_: Throwable) {
                ContextCompat.startForegroundService(context, Intent(context, TrackerService::class.java).setAction(action))
            }
        }
    }
}
