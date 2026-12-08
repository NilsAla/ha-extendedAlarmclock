package de.alaze.haextendedalarmclock.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import de.alaze.haextendedalarmclock.HaAlarmApplication
import de.alaze.haextendedalarmclock.R
import de.alaze.haextendedalarmclock.alarm.AlarmRingingService
import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.AudioSource
import de.alaze.haextendedalarmclock.model.RingingState
import de.alaze.haextendedalarmclock.storage.AlarmStateStore
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Fullscreen alarm overlay designed for Echo Show 5 (960x480 landscape).
 * Appears over lockscreen & View Assist ONLY while ringing and releases the screen
 * immediately via finishAndRemoveTask() when stopped, snoozed, awake, or auto-ended.
 */
class AlarmRingingActivity : AppCompatActivity(), AlarmStateStore.Listener {

    private lateinit var tvClock: TextView
    private lateinit var tvDate: TextView
    private lateinit var tvAlarmType: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnStop: Button
    private lateinit var btnSnooze: Button

    private val handler = Handler(Looper.getMainLooper())
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY)
    private val dateFormatter = DateTimeFormatter.ofPattern("EEEE, d. MMMM", Locale.GERMANY)

    private val app: HaAlarmApplication
        get() = application as HaAlarmApplication

    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            closeSafely()
        }
    }

    private val clockTickRunnable = object : Runnable {
        override fun run() {
            updateClockDisplay()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Wake screen and display over lockscreen / dashboard
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_alarm_ringing)
        enterImmersiveMode()

        tvClock = findViewById(R.id.tvClock)
        tvDate = findViewById(R.id.tvDate)
        tvAlarmType = findViewById(R.id.tvAlarmType)
        tvStatus = findViewById(R.id.tvStatus)
        btnStop = findViewById(R.id.btnStop)
        btnSnooze = findViewById(R.id.btnSnooze)

        // Prevent accidental back press from hiding active ringing screen
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally ignore back press while alarm is ringing
            }
        })

        btnStop.setOnClickListener {
            app.alarmController.stopAlarm()
            closeSafely()
        }

        btnSnooze.setOnClickListener {
            app.alarmController.snoozeAlarm()
            closeSafely()
        }

        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(AlarmRingingService.ACTION_CLOSE_RINGING_UI),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        app.stateStore.addListener(this)

        renderState(app.stateStore.getSnapshot(), app.stateStore.getRingingState())
        updateClockDisplay()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        if (!app.stateStore.getRingingState().isRinging) {
            closeSafely()
            return
        }
        AlarmRingingService.notifyUiVisible(this)
        handler.post(clockTickRunnable)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveMode()
        }
    }

    override fun onPause() {
        handler.removeCallbacks(clockTickRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(clockTickRunnable)
        app.stateStore.removeListener(this)
        runCatching { unregisterReceiver(closeReceiver) }
        super.onDestroy()
    }

    override fun onStateChanged(snapshot: AlarmSnapshot, ringing: RingingState) {
        runOnUiThread {
            if (!ringing.isRinging) {
                closeSafely()
            } else {
                renderState(snapshot, ringing)
            }
        }
    }

    private fun closeSafely() {
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
        }
    }

    private fun updateClockDisplay() {
        val now = ZonedDateTime.now()
        tvClock.text = now.format(timeFormatter)
        tvDate.text = now.format(dateFormatter)
    }

    private fun renderState(snapshot: AlarmSnapshot, ringing: RingingState) {
        val typeLabel = when (ringing.activeType) {
            AlarmType.NACHWECKER -> "NACHWECKER"
            AlarmType.SNOOZE -> "SCHLUMMERN"
            AlarmType.ONCE -> "EINMALWECKER"
            AlarmType.TEST -> "TESTALARM"
            AlarmType.WEEKLY -> "WECKER"
            AlarmType.NONE -> "WECKER"
        }
        tvAlarmType.text = if (ringing.escalated) "$typeLabel · ESKALATION" else typeLabel

        val sourceLabel = when (ringing.audioSource) {
            AudioSource.RADIO -> "Radio"
            AudioSource.TONE -> "Lokaler Weckton"
            AudioSource.NONE -> "Starte…"
        }
        val detail = ringing.streamStatusText.takeIf { it.isNotBlank() } ?: sourceLabel
        tvStatus.text = "$detail · ${ringing.currentVolumePercent} %"

        btnSnooze.text = getString(R.string.btn_snooze_format, snapshot.options.snoozeMinutes)
    }

    private fun enterImmersiveMode() {
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
