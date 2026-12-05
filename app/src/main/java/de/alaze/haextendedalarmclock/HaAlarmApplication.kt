package de.alaze.haextendedalarmclock

import android.app.Application
import de.alaze.haextendedalarmclock.alarm.AlarmController
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.scheduler.SystemAlarmManager
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import de.alaze.haextendedalarmclock.util.AlarmLog

class HaAlarmApplication : Application() {

    lateinit var stateStore: AlarmStateStore
        private set
    lateinit var systemAlarmManager: SystemAlarmManager
        private set
    lateinit var alarmController: AlarmController
        private set

    override fun onCreate() {
        super.onCreate()
        AlarmLog.i("HaAlarmApplication onCreate (v${BuildConfig.VERSION_NAME})")

        stateStore = AlarmStateStore(this)
        systemAlarmManager = SystemAlarmManager(this)
        alarmController = AlarmController(this, stateStore, systemAlarmManager)

        // Self-check on every app start: verify AlarmManager really holds our next alarm
        alarmController.verifyAndRescheduleIfMissing("app_start")

        // Start decoupled MQTT service if broker is configured
        if (stateStore.getSnapshot().mqtt.isConfigured) {
            MqttForegroundService.startOrReconnect(this)
        }
    }
}
