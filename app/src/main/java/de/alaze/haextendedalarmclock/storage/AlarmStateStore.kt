package de.alaze.haextendedalarmclock.storage

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import de.alaze.haextendedalarmclock.model.AlarmOptions
import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.AudioSource
import de.alaze.haextendedalarmclock.model.LastAlarmRun
import de.alaze.haextendedalarmclock.model.MqttConfig
import de.alaze.haextendedalarmclock.model.OtaConfig
import de.alaze.haextendedalarmclock.model.RingingState
import de.alaze.haextendedalarmclock.model.RuntimeState
import de.alaze.haextendedalarmclock.model.WebServerConfig
import de.alaze.haextendedalarmclock.model.WeeklyConfig
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Direct-Boot-safe persistent state store backed by Device-Protected Storage.
 * Guarantees all alarms, exceptions, options, MQTT config, and user-chosen custom alarm audio
 * are immediately readable after a power outage before the device is unlocked.
 */
class AlarmStateStore(context: Context) {

    interface Listener {
        fun onStateChanged(snapshot: AlarmSnapshot, ringing: RingingState)
    }

    private val deContext: Context = context.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences =
        deContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    private var cachedSnapshot: AlarmSnapshot = loadFromPrefs()

    @Volatile
    private var cachedRinging: RingingState = RingingState()

    fun getSnapshot(): AlarmSnapshot = cachedSnapshot

    fun getRingingState(): RingingState = cachedRinging

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun update(transform: (AlarmSnapshot) -> AlarmSnapshot): AlarmSnapshot {
        val updated: AlarmSnapshot
        synchronized(lock) {
            updated = transform(cachedSnapshot)
            saveToPrefs(updated)
            cachedSnapshot = updated
        }
        notifyListeners(updated, cachedRinging)
        return updated
    }

    fun updateRingingState(transform: (RingingState) -> RingingState): RingingState {
        val updated: RingingState
        val snap: AlarmSnapshot
        synchronized(lock) {
            updated = transform(cachedRinging)
            cachedRinging = updated
            snap = cachedSnapshot
        }
        notifyListeners(snap, updated)
        return updated
    }

    /**
     * Copies a user-selected audio document URI into Device-Protected app files
     * so the custom alarm sound works even in Direct Boot mode after power loss.
     */
    fun importCustomToneFromUri(sourceContext: Context, uri: Uri): Result<Pair<String, String>> {
        return runCatching {
            val displayName = resolveDisplayName(sourceContext, uri) ?: "eigener_weckton.audio"
            val ext = displayName.substringAfterLast('.', "").lowercase()
                .takeIf { it.matches(Regex("[a-z0-9]{1,6}")) } ?: "audio"

            // Remove old copied custom tone files in our dedicated directory
            val toneDir = File(deContext.filesDir, CUSTOM_TONE_DIR).apply { mkdirs() }
            toneDir.listFiles()?.forEach { it.delete() }

            val targetFile = File(toneDir, "custom_alarm_tone.$ext")
            val input = sourceContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Ausgewählte Audiodatei konnte nicht geöffnet werden")

            input.use { inStream ->
                FileOutputStream(targetFile).use { outStream ->
                    val copied = inStream.copyTo(outStream)
                    if (copied <= 0L) {
                        throw IllegalStateException("Ausgewählte Audiodatei ist leer")
                    }
                }
            }

            update { snap ->
                snap.copy(
                    options = snap.options.copy(
                        customTonePath = targetFile.absolutePath,
                        customToneDisplayName = displayName
                    )
                )
            }
            AlarmLog.i("Eigener Weckton gespeichert: $displayName -> ${targetFile.absolutePath}")
            Pair(targetFile.absolutePath, displayName)
        }
    }

