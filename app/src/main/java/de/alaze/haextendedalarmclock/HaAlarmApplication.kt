package de.alaze.haextendedalarmclock

import android.app.Application
import de.alaze.haextendedalarmclock.alarm.AlarmController
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.scheduler.SystemAlarmManager
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import de.alaze.haextendedalarmclock.util.AlarmLog
import de.alaze.haextendedalarmclock.web.AndroidWebServerDelegate
import de.alaze.haextendedalarmclock.web.LocalWebServer

class HaAlarmApplication : Application() {

    lateinit var stateStore: AlarmStateStore
        private set
    lateinit var systemAlarmManager: SystemAlarmManager
        private set
    lateinit var alarmController: AlarmController
        private set
    lateinit var localWebServer: LocalWebServer
        private set

    override fun onCreate() {
        super.onCreate()
        AlarmLog.i("HaAlarmApplication onCreate (v${BuildConfig.VERSION_NAME})")

        stateStore = AlarmStateStore(this)
        systemAlarmManager = SystemAlarmManager(this)
        alarmController = AlarmController(this, stateStore, systemAlarmManager)

        val webCfg = stateStore.getSnapshot().web
        localWebServer = LocalWebServer(
            delegate = AndroidWebServerDelegate(this, alarmController),
            preferredPort = webCfg.port
        )
        if (webCfg.enabled) {
            localWebServer.start()
        }

        // Self-check on every app start: verify AlarmManager really holds our next alarm
        alarmController.verifyAndRescheduleIfMissing("app_start")

        // Keep lightweight background service running for MQTT & reachable LAN Web-UI
        MqttForegroundService.startOrReconnect(this)
    }
}
