package de.alaze.haextendedalarmclock.web

import android.content.Context
import de.alaze.haextendedalarmclock.alarm.AlarmController
import de.alaze.haextendedalarmclock.model.ValidationUtils
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.ota.OtaReleaseInfo
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.time.ZoneId

/**
 * Android runtime implementation of [WebServerDelegate] connecting [LocalWebServer]
 * directly to [AlarmController], [MqttForegroundService], and bundled assets.
 */
class AndroidWebServerDelegate(
    context: Context,
    private val controller: AlarmController
) : WebServerDelegate {

    private val appContext = context.applicationContext

    override fun hasWebPassword(): Boolean =
        controller.store.getSnapshot().web.hasPassword

    override fun getWebPasswordHashAndSalt(): Pair<String, String> {
        val web = controller.store.getSnapshot().web
        return web.passwordHash to web.passwordSalt
    }

    override fun saveWebPasswordHashAndSalt(hash: String, salt: String) {
        controller.setWebPasswordCredentials(hash, salt)
    }

    override fun buildStatusJson(webRunning: Boolean, webPort: Int, webUrl: String?): JSONObject =
        controller.buildStatusJson(
            mqttConnected = MqttForegroundService.isConnected,
            mqttLastError = MqttForegroundService.lastError,
            lastHeartbeatIso = MqttForegroundService.lastHeartbeatIso,
            webRunning = webRunning,
            webUrl = webUrl,
            webPort = webPort
        )

    override fun setWeekly(time: String?, days: Set<Int>?, enabled: Boolean?): Result<Unit> =
        controller.setWeekly(time, days, enabled).map { Unit }

    override fun setOnce(dateTimeRaw: String): Result<Unit> =
        controller.setOnce(dateTimeRaw).map { Unit }

    override fun setExceptionsJson(datesJson: String): Result<Unit> =
        controller.setExceptionsFromJson(datesJson).map { Unit }

    override fun setOptions(
        streamUrl: String?,
        fadeStartPercent: Int?,
        targetVolumePercent: Int?,
        fadeDurationSec: Int?,
        escalationMinutes: Int?,
        autoEndMinutes: Int?,
        nachweckerOffsetMinutes: Int?,
        snoozeMinutes: Int?,
        clearCustomTone: Boolean
    ): Result<Unit> {
        if (clearCustomTone) {
            controller.store.clearCustomTone()
        }
        return controller.setOptions(
            streamUrl = streamUrl,
            fadeStartPercent = fadeStartPercent,
            targetVolumePercent = targetVolumePercent,
            fadeDurationSec = fadeDurationSec,
            escalationMinutes = escalationMinutes,
            autoEndMinutes = autoEndMinutes,
            nachweckerOffsetMinutes = nachweckerOffsetMinutes,
            snoozeMinutes = snoozeMinutes,
            clearCustomTone = clearCustomTone
        ).map { Unit }
    }

    override fun setMqttConfig(
        host: String?,
        port: Int?,
        username: String?,
        password: String?,
        clientId: String?,
        topicPrefix: String?,
        deviceName: String?,
        useTls: Boolean?,
        clearPassword: Boolean
    ): Result<Unit> = controller.setMqttConfig(
        host = host,
        port = port,
        username = username,
        password = password,
        clientId = clientId,
        topicPrefix = topicPrefix,
        deviceName = deviceName,
        useTls = useTls,
        clearPassword = clearPassword
    ).map { Unit }

    override fun setOtaConfig(
        githubRepo: String?,
        githubToken: String?,
        directApkUrl: String?,
        clearToken: Boolean
    ): Result<Unit> = controller.setOtaConfig(
        githubRepo = githubRepo,
        githubToken = githubToken,
        directApkUrl = directApkUrl,
        clearToken = clearToken
    ).map { Unit }

    override fun checkOtaUpdate(): Result<OtaReleaseInfo> {
        val cfg = controller.store.getSnapshot().ota
        return controller.otaUpdateManager.checkForUpdate(cfg)
    }

    override fun triggerOtaInstall(force: Boolean): Result<Unit> = runCatching {
        controller.triggerOtaUpdateInBackground(forceInstall = force)
    }

    override fun executeAction(action: String): Result<JSONObject> = runCatching {
        when (action) {
            "stop" -> JSONObject().put("ok", true).put("was_ringing", controller.stopAlarm())
            "snooze" -> JSONObject().put("ok", true).put("snoozed", controller.snoozeAlarm())
            "awake" -> {
                controller.markAwake()
                JSONObject().put("ok", true)
            }
            "skip_next" -> {
                controller.skipNext().getOrThrow()
                JSONObject().put("ok", true)
            }
            "unskip" -> {
                controller.unskip().getOrThrow()
                JSONObject().put("ok", true)
            }
            "test" -> {
                val triggerAt = controller.triggerTest(forceStreamFail = false, delaySeconds = 10)
                JSONObject().put("ok", true)
                    .put("trigger_at_iso", ValidationUtils.formatIso(triggerAt, ZoneId.systemDefault()))
            }
            "test_stream_fail" -> {
                val triggerAt = controller.triggerTest(forceStreamFail = true, delaySeconds = 10)
                JSONObject().put("ok", true)
                    .put("trigger_at_iso", ValidationUtils.formatIso(triggerAt, ZoneId.systemDefault()))
            }
            "self_check" -> {
                val ok = controller.verifyAndRescheduleIfMissing("web_ui")
                JSONObject().put("ok", true).put("alarm_manager_ok", ok)
            }
            else -> throw IllegalArgumentException("Unbekannte Aktion: '$action'")
        }
    }

    override fun loadIndexHtml(): ByteArray {
        return runCatching {
            appContext.assets.open("web/index.html").use { it.readBytes() }
        }.getOrElse {
            "<!doctype html><html><body><h1>Web-UI Asset nicht gefunden</h1></body></html>"
                .toByteArray(StandardCharsets.UTF_8)
        }
    }
}
