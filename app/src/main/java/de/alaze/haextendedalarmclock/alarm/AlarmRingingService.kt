package de.alaze.haextendedalarmclock.alarm

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.R
import de.alaze.haextendedalarmclock.audio.LocalTonePlayer
import de.alaze.haextendedalarmclock.audio.PlaybackProbe
import de.alaze.haextendedalarmclock.audio.StreamWatchdog
import de.alaze.haextendedalarmclock.audio.WatchdogOutcome
import de.alaze.haextendedalarmclock.audio.VolumeController
import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.AudioSource
import de.alaze.haextendedalarmclock.model.RingingState
import de.alaze.haextendedalarmclock.ui.AlarmRingingActivity
import de.alaze.haextendedalarmclock.util.AlarmLog
import kotlin.math.roundToInt

/**
 * Foreground Service managing active alarm playback:
 * - WakeLock + WiFiLock
 * - Transient exclusive USAGE_ALARM audio focus
 * - Alarm volume capture, smooth hardware+software fade-in, manual-override detection,
 *   escalation to 100%, and clean restoration
 * - Media3 ExoPlayer internet stream on USAGE_ALARM + StreamWatchdog (15s start / 10s stall)
 * - Automatic 3-tier LocalTonePlayer fallback
 * - Auto-end timeout delegating Nachwecker creation to AlarmController
 */
