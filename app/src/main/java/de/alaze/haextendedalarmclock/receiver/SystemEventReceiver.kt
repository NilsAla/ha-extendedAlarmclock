package de.alaze.haextendedalarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.mqtt.MqttForegroundService
import de.alaze.haextendedalarmclock.util.AlarmLog

/**
 * Direct-Boot-aware system receiver rescheduling the next alarm after reboots,
 * app updates, and time/timezone/date changes.
 */
class SystemEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        AlarmLog.i("SystemEventReceiver: $action")
        val app = context.applicationContext as HaAlarmApplication

        app.alarmController.recalculateAndSchedule("system:$action")

        // Keep background service & local Web-UI alive after reboot or OTA update
        MqttForegroundService.startOrReconnect(context.applicationContext)
    }
}
