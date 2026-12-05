package de.alaze.haextendedalarmclock.ui

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import de.alaze.haextendedalarmclock.BuildConfig
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.R
import de.alaze.haextendedalarmclock.audio.LocalTonePlayer
import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.RingingState
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.ota.OtaReleaseInfo
import de.alaze.haextendedalarmclock.scheduler.AlarmScheduler
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Compact status, diagnostics & custom alarm tone selection Activity (callable via `am start`).
 */
class InfoActivity : AppCompatActivity(), AlarmStateStore.Listener {

    private lateinit var tvVersion: TextView
    private lateinit var tvStateSummary: TextView
    private lateinit var tvNextAlarm: TextView
    private lateinit var tvScheduleDetail: TextView
    private lateinit var tvLastRun: TextView
    private lateinit var tvMqttStatus: TextView
    private lateinit var tvCustomToneName: TextView
    private lateinit var tvToneFeedback: TextView
    private lateinit var btnPickTone: Button
    private lateinit var btnPreviewTone: Button
    private lateinit var btnResetTone: Button
    private lateinit var tvOtaSource: TextView
    private lateinit var tvOtaStatus: TextView
    private lateinit var btnOtaCheck: Button
    private lateinit var btnOtaInstall: Button
    private lateinit var tvWebUrl: TextView
    private lateinit var tvWebStatus: TextView
    private lateinit var btnResetWebPass: Button

    private lateinit var previewPlayer: LocalTonePlayer
    private var isPreviewing = false
    private var otaBusy = false
    private var lastFoundRelease: OtaReleaseInfo? = null

    private val displayFormatter = DateTimeFormatter.ofPattern("EEE, dd.MM.yyyy HH:mm", Locale.GERMANY)

    private val app: HaAlarmApplication
        get() = application as HaAlarmApplication

    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        stopPreview()
        app.stateStore.importCustomToneFromUri(this, uri).fold(
            onSuccess = { (_, displayName) ->
                tvToneFeedback.text = "Gespeichert (Direct-Boot-sicher): $displayName"
                renderState(app.stateStore.getSnapshot(), app.stateStore.getRingingState())
            },
            onFailure = { err ->
                tvToneFeedback.text = "Fehler beim Laden: ${err.message}"
            }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_info)

        previewPlayer = LocalTonePlayer(this)

        tvVersion = findViewById(R.id.tvVersion)
        tvStateSummary = findViewById(R.id.tvStateSummary)
        tvNextAlarm = findViewById(R.id.tvNextAlarm)
        tvScheduleDetail = findViewById(R.id.tvScheduleDetail)
        tvLastRun = findViewById(R.id.tvLastRun)
        tvMqttStatus = findViewById(R.id.tvMqttStatus)
        tvCustomToneName = findViewById(R.id.tvCustomToneName)
        tvToneFeedback = findViewById(R.id.tvToneFeedback)
        btnPickTone = findViewById(R.id.btnPickTone)
        btnPreviewTone = findViewById(R.id.btnPreviewTone)
        btnResetTone = findViewById(R.id.btnResetTone)
        tvOtaSource = findViewById(R.id.tvOtaSource)
        tvOtaStatus = findViewById(R.id.tvOtaStatus)
        btnOtaCheck = findViewById(R.id.btnOtaCheck)
        btnOtaInstall = findViewById(R.id.btnOtaInstall)
        tvWebUrl = findViewById(R.id.tvWebUrl)
        tvWebStatus = findViewById(R.id.tvWebStatus)
        btnResetWebPass = findViewById(R.id.btnResetWebPass)

        tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        btnPickTone.setOnClickListener {
            audioPickerLauncher.launch(arrayOf("audio/*"))
        }

        btnPreviewTone.setOnClickListener {
            if (isPreviewing) {
                stopPreview()
            } else {
                val path = app.stateStore.getSnapshot().options.customTonePath
                val tier = previewPlayer.startLooping(path)
                if (tier != LocalTonePlayer.Tier.FAILED) {
                    isPreviewing = true
                    btnPreviewTone.text = getString(R.string.btn_preview_stop)
                    val tierName = when (tier) {
                        LocalTonePlayer.Tier.CUSTOM_FILE -> "Eigene Audiodatei"
                        LocalTonePlayer.Tier.BUILTIN_RAW -> "Eingebauter Standardton"
                        LocalTonePlayer.Tier.SYSTEM_ALARM -> "System-Alarmton"
                        LocalTonePlayer.Tier.FAILED -> "Fehler"
                    }
                    tvToneFeedback.text = "Vorschau aktiv ($tierName)"
                } else {
                    tvToneFeedback.text = "Vorschau fehlgeschlagen – kein abspielbarer Ton gefunden"
                }
            }
        }

