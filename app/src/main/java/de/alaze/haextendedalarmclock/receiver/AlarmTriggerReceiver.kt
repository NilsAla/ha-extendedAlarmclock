package de.alaze.haextendedalarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.scheduler.SystemAlarmManager
import de.alaze.haextendedalarmclock.util.AlarmLog

class AlarmTriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val type = AlarmType.fromWire(intent.getStringExtra(SystemAlarmManager.EXTRA_ALARM_TYPE))
        val triggerEpochMs = intent.getLongExtra(
            SystemAlarmManager.EXTRA_TRIGGER_EPOCH_MS,
            System.currentTimeMillis()
        )
        val forceStreamFail = intent.getBooleanExtra(
            SystemAlarmManager.EXTRA_FORCE_STREAM_FAIL,
            false
        )

        AlarmLog.i("AlarmTriggerReceiver ausgelöst: type=${type.wireValue}, forceStreamFail=$forceStreamFail")
        val app = context.applicationContext as HaAlarmApplication
        app.alarmController.onAlarmTriggered(type, triggerEpochMs, forceStreamFail)
    }
}
