package de.alaze.haextendedalarmclock.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import de.alaze.haextendedalarmclock.R
import de.alaze.haextendedalarmclock.util.AlarmLog
import java.io.File

/**
 * Plays the local looping alarm tone on USAGE_ALARM using a strict 3-tier fallback chain:
 * 1. User-selected or ADB-configured custom audio file path
 * 2. Built-in res/raw/fallback_alarm audio resource
 * 3. System default alarm tone (RingtoneManager.TYPE_ALARM)
 */
class LocalTonePlayer(context: Context) {

    private val appContext = context.applicationContext
    private var mediaPlayer: MediaPlayer? = null

    enum class Tier {
        CUSTOM_FILE,
        BUILTIN_RAW,
        SYSTEM_ALARM,
        FAILED
    }

    @Synchronized
    fun startLooping(customTonePath: String?): Tier {
        stop()

        // Tier 1: Custom audio file (device-protected copy or external path)
        if (!customTonePath.isNullOrBlank()) {
            val file = File(customTonePath)
            if (file.exists() && file.canRead() && file.length() > 0L) {
                if (tryPlay { setDataSource(file.absolutePath) }) {
                    AlarmLog.i("Lokaler Weckton gestartet (Tier 1 - Eigener Ton): ${file.absolutePath}")
                    return Tier.CUSTOM_FILE
                }
                AlarmLog.w("Eigener Weckton konnte nicht abgespielt werden: ${file.absolutePath}")
            } else {
                AlarmLog.w("Eigener Weckton nicht vorhanden/lesbar: $customTonePath")
            }
        }

        // Tier 2: Built-in res/raw/fallback_alarm
        if (tryPlayRaw(R.raw.fallback_alarm)) {
            AlarmLog.i("Lokaler Weckton gestartet (Tier 2 - Eingebauter Ton)")
            return Tier.BUILTIN_RAW
        }

        // Tier 3: System alarm tone
        val systemUri: Uri? = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        if (systemUri != null && tryPlay { setDataSource(appContext, systemUri) }) {
            AlarmLog.i("Lokaler Weckton gestartet (Tier 3 - System-Alarmton)")
            return Tier.SYSTEM_ALARM
        }

        AlarmLog.e("Alle drei Stufen der lokalen Weckton-Kette sind fehlgeschlagen!")
        return Tier.FAILED
    }

    @Synchronized
    fun isPlaying(): Boolean = runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)

    @Synchronized
    fun stop() {
        val player = mediaPlayer ?: return
        mediaPlayer = null
        runCatching {
            if (player.isPlaying) player.stop()
        }
        runCatching { player.reset() }
        runCatching { player.release() }
    }

    private fun tryPlayRaw(resId: Int): Boolean {
        return try {
            val afd = appContext.resources.openRawResourceFd(resId) ?: return false
            afd.use { descriptor ->
                tryPlay {
                    setDataSource(descriptor.fileDescriptor, descriptor.startOffset, descriptor.length)
                }
            }
        } catch (t: Throwable) {
            AlarmLog.w("Fehler beim Laden von res/raw/fallback_alarm", t)
            false
        }
    }

    private fun tryPlay(configureSource: MediaPlayer.() -> Unit): Boolean {
        val player = MediaPlayer()
        return try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.isLooping = true
            player.configureSource()
            player.prepare()
            player.start()
            mediaPlayer = player
            true
        } catch (t: Throwable) {
            AlarmLog.w("MediaPlayer-Start fehlgeschlagen", t)
            runCatching { player.release() }
            false
        }
    }
}
