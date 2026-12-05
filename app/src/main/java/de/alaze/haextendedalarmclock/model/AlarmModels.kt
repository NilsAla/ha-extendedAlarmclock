package de.alaze.haextendedalarmclock.model

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class AlarmType(val wireValue: String) {
    WEEKLY("weekly"),
    ONCE("once"),
    SNOOZE("snooze"),
    NACHWECKER("nachwecker"),
    TEST("test"),
    NONE("none");

    companion object {
        fun fromWire(value: String?): AlarmType =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: NONE
    }
}

enum class AudioSource(val wireValue: String) {
    RADIO("radio"),
    TONE("tone"),
    NONE("none");

    companion object {
        fun fromWire(value: String?): AudioSource =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: NONE
    }
}

enum class AlarmEventType(val wireValue: String) {
    ALARM_STARTED("alarm_started"),
    STREAM_OK("stream_ok"),
    STREAM_FAILED_FALLBACK("stream_failed_fallback"),
    ESCALATED("escalated"),
    SNOOZED("snoozed"),
    STOPPED("stopped"),
    AWAKE("awake"),
    AUTO_END("auto_end"),
    NACHWECKER_STARTED("nachwecker_started")
}

data class WeeklyConfig(
    val enabled: Boolean = false,
    val time: String = "07:00",
    val days: Set<Int> = setOf(1, 2, 3, 4, 5)
) {
    fun localTime(): LocalTime = LocalTime.parse(time, DateTimeFormatter.ofPattern("HH:mm"))

    fun daysWireString(): String = days.sorted().joinToString(",")
}

data class AlarmOptions(
    val streamUrl: String = DEFAULT_STREAM_URL,
    val fadeStartPercent: Int = 15,
    val targetVolumePercent: Int = 70,
    val fadeDurationSec: Int = 100,
    val escalationMinutes: Int = 10,
    val autoEndMinutes: Int = 15,
    val nachweckerOffsetMinutes: Int = 30,
    val snoozeMinutes: Int = 9,
    val customTonePath: String? = null,
    val customToneDisplayName: String? = null
) {
    companion object {
        const val DEFAULT_STREAM_URL =
            "https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3"
    }
}

data class MqttConfig(
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val password: String = "",
    val clientId: String = "",
    val deviceName: String = "HA Extended Alarm Clock",
    val topicPrefix: String = "",
    val useTls: Boolean = false
) {
    val isConfigured: Boolean
        get() = host.isNotBlank() && port in 1..65535

    val hasPassword: Boolean
        get() = password.isNotBlank()

    fun effectiveSlug(): String = ValidationUtils.slugify(deviceName)

    fun effectiveTopicPrefix(): String =
        topicPrefix.trim().trim('/').ifBlank { "ha_extended_alarm_clock/${effectiveSlug()}" }

    fun effectiveClientId(): String =
        clientId.trim().ifBlank { "ha_ext_alarm_${effectiveSlug()}" }
}

data class OtaConfig(
    val githubRepo: String = DEFAULT_GITHUB_REPO,
    val githubToken: String = "",
    val directApkUrl: String = ""
) {
    val isConfigured: Boolean
        get() = directApkUrl.isNotBlank() || githubRepo.isNotBlank()

    val hasToken: Boolean
        get() = githubToken.isNotBlank()

    companion object {
        const val DEFAULT_GITHUB_REPO = "NilsAla/ha-extendedAlarmclock"
    }
}

data class WebServerConfig(
    val enabled: Boolean = true,
    val port: Int = DEFAULT_PORT,
    val passwordHash: String = "",
    val passwordSalt: String = ""
) {
    val hasPassword: Boolean
        get() = passwordHash.isNotBlank() && passwordSalt.isNotBlank()

    companion object {
        const val DEFAULT_PORT = 8080
    }
}

data class LastAlarmRun(
    val result: String = "none",
    val timestampIso: String? = null,
    val triggerType: AlarmType = AlarmType.NONE,
    val audioSource: AudioSource = AudioSource.NONE,
    val escalated: Boolean = false
)

data class RingingState(
    val isRinging: Boolean = false,
    val activeType: AlarmType = AlarmType.NONE,
    val audioSource: AudioSource = AudioSource.NONE,
    val escalated: Boolean = false,
    val currentVolumePercent: Int = 0,
    val streamStatusText: String = "",
    val originEpochMs: Long? = null,
    val isTestRun: Boolean = false
)

data class RuntimeState(
    val skipNextTargetEpochMs: Long? = null,
    val pendingSnoozeEpochMs: Long? = null,
    val pendingNachweckerEpochMs: Long? = null,
    val activeOriginEpochMs: Long? = null,
    val disarmedNachweckerDateIso: String? = null,
    val lastScheduledEpochMs: Long? = null,
    val lastScheduledType: AlarmType = AlarmType.NONE
) {
    fun disarmedDate(): LocalDate? =
        disarmedNachweckerDateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}

data class AlarmSnapshot(
    val weekly: WeeklyConfig = WeeklyConfig(),
    val onceDateTimeIso: String? = null,
    val exceptionDates: Set<LocalDate> = emptySet(),
    val options: AlarmOptions = AlarmOptions(),
    val runtime: RuntimeState = RuntimeState(),
    val lastRun: LastAlarmRun = LastAlarmRun(),
    val mqtt: MqttConfig = MqttConfig(),
    val ota: OtaConfig = OtaConfig(),
    val web: WebServerConfig = WebServerConfig()
)

data class ScheduledAlarm(
    val triggerAtEpochMs: Long,
    val triggerAt: ZonedDateTime,
    val type: AlarmType
) {
    fun isoString(): String = triggerAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
}

object ValidationUtils {
    val TIME_REGEX = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    fun isValidTime(value: String): Boolean = TIME_REGEX.matches(value.trim())

    fun parseDays(input: String): Set<Int>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return emptySet()
        val parts = trimmed.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val result = mutableSetOf<Int>()
        for (part in parts) {
            val day = part.toIntOrNull() ?: return null
            if (day !in 1..7) return null
            result.add(day)
        }
        return result
    }

    fun parseOnceDateTime(input: String, zoneId: ZoneId): ZonedDateTime? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val normalized = trimmed.replace(' ', 'T')
        return runCatching { ZonedDateTime.parse(normalized).withZoneSameInstant(zoneId) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(normalized).atZoneSameInstant(zoneId) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(normalized).atZone(zoneId) }.getOrNull()
    }

    fun formatOnceCanonical(zdt: ZonedDateTime): String =
        zdt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))

    fun parseDateList(dates: Collection<String>): Set<LocalDate>? {
        val out = mutableSetOf<LocalDate>()
        for (raw in dates) {
            val s = raw.trim()
            if (!DATE_REGEX.matches(s)) return null
            val parsed = runCatching { LocalDate.parse(s) }.getOrNull() ?: return null
            out.add(parsed)
        }
        return out
    }

    fun isValidStreamUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
    }

    fun isValidGithubRepo(repo: String): Boolean =
        Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(repo.trim())

    fun slugify(input: String): String {
        val lower = input.lowercase(Locale.ROOT)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss")
        val cleaned = lower.replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return cleaned.ifBlank { "alarm_clock" }
    }

    fun formatIso(epochMs: Long, zoneId: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
}
