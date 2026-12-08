package de.alaze.haextendedalarmclock.mqtt

import de.alaze.haextendedalarmclock.BuildConfig
import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.model.MqttConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds Home Assistant MQTT Discovery payloads for all entities under one unified device.
 */
object HaDiscoveryBuilder {

    data class DiscoveryMessage(val topic: String, val payload: String)

    fun buildAll(config: MqttConfig): List<DiscoveryMessage> {
        val slug = config.effectiveSlug()
        val prefix = config.effectiveTopicPrefix()
        val availTopic = "$prefix/availability"
        val deviceObj = JSONObject().apply {
            put("identifiers", JSONArray().put("ha_ext_alarm_$slug"))
            put("name", config.deviceName)
            put("manufacturer", "Custom")
            put("model", "HA Extended Alarm Clock")
            put("sw_version", BuildConfig.VERSION_NAME)
        }

        val list = mutableListOf<DiscoveryMessage>()

        fun addEntity(
            component: String,
            objectId: String,
            name: String,
            includeAvailability: Boolean = true,
            configure: JSONObject.() -> Unit
        ) {
            val payload = JSONObject().apply {
                put("name", name)
                put("unique_id", "ha_ext_alarm_${slug}_$objectId")
                put("device", deviceObj)
                if (includeAvailability) {
                    put("availability_topic", availTopic)
                    put("payload_available", "online")
                    put("payload_not_available", "offline")
                }
                configure()
            }
            val topic = "homeassistant/$component/ha_ext_alarm_$slug/$objectId/config"
            list.add(DiscoveryMessage(topic, payload.toString()))
        }

        // --- binary_sensor ---
        // Online sensor intentionally omits availability_topic so LWT "offline" shows as OFF instead of unavailable
        addEntity("binary_sensor", "online", "Online", includeAvailability = false) {
            put("state_topic", availTopic)
            put("payload_on", "online")
            put("payload_off", "offline")
            put("device_class", "connectivity")
            put("icon", "mdi:lan-connect")
        }
        addEntity("binary_sensor", "ringing", "Klingelt") {
            put("state_topic", "$prefix/state/ringing")
            put("payload_on", "ON")
            put("payload_off", "OFF")
            put("icon", "mdi:alarm-light")
        }

        // --- sensor ---
        addEntity("sensor", "next_alarm", "Nächster Wecker") {
            put("state_topic", "$prefix/state/next_alarm")
            put("device_class", "timestamp")
            put("icon", "mdi:alarm")
        }
        addEntity("sensor", "next_alarm_type", "Art nächster Wecker") {
            put("state_topic", "$prefix/state/next_alarm_type")
            put("icon", "mdi:tag-outline")
        }
        addEntity("sensor", "source", "Quelle") {
            put("state_topic", "$prefix/state/source")
            put("icon", "mdi:radio")
        }
        addEntity("sensor", "last_alarm", "Letzter Weckvorgang") {
            put("state_topic", "$prefix/state/last_alarm")
            put("json_attributes_topic", "$prefix/state/last_alarm_attrs")
            put("icon", "mdi:history")
        }
        addEntity("sensor", "last_heartbeat", "Letzter Heartbeat") {
            put("state_topic", "$prefix/state/heartbeat")
            put("device_class", "timestamp")
            put("entity_category", "diagnostic")
            put("icon", "mdi:heart-pulse")
        }
        addEntity("sensor", "exceptions_count", "Ausnahmen-Anzahl") {
            put("state_topic", "$prefix/state/exceptions_count")
            put("entity_category", "diagnostic")
            put("icon", "mdi:calendar-remove")
        }

        // --- switch ---
        addEntity("switch", "weekly_enabled", "Wiederkehrender Wecker aktiv") {
            put("state_topic", "$prefix/state/weekly_enabled")
            put("command_topic", "$prefix/cmd/weekly_enabled/set")
            put("payload_on", "ON")
            put("payload_off", "OFF")
            put("icon", "mdi:alarm-check")
        }
        addEntity("switch", "skip_next", "Nächsten Termin aussetzen") {
            put("state_topic", "$prefix/state/skip_next")
            put("command_topic", "$prefix/cmd/skip_next/set")
            put("payload_on", "ON")
            put("payload_off", "OFF")
            put("icon", "mdi:alarm-off")
        }

        // --- text ---
        addEntity("text", "weekly_time", "Weckzeit") {
            put("state_topic", "$prefix/state/weekly_time")
            put("command_topic", "$prefix/cmd/weekly_time/set")
            put("pattern", "^([01]\\d|2[0-3]):[0-5]\\d$")
            put("icon", "mdi:clock-outline")
        }
        addEntity("text", "weekly_days", "Wochentage") {
            put("state_topic", "$prefix/state/weekly_days")
            put("command_topic", "$prefix/cmd/weekly_days/set")
            put("pattern", "^(|[1-7](,[1-7])*)$")
            put("icon", "mdi:calendar-week")
        }
        addEntity("text", "once_alarm", "Einmaliger Wecker") {
            put("state_topic", "$prefix/state/once_alarm")
            put("command_topic", "$prefix/cmd/once_alarm/set")
            put("icon", "mdi:calendar-clock")
        }
        addEntity("text", "stream_url", "Stream-URL") {
            put("state_topic", "$prefix/state/stream_url")
            put("command_topic", "$prefix/cmd/stream_url/set")
            put("icon", "mdi:radio-tower")
        }

        // --- number ---
        addEntity("number", "target_volume", "Ziellautstärke") {
            put("state_topic", "$prefix/state/target_volume")
            put("command_topic", "$prefix/cmd/target_volume/set")
            put("min", 0)
            put("max", 100)
            put("step", 1)
            put("unit_of_measurement", "%")
            put("mode", "slider")
            put("icon", "mdi:volume-high")
        }
        addEntity("number", "nachwecker_offset", "Nachwecker-Versatz") {
            put("state_topic", "$prefix/state/nachwecker_offset")
            put("command_topic", "$prefix/cmd/nachwecker_offset/set")
            put("min", 5)
            put("max", 180)
            put("step", 1)
            put("unit_of_measurement", "min")
            put("mode", "box")
            put("icon", "mdi:alarm-plus")
        }
        addEntity("number", "snooze_minutes", "Snooze-Dauer") {
            put("state_topic", "$prefix/state/snooze_minutes")
            put("command_topic", "$prefix/cmd/snooze_minutes/set")
            put("min", 1)
            put("max", 60)
            put("step", 1)
            put("unit_of_measurement", "min")
            put("mode", "box")
            put("icon", "mdi:alarm-snooze")
        }

        // --- button ---
        addEntity("button", "stop", "Stopp") {
            put("command_topic", "$prefix/cmd/action/stop")
            put("payload_press", "PRESS")
            put("icon", "mdi:stop-circle-outline")
        }
        addEntity("button", "snooze", "Snooze") {
            put("command_topic", "$prefix/cmd/action/snooze")
            put("payload_press", "PRESS")
            put("icon", "mdi:alarm-snooze")
        }
        addEntity("button", "awake", "Wach") {
            put("command_topic", "$prefix/cmd/action/awake")
            put("payload_press", "PRESS")
            put("icon", "mdi:account-check")
        }
        addEntity("button", "test", "Test in 10 s") {
            put("command_topic", "$prefix/cmd/action/test")
            put("payload_press", "PRESS")
            put("icon", "mdi:bell-ring-outline")
        }
        addEntity("button", "test_stream_fail", "Test Stream-Ausfall") {
            put("command_topic", "$prefix/cmd/action/test_stream_fail")
            put("payload_press", "PRESS")
            put("icon", "mdi:wifi-alert")
        }
        addEntity("button", "ota_update", "Update installieren") {
            put("command_topic", "$prefix/cmd/action/ota_update")
            put("payload_press", "PRESS")
            put("entity_category", "config")
            put("icon", "mdi:cellphone-arrow-down")
        }

        // --- event ---
        addEntity("event", "alarm_event", "Weckereignisse") {
            put("state_topic", "$prefix/event")
            val types = JSONArray()
            AlarmEventType.entries.forEach { types.put(it.wireValue) }
            put("event_types", types)
            put("icon", "mdi:bell-badge-outline")
        }

        return list
    }
}