    fun clearCustomTone() {
        runCatching {
            val toneDir = File(deContext.filesDir, CUSTOM_TONE_DIR)
            toneDir.listFiles()?.forEach { it.delete() }
        }
        update { snap ->
            snap.copy(
                options = snap.options.copy(
                    customTonePath = null,
                    customToneDisplayName = null
                )
            )
        }
        AlarmLog.i("Eigener Weckton zurückgesetzt auf Standardton")
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun notifyListeners(snapshot: AlarmSnapshot, ringing: RingingState) {
        for (listener in listeners) {
            runCatching { listener.onStateChanged(snapshot, ringing) }
                .onFailure { AlarmLog.w("State listener error", it) }
        }
    }

    private fun loadFromPrefs(): AlarmSnapshot {
        val daysStr = prefs.getString(KEY_WEEKLY_DAYS, "1,2,3,4,5") ?: "1,2,3,4,5"
        val days = daysStr.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..7 }
            .toSet()

        val exceptions = mutableSetOf<LocalDate>()
        val excJson = prefs.getString(KEY_EXCEPTIONS, "[]") ?: "[]"
        runCatching {
            val arr = JSONArray(excJson)
            for (i in 0 until arr.length()) {
                runCatching { LocalDate.parse(arr.getString(i)) }.getOrNull()?.let { exceptions.add(it) }
            }
        }

        val weekly = WeeklyConfig(
            enabled = prefs.getBoolean(KEY_WEEKLY_ENABLED, false),
            time = prefs.getString(KEY_WEEKLY_TIME, "07:00") ?: "07:00",
            days = days
        )

        val options = AlarmOptions(
            streamUrl = prefs.getString(KEY_STREAM_URL, AlarmOptions.DEFAULT_STREAM_URL)
                ?: AlarmOptions.DEFAULT_STREAM_URL,
            fadeStartPercent = prefs.getInt(KEY_FADE_START, 15).coerceIn(0, 100),
            targetVolumePercent = prefs.getInt(KEY_TARGET_VOL, 70).coerceIn(0, 100),
            fadeDurationSec = prefs.getInt(KEY_FADE_SEC, 100).coerceIn(0, 600),
            escalationMinutes = prefs.getInt(KEY_ESCALATION_MIN, 10).coerceIn(1, 120),
            autoEndMinutes = prefs.getInt(KEY_AUTO_END_MIN, 15).coerceIn(1, 180),
            nachweckerOffsetMinutes = prefs.getInt(KEY_NACHWECKER_MIN, 30).coerceIn(5, 240),
            snoozeMinutes = prefs.getInt(KEY_SNOOZE_MIN, 9).coerceIn(1, 60),
            customTonePath = prefs.getString(KEY_CUSTOM_TONE_PATH, null)?.takeIf { it.isNotBlank() },
            customToneDisplayName = prefs.getString(KEY_CUSTOM_TONE_NAME, null)?.takeIf { it.isNotBlank() }
        )

        val runtime = RuntimeState(
            skipNextTargetEpochMs = prefs.getLongOrNull(KEY_SKIP_TARGET_MS),
            pendingSnoozeEpochMs = prefs.getLongOrNull(KEY_PENDING_SNOOZE_MS),
            pendingNachweckerEpochMs = prefs.getLongOrNull(KEY_PENDING_NACHWECKER_MS),
            activeOriginEpochMs = prefs.getLongOrNull(KEY_ACTIVE_ORIGIN_MS),
            disarmedNachweckerDateIso = prefs.getString(KEY_DISARMED_DATE, null)?.takeIf { it.isNotBlank() },
            lastScheduledEpochMs = prefs.getLongOrNull(KEY_LAST_SCHEDULED_MS),
            lastScheduledType = AlarmType.fromWire(prefs.getString(KEY_LAST_SCHEDULED_TYPE, null))
        )

        val lastRun = LastAlarmRun(
            result = prefs.getString(KEY_LAST_RESULT, "none") ?: "none",
            timestampIso = prefs.getString(KEY_LAST_TS, null)?.takeIf { it.isNotBlank() },
            triggerType = AlarmType.fromWire(prefs.getString(KEY_LAST_TRIGGER_TYPE, null)),
            audioSource = AudioSource.fromWire(prefs.getString(KEY_LAST_SOURCE, null)),
            escalated = prefs.getBoolean(KEY_LAST_ESCALATED, false)
        )

        val mqtt = MqttConfig(
            host = prefs.getString(KEY_MQTT_HOST, "") ?: "",
            port = prefs.getInt(KEY_MQTT_PORT, 1883),
            username = prefs.getString(KEY_MQTT_USER, "") ?: "",
            password = prefs.getString(KEY_MQTT_PASS, "") ?: "",
            clientId = prefs.getString(KEY_MQTT_CLIENT_ID, "") ?: "",
            deviceName = prefs.getString(KEY_MQTT_DEVICE_NAME, "HA Extended Alarm Clock")
                ?: "HA Extended Alarm Clock",
            topicPrefix = prefs.getString(KEY_MQTT_PREFIX, "") ?: "",
            useTls = prefs.getBoolean(KEY_MQTT_TLS, false)
        )

        val ota = OtaConfig(
            githubRepo = prefs.getString(KEY_OTA_REPO, OtaConfig.DEFAULT_GITHUB_REPO)
                ?: OtaConfig.DEFAULT_GITHUB_REPO,
            githubToken = prefs.getString(KEY_OTA_TOKEN, "") ?: "",
            directApkUrl = prefs.getString(KEY_OTA_DIRECT_URL, "") ?: ""
        )

        val web = WebServerConfig(
            enabled = prefs.getBoolean(KEY_WEB_ENABLED, true),
            port = prefs.getInt(KEY_WEB_PORT, WebServerConfig.DEFAULT_PORT).coerceIn(1024, 65535),
            passwordHash = prefs.getString(KEY_WEB_PASS_HASH, "") ?: "",
            passwordSalt = prefs.getString(KEY_WEB_PASS_SALT, "") ?: ""
        )

        return AlarmSnapshot(
            weekly = weekly,
            onceDateTimeIso = prefs.getString(KEY_ONCE_ISO, null)?.takeIf { it.isNotBlank() },
            exceptionDates = exceptions,
            options = options,
            runtime = runtime,
            lastRun = lastRun,
            mqtt = mqtt,
            ota = ota,
            web = web
        )
    }

