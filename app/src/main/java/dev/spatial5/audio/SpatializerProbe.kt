package dev.spatial5.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import android.os.Build

/**
 * Public-API audio capabilities diagnostic report (Play Store compliant: zero hidden-API reflection).
 */
object SpatializerProbe {

    fun run(audio: AudioManager): String = buildString {
        val sr = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
        val fpb = audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "?"
        append("native output: $sr Hz · $fpb frames/buf")

        val outs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in REPORT_TYPES }
            .joinToString { "${it.productName} (type ${it.type})" }
            .ifEmpty { "none" }
        append("\nheadphones: $outs")

        if (Build.VERSION.SDK_INT >= 32) {
            val sp = audio.spatializer
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            fun fmt(mask: Int) = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(mask)
                .build()
            append("\nspatializer: available ${sp.isAvailable} · enabled ${sp.isEnabled}")
            if (Build.VERSION.SDK_INT >= 33) append(" · head tracker ${sp.isHeadTrackerAvailable}")
            append(" · stereo ${sp.canBeSpatialized(attrs, fmt(AudioFormat.CHANNEL_OUT_STEREO))}")
            append(" · 5.1 ${sp.canBeSpatialized(attrs, fmt(AudioFormat.CHANNEL_OUT_5POINT1))}")
        }

        val fx = try { AudioEffect.queryEffects()?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
        val hasDp = fx.any { it.type == AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING }
        append("\nDynamicsProcessing: ${if (hasDp) "yes" else "no"} · total effects: ${fx.size}")
    }

    private val REPORT_TYPES = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        add(AudioDeviceInfo.TYPE_USB_DEVICE)
        add(AudioDeviceInfo.TYPE_HEARING_AID)
        if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        if (Build.VERSION.SDK_INT >= 33) add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
    }
}
