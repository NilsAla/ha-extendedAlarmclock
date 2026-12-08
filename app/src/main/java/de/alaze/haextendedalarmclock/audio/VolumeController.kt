package de.alaze.haextendedalarmclock.audio

import android.content.Context
import android.media.AudioManager
import de.alaze.haextendedalarmclock.util.AlarmLog
import kotlin.math.roundToInt

/**
 * Manages STREAM_ALARM volume during ringing and safely restores the prior system volume afterward.
 *
 * Designed specifically for devices with coarse STREAM_ALARM scales and elevated non-privileged
 * minimums (e.g. Echo Show 5 LineageOS 18.1: max=7, min w/o perm=3):
 * - Avoids redundant setStreamVolume() calls when the target index is unchanged.
 * - Tracks the effective post-clamping stream index so manual hardware volume key presses can be
 *   detected without false positives and are never overwritten by the fade loop.
 * - Computes a companion software gain (0.15f..1.0f) for smooth fade-in below hardware clamping.
 */
class VolumeController(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var savedVolumeIndex: Int? = null
    private var lastEffectiveIndex: Int? = null
    private var lastRequestedIndex: Int? = null

    fun captureOriginalVolume() {
        if (savedVolumeIndex == null) {
            val current = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            savedVolumeIndex = current
            AlarmLog.d("Alarmlautstärke gesichert: Index $current / ${maxVolume()}")
        }
        lastEffectiveIndex = null
        lastRequestedIndex = null
    }

    /**
     * Applies [percent] to STREAM_ALARM only when the resulting index differs from the current
     * system index (or when [force] is true). Returns the companion software gain (0.0f..1.0f)
     * that a player can apply when hardware volume is clamped above [percent].
     */
    fun setAlarmVolumePercent(percent: Int, force: Boolean = false): Float {
        val clamped = percent.coerceIn(0, 100)
        val max = maxVolume()
        val targetIndex = percentToIndex(clamped, max)
        val currentIndex = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)

        if (shouldApplyStreamVolume(force, lastEffectiveIndex, lastRequestedIndex, targetIndex, currentIndex)) {
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, targetIndex, 0)
            }.onFailure {
                AlarmLog.w("Konnte STREAM_ALARM Lautstärke nicht setzen", it)
            }
        }

        val effectiveIndex = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
        lastRequestedIndex = targetIndex
        lastEffectiveIndex = effectiveIndex
        return computeSoftwareGain(clamped, effectiveIndex, max)
    }

    /**
     * Returns true if the current STREAM_ALARM index differs from the last effective index
     * observed immediately after our own setAlarmVolumePercent() call — indicating that the user
     * manually pressed the hardware volume buttons or another controller changed the volume.
     */
    fun hasUserAdjustedVolume(): Boolean {
        val expected = lastEffectiveIndex ?: return false
        val current = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
        return current != expected
    }

    fun currentVolumeIndex(): Int = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)

    fun restoreOriginalVolume() {
        val saved = savedVolumeIndex ?: return
        savedVolumeIndex = null
        lastEffectiveIndex = null
        lastRequestedIndex = null
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0)
            AlarmLog.d("Alarmlautstärke wiederhergestellt: Index $saved")
        }.onFailure {
            AlarmLog.w("Konnte STREAM_ALARM Lautstärke nicht wiederherstellen", it)
        }
    }

    fun maxVolume(): Int = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)

    fun logAudioDiagnostics() {
        runCatching {
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = maxVolume()
            val muted = audioManager.isStreamMute(AudioManager.STREAM_ALARM)
            val ringerMode = audioManager.ringerMode
            val audioMode = audioManager.mode
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .joinToString(",") { "${it.type}:${it.productName}" }
            val activeRecorders = runCatching {
                audioManager.activeRecordingConfigurations.size
            }.getOrDefault(-1)
            AlarmLog.i(
                "Audio-Diagnose: STREAM_ALARM=$cur/$max muted=$muted ringerMode=$ringerMode " +
                    "audioMode=$audioMode activeRecorders=$activeRecorders outputs=[$outputs]"
            )
            if (muted) {
                AlarmLog.w("WARNUNG: STREAM_ALARM ist stummgeschaltet!")
            }
            if (activeRecorders > 0) {
                AlarmLog.w(
                    "Hinweis: $activeRecorders aktive Mikrofon-Aufnahme(n) erkannt " +
                        "(auf Echo Show 5 / LineageOS 18.1 kann paralleles Mic-Capture den Lautsprecher-HAL stummschalten)"
                )
            }
        }.onFailure {
            AlarmLog.w("Audio-Diagnose fehlgeschlagen", it)
        }
    }

    companion object {
        internal const val MIN_FADE_SOFTWARE_GAIN = 0.15f

        /**
         * Maps a percentage (0..100) onto an integer Android stream volume index (0..[maxIndex]).
         */
        fun percentToIndex(percent: Int, maxIndex: Int): Int {
            val clamped = percent.coerceIn(0, 100)
            val safeMax = maxIndex.coerceAtLeast(1)
            return if (clamped == 0) {
                0
            } else {
                ((clamped / 100.0) * safeMax).roundToInt().coerceIn(1, safeMax)
            }
        }

        /**
         * Computes a software player gain (0.0f..1.0f) so fade-in remains smooth even when the OS
         * clamps STREAM_ALARM to a higher minimum index (e.g. Echo Show 5 min w/o perm = 3/7 ≈ 43%).
         */
        fun computeSoftwareGain(
            desiredPercent: Int,
            effectiveStreamIndex: Int,
            maxStreamIndex: Int
        ): Float {
            val clamped = desiredPercent.coerceIn(0, 100)
            if (clamped == 0) return 0f
            val safeMax = maxStreamIndex.coerceAtLeast(1)
            if (effectiveStreamIndex <= 0) return 1f
            val effectivePercent = (effectiveStreamIndex.toDouble() / safeMax.toDouble()) * 100.0
            if (clamped >= effectivePercent) return 1f
            return (clamped / effectivePercent).toFloat().coerceIn(MIN_FADE_SOFTWARE_GAIN, 1f)
        }

        internal fun shouldApplyStreamVolume(
            force: Boolean,
            lastEffectiveIndex: Int?,
            lastRequestedIndex: Int?,
            targetIndex: Int,
            currentIndex: Int
        ): Boolean {
            if (force || lastEffectiveIndex == null) return true
            if (targetIndex == lastRequestedIndex) return false
            return targetIndex != currentIndex
        }
    }
}
