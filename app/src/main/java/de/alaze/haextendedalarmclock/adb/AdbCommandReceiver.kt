package de.alaze.haextendedalarmclock.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.model.ValidationUtils
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.json.JSONObject
import java.time.ZoneId

/**
 * Explicit ADB broadcast interface returning compact one-line JSON via setResultData(),
 * directly consumable by Home Assistant's androidtv.adb_command (adb_response attribute).
 */
class AdbCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as HaAlarmApplication
        val controller = app.alarmController

        val cmd = resolveCommandName(intent)
        if (cmd.isNullOrBlank()) {
            respondError("Fehlender Befehl: --es cmd <BEFEHL> oder Action CMD.<BEFEHL>")
            return
        }

        AlarmLog.i("ADB-Befehl empfangen: $cmd")

        try {
            when (cmd.uppercase()) {
                "STATUS" -> {
                    val web = app.localWebServer
                    val json = controller.buildStatusJson(
                        mqttConnected = MqttForegroundService.isConnected,
                        mqttLastError = MqttForegroundService.lastError,
                        lastHeartbeatIso = MqttForegroundService.lastHeartbeatIso,
                        webRunning = web.isRunning,
                        webUrl = web.getDisplayUrl(),
                        webPort = web.boundPort
                    )
                    respondOk(json)
                }

                "SET_WEEKLY" -> {
                    val time = intent.getStringExtra("time")
                    val daysRaw = intent.getStringExtra("days")
                    val days = if (daysRaw != null) {
                        ValidationUtils.parseDays(daysRaw)
                            ?: return respondError("Ungültige Wochentage '$daysRaw' (ISO 1..7 kommagetrennt)")
                    } else null
                    val enabled = intent.getBooleanExtraFlex("enabled")

                    controller.setWeekly(time, days, enabled).fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_WEEKLY")
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_WEEKLY fehlgeschlagen") }
                    )
                }

                "SET_ONCE" -> {
                    val dt = intent.getStringExtra("datetime")
                        ?: intent.getStringExtra("value")
                        ?: return respondError("Parameter 'datetime' fehlt (z. B. 2026-12-24T06:30)")

                    controller.setOnce(dt).fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_ONCE")
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_ONCE fehlgeschlagen") }
                    )
                }

                "CLEAR_ONCE" -> {
                    controller.clearOnce().fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "CLEAR_ONCE")
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "CLEAR_ONCE fehlgeschlagen") }
                    )
                }

                "SET_EXCEPTIONS" -> {
                    val datesJson = intent.getStringExtra("dates")
                        ?: intent.getStringExtra("json")
                        ?: "[]"
                    controller.setExceptionsFromJson(datesJson).fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_EXCEPTIONS")
                                put("exceptions_count", controller.store.getSnapshot().exceptionDates.size)
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_EXCEPTIONS fehlgeschlagen") }
                    )
                }

                "SKIP_NEXT" -> {
                    controller.skipNext().fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SKIP_NEXT")
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "SKIP_NEXT fehlgeschlagen") }
                    )
                }

                "UNSKIP" -> {
                    controller.unskip().fold(
                        onSuccess = { next ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "UNSKIP")
                                put("next_alarm_iso", next?.isoString() ?: JSONObject.NULL)
                            })
                        },
                        onFailure = { respondError(it.message ?: "UNSKIP fehlgeschlagen") }
                    )
                }

                "SET_OPTIONS" -> {
                    val customToneProvided = intent.hasExtra("custom_tone_path")
                    val customToneRaw = intent.getStringExtra("custom_tone_path")
                    controller.setOptions(
                        streamUrl = intent.getStringExtra("stream_url"),
                        fadeStartPercent = intent.getIntExtraFlex("fade_start"),
                        targetVolumePercent = intent.getIntExtraFlex("target_volume"),
                        fadeDurationSec = intent.getIntExtraFlex("fade_sec"),
                        escalationMinutes = intent.getIntExtraFlex("escalation_min"),
                        autoEndMinutes = intent.getIntExtraFlex("auto_end_min"),
                        nachweckerOffsetMinutes = intent.getIntExtraFlex("nachwecker_min"),
                        snoozeMinutes = intent.getIntExtraFlex("snooze_min"),
                        customTonePath = if (customToneProvided && !customToneRaw.isNullOrBlank()) customToneRaw else null,
                        clearCustomTone = customToneProvided && customToneRaw.isNullOrBlank()
                    ).fold(
                        onSuccess = {
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_OPTIONS")
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_OPTIONS fehlgeschlagen") }
                    )
                }

                "SET_MQTT" -> {
                    controller.setMqttConfig(
                        host = intent.getStringExtra("host"),
                        port = intent.getIntExtraFlex("port"),
                        username = intent.getStringExtra("user") ?: intent.getStringExtra("username"),
                        password = intent.getStringExtra("pass") ?: intent.getStringExtra("password"),
                        clientId = intent.getStringExtra("client_id"),
                        topicPrefix = intent.getStringExtra("prefix") ?: intent.getStringExtra("topic_prefix"),
                        deviceName = intent.getStringExtra("device_name"),
                        useTls = intent.getBooleanExtraFlex("tls")
                    ).fold(
                        onSuccess = { cfg ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_MQTT")
                                put("host", cfg.host)
                                put("port", cfg.port)
                                put("tls", cfg.useTls)
                                put("device_name", cfg.deviceName)
                                put("prefix", cfg.effectiveTopicPrefix())
                                // SECURITY: password never returned
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_MQTT fehlgeschlagen") }
                    )
                }

                "STOP" -> {
                    val wasRinging = controller.stopAlarm()
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "STOP")
                        put("was_ringing", wasRinging)
                    })
                }

                "SNOOZE" -> {
                    val snoozed = controller.snoozeAlarm()
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "SNOOZE")
                        put("snoozed", snoozed)
                    })
                }

                "AWAKE" -> {
                    controller.markAwake()
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "AWAKE")
                    })
                }

                "TEST" -> {
                    val mode = intent.getStringExtra("mode")?.lowercase()
                    val forceFail = mode == "stream_fail" ||
                        intent.getBooleanExtraFlex("stream_fail") == true
                    val delaySec = intent.getIntExtraFlex("delay_sec") ?: 10
                    val triggerAtMs = controller.triggerTest(forceFail, delaySec)
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "TEST")
                        put("stream_fail", forceFail)
                        put("delay_sec", delaySec)
                        put("trigger_at_iso", ValidationUtils.formatIso(triggerAtMs, ZoneId.systemDefault()))
                    })
                }

                "SET_OTA" -> {
                    controller.setOtaConfig(
                        githubRepo = intent.getStringExtra("repo"),
                        githubToken = intent.getStringExtra("token"),
                        directApkUrl = intent.getStringExtra("url")
                    ).fold(
                        onSuccess = { cfg ->
                            respondOk(JSONObject().apply {
                                put("ok", true)
                                put("cmd", "SET_OTA")
                                put("github_repo", cfg.githubRepo)
                                put("has_token", cfg.hasToken)
                                put("direct_url", cfg.directApkUrl.ifBlank { JSONObject.NULL })
                            })
                        },
                        onFailure = { respondError(it.message ?: "SET_OTA fehlgeschlagen") }
                    )
                }

                "OTA_UPDATE" -> {
                    val overrideUrl = intent.getStringExtra("url")
                    val force = intent.getBooleanExtraFlex("force") == true
                    controller.triggerOtaUpdateInBackground(
                        directUrlOverride = overrideUrl,
                        forceInstall = force
                    )
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "OTA_UPDATE")
                        put("started", true)
                        put("force", force)
                    })
                }

                "RESET_WEB_PASS" -> {
                    controller.clearWebPassword()
                    app.localWebServer.authManager.invalidateAllSessions()
                    respondOk(JSONObject().apply {
                        put("ok", true)
                        put("cmd", "RESET_WEB_PASS")
                        put("reset", true)
                    })
                }

                else -> respondError("Unbekannter Befehl: '$cmd'")
            }
        } catch (t: Throwable) {
            AlarmLog.e("Fehler bei ADB-Befehl $cmd", t)
            respondError(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun resolveCommandName(intent: Intent): String? {
        intent.getStringExtra("cmd")?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        val action = intent.action ?: return null
        val prefix = "de.alaze.haextendedalarmclock.CMD."
        return if (action.startsWith(prefix)) action.removePrefix(prefix).trim() else null
    }

    @Suppress("DEPRECATION")
    private fun Intent.getBooleanExtraFlex(key: String): Boolean? {
        if (!hasExtra(key)) return null
        val raw = extras?.get(key) ?: return null
        return when (raw) {
            is Boolean -> raw
            is Int -> raw != 0
            is String -> when (raw.trim().lowercase()) {
                "true", "1", "on", "yes" -> true
                "false", "0", "off", "no" -> false
                else -> null
            }
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.getIntExtraFlex(key: String): Int? {
        if (!hasExtra(key)) return null
        val raw = extras?.get(key) ?: return null
        return when (raw) {
            is Int -> raw
            is Long -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun respondOk(json: JSONObject) {
        resultCode = RESULT_OK
        resultData = json.toString()
    }

    private fun respondError(message: String) {
        resultCode = RESULT_ERROR
        resultData = JSONObject().apply {
            put("ok", false)
            put("error", message)
        }.toString()
    }

    companion object {
        private const val RESULT_OK = 0
        private const val RESULT_ERROR = 1
    }
}
