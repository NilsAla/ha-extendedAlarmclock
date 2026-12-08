package de.alaze.haextendedalarmclock.mqtt

import de.alaze.haextendedalarmclock.model.AlarmEventType
import de.alaze.haextendedalarmclock.model.MqttConfig
import de.alaze.haextendedalarmclock.model.ValidationUtils
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HaDiscoveryBuilderTest {

    @Test
    fun discoveryContainsAll24EntitiesWithUniqueIdsAndValidJson() {
        val cfg = MqttConfig(
            host = "192.168.42.10",
            deviceName = "Nachttisch-Wecker"
        )
        val messages = HaDiscoveryBuilder.buildAll(cfg)
        assertEquals(24, messages.size)

        val uniqueIds = mutableSetOf<String>()
        for (msg in messages) {
            val json = JSONObject(msg.payload)
            val uid = json.getString("unique_id")
            assertTrue("Duplicate unique_id: $uid", uniqueIds.add(uid))
            val device = json.getJSONObject("device")
            assertEquals("HA Extended Alarm Clock", device.getString("model"))
            assertEquals("Nachttisch-Wecker", device.getString("name"))
        }

        // Verify Online binary_sensor omits availability_topic so LWT offline maps to OFF
        val onlineMsg = messages.first { it.topic.endsWith("/online/config") }
        val onlineJson = JSONObject(onlineMsg.payload)
        assertFalse(onlineJson.has("availability_topic"))
        assertEquals("ha_extended_alarm_clock/nachttisch_wecker/availability", onlineJson.getString("state_topic"))

        // Verify exceptions_count diagnostic sensor is declared
        val exceptionsMsg = messages.first { it.topic.endsWith("/exceptions_count/config") }
        val exceptionsJson = JSONObject(exceptionsMsg.payload)
        assertEquals("ha_extended_alarm_clock/nachttisch_wecker/state/exceptions_count", exceptionsJson.getString("state_topic"))
        assertEquals("diagnostic", exceptionsJson.getString("entity_category"))

        // Verify Event entity declares all 9 alarm event types
        val eventMsg = messages.first { it.topic.contains("/event/") }
        val eventTypes = JSONObject(eventMsg.payload).getJSONArray("event_types")
        assertEquals(AlarmEventType.entries.size, eventTypes.length())
    }

    @Test
    fun validationUtilsValidatesTimesDaysAndUrls() {
        assertTrue(ValidationUtils.isValidTime("06:30"))
        assertTrue(ValidationUtils.isValidTime("23:59"))
        assertFalse(ValidationUtils.isValidTime("24:00"))
        assertFalse(ValidationUtils.isValidTime("7:00"))

        assertEquals(setOf(1, 2, 3, 4, 5), ValidationUtils.parseDays("1,2,3,4,5"))
        assertNull(ValidationUtils.parseDays("0,1,2"))
        assertNull(ValidationUtils.parseDays("1,8"))

        assertTrue(ValidationUtils.isValidStreamUrl("https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3"))
        assertFalse(ValidationUtils.isValidStreamUrl("ftp://invalid.local/stream"))

        assertEquals("nachttisch_wecker", ValidationUtils.slugify("Nachttisch-Wecker"))
        assertEquals("schlafzimmer_ueber", ValidationUtils.slugify("Schlafzimmer Über"))
    }
}