    private fun saveToPrefs(s: AlarmSnapshot) {
        val excArr = JSONArray()
        s.exceptionDates.sorted().forEach { excArr.put(it.toString()) }

        prefs.edit().apply {
            putBoolean(KEY_WEEKLY_ENABLED, s.weekly.enabled)
            putString(KEY_WEEKLY_TIME, s.weekly.time)
            putString(KEY_WEEKLY_DAYS, s.weekly.daysWireString())
            putString(KEY_ONCE_ISO, s.onceDateTimeIso)
            putString(KEY_EXCEPTIONS, excArr.toString())

            putString(KEY_STREAM_URL, s.options.streamUrl)
            putInt(KEY_FADE_START, s.options.fadeStartPercent)
            putInt(KEY_TARGET_VOL, s.options.targetVolumePercent)
            putInt(KEY_FADE_SEC, s.options.fadeDurationSec)
            putInt(KEY_ESCALATION_MIN, s.options.escalationMinutes)
            putInt(KEY_AUTO_END_MIN, s.options.autoEndMinutes)
            putInt(KEY_NACHWECKER_MIN, s.options.nachweckerOffsetMinutes)
            putInt(KEY_SNOOZE_MIN, s.options.snoozeMinutes)
            putString(KEY_CUSTOM_TONE_PATH, s.options.customTonePath)
            putString(KEY_CUSTOM_TONE_NAME, s.options.customToneDisplayName)

            putLongOrRemove(KEY_SKIP_TARGET_MS, s.runtime.skipNextTargetEpochMs)
            putLongOrRemove(KEY_PENDING_SNOOZE_MS, s.runtime.pendingSnoozeEpochMs)
            putLongOrRemove(KEY_PENDING_NACHWECKER_MS, s.runtime.pendingNachweckerEpochMs)
            putLongOrRemove(KEY_ACTIVE_ORIGIN_MS, s.runtime.activeOriginEpochMs)
            putString(KEY_DISARMED_DATE, s.runtime.disarmedNachweckerDateIso)
            putLongOrRemove(KEY_LAST_SCHEDULED_MS, s.runtime.lastScheduledEpochMs)
            putString(KEY_LAST_SCHEDULED_TYPE, s.runtime.lastScheduledType.wireValue)

            putString(KEY_LAST_RESULT, s.lastRun.result)
            putString(KEY_LAST_TS, s.lastRun.timestampIso)
            putString(KEY_LAST_TRIGGER_TYPE, s.lastRun.triggerType.wireValue)
            putString(KEY_LAST_SOURCE, s.lastRun.audioSource.wireValue)
            putBoolean(KEY_LAST_ESCALATED, s.lastRun.escalated)

            putString(KEY_MQTT_HOST, s.mqtt.host)
            putInt(KEY_MQTT_PORT, s.mqtt.port)
            putString(KEY_MQTT_USER, s.mqtt.username)
            putString(KEY_MQTT_PASS, s.mqtt.password)
            putString(KEY_MQTT_CLIENT_ID, s.mqtt.clientId)
            putString(KEY_MQTT_DEVICE_NAME, s.mqtt.deviceName)
            putString(KEY_MQTT_PREFIX, s.mqtt.topicPrefix)
            putBoolean(KEY_MQTT_TLS, s.mqtt.useTls)

            putString(KEY_OTA_REPO, s.ota.githubRepo)
            putString(KEY_OTA_TOKEN, s.ota.githubToken)
            putString(KEY_OTA_DIRECT_URL, s.ota.directApkUrl)

            putBoolean(KEY_WEB_ENABLED, s.web.enabled)
            putInt(KEY_WEB_PORT, s.web.port)
            putString(KEY_WEB_PASS_HASH, s.web.passwordHash)
            putString(KEY_WEB_PASS_SALT, s.web.passwordSalt)
        }.commit()
    }