class AlarmRingingService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var volumeController: VolumeController
    private lateinit var localTonePlayer: LocalTonePlayer

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var exoPlayer: ExoPlayer? = null
    private var watchdog: StreamWatchdog? = null

    @Volatile
    private var playerErrorOccurred = false

    private var activeType: AlarmType = AlarmType.NONE
    private var originEpochMs: Long = 0L
    private var isTestRun: Boolean = false
    private var forceStreamFail: Boolean = false
    private var ringingStartedElapsedMs: Long = 0L
    private var currentSource: AudioSource = AudioSource.NONE
    private var escalated: Boolean = false
    private var activeSession = false
    private var fadeAbortedByUser = false

    private val app: HaAlarmApplication
        get() = application as HaAlarmApplication

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        volumeController = VolumeController(this)
        localTonePlayer = LocalTonePlayer(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AlarmLog.i("AlarmRingingService: STOP empfangen")
                stopRingingSession()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val type = AlarmType.fromWire(intent.getStringExtra(EXTRA_ALARM_TYPE))
                val origin = intent.getLongExtra(EXTRA_ORIGIN_EPOCH_MS, System.currentTimeMillis())
                val forceFail = intent.getBooleanExtra(EXTRA_FORCE_STREAM_FAIL, false)
                startRingingSession(type, origin, forceFail)
                return START_STICKY
            }
            ACTION_UI_VISIBLE -> {
                if (activeSession) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildRingingNotification(activeType, useHeadsUpFullScreen = false))
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startRingingSession(type: AlarmType, originMs: Long, forceFail: Boolean) {
        // Reset any previous active audio cleanly
        stopAudioAndTimersOnly()

        activeType = type
        originEpochMs = originMs
        isTestRun = type == AlarmType.TEST
        forceStreamFail = forceFail
        escalated = false
        fadeAbortedByUser = false
        playerErrorOccurred = false
        ringingStartedElapsedMs = SystemClock.elapsedRealtime()
        activeSession = true

        acquireLocks()
        requestAlarmAudioFocus()
        volumeController.captureOriginalVolume()
        volumeController.logAudioDiagnostics()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val needsFullScreenWake = !pm.isInteractive || km.isKeyguardLocked
        val notification = buildRingingNotification(type, useHeadsUpFullScreen = needsFullScreenWake)
        startForeground(NOTIFICATION_ID, notification)

        val options = app.stateStore.getSnapshot().options
        AlarmLog.i("Weckvorgang gestartet: type=${type.wireValue}, forceStreamFail=$forceFail, url=${options.streamUrl}")

        if (type == AlarmType.NACHWECKER) {
            // Nachwecker ALWAYS uses local tone directly at high volume
            val vol = maxOf(options.targetVolumePercent, 90)
            startLocalTone(vol, "Nachwecker · Lokaler Weckton")
            AlarmEventBus.emit(
                AlarmEventType.NACHWECKER_STARTED,
                mapOf("source" to AudioSource.TONE.wireValue, "volume" to vol)
            )
        } else {
            AlarmEventBus.emit(
                AlarmEventType.ALARM_STARTED,
                mapOf(
                    "trigger_type" to type.wireValue,
                    "stream_url" to options.streamUrl,
                    "test" to isTestRun,
                    "force_stream_fail" to forceFail
                )
            )
            startRadioStream(options.streamUrl, options.fadeStartPercent, forceFail)
            scheduleFadeStep()
            scheduleWatchdogTick()
        }

        // Schedule Escalation & Auto-End
        handler.postDelayed(escalationRunnable, options.escalationMinutes * 60_000L)
        handler.postDelayed(autoEndRunnable, options.autoEndMinutes * 60_000L)

        // Launch fullscreen alarm overlay over lockscreen & View Assist
        launchRingingActivity()
    }

    private fun startRadioStream(streamUrl: String, startPercent: Int, simulateFailure: Boolean) {
        currentSource = AudioSource.RADIO
        val initialGain = volumeController.setAlarmVolumePercent(startPercent, force = true)
        updateRingingState(
            source = AudioSource.RADIO,
            volumePercent = startPercent,
            statusText = if (simulateFailure) "Test: Simuliere Stream-Ausfall…" else "Verbinde Radiostream…"
        )

        val effectiveUrl = if (simulateFailure) {
            "http://127.0.0.1:1/simulated_stream_failure.mp3"
        } else {
            streamUrl
        }

        val wd = StreamWatchdog(
            startTimeoutMs = if (simulateFailure) 3_000L else StreamWatchdog.DEFAULT_START_TIMEOUT_MS,
            stallTimeoutMs = StreamWatchdog.DEFAULT_STALL_TIMEOUT_MS
        )
        wd.start(SystemClock.elapsedRealtime(), initialPosMs = 0L)
        watchdog = wd

        try {
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_ALARM)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

            val player = ExoPlayer.Builder(this)
                .setAudioAttributes(audioAttrs, false)
                .build()

            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    AlarmLog.w("ExoPlayer-Fehler: ${error.errorCodeName} (${error.message})")
                    playerErrorOccurred = true
                    triggerStreamFallback("player_error:${error.errorCodeName}")
                }
            })

            player.volume = initialGain
            player.setMediaItem(MediaItem.fromUri(effectiveUrl))
            player.playWhenReady = true
            player.prepare()
            exoPlayer = player
        } catch (t: Throwable) {
            AlarmLog.e("ExoPlayer konnte nicht initialisiert werden", t)
            playerErrorOccurred = true
            triggerStreamFallback("init_exception")
        }
    }

    private fun scheduleWatchdogTick() {
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, 1_000L)
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!activeSession || currentSource != AudioSource.RADIO) return
            val player = exoPlayer
            val wd = watchdog ?: return

            val probe = object : PlaybackProbe {
                override val isPlaying: Boolean = player?.isPlaying == true
                override val isBuffering: Boolean =
                    player?.playbackState == Player.STATE_BUFFERING
                override val hasError: Boolean =
                    playerErrorOccurred || player == null || player.playbackState == Player.STATE_ENDED
                override val currentPositionMs: Long = player?.currentPosition ?: 0L
            }

            when (val outcome = wd.tick(SystemClock.elapsedRealtime(), probe)) {
                WatchdogOutcome.STREAM_OK_FIRST_TIME -> {
                    AlarmLog.i("Stream-Watchdog: Echte Wiedergabe bestätigt (pos=${probe.currentPositionMs}ms)")
                    updateRingingState(
                        source = AudioSource.RADIO,
                        statusText = "Radio läuft"
                    )
                    AlarmEventBus.emit(
                        AlarmEventType.STREAM_OK,
                        mapOf("position_ms" to probe.currentPositionMs, "test" to isTestRun)
                    )
                }
                WatchdogOutcome.FALLBACK_ERROR,
                WatchdogOutcome.FALLBACK_START_TIMEOUT,
                WatchdogOutcome.FALLBACK_BUFFERING_STALL,
                WatchdogOutcome.FALLBACK_PLAYBACK_STALL -> {
                    triggerStreamFallback(outcome.name.lowercase())
                    return
                }
                WatchdogOutcome.WAITING_FOR_START,
                WatchdogOutcome.OK -> Unit
            }

            handler.postDelayed(this, 1_000L)
        }
    }

    private fun triggerStreamFallback(reason: String) {
        if (!activeSession || currentSource == AudioSource.TONE) return
        AlarmLog.w("Stream-Ausfall erkannt ($reason) -> schalte sofort auf lokalen Weckton um!")
        releaseExoPlayer()
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(fadeRunnable)

        val options = app.stateStore.getSnapshot().options
        val fallbackVolume = maxOf(options.targetVolumePercent, 85)
        startLocalTone(fallbackVolume, "Stream-Ausfall · Lokaler Weckton")

        AlarmEventBus.emit(
            AlarmEventType.STREAM_FAILED_FALLBACK,
            mapOf("reason" to reason, "volume" to fallbackVolume, "test" to isTestRun)
        )
    }

    private fun startLocalTone(volumePercent: Int, statusText: String) {
        currentSource = AudioSource.TONE
        volumeController.setAlarmVolumePercent(volumePercent, force = true)
        val customPath = app.stateStore.getSnapshot().options.customTonePath
        localTonePlayer.startLooping(customPath)
        updateRingingState(
            source = AudioSource.TONE,
            volumePercent = volumePercent,
            statusText = statusText
        )
    }

    private fun scheduleFadeStep() {
        handler.removeCallbacks(fadeRunnable)
        handler.postDelayed(fadeRunnable, 2_000L)
    }

    private val fadeRunnable = object : Runnable {
        override fun run() {
            if (!activeSession || currentSource != AudioSource.RADIO || escalated || fadeAbortedByUser) return

            // Respect manual hardware volume button presses instead of overwriting them every 2s
            if (volumeController.hasUserAdjustedVolume()) {
                fadeAbortedByUser = true
                exoPlayer?.volume = 1f
                val manualPct = ((volumeController.currentVolumeIndex().toDouble() / volumeController.maxVolume()) * 100.0)
                    .roundToInt().coerceIn(0, 100)
                AlarmLog.i("Manuelle Lautstärkeänderung erkannt (Index ${volumeController.currentVolumeIndex()}/${volumeController.maxVolume()}) -> beende Fade-In")
                val curState = app.stateStore.getRingingState()
                updateRingingState(
                    source = AudioSource.RADIO,
                    volumePercent = manualPct,
                    statusText = curState.streamStatusText
                )
                return
            }

            val options = app.stateStore.getSnapshot().options
            val elapsedSec = (SystemClock.elapsedRealtime() - ringingStartedElapsedMs) / 1000.0
            val durationSec = options.fadeDurationSec.coerceAtLeast(1).toDouble()
            val progress = (elapsedSec / durationSec).coerceIn(0.0, 1.0)
            val start = options.fadeStartPercent
            val target = options.targetVolumePercent
            val currentVol = (start + (target - start) * progress).roundToInt().coerceIn(0, 100)

            val softwareGain = volumeController.setAlarmVolumePercent(currentVol)
            exoPlayer?.volume = if (progress >= 1.0) 1f else softwareGain

            val curState = app.stateStore.getRingingState()
            if (curState.currentVolumePercent != currentVol) {
                updateRingingState(
                    source = AudioSource.RADIO,
                    volumePercent = currentVol,
                    statusText = curState.streamStatusText
                )
            }

            if (progress < 1.0) {
                handler.postDelayed(this, 2_000L)
            }
        }
    }

    private val escalationRunnable = Runnable {
        if (!activeSession) return@Runnable
        AlarmLog.w("Eskalation erreicht -> wechsle auf lokalen Weckton bei 100 % Lautstärke")
        escalated = true
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(fadeRunnable)
        releaseExoPlayer()

        if (!localTonePlayer.isPlaying()) {
            startLocalTone(100, "Eskalation · Maximale Lautstärke")
        } else {
            volumeController.setAlarmVolumePercent(100, force = true)
            updateRingingState(
                source = AudioSource.TONE,
                volumePercent = 100,
                statusText = "Eskalation · Maximale Lautstärke"
            )
        }

        AlarmEventBus.emit(
            AlarmEventType.ESCALATED,
            mapOf("trigger_type" to activeType.wireValue, "test" to isTestRun)
        )
    }

    private val autoEndRunnable = Runnable {
        if (!activeSession) return@Runnable
        AlarmLog.i("Auto-Ende erreicht nach konfigurierter Dauer")
        val type = activeType
        val origin = originEpochMs
        val source = currentSource
        val wasEscalated = escalated
        val testRun = isTestRun

        stopRingingSession()
        app.alarmController.onAutoEnd(
            activeType = type,
            originEpochMs = origin,
            audioSource = source,
            escalated = wasEscalated,
            isTestRun = testRun
        )
    }

    private fun stopRingingSession() {
        activeSession = false
        stopAudioAndTimersOnly()
        volumeController.restoreOriginalVolume()
        abandonAlarmAudioFocus()
        releaseLocks()

        app.stateStore.updateRingingState { RingingState() }
        sendBroadcast(Intent(ACTION_CLOSE_RINGING_UI).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopAudioAndTimersOnly() {
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(fadeRunnable)
        handler.removeCallbacks(escalationRunnable)
        handler.removeCallbacks(autoEndRunnable)
        releaseExoPlayer()
        localTonePlayer.stop()
        watchdog = null
    }

    private fun releaseExoPlayer() {
        val player = exoPlayer ?: return
        exoPlayer = null
        runCatching { player.stop() }
        runCatching { player.release() }
    }

    private fun updateRingingState(
        source: AudioSource,
        volumePercent: Int = app.stateStore.getRingingState().currentVolumePercent,
        statusText: String = app.stateStore.getRingingState().streamStatusText
    ) {
        app.stateStore.updateRingingState {
            RingingState(
                isRinging = activeSession,
                activeType = activeType,
                audioSource = source,
                escalated = escalated,
                currentVolumePercent = volumePercent,
                streamStatusText = statusText,
                originEpochMs = originEpochMs,
                isTestRun = isTestRun
            )
        }
    }

    private fun launchRingingActivity() {
        val uiIntent = Intent(this, AlarmRingingActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        runCatching { startActivity(uiIntent) }
            .onFailure { AlarmLog.w("Konnte AlarmRingingActivity nicht direkt starten", it) }
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "HAExtAlarm:RingingWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "HAExtAlarm:RingingWifiLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun requestAlarmAudioFocus() {
        runCatching {
            abandonAlarmAudioFocus()
            val attrs = AndroidAudioAttributes.Builder()
                .setUsage(AndroidAudioAttributes.USAGE_ALARM)
                .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    AlarmLog.d("AudioFocus geändert: $change (Wecker spielt weiter)")
                }
                .build()
            val result = audioManager.requestAudioFocus(req)
            audioFocusRequest = req
            AlarmLog.i("AudioFocus (USAGE_ALARM, TRANSIENT_EXCLUSIVE) angefordert -> Ergebnis=$result")
        }.onFailure {
            AlarmLog.w("Konnte AudioFocus nicht anfordern (Wecker startet trotzdem)", it)
        }
    }

    private fun abandonAlarmAudioFocus() {
        val req = audioFocusRequest ?: return
        audioFocusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
            .onFailure { AlarmLog.w("Konnte AudioFocus nicht freigeben", it) }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val wakeChannel = NotificationChannel(
            CHANNEL_ID_WAKE,
            "Wecker (Bildschirm wecken)",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Weckt den Bildschirm bei ausgeschaltetem Display"
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val silentChannel = NotificationChannel(
            CHANNEL_ID_SILENT,
            "Aktiver Wecker",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Dezente Hintergrund-Benachrichtigung während des Klingelns"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(wakeChannel)
        nm.createNotificationChannel(silentChannel)
    }

    private fun buildRingingNotification(
        type: AlarmType,
        useHeadsUpFullScreen: Boolean
    ): Notification {
        val fullScreenIntent = Intent(this, AlarmRingingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPi = PendingIntent.getActivity(
            this,
            2001,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val label = when (type) {
            AlarmType.NACHWECKER -> "Nachwecker aktiv"
            AlarmType.SNOOZE -> "Schlummer-Wecker aktiv"
            AlarmType.TEST -> "Testalarm aktiv"
            else -> "Wecker klingelt"
        }
        val channelId = if (useHeadsUpFullScreen) CHANNEL_ID_WAKE else CHANNEL_ID_SILENT
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_alarm_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(label)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(fullScreenPi)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (useHeadsUpFullScreen) {
            builder
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(fullScreenPi, true)
        } else {
            builder.setPriority(NotificationCompat.PRIORITY_LOW)
        }
        return builder.build()
    }

    override fun onDestroy() {
        activeSession = false
        stopAudioAndTimersOnly()
        volumeController.restoreOriginalVolume()
        abandonAlarmAudioFocus()
        releaseLocks()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "de.alaze.haextendedalarmclock.RING_START"
        const val ACTION_STOP = "de.alaze.haextendedalarmclock.RING_STOP"
        const val ACTION_UI_VISIBLE = "de.alaze.haextendedalarmclock.RING_UI_VISIBLE"
        const val ACTION_CLOSE_RINGING_UI = "de.alaze.haextendedalarmclock.CLOSE_RINGING_UI"

        private const val EXTRA_ALARM_TYPE = "extra_alarm_type"
        private const val EXTRA_ORIGIN_EPOCH_MS = "extra_origin_epoch_ms"
        private const val EXTRA_FORCE_STREAM_FAIL = "extra_force_stream_fail"

        private const val CHANNEL_ID_WAKE = "ha_ext_alarm_ringing_wake"
        private const val CHANNEL_ID_SILENT = "ha_ext_alarm_ringing_silent"
        private const val NOTIFICATION_ID = 4101

        fun startRinging(
            context: Context,
            alarmType: AlarmType,
            originEpochMs: Long,
            forceStreamFail: Boolean
        ) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ALARM_TYPE, alarmType.wireValue)
                putExtra(EXTRA_ORIGIN_EPOCH_MS, originEpochMs)
                putExtra(EXTRA_FORCE_STREAM_FAIL, forceStreamFail)
            }
            context.startForegroundService(intent)
        }

        fun notifyUiVisible(context: Context) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_UI_VISIBLE
            }
            runCatching { context.startService(intent) }
        }

        fun stopRinging(context: Context) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
