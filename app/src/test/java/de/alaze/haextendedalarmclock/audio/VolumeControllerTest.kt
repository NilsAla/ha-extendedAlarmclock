package de.alaze.haextendedalarmclock.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeControllerTest {

    @Test
    fun percentToIndexMapsEchoShowSevenStepScaleCorrectly() {
        assertEquals(0, VolumeController.percentToIndex(0, 7))
        assertEquals(1, VolumeController.percentToIndex(15, 7))
        assertEquals(3, VolumeController.percentToIndex(47, 7))
        assertEquals(4, VolumeController.percentToIndex(56, 7))
        assertEquals(5, VolumeController.percentToIndex(70, 7))
        assertEquals(6, VolumeController.percentToIndex(90, 7))
        assertEquals(7, VolumeController.percentToIndex(100, 7))
    }

    @Test
    fun computeSoftwareGainSmoothsFadeBelowHardwareMinClamp() {
        // Echo Show 5 LineageOS 18.1 clamps non-privileged STREAM_ALARM to index 3/7 (~42.86%)
        val gainAt15 = VolumeController.computeSoftwareGain(
            desiredPercent = 15,
            effectiveStreamIndex = 3,
            maxStreamIndex = 7
        )
        val gainAt30 = VolumeController.computeSoftwareGain(
            desiredPercent = 30,
            effectiveStreamIndex = 3,
            maxStreamIndex = 7
        )
        val gainAt45 = VolumeController.computeSoftwareGain(
            desiredPercent = 45,
            effectiveStreamIndex = 3,
            maxStreamIndex = 7
        )
        val gainAt100 = VolumeController.computeSoftwareGain(
            desiredPercent = 100,
            effectiveStreamIndex = 7,
            maxStreamIndex = 7
        )

        assertEquals(0.35f, gainAt15, 0.02f)
        assertEquals(0.70f, gainAt30, 0.02f)
        assertTrue("Gain increases smoothly during fade", gainAt30 > gainAt15)
        assertEquals(1.0f, gainAt45, 0.001f)
        assertEquals(1.0f, gainAt100, 0.001f)
    }

    @Test
    fun computeSoftwareGainRespectsZeroAndMinimumFloor() {
        assertEquals(0f, VolumeController.computeSoftwareGain(0, 3, 7), 0.0001f)
        assertEquals(
            VolumeController.MIN_FADE_SOFTWARE_GAIN,
            VolumeController.computeSoftwareGain(1, 7, 7),
            0.0001f
        )
    }

    @Test
    fun shouldApplyStreamVolumeSkipsRedundantClampedCalls() {
        // Initial call always applies
        assertTrue(
            VolumeController.shouldApplyStreamVolume(
                force = false,
                lastEffectiveIndex = null,
                lastRequestedIndex = null,
                targetIndex = 1,
                currentIndex = 3
            )
        )
        // Repeated tick for the same clamped targetIndex (1 while OS clamps to 3) skips redundant IPC
        assertFalse(
            VolumeController.shouldApplyStreamVolume(
                force = false,
                lastEffectiveIndex = 3,
                lastRequestedIndex = 1,
                targetIndex = 1,
                currentIndex = 3
            )
        )
        // Advancing to a higher index above currentIndex applies
        assertTrue(
            VolumeController.shouldApplyStreamVolume(
                force = false,
                lastEffectiveIndex = 3,
                lastRequestedIndex = 3,
                targetIndex = 4,
                currentIndex = 3
            )
        )
        // Forced call always applies
        assertTrue(
            VolumeController.shouldApplyStreamVolume(
                force = true,
                lastEffectiveIndex = 3,
                lastRequestedIndex = 3,
                targetIndex = 3,
                currentIndex = 3
            )
        )
    }
}
