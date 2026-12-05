package de.alaze.haextendedalarmclock.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamWatchdogTest {

    private class FakeProbe(
        override var isPlaying: Boolean = false,
        override var isBuffering: Boolean = false,
        override var hasError: Boolean = false,
        override var currentPositionMs: Long = 0L
    ) : PlaybackProbe

    @Test
    fun healthyStreamConfirmsOncePositionTrulyAdvances() {
        val wd = StreamWatchdog(startTimeoutMs = 15_000L, stallTimeoutMs = 10_000L)
        val probe = FakeProbe(isPlaying = false, isBuffering = true, currentPositionMs = 0L)
        wd.start(nowMs = 0L, initialPosMs = 0L)

        // Buffering for 3 seconds
        assertEquals(WatchdogOutcome.WAITING_FOR_START, wd.tick(1_000L, probe))
        assertEquals(WatchdogOutcome.WAITING_FOR_START, wd.tick(3_000L, probe))
        assertFalse(wd.hasConfirmedStreamOk())

        // Player says playing, position advances -> confirmed!
        probe.isBuffering = false
        probe.isPlaying = true
        probe.currentPositionMs = 950L
        assertEquals(WatchdogOutcome.STREAM_OK_FIRST_TIME, wd.tick(4_000L, probe))
        assertTrue(wd.hasConfirmedStreamOk())

        // Subsequent ticks with advancing position stay OK
        probe.currentPositionMs = 1_950L
        assertEquals(WatchdogOutcome.OK, wd.tick(5_000L, probe))
        probe.currentPositionMs = 2_950L
        assertEquals(WatchdogOutcome.OK, wd.tick(6_000L, probe))
        assertFalse(wd.isFailed())
    }

    @Test
    fun streamNeverStartsTriggersFallbackAt15Seconds() {
        val wd = StreamWatchdog(startTimeoutMs = 15_000L, stallTimeoutMs = 10_000L)
        val probe = FakeProbe(isPlaying = false, isBuffering = true, currentPositionMs = 0L)
        wd.start(nowMs = 1_000L, initialPosMs = 0L)

        assertEquals(WatchdogOutcome.WAITING_FOR_START, wd.tick(10_000L, probe))
        assertEquals(WatchdogOutcome.WAITING_FOR_START, wd.tick(15_999L, probe))
        assertEquals(WatchdogOutcome.FALLBACK_START_TIMEOUT, wd.tick(16_000L, probe))
        assertTrue(wd.isFailed())
    }

    @Test
    fun playerReportsPlayingWithoutPositionProgressStillFails() {
        // Explicit requirement: "Player meldet playing" reicht nicht als Beweis!
        val wd = StreamWatchdog(startTimeoutMs = 15_000L, stallTimeoutMs = 10_000L)
        val probe = FakeProbe(isPlaying = true, isBuffering = false, currentPositionMs = 0L)
        wd.start(nowMs = 0L, initialPosMs = 0L)

        for (sec in 1..14) {
            assertEquals(WatchdogOutcome.WAITING_FOR_START, wd.tick(sec * 1_000L, probe))
        }
        assertFalse(wd.hasConfirmedStreamOk())
        assertEquals(WatchdogOutcome.FALLBACK_START_TIMEOUT, wd.tick(15_000L, probe))
    }

    @Test
    fun streamPlayerErrorTriggersImmediateFallback() {
        val wd = StreamWatchdog()
        val probe = FakeProbe(isPlaying = true, currentPositionMs = 500L)
        wd.start(nowMs = 0L, initialPosMs = 0L)
        assertEquals(WatchdogOutcome.STREAM_OK_FIRST_TIME, wd.tick(1_000L, probe))

        // Stream breaks with error
        probe.hasError = true
        assertEquals(WatchdogOutcome.FALLBACK_ERROR, wd.tick(2_000L, probe))
        assertTrue(wd.isFailed())
    }

    @Test
    fun bufferingStallOver10SecondsTriggersFallbackWhileShortRecoverySurvives() {
        val wd = StreamWatchdog(startTimeoutMs = 15_000L, stallTimeoutMs = 10_000L)
        val probe = FakeProbe(isPlaying = true, isBuffering = false, currentPositionMs = 1_000L)
        wd.start(nowMs = 0L, initialPosMs = 0L)
        assertEquals(WatchdogOutcome.STREAM_OK_FIRST_TIME, wd.tick(1_000L, probe))

        // Brief 4-second buffering -> recovers cleanly
        probe.isBuffering = true
        probe.isPlaying = false
        assertEquals(WatchdogOutcome.OK, wd.tick(2_000L, probe))
        assertEquals(WatchdogOutcome.OK, wd.tick(6_000L, probe))

        probe.isBuffering = false
        probe.isPlaying = true
        probe.currentPositionMs = 2_000L
        assertEquals(WatchdogOutcome.OK, wd.tick(7_000L, probe))

        // Long buffering >= 10s -> triggers fallback
        probe.isBuffering = true
        probe.isPlaying = false
        assertEquals(WatchdogOutcome.OK, wd.tick(8_000L, probe))
        assertEquals(WatchdogOutcome.OK, wd.tick(17_000L, probe))
        assertEquals(WatchdogOutcome.FALLBACK_BUFFERING_STALL, wd.tick(18_000L, probe))
    }

    @Test
    fun frozenPlaybackPositionWhilePlayingTriggersFallbackAfter10Seconds() {
        val wd = StreamWatchdog(startTimeoutMs = 15_000L, stallTimeoutMs = 10_000L)
        val probe = FakeProbe(isPlaying = true, isBuffering = false, currentPositionMs = 2_000L)
        wd.start(nowMs = 0L, initialPosMs = 0L)
        assertEquals(WatchdogOutcome.STREAM_OK_FIRST_TIME, wd.tick(1_000L, probe))

        // Player stays isPlaying=true but position freezes at 2_000ms
        assertEquals(WatchdogOutcome.OK, wd.tick(6_000L, probe))
        assertEquals(WatchdogOutcome.OK, wd.tick(10_999L, probe))
        assertEquals(WatchdogOutcome.FALLBACK_PLAYBACK_STALL, wd.tick(11_000L, probe))
    }
}
