package de.alaze.haextendedalarmclock.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.ScheduledAlarm
import de.alaze.haextendedalarmclock.receiver.AlarmTriggerReceiver
import de.alaze.haextendedalarmclock.ui.InfoActivity
import de.alaze.haextendedalarmclock.util.AlarmLog

/**
 * Wraps Android's AlarmManager.setAlarmClock() so exactly one exact, Doze-proof
 * alarm is registered at any time, plus a separate isolated slot for TEST alarms.
 */
class SystemAlarmManager(context: Context) {

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun scheduleNext(alarm: ScheduledAlarm?) {
        cancelMainAlarm()
        if (alarm == null) {
            AlarmLog.i("Kein nächster Wecker einzuplanen (AlarmManager geleert)")
            return
        }

        val triggerPi = buildTriggerPendingIntent(
            requestCode = REQ_MAIN_ALARM,
            alarmType = alarm.type,
            triggerEpochMs = alarm.triggerAtEpochMs,
            forceStreamFail = false,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showPi = PendingIntent.getActivity(
            appContext,
            REQ_SHOW_INFO,
            Intent(appContext, InfoActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val info = AlarmManager.AlarmClockInfo(alarm.triggerAtEpochMs, showPi)
        alarmManager.setAlarmClock(info, triggerPi)
        AlarmLog.i("AlarmManager geplant: ${alarm.type.wireValue} um ${alarm.isoString()}")
    }

    fun scheduleTestAlarm(delaySeconds: Int, forceStreamFail: Boolean): Long {
        val triggerAtMs = System.currentTimeMillis() + delaySeconds.coerceIn(1, 300) * 1000L
        val triggerPi = buildTriggerPendingIntent(
            requestCode = REQ_TEST_ALARM,
            alarmType = AlarmType.TEST,
            triggerEpochMs = triggerAtMs,
            forceStreamFail = forceStreamFail,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showPi = PendingIntent.getActivity(
            appContext,
            REQ_SHOW_INFO,
            Intent(appContext, InfoActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, showPi), triggerPi)
        AlarmLog.i("TEST-Alarm geplant in ${delaySeconds}s (streamFail=$forceStreamFail)")
        return triggerAtMs
    }

    fun cancelMainAlarm() {
        val existing = PendingIntent.getBroadcast(
            appContext,
            REQ_MAIN_ALARM,
            Intent(appContext, AlarmTriggerReceiver::class.java).setAction(ACTION_ALARM_TRIGGER),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    /**
     * Verifies that our main alarm PendingIntent is actually registered in AlarmManager
     * and matches the expected trigger timestamp.
     */
    fun isMainAlarmScheduled(expectedEpochMs: Long?): Boolean {
        val existing = PendingIntent.getBroadcast(
            appContext,
            REQ_MAIN_ALARM,
            Intent(appContext, AlarmTriggerReceiver::class.java).setAction(ACTION_ALARM_TRIGGER),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (expectedEpochMs == null) {
            return existing == null
        }
        if (existing == null) return false

        val sysNext = alarmManager.nextAlarmClock
        // If another app has an earlier alarm, our PendingIntent still exists;
        // if system has NO alarmClock at all, ours was definitely wiped (e.g. Force Stop).
        if (sysNext == null) return false
        return sysNext.triggerTime <= expectedEpochMs
    }

    private fun buildTriggerPendingIntent(
        requestCode: Int,
        alarmType: AlarmType,
        triggerEpochMs: Long,
        forceStreamFail: Boolean,
        flags: Int
    ): PendingIntent {
        val intent = Intent(appContext, AlarmTriggerReceiver::class.java).apply {
            action = ACTION_ALARM_TRIGGER
            putExtra(EXTRA_ALARM_TYPE, alarmType.wireValue)
            putExtra(EXTRA_TRIGGER_EPOCH_MS, triggerEpochMs)
            putExtra(EXTRA_FORCE_STREAM_FAIL, forceStreamFail)
        }
        return PendingIntent.getBroadcast(appContext, requestCode, intent, flags)
    }

    companion object {
        const val ACTION_ALARM_TRIGGER = "de.alaze.haextendedalarmclock.ACTION_ALARM_TRIGGER"
        const val EXTRA_ALARM_TYPE = "extra_alarm_type"
        const val EXTRA_TRIGGER_EPOCH_MS = "extra_trigger_epoch_ms"
        const val EXTRA_FORCE_STREAM_FAIL = "extra_force_stream_fail"

        private const val REQ_MAIN_ALARM = 1001
        private const val REQ_TEST_ALARM = 1002
        private const val REQ_SHOW_INFO = 1003
    }
}
