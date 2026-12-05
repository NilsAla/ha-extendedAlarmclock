package de.alaze.haextendedalarmclock.audio

import android.content.Context
import android.media.AudioManager
import de.alaze.haextendedalarmclock.util.AlarmLog
import kotlin.math.roundToInt

/**
 * Manages STREAM_ALARM volume during ringing and safely restores the prior system volume afterward.
 */
class VolumeController(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var savedVolumeIndex: Int? = null

    fun captureOriginalVolume() {
        if (savedVolumeIndex == null) {
            val current = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            savedVolumeIndex = current
            AlarmLog.d("Alarmlautstärke gesichert: Index $current / ${maxVolume()}")
        }
    }

    fun setAlarmVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val max = maxVolume()
        val index = if (clamped == 0) {
            0
        } else {
            ((clamped / 100.0) * max).roundToInt().coerceIn(1, max)
        }
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, index, 0)
        }.onFailure {
            AlarmLog.w("Konnte STREAM_ALARM Lautstärke nicht setzen", it)
        }
    }

    fun restoreOriginalVolume() {
        val saved = savedVolumeIndex ?: return
        savedVolumeIndex = null
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0)
            AlarmLog.d("Alarmlautstärke wiederhergestellt: Index $saved")
        }.onFailure {
            AlarmLog.w("Konnte STREAM_ALARM Lautstärke nicht wiederherstellen", it)
        }
    }

    fun maxVolume(): Int = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
}
