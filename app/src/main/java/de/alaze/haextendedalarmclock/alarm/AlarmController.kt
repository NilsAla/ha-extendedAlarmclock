package de.alaze.haextendedalarmclock.alarm

import android.content.Context
import de.alaze.haextendedalarmclock.BuildConfig
import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.model.AlarmOptions
import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.AudioSource
import de.alaze.haextendedalarmclock.model.LastAlarmRun
import de.alaze.haextendedalarmclock.model.MqttConfig
import de.alaze.haextendedalarmclock.model.OtaConfig
import de.alaze.haextendedalarmclock.model.ScheduledAlarm
import de.alaze.haextendedalarmclock.model.ValidationUtils
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.ota.OtaUpdateManager
import de.alaze.haextendedalarmclock.scheduler.AlarmScheduler
import de.alaze.haextendedalarmclock.scheduler.SystemAlarmManager
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Central coordinator for alarm configuration, scheduling, ringing lifecycle,
 * Nachwecker/Snooze/Awake state transitions, and status reporting.
 */
class AlarmController(
    context: Context,
    val store: AlarmStateStore,
    val systemAlarmManager: SystemAlarmManager
) {
    private val appContext = context.applicationContext
    val otaUpdateManager = OtaUpdateManager(appContext)

    @Synchronized
    fun recalculateAndSchedule(reason: String): ScheduledAlarm? {
        val now = ZonedDateTime.now()
        val nowMs = now.toInstant().toEpochMilli()

        // Clean expired transient state before computing next alarm
        var snap = store.getSnapshot()
        val cleanedOnce = snap.onceDateTimeIso?.let { iso ->
            val zdt = ValidationUtils.parseOnceDateTime(iso, now.zone)
            if (zdt != null && zdt.toInstant().toEpochMilli() > nowMs) iso else null
        }
        val cleanedSkip = snap.runtime.skipNextTargetEpochMs?.takeIf { it > nowMs }
        val cleanedSnooze = snap.runtime.pendingSnoozeEpochMs?.takeIf { it > nowMs }
        val cleanedNachwecker = snap.runtime.pendingNachweckerEpochMs?.takeIf { it > nowMs }

        if (cleanedOnce != snap.onceDateTimeIso ||
            cleanedSkip != snap.runtime.skipNextTargetEpochMs ||
            cleanedSnooze != snap.runtime.pendingSnoozeEpochMs ||
            cleanedNachwecker != snap.runtime.pendingNachweckerEpochMs
        ) {
            snap = store.update {
                it.copy(
                    onceDateTimeIso = cleanedOnce,
                    runtime = it.runtime.copy(
                        skipNextTargetEpochMs = cleanedSkip,
                        pendingSnoozeEpochMs = cleanedSnooze,
                        pendingNachweckerEpochMs = cleanedNachwecker
                    )
                )
            }
        }

        val next = AlarmScheduler.computeNextAlarm(snap, now)
        systemAlarmManager.scheduleNext(next)

        store.update {
            it.copy(
                runtime = it.runtime.copy(
                    lastScheduledEpochMs = next?.triggerAtEpochMs,
                    lastScheduledType = next?.type ?: AlarmType.NONE
                )
            )
        }
        AlarmLog.i("Neuplanung ($reason): next=${next?.type?.wireValue ?: "none"} @ ${next?.isoString() ?: "-"}")
        return next
    }

    @Synchronized
    fun verifyAndRescheduleIfMissing(reason: String): Boolean {
        val snap = store.getSnapshot()
        val now = ZonedDateTime.now()
        val expected = AlarmScheduler.computeNextAlarm(snap, now)
        val isScheduled = systemAlarmManager.isMainAlarmScheduled(expected?.triggerAtEpochMs)
        val storedMismatch = snap.runtime.lastScheduledEpochMs != expected?.triggerAtEpochMs

        if (!isScheduled || storedMismatch) {
            AlarmLog.w("Self-Check ($reason): AlarmManager-Abweichung erkannt (scheduled=$isScheduled, mismatch=$storedMismatch) -> plane neu!")
            recalculateAndSchedule("self_check:$reason")
            return false
        }
        AlarmLog.d("Self-Check ($reason): AlarmManager OK (${expected?.isoString() ?: "kein Termin"})")
        return true
    }

    // --- Configuration mutations (all idempotent) ---

    fun setWeekly(time: String?, days: Set<Int>?, enabled: Boolean?): Result<ScheduledAlarm?> {
        if (time != null && !ValidationUtils.isValidTime(time)) {
            return Result.failure(IllegalArgumentException("Ungültige Uhrzeit '$time' (erwartet HH:MM)"))
        }
        if (days != null && days.any { it !in 1..7 }) {
            return Result.failure(IllegalArgumentException("Wochentage müssen ISO 1..7 sein"))
        }
        store.update { snap ->
            snap.copy(
                weekly = snap.weekly.copy(
                    time = time?.trim() ?: snap.weekly.time,
                    days = days ?: snap.weekly.days,
                    enabled = enabled ?: snap.weekly.enabled
                )
            )
        }
        return Result.success(recalculateAndSchedule("set_weekly"))
    }

    fun setOnce(dateTimeRaw: String): Result<ScheduledAlarm?> {
        val trimmed = dateTimeRaw.trim()
        if (trimmed.isEmpty()) {
            return clearOnce()
        }
        val zone = ZoneId.systemDefault()
        val parsed = ValidationUtils.parseOnceDateTime(trimmed, zone)
            ?: return Result.failure(IllegalArgumentException("Ungültiges ISO-Datum/Zeit '$dateTimeRaw'"))

        val now = ZonedDateTime.now(zone)
        if (!parsed.isAfter(now)) {
            return Result.failure(IllegalArgumentException("Einmaliger Wecker liegt in der Vergangenheit"))
        }

        val canonical = ValidationUtils.formatOnceCanonical(parsed)
        store.update { it.copy(onceDateTimeIso = canonical) }
        return Result.success(recalculateAndSchedule("set_once"))
    }

    fun clearOnce(): Result<ScheduledAlarm?> {
        store.update { it.copy(onceDateTimeIso = null) }
        return Result.success(recalculateAndSchedule("clear_once"))
    }

    fun setExceptions(dates: Set<LocalDate>): Result<ScheduledAlarm?> {
        store.update { it.copy(exceptionDates = dates) }
        return Result.success(recalculateAndSchedule("set_exceptions"))
    }

    fun setExceptionsFromJson(jsonArrayString: String): Result<ScheduledAlarm?> {
        val list = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(jsonArrayString.trim().ifEmpty { "[]" })
            for (i in 0 until arr.length()) {
                list.add(arr.getString(i))
            }
        }.onFailure {
            return Result.failure(IllegalArgumentException("Ungültiges JSON-Array für Ausnahmedaten: ${it.message}"))
        }

        val parsed = ValidationUtils.parseDateList(list)
            ?: return Result.failure(IllegalArgumentException("Ausnahmedaten müssen Format YYYY-MM-DD haben"))

        return setExceptions(parsed)
    }

    fun skipNext(): Result<ScheduledAlarm?> {
        val now = ZonedDateTime.now()
        val snap = store.getSnapshot()
        if (AlarmScheduler.isSkipActive(snap, now)) {
            // Idempotent: already skipped
            return Result.success(recalculateAndSchedule("skip_next_idempotent"))
        }
        val nextRegular = AlarmScheduler.computeNextRegularUnskipped(snap, now)
            ?: return Result.success(recalculateAndSchedule("skip_next_none"))

        store.update {
            it.copy(
                runtime = it.runtime.copy(skipNextTargetEpochMs = nextRegular.triggerAtEpochMs)
            )
        }
        return Result.success(recalculateAndSchedule("skip_next"))
    }

    fun unskip(): Result<ScheduledAlarm?> {
        store.update {
            it.copy(
                runtime = it.runtime.copy(skipNextTargetEpochMs = null)
            )
        }
        return Result.success(recalculateAndSchedule("unskip"))
    }

    fun setOptions(
        streamUrl: String? = null,
        fadeStartPercent: Int? = null,
        targetVolumePercent: Int? = null,
        fadeDurationSec: Int? = null,
        escalationMinutes: Int? = null,
        autoEndMinutes: Int? = null,
        nachweckerOffsetMinutes: Int? = null,
        snoozeMinutes: Int? = null,
        customTonePath: String? = null,
        clearCustomTone: Boolean = false
    ): Result<AlarmOptions> {
        if (streamUrl != null && !ValidationUtils.isValidStreamUrl(streamUrl)) {
            return Result.failure(IllegalArgumentException("Stream-URL muss mit http:// oder https:// beginnen"))
        }
        if (fadeStartPercent != null && fadeStartPercent !in 0..100) {
            return Result.failure(IllegalArgumentException("fade_start muss 0..100 sein"))
        }
        if (targetVolumePercent != null && targetVolumePercent !in 0..100) {
            return Result.failure(IllegalArgumentException("target_volume muss 0..100 sein"))
        }
        if (fadeDurationSec != null && fadeDurationSec !in 0..600) {
            return Result.failure(IllegalArgumentException("fade_sec muss 0..600 sein"))
        }
        if (escalationMinutes != null && escalationMinutes !in 1..120) {
            return Result.failure(IllegalArgumentException("escalation_min muss 1..120 sein"))
        }
        if (autoEndMinutes != null && autoEndMinutes !in 1..180) {
            return Result.failure(IllegalArgumentException("auto_end_min muss 1..180 sein"))
        }
        if (nachweckerOffsetMinutes != null && nachweckerOffsetMinutes !in 5..240) {
            return Result.failure(IllegalArgumentException("nachwecker_min muss 5..240 sein"))
        }
        if (snoozeMinutes != null && snoozeMinutes !in 1..60) {
            return Result.failure(IllegalArgumentException("snooze_min muss 1..60 sein"))
        }

        val updated = store.update { snap ->
            val newTonePath = when {
                clearCustomTone -> null
                customTonePath != null -> customTonePath.trim().ifBlank { null }
                else -> snap.options.customTonePath
            }
            val newToneName = when {
                clearCustomTone -> null
                customTonePath != null -> customTonePath.trim().substringAfterLast('/').ifBlank { null }
                else -> snap.options.customToneDisplayName
            }
            snap.copy(
                options = snap.options.copy(
                    streamUrl = streamUrl?.trim() ?: snap.options.streamUrl,
                    fadeStartPercent = fadeStartPercent ?: snap.options.fadeStartPercent,
                    targetVolumePercent = targetVolumePercent ?: snap.options.targetVolumePercent,
                    fadeDurationSec = fadeDurationSec ?: snap.options.fadeDurationSec,
                    escalationMinutes = escalationMinutes ?: snap.options.escalationMinutes,
                    autoEndMinutes = autoEndMinutes ?: snap.options.autoEndMinutes,
                    nachweckerOffsetMinutes = nachweckerOffsetMinutes ?: snap.options.nachweckerOffsetMinutes,
                    snoozeMinutes = snoozeMinutes ?: snap.options.snoozeMinutes,
                    customTonePath = newTonePath,
                    customToneDisplayName = newToneName
                )
            )
        }
        recalculateAndSchedule("set_options")
        return Result.success(updated.options)
    }

    fun setMqttConfig(
        host: String?,
        port: Int?,
        username: String?,
        password: String?,
        clientId: String?,
        topicPrefix: String?,
        deviceName: String?,
        useTls: Boolean?,
        clearPassword: Boolean = false
    ): Result<MqttConfig> {
        if (port != null && port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Ungültiger MQTT-Port: $port"))
        }
        val updated = store.update { snap ->
            val newPass = when {
                clearPassword -> ""
                password != null -> password
                else -> snap.mqtt.password
            }
            snap.copy(
                mqtt = snap.mqtt.copy(
                    host = host?.trim() ?: snap.mqtt.host,
                    port = port ?: snap.mqtt.port,
                    username = username?.trim() ?: snap.mqtt.username,
                    password = newPass,
                    clientId = clientId?.trim() ?: snap.mqtt.clientId,
                    topicPrefix = topicPrefix?.trim() ?: snap.mqtt.topicPrefix,
                    deviceName = deviceName?.trim()?.ifBlank { snap.mqtt.deviceName } ?: snap.mqtt.deviceName,
                    useTls = useTls ?: snap.mqtt.useTls
                )
            )
        }
        AlarmLog.i("MQTT-Konfiguration aktualisiert (host=${updated.mqtt.host}, port=${updated.mqtt.port}, tls=${updated.mqtt.useTls})")
        MqttForegroundService.startOrReconnect(appContext)
        return Result.success(updated.mqtt)
    }

    fun setOtaConfig(
        githubRepo: String?,
        githubToken: String?,
        directApkUrl: String?,
        clearToken: Boolean = false
    ): Result<OtaConfig> {
        if (githubRepo != null && githubRepo.isNotBlank() && !ValidationUtils.isValidGithubRepo(githubRepo)) {
            return Result.failure(IllegalArgumentException("Ungültiges GitHub-Repo '$githubRepo' (erwartet owner/repo)"))
        }
        if (directApkUrl != null && directApkUrl.isNotBlank() && !ValidationUtils.isValidStreamUrl(directApkUrl)) {
            return Result.failure(IllegalArgumentException("Direkt-URL muss mit http:// oder https:// beginnen"))
        }
        val updated = store.update { snap ->
            val newToken = when {
                clearToken -> ""
                githubToken != null -> githubToken.trim()
                else -> snap.ota.githubToken
            }
            snap.copy(
                ota = snap.ota.copy(
                    githubRepo = githubRepo?.trim() ?: snap.ota.githubRepo,
                    githubToken = newToken,
                    directApkUrl = directApkUrl?.trim() ?: snap.ota.directApkUrl
                )
            )
        }
        AlarmLog.i("OTA-Konfiguration aktualisiert (repo=${updated.ota.githubRepo}, hasToken=${updated.ota.hasToken}, hasDirectUrl=${updated.ota.directApkUrl.isNotBlank()})")
        return Result.success(updated.ota)
    }

    fun setWebPasswordCredentials(hash: String, salt: String) {
        store.update { snap ->
            snap.copy(
                web = snap.web.copy(
                    passwordHash = hash,
                    passwordSalt = salt
                )
            )
        }
        AlarmLog.i("Web-UI Passwort wurde aktualisiert")
    }

    fun clearWebPassword() {
        store.update { snap ->
            snap.copy(
                web = snap.web.copy(
                    passwordHash = "",
                    passwordSalt = ""
                )
            )
        }
        AlarmLog.i("Web-UI Passwort wurde zurückgesetzt")
    }

    fun triggerOtaUpdateInBackground(
        directUrlOverride: String? = null,
        forceInstall: Boolean = false
    ) {
        val baseCfg = store.getSnapshot().ota
        val effectiveCfg = if (!directUrlOverride.isNullOrBlank()) {
            baseCfg.copy(directApkUrl = directUrlOverride.trim())
        } else baseCfg

        Thread({
            AlarmLog.i("Starte Hintergrund-OTA-Prüfung (force=$forceInstall)")
            otaUpdateManager.checkForUpdate(effectiveCfg).fold(
                onSuccess = { release ->
                    if (!release.isNewer && !forceInstall && !release.isDirectUrl) {
                        AlarmLog.i("OTA: Bereits aktuell (${BuildConfig.VERSION_NAME}, Remote: ${release.versionName})")
                        return@fold
                    }
                    otaUpdateManager.downloadApk(effectiveCfg, release).fold(
                        onSuccess = { file ->
                            otaUpdateManager.launchInstaller(file)
                                .onFailure { AlarmLog.e("OTA-Installer konnte nicht gestartet werden", it) }
                        },
                        onFailure = { AlarmLog.e("OTA-Download fehlgeschlagen", it) }
                    )
                },
                onFailure = { AlarmLog.w("OTA-Prüfung fehlgeschlagen: ${it.message}") }
            )
        }, "HAExtAlarm-OTA").start()
    }

    // --- Ringing lifecycle actions ---

    @Synchronized
    fun onAlarmTriggered(alarmType: AlarmType, triggerEpochMs: Long, forceStreamFail: Boolean) {
        val nowMs = System.currentTimeMillis()
        val isTest = alarmType == AlarmType.TEST

        if (!isTest) {
            store.update { current ->
                var newOnce = current.onceDateTimeIso
                var newSnooze = current.runtime.pendingSnoozeEpochMs
                var newNachwecker = current.runtime.pendingNachweckerEpochMs
                var newOrigin = current.runtime.activeOriginEpochMs

                when (alarmType) {
                    AlarmType.ONCE -> {
                        newOnce = null
                        newOrigin = triggerEpochMs
                    }
                    AlarmType.WEEKLY -> {
                        newOrigin = triggerEpochMs
                    }
                    AlarmType.SNOOZE -> {
                        newSnooze = null
                        if (newOrigin == null) newOrigin = triggerEpochMs
                    }
                    AlarmType.NACHWECKER -> {
                        newNachwecker = null
                    }
                    else -> Unit
                }

                // If once coincided with the exact same timestamp, consume it too
                if (newOnce != null) {
                    val onceMs = ValidationUtils.parseOnceDateTime(newOnce, ZoneId.systemDefault())
                        ?.toInstant()?.toEpochMilli()
                    if (onceMs != null && onceMs <= nowMs + 1000L) {
                        newOnce = null
                    }
                }

                current.copy(
                    onceDateTimeIso = newOnce,
                    runtime = current.runtime.copy(
                        pendingSnoozeEpochMs = newSnooze,
                        pendingNachweckerEpochMs = newNachwecker,
                        activeOriginEpochMs = newOrigin
                    )
                )
            }
            recalculateAndSchedule("alarm_triggered_${alarmType.wireValue}")
        }

        val originForService = if (isTest) nowMs else (store.getSnapshot().runtime.activeOriginEpochMs ?: triggerEpochMs)
        AlarmRingingService.startRinging(
            context = appContext,
            alarmType = alarmType,
            originEpochMs = originForService,
            forceStreamFail = forceStreamFail
        )
    }

    fun triggerTest(forceStreamFail: Boolean, delaySeconds: Int = 10): Long {
        return systemAlarmManager.scheduleTestAlarm(delaySeconds, forceStreamFail)
    }

    @Synchronized
    fun stopAlarm(): Boolean {
        val ringing = store.getRingingState()
        val todayIso = LocalDate.now().toString()
        val nowIso = ValidationUtils.formatIso(System.currentTimeMillis(), ZoneId.systemDefault())

        // STOP always disarms Nachwecker for today (except during a TEST alarm)
        if (!ringing.isTestRun) {
            store.update { snap ->
                snap.copy(
                    runtime = snap.runtime.copy(
                        pendingNachweckerEpochMs = null,
                        disarmedNachweckerDateIso = todayIso
                    ),
                    lastRun = if (ringing.isRinging) {
                        LastAlarmRun(
                            result = "stopped",
                            timestampIso = nowIso,
                            triggerType = ringing.activeType,
                            audioSource = ringing.audioSource,
                            escalated = ringing.escalated
                        )
                    } else snap.lastRun
                )
            }
            recalculateAndSchedule("stop")
        }

        if (ringing.isRinging) {
            AlarmRingingService.stopRinging(appContext)
            AlarmEventBus.emit(
                AlarmEventType.STOPPED,
                mapOf(
                    "trigger_type" to ringing.activeType.wireValue,
                    "source" to ringing.audioSource.wireValue,
                    "test" to ringing.isTestRun
                )
            )
            return true
        }
        return false
    }

    @Synchronized
    fun snoozeAlarm(): Boolean {
        val ringing = store.getRingingState()
        if (!ringing.isRinging) {
            return false
        }

        val nowMs = System.currentTimeMillis()
        val nowIso = ValidationUtils.formatIso(nowMs, ZoneId.systemDefault())
        val snoozeMin = store.getSnapshot().options.snoozeMinutes

        // SNOOZE does NOT disarm Nachwecker!
        if (!ringing.isTestRun) {
            val snoozeAtMs = nowMs + snoozeMin * 60_000L
            store.update { snap ->
                snap.copy(
                    runtime = snap.runtime.copy(
                        pendingSnoozeEpochMs = snoozeAtMs
                    ),
                    lastRun = LastAlarmRun(
                        result = "snoozed",
                        timestampIso = nowIso,
                        triggerType = ringing.activeType,
                        audioSource = ringing.audioSource,
                        escalated = ringing.escalated
                    )
                )
            }
            recalculateAndSchedule("snooze")
        }

        AlarmRingingService.stopRinging(appContext)
        AlarmEventBus.emit(
            AlarmEventType.SNOOZED,
            mapOf(
                "snooze_minutes" to snoozeMin,
                "trigger_type" to ringing.activeType.wireValue,
                "test" to ringing.isTestRun
            )
        )
        return true
    }

    @Synchronized
    fun markAwake(): Boolean {
        val ringing = store.getRingingState()
        val todayIso = LocalDate.now().toString()
        val nowIso = ValidationUtils.formatIso(System.currentTimeMillis(), ZoneId.systemDefault())

        // AWAKE stops ringing AND disarms Nachwecker + open snoozes for today
        store.update { snap ->
            snap.copy(
                runtime = snap.runtime.copy(
                    pendingSnoozeEpochMs = null,
                    pendingNachweckerEpochMs = null,
                    disarmedNachweckerDateIso = todayIso
                ),
                lastRun = if (ringing.isRinging && !ringing.isTestRun) {
                    LastAlarmRun(
                        result = "awake",
                        timestampIso = nowIso,
                        triggerType = ringing.activeType,
                        audioSource = ringing.audioSource,
                        escalated = ringing.escalated
                    )
                } else snap.lastRun
            )
        }

        if (ringing.isRinging) {
            AlarmRingingService.stopRinging(appContext)
        }
        recalculateAndSchedule("awake")
        AlarmEventBus.emit(
            AlarmEventType.AWAKE,
            mapOf(
                "was_ringing" to ringing.isRinging,
                "disarmed_date" to todayIso
            )
        )
        return true
    }

    @Synchronized
    fun onAutoEnd(
        activeType: AlarmType,
        originEpochMs: Long,
        audioSource: AudioSource,
        escalated: Boolean,
        isTestRun: Boolean
    ) {
        val nowMs = System.currentTimeMillis()
        val nowIso = ValidationUtils.formatIso(nowMs, ZoneId.systemDefault())
        val today = LocalDate.now()

        if (!isTestRun) {
            val snap = store.getSnapshot()
            val shouldPlanNachwecker =
                activeType != AlarmType.NACHWECKER &&
                    !AlarmScheduler.isNachweckerDisarmedForDate(snap, today)

            val nachweckerAtMs = if (shouldPlanNachwecker) {
                AlarmScheduler.computeNachweckerEpochMs(
                    originEpochMs = originEpochMs,
                    autoEndEpochMs = nowMs,
                    nachweckerOffsetMinutes = snap.options.nachweckerOffsetMinutes
                )
            } else null

            store.update { current ->
                current.copy(
                    runtime = current.runtime.copy(
                        pendingNachweckerEpochMs = nachweckerAtMs ?: current.runtime.pendingNachweckerEpochMs
                    ),
                    lastRun = LastAlarmRun(
                        result = "auto_end",
                        timestampIso = nowIso,
                        triggerType = activeType,
                        audioSource = audioSource,
                        escalated = escalated
                    )
                )
            }
            recalculateAndSchedule("auto_end")
        }

        AlarmEventBus.emit(
            AlarmEventType.AUTO_END,
            mapOf(
                "trigger_type" to activeType.wireValue,
                "source" to audioSource.wireValue,
                "escalated" to escalated,
                "test" to isTestRun
            )
        )
    }

    // --- Status JSON (NEVER includes MQTT password!) ---

    fun buildStatusJson(
        mqttConnected: Boolean,
        mqttLastError: String?,
        lastHeartbeatIso: String?,
        webRunning: Boolean = false,
        webUrl: String? = null,
        webPort: Int = 8080
    ): JSONObject {
        val snap = store.getSnapshot()
        val ringing = store.getRingingState()
        val now = ZonedDateTime.now()
        val next = AlarmScheduler.computeNextAlarm(snap, now)
        val scheduledInSystem = systemAlarmManager.isMainAlarmScheduled(next?.triggerAtEpochMs)
        val exceptionsArr = JSONArray().apply {
            snap.exceptionDates.sorted().forEach { put(it.toString()) }
        }

        return JSONObject().apply {
            put("ok", true)
            put("app_version", BuildConfig.VERSION_NAME)
            put("server_time_iso", ValidationUtils.formatIso(System.currentTimeMillis(), ZoneId.systemDefault()))
            put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
            put("next_alarm_type", (next?.type ?: AlarmType.NONE).wireValue)
            put("alarm_scheduled_in_system", scheduledInSystem)
            put("skip_next", AlarmScheduler.isSkipActive(snap, now))
            put("ringing", ringing.isRinging)
            put("active_type", ringing.activeType.wireValue)
            put("source", ringing.audioSource.wireValue)
            put("escalated", ringing.escalated)
            put("current_volume", ringing.currentVolumePercent)
            put("stream_status", ringing.streamStatusText)
            put("weekly", JSONObject().apply {
                put("enabled", snap.weekly.enabled)
                put("time", snap.weekly.time)
                put("days", snap.weekly.daysWireString())
            })
            put("once", snap.onceDateTimeIso ?: JSONObject.NULL)
            put("exceptions_count", snap.exceptionDates.size)
            put("exceptions", exceptionsArr)
            put("options", JSONObject().apply {
                put("stream_url", snap.options.streamUrl)
                put("fade_start", snap.options.fadeStartPercent)
                put("target_volume", snap.options.targetVolumePercent)
                put("fade_sec", snap.options.fadeDurationSec)
                put("escalation_min", snap.options.escalationMinutes)
                put("auto_end_min", snap.options.autoEndMinutes)
                put("nachwecker_min", snap.options.nachweckerOffsetMinutes)
                put("snooze_min", snap.options.snoozeMinutes)
                put("custom_tone", snap.options.customToneDisplayName ?: snap.options.customTonePath ?: JSONObject.NULL)
            })
            put("last_alarm", JSONObject().apply {
                put("result", snap.lastRun.result)
                put("timestamp", snap.lastRun.timestampIso ?: JSONObject.NULL)
                put("trigger_type", snap.lastRun.triggerType.wireValue)
                put("source", snap.lastRun.audioSource.wireValue)
                put("escalated", snap.lastRun.escalated)
            })
            put("mqtt", JSONObject().apply {
                put("configured", snap.mqtt.isConfigured)
                put("connected", mqttConnected)
                put("host", snap.mqtt.host)
                put("port", snap.mqtt.port)
                put("username", snap.mqtt.username)
                put("has_password", snap.mqtt.hasPassword)
                put("client_id", snap.mqtt.clientId)
                put("tls", snap.mqtt.useTls)
                put("device_name", snap.mqtt.deviceName)
                put("prefix", snap.mqtt.effectiveTopicPrefix())
                put("prefix_raw", snap.mqtt.topicPrefix)
                put("last_heartbeat", lastHeartbeatIso ?: JSONObject.NULL)
                put("last_error", mqttLastError ?: JSONObject.NULL)
                // SECURITY: password is NEVER serialized here
            })
            put("ota", JSONObject().apply {
                put("github_repo", snap.ota.githubRepo)
                put("has_token", snap.ota.hasToken)
                put("direct_url", snap.ota.directApkUrl.ifBlank { JSONObject.NULL })
                // SECURITY: githubToken is NEVER serialized here
            })
            put("web", JSONObject().apply {
                put("running", webRunning)
                put("port", webPort)
                put("url", webUrl ?: JSONObject.NULL)
                put("has_password", snap.web.hasPassword)
                // SECURITY: passwordHash and passwordSalt are NEVER serialized here
            })
        }
    }
}
