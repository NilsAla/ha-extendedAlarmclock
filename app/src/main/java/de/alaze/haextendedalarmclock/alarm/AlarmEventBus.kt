package de.alaze.haextendedalarmclock.alarm

import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.util.AlarmLog
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Decoupled internal event bus so AlarmRingingService and AlarmController can publish
 * HA alarm events without any hard dependency on MQTT connectivity.
 */
object AlarmEventBus {

    interface Listener {
        fun onAlarmEvent(eventType: AlarmEventType, attributes: Map<String, Any?>)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun emit(eventType: AlarmEventType, attributes: Map<String, Any?> = emptyMap()) {
        AlarmLog.i("Event: ${eventType.wireValue} $attributes")
        for (listener in listeners) {
            runCatching { listener.onAlarmEvent(eventType, attributes) }
                .onFailure { AlarmLog.w("EventBus listener error", it) }
        }
    }
}