        btnResetTone.setOnClickListener {
            stopPreview()
            app.stateStore.clearCustomTone()
            tvToneFeedback.text = "Zurückgesetzt auf eingebauten Standardton"
            renderState(app.stateStore.getSnapshot(), app.stateStore.getRingingState())
        }

        btnOtaCheck.setOnClickListener {
            runOtaCheck(autoInstall = false)
        }

        btnOtaInstall.setOnClickListener {
            val cached = lastFoundRelease
            if (cached != null) {
                runOtaDownloadAndInstall(cached)
            } else {
                runOtaCheck(autoInstall = true)
            }
        }

        btnResetWebPass.setOnClickListener {
            app.alarmController.clearWebPassword()
            app.localWebServer.authManager.invalidateAllSessions()
            tvWebStatus.text = "Web-Passwort zurückgesetzt – beim nächsten Aufruf im Browser neu festlegen."
            renderState(app.stateStore.getSnapshot(), app.stateStore.getRingingState())
        }

        app.stateStore.addListener(this)
    }

    private fun setOtaButtonsEnabled(enabled: Boolean) {
        otaBusy = !enabled
        btnOtaCheck.isEnabled = enabled
        btnOtaInstall.isEnabled = enabled
    }

    private fun runOtaCheck(autoInstall: Boolean) {
        if (otaBusy) return
        val cfg = app.stateStore.getSnapshot().ota
        setOtaButtonsEnabled(false)
        tvOtaStatus.text = "Suche nach Update…"

        Thread({
            val res = app.alarmController.otaUpdateManager.checkForUpdate(cfg)
            runOnUiThread {
                res.fold(
                    onSuccess = { release ->
                        lastFoundRelease = release
                        when {
                            release.isDirectUrl -> {
                                tvOtaStatus.text = "Direkt-APK bereit: ${release.assetName}"
                                if (autoInstall) {
                                    setOtaButtonsEnabled(true)
                                    runOtaDownloadAndInstall(release)
                                } else {
                                    setOtaButtonsEnabled(true)
                                }
                            }
                            release.isNewer -> {
                                tvOtaStatus.text = "Neues Update gefunden: v${release.versionName} (${release.assetName})"
                                if (autoInstall) {
                                    setOtaButtonsEnabled(true)
                                    runOtaDownloadAndInstall(release)
                                } else {
                                    setOtaButtonsEnabled(true)
                                }
                            }
                            else -> {
                                tvOtaStatus.text =
                                    "Bereits aktuell (installiert: v${BuildConfig.VERSION_NAME}, neuestes Release: v${release.versionName})"
                                setOtaButtonsEnabled(true)
                            }
                        }
                    },
                    onFailure = { err ->
                        tvOtaStatus.text = "Update-Prüfung fehlgeschlagen: ${err.message}"
                        setOtaButtonsEnabled(true)
                    }
                )
            }
        }, "HAExtAlarm-OTA-UI").start()
    }

    private fun runOtaDownloadAndInstall(release: OtaReleaseInfo) {
        if (otaBusy) return
        val cfg = app.stateStore.getSnapshot().ota
        setOtaButtonsEnabled(false)
        tvOtaStatus.text = "Lade ${release.assetName} herunter (0 %)…"

        Thread({
            val dl = app.alarmController.otaUpdateManager.downloadApk(cfg, release) { pct ->
                runOnUiThread {
                    tvOtaStatus.text = "Lade ${release.assetName} herunter ($pct %)…"
                }
            }
            runOnUiThread {
                dl.fold(
                    onSuccess = { apkFile ->
                        tvOtaStatus.text = "Download fertig – starte Android-Installer…"
                        app.alarmController.otaUpdateManager.launchInstaller(apkFile).onFailure { err ->
                            tvOtaStatus.text = "Installer-Fehler: ${err.message}"
                        }
                        setOtaButtonsEnabled(true)
                    },
                    onFailure = { err ->
                        tvOtaStatus.text = "Download fehlgeschlagen: ${err.message}"
                        setOtaButtonsEnabled(true)
                    }
                )
            }
        }, "HAExtAlarm-OTA-DL").start()
    }

    override fun onResume() {
        super.onResume()
        app.alarmController.verifyAndRescheduleIfMissing("info_activity_open")
        renderState(app.stateStore.getSnapshot(), app.stateStore.getRingingState())
    }

    override fun onPause() {
        stopPreview()
        super.onPause()
    }

    override fun onDestroy() {
        stopPreview()
        app.stateStore.removeListener(this)
        super.onDestroy()
    }

    override fun onStateChanged(snapshot: AlarmSnapshot, ringing: RingingState) {
        runOnUiThread {
            renderState(snapshot, ringing)
        }
    }

    private fun stopPreview() {
        if (isPreviewing) {
            previewPlayer.stop()
            isPreviewing = false
            btnPreviewTone.text = getString(R.string.btn_preview_tone)
        }
    }

    private fun renderState(snapshot: AlarmSnapshot, ringing: RingingState) {
        val now = ZonedDateTime.now()
        val next = AlarmScheduler.computeNextAlarm(snapshot, now)
        val inSystem = app.systemAlarmManager.isMainAlarmScheduled(next?.triggerAtEpochMs)
        val skipActive = AlarmScheduler.isSkipActive(snapshot, now)

        tvStateSummary.text = if (ringing.isRinging) {
            "KLINGELT (${ringing.activeType.wireValue} · ${ringing.audioSource.wireValue})"
        } else {
            "Bereit"
        }

        tvNextAlarm.text = if (next != null) {
            val sysHint = if (inSystem) "System-Alarm OK" else "Neuplanung erforderlich"
            "${next.triggerAt.format(displayFormatter)} (${next.type.wireValue}) · $sysHint"
        } else {
            "Kein Wecker geplant"
        }

        val weeklyStatus = if (snapshot.weekly.enabled) {
            "Wöchentlich: ${snapshot.weekly.time} (Tage ${snapshot.weekly.daysWireString()})"
        } else {
            "Wöchentlich: aus (${snapshot.weekly.time})"
        }
        val onceStatus = snapshot.onceDateTimeIso?.let { "Einmalig: $it" } ?: "Einmalig: keiner"
        val skipText = if (skipActive) " · Nächster ausgesetzt" else ""
        tvScheduleDetail.text =
            "$weeklyStatus · $onceStatus · Ausnahmen: ${snapshot.exceptionDates.size}$skipText"

        val last = snapshot.lastRun
        tvLastRun.text = if (last.timestampIso != null) {
            "Ergebnis: ${last.result} (${last.triggerType.wireValue}, Quelle: ${last.audioSource.wireValue})\nZeit: ${last.timestampIso}"
        } else {
            "Noch kein Weckvorgang aufgezeichnet"
        }

        val mqtt = snapshot.mqtt
        tvMqttStatus.text = when {
            !mqtt.isConfigured -> "Nicht konfiguriert (über Web-UI oder ADB einrichten)"
            MqttForegroundService.isConnected ->
                "Verbunden mit ${mqtt.host}:${mqtt.port} (${mqtt.effectiveTopicPrefix()})\nLetzter Heartbeat: ${MqttForegroundService.lastHeartbeatIso ?: "-"}"
            else ->
                "Getrennt (${mqtt.host}:${mqtt.port}) · Fehler: ${MqttForegroundService.lastError ?: "verbinde…"}"
        }

        val toneLabel = snapshot.options.customToneDisplayName
            ?: snapshot.options.customTonePath?.substringAfterLast('/')
        tvCustomToneName.text = if (toneLabel != null) {
            "Aktiv: Eigene Audiodatei ($toneLabel)"
        } else {
            "Aktiv: Eingebauter Standardton (Fallback-Kette aktiv)"
        }
        btnResetTone.isEnabled = toneLabel != null

        val ota = snapshot.ota
        tvOtaSource.text = when {
            ota.directApkUrl.isNotBlank() -> "Quelle: Direkt-URL (${ota.directApkUrl})"
            ota.hasToken -> "Quelle: GitHub ${ota.githubRepo} (Token aktiv)"
            else -> "Quelle: GitHub ${ota.githubRepo} (öffentlich)"
        }

        val webServer = app.localWebServer
        tvWebUrl.text = if (webServer.isRunning) {
            webServer.getDisplayUrl() ?: "http://<WLAN-IP>:${webServer.boundPort}"
        } else {
            "Webserver gestoppt"
        }
        tvWebStatus.text = if (snapshot.web.hasPassword) {
            "Aktiv · Passwortschutz eingerichtet (Port ${webServer.boundPort})"
        } else {
            "Aktiv · Beim ersten Aufruf im Browser Passwort festlegen (Port ${webServer.boundPort})"
        }
        btnResetWebPass.isEnabled = snapshot.web.hasPassword
    }
}
