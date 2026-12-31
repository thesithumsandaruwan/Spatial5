package dev.spatial5

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

class Prefs(context: Context) {
    val sp: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var faceMode: Boolean
        get() = sp.getBoolean(K_FACE_MODE, false)   // private by default: phone motion, no camera
        set(v) = sp.edit { putBoolean(K_FACE_MODE, v) }
    var strength: Int
        get() = sp.getInt(K_STRENGTH, 60)
        set(v) = sp.edit { putInt(K_STRENGTH, v) }
    var smoothness: Int
        get() = sp.getInt(K_SMOOTH, 50)
        set(v) = sp.edit { putInt(K_SMOOTH, v) }
    var invert: Boolean
        get() = sp.getBoolean(K_INVERT, false)
        set(v) = sp.edit { putBoolean(K_INVERT, v) }
    var autoRecenter: Boolean
        get() = sp.getBoolean(K_RECENTER, false)
        set(v) = sp.edit { putBoolean(K_RECENTER, v) }
    var global: Boolean
        get() = sp.getBoolean(K_GLOBAL, false)
        set(v) = sp.edit { putBoolean(K_GLOBAL, v) }
    var pauseScreenOff: Boolean
        get() = sp.getBoolean(K_SCREEN, true)
        set(v) = sp.edit { putBoolean(K_SCREEN, v) }

    var immersive: Boolean
        get() = sp.getBoolean(K_IMMERSIVE, false)   // private by default: Standard, no audio sharing
        set(v) = sp.edit { putBoolean(K_IMMERSIVE, v) }
    var worldAnchor: Boolean
        get() = sp.getBoolean(K_WORLD, true)
        set(v) = sp.edit { putBoolean(K_WORLD, v) }
    /** 0..100 -> stage half-width 20..70 degrees. */
    var width: Int
        get() = sp.getInt(K_WIDTH, 40)
        set(v) = sp.edit { putInt(K_WIDTH, v) }
    var room: Int
        get() = sp.getInt(K_ROOM, 20)
        set(v) = sp.edit { putInt(K_ROOM, v) }

    val stageHalfWidthDeg get() = 20f + width * 0.5f

    /** Movie (Cinema) profile: Auto = whenever the screen is in landscape. */
    var movieMode: Int
        get() = sp.getInt(K_MOVIE, MOVIE_AUTO)
        set(v) = sp.edit { putInt(K_MOVIE, v) }

    /** Finds the best stage width and room for each song automatically. */
    var autoTune: Boolean
        get() = sp.getBoolean(K_AUTO, true)
        set(v) = sp.edit { putBoolean(K_AUTO, v) }

    /** Track whether Android 13+ notification permission was already asked once (never loop if declined). */
    var notifPrompted: Boolean
        get() = sp.getBoolean(K_NOTIF_PROMPTED, false)
        set(v) = sp.edit { putBoolean(K_NOTIF_PROMPTED, v) }

    /** Apps learned to block audio capture: they start in standard mode (no muting blip). */
    val blocked: Set<String> get() = sp.getStringSet(K_BLOCKED, null)?.toSet() ?: emptySet()
    fun addBlocked(pkgs: Set<String>) {
        val cur = blocked
        val next = cur + pkgs
        if (next.size != cur.size) sp.edit { putStringSet(K_BLOCKED, next) }
    }

    /** Apps proven capturable (they produced audio while muted): never switched out on a gap between songs. */
    val verified: Set<String> get() = sp.getStringSet(K_VERIFIED, null)?.toSet() ?: emptySet()
    fun addVerified(pkgs: Set<String>) {
        val cur = verified
        val next = cur + pkgs
        if (next.size != cur.size) sp.edit { putStringSet(K_VERIFIED, next) }
    }

    /** Every app that has announced an audio session: first candidates when identifying a scanned player. */
    val knownPlayers: Set<String> get() = sp.getStringSet(K_PLAYERS, null)?.toSet() ?: emptySet()
    fun addKnownPlayer(pkg: String) {
        if (pkg.isEmpty()) return
        val cur = knownPlayers
        if (pkg !in cur) sp.edit { putStringSet(K_PLAYERS, cur + pkg) }
    }

    fun clearBlocked() { sp.edit { remove(K_BLOCKED) } }

    fun removeBlocked(pkgs: Set<String>) {
        val cur = blocked
        if (pkgs.any { it in cur }) sp.edit { putStringSet(K_BLOCKED, cur - pkgs) }
    }

    companion object {
        const val K_IMMERSIVE = "immersive"
        const val K_AUTO = "auto_tune"
        const val K_MOVIE = "movie_mode"
        const val MOVIE_AUTO = 0
        const val MOVIE_ON = 1
        const val MOVIE_OFF = 2
        const val K_BLOCKED = "blocked_pkgs"
        const val K_VERIFIED = "verified_pkgs"
        const val K_PLAYERS = "known_players"
        const val K_WORLD = "world_anchor"
        const val K_WIDTH = "width"
        const val K_ROOM = "room"
        const val K_FACE_MODE = "face_mode"
        const val K_STRENGTH = "strength"
        const val K_SMOOTH = "smoothness"
        const val K_INVERT = "invert"
        const val K_RECENTER = "auto_recenter"
        const val K_GLOBAL = "global"
        const val K_SCREEN = "pause_screen_off"
        const val K_NOTIF_PROMPTED = "notif_prompted"
    }
}
