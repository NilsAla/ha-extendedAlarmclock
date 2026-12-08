package de.alaze.haextendedalarmclock.mqtt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.R
import de.alaze.haextendedalarmclock.alarm.AlarmEventBus
import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.MqttConfig
import de.alaze.haextendedalarmclock.model.RingingState
import de.alaze.haextendedalarmclock.model.ValidationUtils
import de.alaze.haextendedalarmclock.scheduler.AlarmScheduler
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import de.alaze.haextendedalarmclock.ui.InfoActivity
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Decoupled Foreground Service running Eclipse Paho mqttv3 directly.
 * Never blocks or interferes with local alarm execution; reconnects with exponential backoff.
 */
class MqttForegroundService : Service(), AlarmStateStore.Listener, AlarmEventBus.Listener {

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "HAExtAlarm-MQTT").apply { isDaemon = true }
    }

    private var client: MqttAsyncClient? = null
    private var activeConfig: MqttConfig? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var backoffSec = INITIAL_BACKOFF_SEC
    private var destroyed = false
    private val lastPublishedStates = mutableMapOf<String, String>()

    // Dynamically registered because Android 8+ blocks manifest delivery of implicit ACTION_DATE_CHANGED
    private val dateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_DATE_CHANGED) {
                AlarmLog.i("Datumswechsel erkannt (ACTION_DATE_CHANGED) -> plane Wecker neu")
                app.alarmController.recalculateAndSchedule("system:ACTION_DATE_CHANGED")
            }
        }
    }

    private val app: HaAlarmApplication
        get() = application as HaAlarmApplication

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        if (app.stateStore.getSnapshot().web.enabled && !app.localWebServer.isRunning) {
            app.localWebServer.start()
        }
        startForeground(NOTIFICATION_ID, buildNotification("Dienst aktiv · Web-UI :${app.localWebServer.boundPort}"))
        app.stateStore.addListener(this)
        AlarmEventBus.addListener(this)
        ContextCompat.registerReceiver(
            this,
            dateChangedReceiver,
            IntentFilter(Intent.ACTION_DATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT, ACTION_START, null -> {
                executor.execute { connectOrReconnect(forceReconnect = intent?.action == ACTION_RECONNECT) }
            }
        }
        return START_STICKY
    }

    private fun connectOrReconnect(forceReconnect: Boolean) {
        if (destroyed) return
        val cfg = app.stateStore.getSnapshot().mqtt
        if (!cfg.isConfigured) {
            AlarmLog.i("MQTT nicht konfiguriert -> warte auf Web-UI oder SET_MQTT")
            disconnectInternal()
            isConnected = false
            lastError = "Nicht konfiguriert"
            val webHint = if (app.localWebServer.isRunning) "Web-UI :${app.localWebServer.boundPort} · " else ""
            updateNotification("${webHint}MQTT nicht konfiguriert")
            return
        }

        if (!forceReconnect && client?.isConnected == true && activeConfig == cfg) {
            return
        }

        cancelTasks()
        disconnectInternal()
        lastPublishedStates.clear()
        activeConfig = cfg

        val scheme = if (cfg.useTls) "ssl" else "tcp"
        val brokerUri = "$scheme://${cfg.host}:${cfg.port}"
        val prefix = cfg.effectiveTopicPrefix()
        val clientId = cfg.effectiveClientId()

        try {
            val mqttClient = MqttAsyncClient(brokerUri, clientId, MemoryPersistence())
            mqttClient.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) {
                    AlarmLog.w("MQTT-Verbindung verloren: ${cause?.message}")
                    isConnected = false
                    lastError = cause?.message ?: "Verbindung verloren"
                    updateNotification("MQTT getrennt – verbinde neu…")
                    executor.execute { scheduleReconnect() }
                }

                override fun messageArrived(topic: String, message: MqttMessage) {
                    handleIncomingMessage(topic, message)
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
            })

            val options = MqttConnectOptions().apply {
                isCleanSession = true
                isAutomaticReconnect = false // managed cleanly via our own exponential backoff
                connectionTimeout = 15
                keepAliveInterval = 45
                // Default Paho maxInflight=10 drops QoS-1 messages (32202) during discovery/state bursts
                maxInflight = MQTT_MAX_INFLIGHT
                if (cfg.username.isNotBlank()) {
                    userName = cfg.username
                    password = cfg.password.toCharArray()
                }
                setWill("$prefix/availability", "offline".toByteArray(StandardCharsets.UTF_8), 1, true)
            }

            client = mqttClient
            AlarmLog.i("Verbinde zu MQTT-Broker $brokerUri (clientId=$clientId)")
            mqttClient.connect(options).waitForCompletion(20_000L)

            // Connected!
            backoffSec = INITIAL_BACKOFF_SEC
            isConnected = true
            lastError = null
            AlarmLog.i("MQTT verbunden mit $brokerUri")
            val webHint = if (app.localWebServer.isRunning) " · Web-UI :${app.localWebServer.boundPort}" else ""
            updateNotification("MQTT verbunden (${cfg.host})$webHint")

            // Self-check AlarmManager on every MQTT connect as required
            runCatching {
                app.alarmController.verifyAndRescheduleIfMissing("mqtt_connect")
            }.onFailure { AlarmLog.w("AlarmManager Self-Check bei MQTT-Connect fehlgeschlagen", it) }

            subscribeTopics(mqttClient, prefix)
            publishDiscoveryAndFullState(mqttClient, cfg)
            startHeartbeatLoop()
        } catch (t: Throwable) {
            isConnected = false
            lastError = t.message ?: t.javaClass.simpleName
            AlarmLog.w("MQTT-Connect fehlgeschlagen (${lastError}) – nächster Versuch in ${backoffSec}s")
            updateNotification("MQTT offline – erneuter Versuch in ${backoffSec}s")
            disconnectInternal()
            scheduleReconnect()
        }
    }

    private fun subscribeTopics(mqttClient: MqttAsyncClient, prefix: String) {
        val topics = arrayOf(
            "$prefix/cmd/#",
            "$prefix/exceptions/set",
            "homeassistant/status"
        )
        val qos = intArrayOf(1, 1, 0)
        mqttClient.subscribe(topics, qos).waitForCompletion(10_000L)
    }

    private fun publishDiscoveryAndFullState(mqttClient: MqttAsyncClient, cfg: MqttConfig) {
        val prefix = cfg.effectiveTopicPrefix()
        lastPublishedStates.clear()

        // Publish availability = online (retained)
        publishRaw(mqttClient, "$prefix/availability", "online", qos = 1, retained = true)

        // Publish Home Assistant MQTT Discovery configs (retained)
        HaDiscoveryBuilder.buildAll(cfg).forEach { msg ->
            publishRaw(mqttClient, msg.topic, msg.payload, qos = 1, retained = true)
        }

        // Publish all current retained states + immediate heartbeat
        publishAllStates(
            mqttClient,
            cfg,
            app.stateStore.getSnapshot(),
            app.stateStore.getRingingState(),
            forceAll = true
        )
        publishHeartbeat(mqttClient, prefix)
    }

    private fun publishAllStates(
        mqttClient: MqttAsyncClient,
        cfg: MqttConfig,
        snap: AlarmSnapshot,
        ringing: RingingState,
        forceAll: Boolean = false
    ) {
        val prefix = cfg.effectiveTopicPrefix()
        val now = ZonedDateTime.now()
        val next = AlarmScheduler.computeNextAlarm(snap, now)

        val attrs = JSONObject().apply {
            put("timestamp", snap.lastRun.timestampIso ?: JSONObject.NULL)
            put("trigger_type", snap.lastRun.triggerType.wireValue)
            put("source", snap.lastRun.audioSource.wireValue)
            put("escalated", snap.lastRun.escalated)
        }

        val stateMap = linkedMapOf(
            "$prefix/state/ringing" to if (ringing.isRinging) "ON" else "OFF",
            "$prefix/state/next_alarm" to (next?.isoString() ?: "None"),
            "$prefix/state/next_alarm_type" to (next?.type ?: AlarmType.NONE).wireValue,
            "$prefix/state/source" to ringing.audioSource.wireValue,
            "$prefix/state/last_alarm" to snap.lastRun.result,
            "$prefix/state/last_alarm_attrs" to attrs.toString(),
            "$prefix/state/weekly_enabled" to if (snap.weekly.enabled) "ON" else "OFF",
            "$prefix/state/skip_next" to if (AlarmScheduler.isSkipActive(snap, now)) "ON" else "OFF",
            "$prefix/state/weekly_time" to snap.weekly.time,
            "$prefix/state/weekly_days" to snap.weekly.daysWireString(),
            "$prefix/state/once_alarm" to (snap.onceDateTimeIso ?: ""),
            "$prefix/state/stream_url" to snap.options.streamUrl,
            "$prefix/state/target_volume" to snap.options.targetVolumePercent.toString(),
            "$prefix/state/nachwecker_offset" to snap.options.nachweckerOffsetMinutes.toString(),
            "$prefix/state/snooze_minutes" to snap.options.snoozeMinutes.toString(),
            "$prefix/state/exceptions_count" to snap.exceptionDates.size.toString()
        )

        for ((topic, payload) in stateMap) {
            if (!forceAll && lastPublishedStates[topic] == payload) continue
            publishRaw(mqttClient, topic, payload, qos = 1, retained = true)
            lastPublishedStates[topic] = payload
        }
    }

    private fun publishHeartbeat(mqttClient: MqttAsyncClient, prefix: String) {
        val nowIso = ValidationUtils.formatIso(System.currentTimeMillis(), ZoneId.systemDefault())
        lastHeartbeatIso = nowIso
        publishRaw(mqttClient, "$prefix/state/heartbeat", nowIso, qos = 0, retained = true)
    }

    private fun startHeartbeatLoop() {
        heartbeatTask?.cancel(false)
        heartbeatTask = executor.scheduleWithFixedDelay(
            {
                val c = client
                val cfg = activeConfig
                if (!destroyed && c != null && c.isConnected && cfg != null) {
                    runCatching { publishHeartbeat(c, cfg.effectiveTopicPrefix()) }
                        .onFailure { AlarmLog.w("Heartbeat-Publish fehlgeschlagen", it) }
                }
            },
            HEARTBEAT_INTERVAL_SEC,
            HEARTBEAT_INTERVAL_SEC,
            TimeUnit.SECONDS
        )
    }

    private fun handleIncomingMessage(topic: String, message: MqttMessage) {
        val payload = String(message.payload, StandardCharsets.UTF_8).trim()
        val cfg = activeConfig ?: return
        val prefix = cfg.effectiveTopicPrefix()

        // Home Assistant birth message -> re-announce discovery and current states
        if (topic == "homeassistant/status") {
            if (payload.equals("online", ignoreCase = true)) {
                executor.execute {
                    val c = client
                    if (c != null && c.isConnected) {
                        AlarmLog.i("Home Assistant online -> sende Discovery & Status erneut")
                        runCatching { publishDiscoveryAndFullState(c, cfg) }
                    }
                }
            }
            return
        }

        // CRITICAL: Never process retained messages on command topics!
        if (message.isRetained) {
            AlarmLog.w("Ignoriere retained Command-Nachricht auf $topic")
            return
        }

        AlarmLog.i("MQTT-Befehl empfangen: $topic -> $payload")
        executor.execute {
            runCatching {
                when (topic) {
                    "$prefix/exceptions/set" -> {
                        app.alarmController.setExceptionsFromJson(payload)
                            .onFailure { AlarmLog.w("MQTT exceptions/set Fehler: ${it.message}") }
                    }
                    "$prefix/cmd/weekly_enabled/set" -> {
                        val on = payload.equals("ON", ignoreCase = true) || payload.equals("true", ignoreCase = true)
                        app.alarmController.setWeekly(time = null, days = null, enabled = on)
                    }
                    "$prefix/cmd/skip_next/set" -> {
                        val skip = payload.equals("ON", ignoreCase = true) || payload.equals("true", ignoreCase = true)
                        if (skip) app.alarmController.skipNext() else app.alarmController.unskip()
                    }
                    "$prefix/cmd/weekly_time/set" -> {
                        app.alarmController.setWeekly(time = payload, days = null, enabled = null)
                            .onFailure { AlarmLog.w("MQTT weekly_time Fehler: ${it.message}") }
                    }
                    "$prefix/cmd/weekly_days/set" -> {
                        val days = ValidationUtils.parseDays(payload)
                        if (days != null) {
                            app.alarmController.setWeekly(time = null, days = days, enabled = null)
                        } else {
                            AlarmLog.w("MQTT weekly_days ungültig: '$payload'")
                        }
                    }
                    "$prefix/cmd/once_alarm/set" -> {
                        app.alarmController.setOnce(payload)
                            .onFailure { AlarmLog.w("MQTT once_alarm Fehler: ${it.message}") }
                    }
                    "$prefix/cmd/stream_url/set" -> {
                        app.alarmController.setOptions(streamUrl = payload)
                            .onFailure { AlarmLog.w("MQTT stream_url Fehler: ${it.message}") }
                    }
                    "$prefix/cmd/target_volume/set" -> {
                        payload.toDoubleOrNull()?.toInt()?.let {
                            app.alarmController.setOptions(targetVolumePercent = it)
                        }
                    }
                    "$prefix/cmd/nachwecker_offset/set" -> {
                        payload.toDoubleOrNull()?.toInt()?.let {
                            app.alarmController.setOptions(nachweckerOffsetMinutes = it)
                        }
                    }
                    "$prefix/cmd/snooze_minutes/set" -> {
                        payload.toDoubleOrNull()?.toInt()?.let {
                            app.alarmController.setOptions(snoozeMinutes = it)
                        }
                    }
                    "$prefix/cmd/action/stop" -> app.alarmController.stopAlarm()
                    "$prefix/cmd/action/snooze" -> app.alarmController.snoozeAlarm()
                    "$prefix/cmd/action/awake" -> app.alarmController.markAwake()
                    "$prefix/cmd/action/test" -> app.alarmController.triggerTest(forceStreamFail = false, delaySeconds = 10)
                    "$prefix/cmd/action/test_stream_fail" -> app.alarmController.triggerTest(forceStreamFail = true, delaySeconds = 10)
                    "$prefix/cmd/action/ota_update" -> app.alarmController.triggerOtaUpdateInBackground()
                    else -> AlarmLog.d("Unbekanntes MQTT-Topic ignoriert: $topic")
                }
            }.onFailure {
                AlarmLog.w("Fehler bei Verarbeitung von MQTT-Nachricht $topic", it)
            }
        }
    }

    override fun onStateChanged(snapshot: AlarmSnapshot, ringing: RingingState) {
        executor.execute {
            val c = client
            val cfg = activeConfig
            if (!destroyed && c != null && c.isConnected && cfg != null) {
                runCatching { publishAllStates(c, cfg, snapshot, ringing) }
                    .onFailure { AlarmLog.w("MQTT-Status-Publish fehlgeschlagen", it) }
            }
        }
    }

    override fun onAlarmEvent(eventType: AlarmEventType, attributes: Map<String, Any?>) {
        executor.execute {
            val c = client
            val cfg = activeConfig
            if (!destroyed && c != null && c.isConnected && cfg != null) {
                val obj = JSONObject().apply {
                    put("event_type", eventType.wireValue)
                    put("timestamp", ValidationUtils.formatIso(System.currentTimeMillis(), ZoneId.systemDefault()))
                    attributes.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
                }
                // Events are NEVER retained!
                runCatching {
                    publishRaw(c, "${cfg.effectiveTopicPrefix()}/event", obj.toString(), qos = 1, retained = false)
                }.onFailure { AlarmLog.w("MQTT-Event-Publish fehlgeschlagen", it) }
            }
        }
    }

    private fun publishRaw(
        mqttClient: MqttAsyncClient,
        topic: String,
        payload: String,
        qos: Int,
        retained: Boolean
    ) {
        val msg = MqttMessage(payload.toByteArray(StandardCharsets.UTF_8)).apply {
            this.qos = qos
            isRetained = retained
        }
        mqttClient.publish(topic, msg)
    }

    private fun scheduleReconnect() {
        if (destroyed) return
        reconnectTask?.cancel(false)
        val delay = backoffSec
        backoffSec = (backoffSec * 2).coerceAtMost(MAX_BACKOFF_SEC)
        reconnectTask = executor.schedule(
            { connectOrReconnect(forceReconnect = true) },
            delay,
            TimeUnit.SECONDS
        )
    }

    private fun cancelTasks() {
        reconnectTask?.cancel(false)
        reconnectTask = null
        heartbeatTask?.cancel(false)
        heartbeatTask = null
    }

    private fun disconnectInternal() {
        val c = client ?: return
        client = null
        runCatching { if (c.isConnected) c.disconnectForcibly(2_000L, 2_000L) }
        runCatching { c.close() }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "MQTT-Hintergrunddienst",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Dezente Statusbenachrichtigung für Home-Assistant-Verbindung"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val infoPi = PendingIntent.getActivity(
            this,
            3001,
            Intent(this, InfoActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(infoPi)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    override fun onDestroy() {
        destroyed = true
        runCatching { unregisterReceiver(dateChangedReceiver) }
        app.stateStore.removeListener(this)
        AlarmEventBus.removeListener(this)
        cancelTasks()
        executor.execute {
            val c = client
            val cfg = activeConfig
            if (c != null && c.isConnected && cfg != null) {
                runCatching {
                    publishRaw(c, "${cfg.effectiveTopicPrefix()}/availability", "offline", 1, true)
                }
            }
            disconnectInternal()
        }
        executor.shutdown()
        isConnected = false
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "de.alaze.haextendedalarmclock.MQTT_START"
        private const val ACTION_RECONNECT = "de.alaze.haextendedalarmclock.MQTT_RECONNECT"
        private const val CHANNEL_ID = "ha_ext_alarm_mqtt"
        private const val NOTIFICATION_ID = 4201

        private const val INITIAL_BACKOFF_SEC = 5L
        private const val MAX_BACKOFF_SEC = 60L
        private const val HEARTBEAT_INTERVAL_SEC = 60L
        private const val MQTT_MAX_INFLIGHT = 128

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        var lastHeartbeatIso: String? = null
            private set

        fun startOrReconnect(context: Context) {
            val intent = Intent(context, MqttForegroundService::class.java).apply {
                action = ACTION_RECONNECT
            }
            runCatching { context.startForegroundService(intent) }
                .onFailure { AlarmLog.w("Konnte MqttForegroundService nicht starten", it) }
        }
    }
}