    private fun SharedPreferences.getLongOrNull(key: String): Long? =
        if (contains(key)) getLong(key, -1L).takeIf { it > 0L } else null

    private fun SharedPreferences.Editor.putLongOrRemove(key: String, value: Long?) {
        if (value == null) remove(key) else putLong(key, value)
    }

    companion object {
        private const val PREFS_NAME = "ha_ext_alarm_direct_boot_state"
        private const val CUSTOM_TONE_DIR = "custom_tones"

        private const val KEY_WEEKLY_ENABLED = "weekly_enabled"
        private const val KEY_WEEKLY_TIME = "weekly_time"
        private const val KEY_WEEKLY_DAYS = "weekly_days"
        private const val KEY_ONCE_ISO = "once_iso"
        private const val KEY_EXCEPTIONS = "exceptions_json"

        private const val KEY_STREAM_URL = "stream_url"
        private const val KEY_FADE_START = "fade_start"
        private const val KEY_TARGET_VOL = "target_vol"
        private const val KEY_FADE_SEC = "fade_sec"
        private const val KEY_ESCALATION_MIN = "escalation_min"
        private const val KEY_AUTO_END_MIN = "auto_end_min"
        private const val KEY_NACHWECKER_MIN = "nachwecker_min"
        private const val KEY_SNOOZE_MIN = "snooze_min"
        private const val KEY_CUSTOM_TONE_PATH = "custom_tone_path"
        private const val KEY_CUSTOM_TONE_NAME = "custom_tone_name"

        private const val KEY_SKIP_TARGET_MS = "skip_target_ms"
        private const val KEY_PENDING_SNOOZE_MS = "pending_snooze_ms"
        private const val KEY_PENDING_NACHWECKER_MS = "pending_nachwecker_ms"
        private const val KEY_ACTIVE_ORIGIN_MS = "active_origin_ms"
        private const val KEY_DISARMED_DATE = "disarmed_date"
        private const val KEY_LAST_SCHEDULED_MS = "last_scheduled_ms"
        private const val KEY_LAST_SCHEDULED_TYPE = "last_scheduled_type"

        private const val KEY_LAST_RESULT = "last_result"
        private const val KEY_LAST_TS = "last_ts"
        private const val KEY_LAST_TRIGGER_TYPE = "last_trigger_type"
        private const val KEY_LAST_SOURCE = "last_source"
        private const val KEY_LAST_ESCALATED = "last_escalated"

        private const val KEY_MQTT_HOST = "mqtt_host"
        private const val KEY_MQTT_PORT = "mqtt_port"
        private const val KEY_MQTT_USER = "mqtt_user"
        private const val KEY_MQTT_PASS = "mqtt_pass"
        private const val KEY_MQTT_CLIENT_ID = "mqtt_client_id"
        private const val KEY_MQTT_DEVICE_NAME = "mqtt_device_name"
        private const val KEY_MQTT_PREFIX = "mqtt_prefix"
        private const val KEY_MQTT_TLS = "mqtt_tls"

        private const val KEY_OTA_REPO = "ota_github_repo"
        private const val KEY_OTA_TOKEN = "ota_github_token"
        private const val KEY_OTA_DIRECT_URL = "ota_direct_url"

        private const val KEY_WEB_ENABLED = "web_enabled"
        private const val KEY_WEB_PORT = "web_port"
        private const val KEY_WEB_PASS_HASH = "web_pass_hash"
        private const val KEY_WEB_PASS_SALT = "web_pass_salt"
    }
}
