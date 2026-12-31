package dev.spatial5

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import dev.spatial5.audio.SpatializerProbe
import dev.spatial5.ui.HeadSceneView
import dev.spatial5.ui.SegmentedControl
import dev.spatial5.ui.Springs
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var scene: HeadSceneView
    private lateinit var status: TextView
    private lateinit var statusDot: ImageView
    private lateinit var yawValue: TextView
    private lateinit var yawCaption: TextView
    private lateinit var toggle: TextView
    private lateinit var quit: View
    private lateinit var enableImmersive: TextView
    private lateinit var audioMode: SegmentedControl
    private lateinit var trackMode: SegmentedControl
    private lateinit var audioCaption: TextView
    private lateinit var trackCaption: TextView
    private lateinit var autoTune: Switch
    private lateinit var widthBar: SeekBar
    private lateinit var roomBar: SeekBar
    private lateinit var widthValue: TextView
    private lateinit var roomValue: TextView
    private lateinit var render: TextView
    private lateinit var refreshAudio: TextView
    private lateinit var apps: LinearLayout
    private var visible = false
    private var lastSessions: String? = null
    private var lastPrimaryStyle: Boolean? = null
    private var lastStatusDotColor: Int = 0
    private val d by lazy { resources.displayMetrics.density }

    // Pre-allocated speaker buffers for zero-allocation VSync updates.
    private val spAz = FloatArray(HeadSceneView.MAX_SPEAKERS)
    private val spLv = FloatArray(HeadSceneView.MAX_SPEAKERS)
    private val spAmb = BooleanArray(HeadSceneView.MAX_SPEAKERS)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        scene = findViewById(R.id.scene)
        status = findViewById(R.id.status); statusDot = findViewById(R.id.status_dot)
        yawValue = findViewById(R.id.yaw_value); yawCaption = findViewById(R.id.yaw_caption)
        toggle = findViewById(R.id.toggle); quit = findViewById(R.id.quit)
        enableImmersive = findViewById(R.id.enable_immersive)
        audioMode = findViewById(R.id.audio_mode); trackMode = findViewById(R.id.track_mode)
        audioCaption = findViewById(R.id.audio_caption); trackCaption = findViewById(R.id.track_caption)
        autoTune = findViewById(R.id.auto_tune)
        widthBar = findViewById(R.id.width); roomBar = findViewById(R.id.room)
        widthValue = findViewById(R.id.width_value); roomValue = findViewById(R.id.room_value)
        render = findViewById(R.id.render); refreshAudio = findViewById(R.id.refresh_audio)
        apps = findViewById(R.id.apps)

        findViewById<TextView>(R.id.title).text = android.text.SpannableString(getString(R.string.title)).apply {
            setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.accent)), length - 1, length, 0)
        }

        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        scene.setBackground(getColor(R.color.hero_bg), dark)
        applyInsets(dark)

        // Primary action
        Springs.pressable(toggle, 0.97f); Springs.pressable(enableImmersive, 0.97f)
        toggle.setOnClickListener {
            when {
                !LiveState.running -> if (ensureStartPermissions()) beginStart()
                LiveState.paused -> TrackerService.send(this, TrackerService.ACTION_RESUME)   // permission kept: no prompt
                else -> TrackerService.send(this, TrackerService.ACTION_PAUSE)
            }
        }
        quit.setOnClickListener { TrackerService.send(this, TrackerService.ACTION_STOP) }
        refreshAudio.apply {
            Springs.pressable(this, 0.94f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (LiveState.running && prefs.immersive && !LiveState.immersiveRunning) {
                    if (ensureAudioPermission()) requestCapture()
                } else if (LiveState.running) {
                    TrackerService.send(this@MainActivity, TrackerService.ACTION_REFRESH_AUDIO)
                }
            }
        }
        enableImmersive.setOnClickListener {
            if (ensureAudioPermission()) requestCapture()
        }
        findViewById<View>(R.id.recenter).apply {
            Springs.pressable(this, 0.9f)
            setOnClickListener {
                if (!LiveState.running) return@setOnClickListener
                performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.KEYBOARD_TAP)
                TrackerService.send(this@MainActivity, TrackerService.ACTION_RECENTER)
            }
        }

        // Audio
        audioMode.segments = listOf(getString(R.string.mode_standard), getString(R.string.mode_immersive))
        audioMode.select(if (prefs.immersive) 1 else 0, false)
        audioMode.onChange = { i -> setImmersiveAudio(i == 1) }
        findViewById<View>(R.id.now_hint_btn).apply { Springs.pressable(this, 0.95f); setOnClickListener { setImmersiveAudio(true) } }
        bindSwitch(R.id.auto_tune, prefs.autoTune) { prefs.autoTune = it; updateTuning() }
        bindSeek(widthBar, prefs.width) { prefs.width = it }
        bindSeek(roomBar, prefs.room) { prefs.room = it }

        // Movies
        val movie = findViewById<SegmentedControl>(R.id.movie_mode)
        movie.segments = listOf(getString(R.string.movie_auto), getString(R.string.movie_on), getString(R.string.movie_off))
        movie.select(prefs.movieMode, false)
        movie.onChange = { i -> prefs.movieMode = i; updateCaptions() }

        // Tracking
        trackMode.segments = listOf(getString(R.string.track_motion), getString(R.string.track_face))
        trackMode.select(if (prefs.faceMode) 1 else 0, false)
        trackMode.onChange = { i -> setFace(i == 1) }
        findViewById<View>(R.id.track_hint_btn).apply { Springs.pressable(this, 0.95f); setOnClickListener { setFace(true) } }
        bindSwitch(R.id.world, prefs.worldAnchor) { prefs.worldAnchor = it }
        bindSwitch(R.id.auto_recenter, prefs.autoRecenter) { prefs.autoRecenter = it }

        // Advanced (collapsed by default: common path first)
        val card = findViewById<View>(R.id.advanced_card)
        val chevron = findViewById<View>(R.id.advanced_chevron)
        findViewById<View>(R.id.advanced_header).setOnClickListener {
            val open = card.visibility != View.VISIBLE
            card.visibility = if (open) View.VISIBLE else View.GONE
            Springs.to(chevron, DynamicAnimation.ROTATION, if (open) 90f else 0f, 0.3f)
        }
        bindSeek(findViewById(R.id.smoothness), prefs.smoothness, findViewById(R.id.smoothness_value)) { prefs.smoothness = it }
        bindSeek(findViewById(R.id.strength), prefs.strength, findViewById(R.id.strength_value)) { prefs.strength = it }
        bindSwitch(R.id.invert, prefs.invert) { prefs.invert = it }
        bindSwitch(R.id.pause_screen, prefs.pauseScreenOff) { prefs.pauseScreenOff = it }

        findViewById<View>(R.id.diag_copy).setOnClickListener {
            val text = deviceReport + "\n" + spatializerProbe + "\n" + LiveState.diag
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("Spatial5 diagnostics", text))
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show()
            }
        }

        updateCaptions(); updateTuning(); updateText()
        handleRestore(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleRestore(intent) }

    /** Opened from "Immersive 3D was stopped by Android · tap to restore": ask again right away. */
    private fun handleRestore(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_RESTORE, false) != true) return
        i.removeExtra(EXTRA_RESTORE)
        if (prefs.immersive && ensureAudioPermission()) requestCapture()
    }

    /** Result of the public audio-capability diagnostic probe (filled once when Diagnostics opens). */
    @Volatile private var spatializerProbe = ""
    private var probeStarted = false

    /** Device facts: Android's own spatializer / head-tracking support and the audio effects on offer. */
    private val deviceReport: String by lazy {
        buildString {
            append("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            if (Build.VERSION.SDK_INT >= 32) {
                val sp = getSystemService(android.media.AudioManager::class.java).spatializer
                append("\nAndroid spatializer: level ").append(when (sp.immersiveAudioLevel) {
                    android.media.Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE -> "none"
                    android.media.Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_MULTICHANNEL -> "multichannel"
                    else -> sp.immersiveAudioLevel.toString()
                })
            } else append("\nAndroid spatializer: not on this Android version")
            val fx = try { android.media.audiofx.AudioEffect.queryEffects()?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
            append("\neffects (${fx.size}): ").append(fx.joinToString { "${it.name} [${it.implementor.take(18)}]" })
        }
    }

    /** Modern Android 15-clean edge-to-edge insets including display cutouts and landscape top padding. */
    private fun applyInsets(dark: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        val heroTop = findViewById<View>(R.id.hero_top)
        val controls = findViewById<View>(R.id.controls)
        val content = findViewById<View>(R.id.content)
        val landscapeLayout = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val baseHeroTop = heroTop.paddingTop
        val baseControlsTop = controls.paddingTop
        val baseControlsBottom = controls.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            heroTop.setPadding(heroTop.paddingLeft, baseHeroTop + bars.top, heroTop.paddingRight, heroTop.paddingBottom)
            controls.setPadding(
                controls.paddingLeft,
                if (landscapeLayout) baseControlsTop + bars.top else baseControlsTop,
                controls.paddingRight,
                baseControlsBottom + bars.bottom
            )
            content.setPadding(bars.left, 0, bars.right, 0)
            ViewCompat.onApplyWindowInsets(v, insets)
        }
        // Readable column on tablets / wide windows.
        controls.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
            val max = (640 * d).toInt(); val w = r - l
            val side = if (w > max) (w - max) / 2 else 0
            if (v.paddingLeft != side) v.post { v.setPadding(side, v.paddingTop, side, v.paddingBottom) }
        }
    }

    private fun updateCaptions() {
        audioCaption.setText(if (prefs.immersive) R.string.caption_immersive else R.string.caption_standard)
        findViewById<TextView>(R.id.dolby_tip).setText(if (prefs.immersive) R.string.tip_dolby_immersive else R.string.tip_dolby_standard)
        trackCaption.setText(if (prefs.faceMode) R.string.caption_face else R.string.caption_motion)
        findViewById<View>(R.id.now_hint).visibility = if (prefs.immersive) View.GONE else View.VISIBLE
        findViewById<View>(R.id.track_hint).visibility = if (prefs.faceMode) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.movie_caption).setText(when (prefs.movieMode) {
            Prefs.MOVIE_ON -> R.string.caption_movie_on
            Prefs.MOVIE_OFF -> R.string.caption_movie_off
            else -> R.string.caption_movie_auto
        })
        val immersive = prefs.immersive
        for (id in intArrayOf(R.id.auto_row, R.id.width_row, R.id.room_row)) findViewById<View>(id).alpha = if (immersive) 1f else 0.4f
        autoTune.isEnabled = immersive
        updateTuning()
    }

    private fun updateTuning() {
        val manual = !prefs.autoTune && prefs.immersive
        widthBar.isEnabled = manual; roomBar.isEnabled = manual
        widthBar.alpha = if (manual) 1f else 0.45f; roomBar.alpha = widthBar.alpha
    }

    /** Starts the service; in immersive mode asks Android for audio-capture consent first. */
    private fun beginStart() {
        val canCapture = prefs.immersive && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (canCapture && !LiveState.immersiveRunning) {
            if (requestCapture(REQ_CAPTURE_START)) return
            // Device cannot open capture dialog: start cleanly in Standard.
            prefs.immersive = false
            audioMode.select(0, true)
            updateCaptions()
            Toast.makeText(this, R.string.capture_declined, Toast.LENGTH_SHORT).show()
        }
        TrackerService.start(this)
    }

    /** Launches Android's MediaProjection dialog (preferring full-screen capture on Android 14+). */
    private fun requestCapture(requestCode: Int = REQ_CAPTURE_TOGGLE): Boolean = try {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, requestCode)
        true
    } catch (_: Throwable) {
        false
    }

    /** Immersive 3D on/off. On asks ONLY for audio permission (and capture if running) before committing. */
    private fun setImmersiveAudio(on: Boolean) {
        if (!on) {
            prefs.immersive = false
            audioMode.select(0, true)
            updateCaptions()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_IMMERSIVE)
            return
        }
        if (LiveState.running && !LiveState.immersiveRunning) {
            if (!requestCapture(REQ_CAPTURE_TOGGLE)) {
                prefs.immersive = false
                audioMode.select(0, true)
                updateCaptions()
                Toast.makeText(this, R.string.capture_declined, Toast.LENGTH_SHORT).show()
            }
            return
        }
        prefs.immersive = true
        audioMode.select(1, true)
        updateCaptions()
    }

    /** Face tracking on/off. On asks ONLY for camera permission before committing; declining stays on Motion. */
    private fun setFace(on: Boolean) {
        if (!on) {
            prefs.faceMode = false
            trackMode.select(0, true)
            updateCaptions()
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_FACE)
            return
        }
        prefs.faceMode = true
        trackMode.select(1, true)
        updateCaptions()
        if (LiveState.running) TrackerService.reload(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE_START && requestCode != REQ_CAPTURE_TOGGLE) return
        if (resultCode == RESULT_OK && data != null) {
            prefs.immersive = true
            audioMode.select(1, true)
            updateCaptions()
            TrackerService.startWithProjection(this, resultCode, data)
        } else {
            // Declined: stay cleanly in Standard without disrupting an already-running service.
            prefs.immersive = false
            audioMode.select(0, true)
            updateCaptions()
            Toast.makeText(this, R.string.capture_declined, Toast.LENGTH_SHORT).show()
            if (requestCode == REQ_CAPTURE_START && !LiveState.running) TrackerService.start(this)
        }
    }

    private fun bindSeek(bar: SeekBar, value: Int, label: TextView? = null, set: (Int) -> Unit) {
        bar.progress = value
        label?.text = "$value%"
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                set(p); label?.text = "$p%"
                if (p == 0 || p == 100 || p % 25 == 0) s.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun bindSwitch(id: Int, value: Boolean, set: (Boolean) -> Unit) = findViewById<Switch>(id).apply {
        isChecked = value
        setOnCheckedChangeListener { v, c -> v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); set(c) }
        // Tapping anywhere on the row toggles it (bigger target).
        (parent as? View)?.setOnClickListener { if (isEnabled) toggle() }
    }

    /** Requests only permissions needed to start the currently selected modes (asks notifications at most once). */
    private fun ensureStartPermissions(): Boolean {
        val needed = buildList {
            if (prefs.faceMode && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
            if (prefs.immersive && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 && !prefs.notifPrompted &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                prefs.notifPrompted = true
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) return true
        requestPermissions(needed.toTypedArray(), REQ_START)
        return false
    }

    private fun ensureAudioPermission(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_IMMERSIVE)
        return false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (permissions.isEmpty()) {
            // System cancelled permission dialog: restore visual controls to committed prefs.
            trackMode.select(if (prefs.faceMode) 1 else 0, true)
            audioMode.select(if (prefs.immersive) 1 else 0, true)
            return
        }
        fun denied(p: String) = permissions.indexOf(p).let { it >= 0 && grantResults.getOrNull(it) != PackageManager.PERMISSION_GRANTED }
        if (denied(Manifest.permission.CAMERA)) {
            setFace(false)
            val permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            Toast.makeText(
                this,
                if (permanentlyDenied) R.string.camera_settings_hint else R.string.camera_declined,
                if (permanentlyDenied) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
        if (denied(Manifest.permission.RECORD_AUDIO)) {
            setImmersiveAudio(false)
            val permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            Toast.makeText(
                this,
                if (permanentlyDenied) R.string.capture_settings_hint else R.string.capture_declined,
                if (permanentlyDenied) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
        when (requestCode) {
            REQ_START -> beginStart()
            REQ_FACE -> if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) setFace(true)
            REQ_IMMERSIVE -> if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) setImmersiveAudio(true)
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        // Reconcile if permissions were revoked in Android Settings while away.
        if (prefs.faceMode && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            prefs.faceMode = false
        }
        if (prefs.immersive && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            prefs.immersive = false
        }
        audioMode.select(if (prefs.immersive) 1 else 0, false)
        trackMode.select(if (prefs.faceMode) 1 else 0, false)
        updateCaptions(); updateText()
        scene.onResume()
        Choreographer.getInstance().removeFrameCallback(frame)
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onPause() {
        visible = false
        Choreographer.getInstance().removeFrameCallback(frame)
        scene.onPause()
        super.onPause()
    }

    // ------------------------------------------------------------------ live updates

    private var lastText = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!visible) return
            val on = LiveState.running && LiveState.active
            val count = fillSpeakers(on)
            scene.update(LiveState.yaw, on, count, spAz, spLv, spAmb)
            if (now - lastText > 150_000_000L) { lastText = now; updateText() }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Populates [spAz]/[spLv]/[spAmb] in place and returns the active speaker count (zero allocations). */
    private fun fillSpeakers(on: Boolean): Int {
        val lv = LiveState.levels
        fun lvl(i: Int, fallback: Float = 0.25f) = if (!on) 0f else lv?.getOrNull(i) ?: fallback
        fun put(slot: Int, azimuth: Float, level: Float, ambient: Boolean) {
            spAz[slot] = azimuth; spLv[slot] = level; spAmb[slot] = ambient
        }
        val w = LiveState.width
        return when (LiveState.layout) {
            LiveState.LAYOUT_SURROUND -> {
                put(0, 30f, lvl(0), false); put(1, -30f, lvl(1), false); put(2, 0f, lvl(2), false)
                put(3, 90f, lvl(6), true); put(4, -90f, lvl(7), true)
                put(5, 145f, lvl(4), true); put(6, -145f, lvl(5), true)
                7
            }
            LiveState.LAYOUT_UPMIX -> {
                val fw = if (LiveState.cinema) 45f else w
                val aw = if (LiveState.cinema) 120f else 110f
                put(0, fw, lvl(0), false); put(1, -fw, lvl(1), false); put(2, 0f, lvl(2), false)
                put(3, aw, lvl(4), true); put(4, -aw, lvl(5), true)
                5
            }
            else -> {
                put(0, 30f, lvl(0), false); put(1, -30f, lvl(1), false)
                2
            }
        }
    }

    private fun updateText() {
        val running = LiveState.running
        val paused = running && LiveState.paused
        toggle.setText(when { !running -> R.string.start; paused -> R.string.resume; else -> R.string.pause })
        val primary = !running || paused
        if (lastPrimaryStyle != primary) {
            lastPrimaryStyle = primary
            (toggle.background.mutate() as? GradientDrawable)?.setColor(getColor(if (primary) R.color.accent else R.color.fill))
            toggle.setTextColor(if (primary) 0xFFFFFFFF.toInt() else getColor(R.color.accent))
        }
        quit.visibility = if (running) View.VISIBLE else View.GONE
        enableImmersive.visibility = if (running && prefs.immersive && !LiveState.immersiveRunning) View.VISIBLE else View.GONE

        val yaw = LiveState.yaw
        yawValue.text = "${abs(yaw).roundToInt()}°"
        yawCaption.text = when {
            !running -> "Not tracking"
            abs(yaw) < 3 -> "Facing forward"
            abs(yaw) > 150 -> "Facing away"
            yaw > 0 -> "Turned left"
            else -> "Turned right"
        }
        status.text = if (running) shortStatus() else "Off"
        val dotColor = getColor(when {
            running && LiveState.active -> R.color.green
            running -> R.color.orange
            else -> R.color.label3
        })
        if (lastStatusDotColor != dotColor) {
            lastStatusDotColor = dotColor
            statusDot.setColorFilter(dotColor)
        }

        if (prefs.autoTune && prefs.immersive) {
            widthBar.progress = ((LiveState.width - 20f) / 0.5f).roundToInt().coerceIn(0, 100)
            roomBar.progress = (LiveState.room * 100).roundToInt().coerceIn(0, 100)
        }
        widthValue.text = "${(if (prefs.autoTune && prefs.immersive) LiveState.width else prefs.stageHalfWidthDeg).roundToInt() * 2}°" +
            if (prefs.autoTune && prefs.immersive) " · Auto" else ""
        roomValue.text = "${(if (prefs.autoTune && prefs.immersive) LiveState.room * 100 else prefs.room.toFloat()).roundToInt()}%" +
            if (prefs.autoTune && prefs.immersive) " · Auto" else ""

        render.text = if (running) LiveState.render else "Head tracking is off"
        refreshAudio.apply {
            visibility = if (running && !LiveState.paused) View.VISIBLE else View.GONE
            setText(if (LiveState.scanning) R.string.refreshing else R.string.refresh)
        }
        // Cinema overrides room-lock and auto-recenter: show it instead of looking switched on.
        val cine = running && LiveState.cinema
        for (id in intArrayOf(R.id.world, R.id.auto_recenter)) {
            val row = findViewById<View>(id).parent as View
            row.alpha = if (cine) 0.4f else 1f
        }
        ((findViewById<View>(R.id.world).parent as ViewGroup).getChildAt(0) as? ViewGroup)?.getChildAt(1)
            ?.let { (it as TextView).setText(if (cine) R.string.world_sub_cinema else R.string.world_sub) }
        val diag = findViewById<TextView>(R.id.diag)
        if (diag.isShown) {
            if (!probeStarted) {
                probeStarted = true; spatializerProbe = "audio capabilities: checking…"
                Thread {
                    spatializerProbe = SpatializerProbe.run(getSystemService(android.media.AudioManager::class.java))
                }.start()
            }
            diag.text = deviceReport + "\n" + spatializerProbe + "\n" + (if (running) LiveState.diag else "service stopped")
        }
        val sessions = if (running) LiveState.sessions else ""
        if (sessions != lastSessions) { lastSessions = sessions; buildAppRows(sessions) }
    }

    private fun shortStatus(): String {
        val s = LiveState.status
        return when {
            LiveState.paused -> "Paused"
            s.startsWith("Paused: phone call") -> "In call"
            s.startsWith("Paused") -> "Connect earbuds"
            s.startsWith("Idle") -> "Waiting for music"
            s.startsWith("Screen off") -> "Camera paused"
            s.startsWith("Camera in use") -> "Camera in use · Motion"
            s.startsWith("Camera permission") -> "Tracking · Motion"
            prefs.faceMode && LiveState.active -> if (!LiveState.faceVisible) "Looking for you…"
                else (if (LiveState.cinema) "Cinema · Face" else "Tracking · Face") + if (LiveState.lowLight) " · Low light" else ""
            else -> if (LiveState.cinema) "Cinema · Motion" else "Tracking · Motion"
        }
    }

    private fun buildAppRows(sessions: String) {
        apps.removeAllViews()
        for (line in sessions.split('\n').filter { it.isNotBlank() }) {
            val (name, mode) = line.split('\t').let { it[0] to it.getOrElse(1) { "" } }
            apps.addView(View(this).apply {
                setBackgroundColor(getColor(R.color.separator))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (0.5f * d).toInt().coerceAtLeast(1)).apply { marginStart = (16 * d).toInt() }
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (48 * d).toInt()
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
            }
            row.addView(TextView(this).apply {
                text = name; setTextColor(getColor(R.color.label)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val is3d = mode == "3D"
            row.addView(TextView(this).apply {
                text = mode
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextColor(getColor(if (is3d) R.color.accent else R.color.label2))
                setPadding((9 * d).toInt(), (3 * d).toInt(), (9 * d).toInt(), (3 * d).toInt())
                background = GradientDrawable().apply { cornerRadius = 100 * d; setColor(getColor(R.color.fill)) }
            })
            apps.addView(row)
        }
    }

    companion object {
        const val EXTRA_RESTORE = "restore_immersive"
        private const val REQ_START = 1
        private const val REQ_CAPTURE_START = 2
        private const val REQ_CAPTURE_TOGGLE = 5
        private const val REQ_FACE = 3
        private const val REQ_IMMERSIVE = 4
    }
}
